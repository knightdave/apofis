package pl.rycerz.apofis.ui.chat

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import pl.rycerz.apofis.chat.Question
import pl.rycerz.apofis.Connected
import pl.rycerz.apofis.api.HermesApi
import pl.rycerz.apofis.api.fixture
import pl.rycerz.apofis.chat.Command
import pl.rycerz.apofis.chat.Composer
import pl.rycerz.apofis.chat.ComposerNote
import pl.rycerz.apofis.chat.NoteKind
import pl.rycerz.apofis.db.ActiveRunEntity
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.SessionEntity
import pl.rycerz.apofis.run.RunFollower
import pl.rycerz.apofis.settings.Credentials
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.sync.ChatRepository
import pl.rycerz.apofis.sync.PendingState
import pl.rycerz.apofis.sync.SendQueue
import pl.rycerz.apofis.ui.FIXED_TODAY
import pl.rycerz.apofis.ui.theme.ApofisTheme
import pl.rycerz.apofis.run.Connection
import pl.rycerz.apofis.run.LiveReply

private const val KEY = "apofis-a"
private const val RUN = "run_1"

private fun digest(i: Int) = "%064x".format(i)

/** Slash commands through the one submit path: a real view model, queue and follower over a local server. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class CommandDispatchTest {
    @get:Rule
    val rule = createComposeRule()

    private lateinit var server: MockWebServer
    private lateinit var db: AppDatabase
    private lateinit var connected: Connected
    private lateinit var follower: RunFollower
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val routes = ConcurrentHashMap<String, (RecordedRequest) -> MockResponse>()
    private val requests = CopyOnWriteArrayList<RecordedRequest>()
    private val stores = CopyOnWriteArrayList<ViewModelStore>()
    private val chats = CopyOnWriteArrayList<ChatViewModel>()
    private val latches = CopyOnWriteArrayList<CountDownLatch>()

    /** When set, a store waits before its transaction until it completes. */
    @Volatile private var storeGate: CompletableDeferred<Unit>? = null

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                return routes["${request.method} ${request.target.substringBefore('?')}"]?.invoke(request) ?: MockResponse.Builder().code(500).build()
            }
        }
        server.start()
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).allowMainThreadQueries().build()
        val api = HermesApi(server.url("/").toString(), "secret-key")
        lateinit var f: RunFollower
        val queue = SendQueue(
            api, db, { s, r -> f.onRunStarted(s, r) }, System::currentTimeMillis, instructions = { storeGate?.await(); null },
            readImage = { ByteArray(10) }, imageSize = { 10L },
        )
        val repo = ChatRepository(api, db, System::currentTimeMillis, queue)
        f = RunFollower(api, db, repo, scope, delayMs = { delay(minOf(it, 20L)) })
        follower = f
        val composer = Composer(CoroutineScope(SupervisorJob(scope.coroutineContext.job) + Dispatchers.IO))
        connected = Connected(Credentials(server.url("/").toString(), "secret-key"), api, db, repo, queue, f, AtomicBoolean(true), scope, composer)
    }

    @After
    fun tearDown() {
        latches.forEach { it.countDown() }
        storeGate?.complete(Unit)
        val jobs = chats.map { it.viewModelScope.coroutineContext.job }
        stores.forEach { it.clear() }
        runBlocking { withTimeout(60_000) { jobs.joinAll() } }
        follower.pauseAll()
        runBlocking { withTimeout(60_000) { scope.coroutineContext.job.cancelAndJoin() } }
        db.close()
        server.close()
        Dispatchers.resetMain()
    }

    private fun latch() = CountDownLatch(1).also { latches += it }

    private fun vm(onNew: () -> Unit = {}): ChatViewModel {
        val store = ViewModelStore().also { stores += it }
        return ViewModelProvider.create(store, viewModelFactory { initializer { ChatViewModel(KEY, connected, onNew = onNew) } })[ChatViewModel::class]
            .also { chats += it }
    }

    private fun json(code: Int, body: String) = { _: RecordedRequest -> MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json").build() }

    /** A chat; one on the server answers its history fetch with no rows. */
    private suspend fun session(onServer: Boolean = false) = db.sessionDao().also {
        routes["GET /api/sessions/$KEY/messages"] = json(200, """{"session_id":"$KEY","data":[]}""")
    }.upsert(
        SessionEntity(
            key = KEY, currentId = KEY, lineageIds = "", title = "Plans", pinned = false, archived = false, startedAt = 1.0,
            lastActiveAt = null, messageCount = 0, preview = null, stale = false, existsOnServer = onServer,
        ),
    )

    /** A live run of [KEY] whose stream stays open until the test ends. */
    private suspend fun heldRun() {
        routes["GET /v1/runs/$RUN"] = json(
            200,
            """{"object":"hermes.run","run_id":"$RUN","status":"running","session_id":"$KEY","admission_id":"adm_1","execution_generation":3,"output":"","pending_controls":[]}""",
        )
        val release = latch()
        routes["GET /v1/runs/$RUN/events"] = {
            release.await(10, TimeUnit.SECONDS)
            MockResponse.Builder().body(": open\n\nid: 9\ndata: {\"event\":\"run.completed\",\"seq\":9}\n\n").addHeader("Content-Type", "text/event-stream").build()
        }
        follower.resumeAll()
        db.activeRunDao().upsert(ActiveRunEntity(RUN, KEY, null, "running", 1L))
        follower.onRunStarted(KEY, RUN)
    }

    private fun titled(title: String) = json(200, """{"object":"hermes.session","session":{"id":"$KEY","source":"api_server","title":"$title","pinned":false,"archived":false,"hidden":false,"started_at":1.0,"message_count":0}}""")

    private fun ChatViewModel.type(text: String) = onDraftChange(composer().draft, text)

    /** The screen's Send, for the run it shows. */
    private fun ChatViewModel.send() = onSendClick(state.value.live?.runId, state.value.answer?.question)

    private suspend fun ChatViewModel.await(condition: (ChatUiState) -> Boolean): ChatUiState =
        withContext(Dispatchers.Default) {
            withTimeoutOrNull(60_000) { state.first(condition) } ?: throw AssertionError("no such state within 60 s; last status ${state.value.status}")
        }

    private suspend fun until(condition: suspend () -> Boolean) = withContext(Dispatchers.Default) { withTimeout(60_000) { while (!condition()) delay(5) } }

    /** Waits until the opening's history fetch ended, so it holds the repository's lock no longer. */
    private suspend fun ChatViewModel.opened() {
        until { lines().any { it.startsWith("GET /api/sessions/$KEY/messages") } }
        await { !it.firstLoad }
    }

    private suspend fun settled() = withContext(Dispatchers.Default) { withTimeout(60_000) { connected.composer.settle() } }

    /** Runs [action] and waits for the coroutines it started and the holder's stores to end. */
    private suspend fun ChatViewModel.ended(action: () -> Boolean): Boolean {
        val parent = viewModelScope.coroutineContext.job
        val before = parent.children.toSet()
        val result = action()
        val started = parent.children.filter { it !in before }.toList()
        withContext(Dispatchers.Default) { withTimeout(60_000) { started.joinAll() } }
        settled()
        return result
    }

    private fun composer() = connected.composer.current(KEY)
    private suspend fun rows() = db.pendingSendDao().rows(KEY)
    private fun lines() = requests.map { "${it.method} ${it.target}" }
    private fun writes() = requests.filter { it.method != "GET" }

    private fun photo() = connected.composer.addImages(KEY, 1).single().also { connected.composer.setImage(it, digest(1)) }

    @Test
    fun unknownCommandSendsNothing() = runBlocking<Unit> {
        session()
        val vm = vm()
        photo()
        vm.type("/status now")
        assertFalse(vm.ended { vm.send() })
        assertEquals(ComposerNote(NoteKind.CMD_UNKNOWN, "/status"), composer().note)
        assertEquals("/status now", composer().draft)
        assertEquals(1, composer().images.size)
        assertEquals(emptyList<String>(), lines())
    }

    @Test
    fun filePathSent() = runBlocking<Unit> {
        session()
        val vm = vm()
        vm.type("/etc/hosts is broken")
        assertTrue(vm.ended { vm.send() })
        assertEquals("/etc/hosts is broken", rows().single().text)
    }

    @Test
    fun aCommandThatCannotRunSaysWhyAndKeepsTheDraft() = runBlocking<Unit> {
        session()
        val vm = vm()
        fun refused(line: String, note: ComposerNote) {
            vm.type(line)
            assertFalse(line, vm.send())
            assertEquals(line, note, composer().note)
            assertEquals(line, composer().draft)
        }
        refused("/new please", ComposerNote(NoteKind.CMD_NO_TEXT, "/new"))
        refused("/queue  ", ComposerNote(NoteKind.CMD_NEEDS_TEXT))
        refused("/stop", ComposerNote(NoteKind.CMD_NOTHING_RUNNING))
        refused("/steer go", ComposerNote(NoteKind.CMD_NOTHING_RUNNING))
        photo()
        refused("/steer look", ComposerNote(NoteKind.CMD_STEER_NO_IMAGES))
        assertEquals(1, composer().images.size)
        assertTrue(rows().isEmpty())
        assertTrue(writes().isEmpty())
    }

    @Test
    fun newStartsANewChatAndClearsTheLine() = runBlocking<Unit> {
        session()
        var started = 0
        val vm = vm(onNew = { started++ })
        vm.type("/new")
        assertTrue(vm.send())
        assertEquals(1, started)
        assertEquals("", composer().draft)
    }

    @Test
    fun steerStoresArgumentOnly() = runBlocking<Unit> {
        session(onServer = true)
        routes["POST /v1/runs/$RUN/steer"] = json(200, fixture("steer_response.json"))
        heldRun()
        val vm = vm()
        vm.await { it.live?.status == "running" }
        vm.type("/steer  go left ")
        assertTrue(vm.ended { vm.send() })
        val row = rows().single()
        assertEquals(PendingState.STEERED, row.state)
        assertEquals("go left", row.text)
        val steer = requests.single { it.target == "/v1/runs/$RUN/steer" }.body!!.utf8()
        assertTrue(steer, steer.contains("go left") && !steer.contains("/steer"))
        assertEquals("", composer().draft)
    }

    @Test
    fun steerAfterRunEndedCreatesNoRun() = runBlocking<Unit> {
        session(onServer = true)
        heldRun()
        val vm = vm()
        vm.await { it.live?.status == "running" }
        storeGate = CompletableDeferred()
        vm.type("/steer go left")
        assertTrue(vm.send())
        db.activeRunDao().delete(RUN) // it ends before the insert
        storeGate!!.complete(Unit)
        settled()
        assertEquals("/steer go left", composer().unsent?.text)
        assertTrue(rows().isEmpty())
        assertTrue(lines().none { it.startsWith("POST") })
    }

    @Test
    fun queueStoresTheTextAndPhotoOnce() = runBlocking<Unit> {
        session(onServer = true)
        heldRun()
        val vm = vm()
        vm.await { it.live != null }
        photo()
        storeGate = CompletableDeferred()
        vm.type("/queue later please")
        assertTrue(vm.send())
        assertFalse("a second Enter", vm.send())
        storeGate!!.complete(Unit)
        settled()
        val row = rows().single()
        assertEquals("later please", row.text)
        assertEquals(digest(1), row.images)
        assertEquals(PendingState.QUEUED, row.state) // never a steer, though a run is running
        assertEquals("", composer().draft)
        assertTrue(composer().images.isEmpty())
        assertTrue(lines().none { it.startsWith("POST") })
    }

    @Test
    fun queueWithoutRunStartsNow() = runBlocking<Unit> {
        session(onServer = true)
        routes["POST /v1/runs"] = json(202, """{"run_id":"run_9","status":"started","replayed":false}""")
        val vm = vm()
        vm.type("/queue now please")
        assertTrue(vm.ended { vm.send() })
        assertTrue(requests.single { it.target == "/v1/runs" }.body!!.utf8().contains("now please"))
    }

    @Test
    fun titleRenames() = runBlocking<Unit> {
        session(onServer = true)
        routes["PATCH /api/sessions/$KEY"] = titled("Hello world")
        val vm = vm()
        vm.type("/title  Hello   world ")
        assertTrue(vm.ended { vm.send() })
        assertEquals("", composer().draft)
        assertEquals("Hello   world", JSONObject(requests.single { it.method == "PATCH" }.body!!.utf8()).getString("title"))
        vm.await { it.title == "Hello world" }
    }

    @Test
    fun titleRefusedKeepsDraft() = runBlocking<Unit> {
        session(onServer = true)
        routes["PATCH /api/sessions/$KEY"] = json(400, """{"error":{"code":"invalid_title","message":"Title is already in use"}}""")
        val vm = vm()
        vm.opened()
        vm.type("/title Taken")
        assertTrue(vm.ended { vm.send() })
        assertEquals(ComposerNote(NoteKind.CMD_TITLE_REFUSED), composer().note)
        assertEquals("/title Taken", composer().draft)
        assertEquals("Plans", db.sessionDao().get(KEY)!!.title)
    }

    /** The chat is left while its new title waits behind another request: the title is stored all the same. */
    @Test
    fun aTitleSurvivesLeavingItsChat() = runBlocking<Unit> {
        session(onServer = true)
        val list = latch()
        routes["GET /api/sessions"] = {
            list.await(10, TimeUnit.SECONDS)
            json(200, """{"object":"list","data":[{"id":"$KEY","source":"api_server","title":"Plans","pinned":false,"archived":false,"hidden":false,""" +
                """"started_at":1.0,"last_active":1.0,"message_count":0,"preview":null}],"has_more":false}""")(it)
        }
        routes["PATCH /api/sessions/$KEY"] = titled("Hello")
        val vm = vm()
        vm.opened()
        val refresh = scope.launch { connected.repo.refreshSessions() }
        until { lines().any { it.startsWith("GET /api/sessions?") } }
        vm.type("/title Hello")
        assertTrue(vm.send())
        stores.last().clear()
        assertTrue("the title still waits behind the list", writes().isEmpty())
        list.countDown()
        withContext(Dispatchers.Default) { withTimeout(60_000) { refresh.join() } }
        until { composer().draft.isEmpty() }
        assertEquals("Hello", db.sessionDao().get(KEY)!!.title)
    }

    @Test
    fun paletteStopStopsTheRun() = runBlocking<Unit> {
        session()
        routes["POST /v1/runs/$RUN/stop"] = json(200, """{"run_id":"$RUN","status":"stopping"}""")
        heldRun()
        val vm = vm()
        vm.await { it.live != null }
        vm.type("/st")
        assertTrue(vm.ended { vm.onCommand(Command.STOP, RUN) })
        assertEquals("", composer().draft)
        assertEquals(1, lines().count { it.endsWith("/stop") })
    }

    /** The line was replaced under the palette row: the command would clear what it was not tapped for. */
    @Test
    fun aPaletteTapForAnotherLineDoesNothing() = runBlocking<Unit> {
        session()
        val vm = vm()
        vm.type("my long draft")
        assertFalse(vm.ended { vm.onCommand(Command.NEW, null) })
        assertEquals("my long draft", composer().draft)
    }

    @Test
    fun modelAndReasoningOpenTheirSheets() = runBlocking<Unit> {
        session()
        val vm = vm()
        vm.type("/model")
        assertTrue(vm.ended { vm.send() })
        assertTrue(vm.await { it.sheet != null }.sheet is ChoiceSheet.Model)
        vm.closeSheet()
        vm.type("/reasoning")
        assertTrue(vm.ended { vm.send() })
        vm.await { it.sheet == ChoiceSheet.Reasoning }
        assertEquals("", composer().draft)
        assertTrue(rows().isEmpty())
    }

    @Test
    fun fastTogglesAndSaysSo() = runBlocking<Unit> {
        session()
        val vm = vm()
        for (on in listOf(true, false)) {
            vm.type("/fast")
            assertTrue(vm.ended { vm.send() })
            assertEquals(ComposerNote(if (on) NoteKind.FAST_ON else NoteKind.FAST_OFF), composer().note)
            assertEquals(on, db.sessionDao().get(KEY)!!.fast)
            assertEquals("", composer().draft)
        }
    }

    @Test
    fun drawnRunIsTheSteerTarget() = runBlocking<Unit> {
        session(onServer = true)
        heldRun()
        val vm = vm()
        vm.await { it.live != null }
        vm.type("about the old reply")
        assertTrue(vm.ended { vm.onSendClick("run_0", null) }) // drawn for a run that has ended: queued, not steering run_1
        assertEquals(PendingState.QUEUED, rows().single().state)
        assertTrue(lines().none { it.endsWith("/steer") })
    }

    /** The screen's Steer passes the run it was drawn for, through the gate. */
    @Test
    fun steerButtonPassesItsDrawnRun() {
        val passed = CopyOnWriteArrayList<String?>()
        val actions = object : ChatActions {
            override fun onSendClick(steerRun: String?, asked: Question?): Boolean = passed.add(steerRun).let { false }
        }
        val live = LiveReply(RUN, "running", "", emptyList(), null, Connection.LIVE)
        val state = ChatUiState(KEY, "Plans", StatusLine.WORKING, emptyList(), ComposerMode.STEER, "and also", live = live)
        rule.setContent {
            ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
                ChatScreen(state, actions, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY)
            }
        }
        rule.onNode(hasTestTag(SEND_TAG)).performClick()
        assertEquals(listOf<String?>(RUN), passed)
    }
}
