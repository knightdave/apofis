package pl.rycerz.apofis.ui.chat

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.time.ZoneOffset
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.apofis.Connected
import pl.rycerz.apofis.api.HermesApi
import pl.rycerz.apofis.api.PendingControl
import org.json.JSONObject
import pl.rycerz.apofis.chat.Answer
import pl.rycerz.apofis.chat.ComposeError
import pl.rycerz.apofis.chat.Composer
import pl.rycerz.apofis.chat.Question
import pl.rycerz.apofis.chat.UserMessage
import pl.rycerz.apofis.db.ActiveRunEntity
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.SessionEntity
import pl.rycerz.apofis.run.Connection
import pl.rycerz.apofis.run.LiveReply
import pl.rycerz.apofis.run.RunFollower
import pl.rycerz.apofis.settings.Credentials
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.sync.ChatRepository
import pl.rycerz.apofis.sync.SendQueue
import pl.rycerz.apofis.ui.FIXED_NOW
import pl.rycerz.apofis.ui.FIXED_TODAY
import pl.rycerz.apofis.ui.shot
import pl.rycerz.apofis.ui.theme.ApofisTheme

private const val KEY = "apofis-a"
private const val RUN = "run_1"

private fun digest(i: Int) = "%064x".format(i)

/**
 * A clarify question answered through the composer: a real view model, queue and follower over a stand-in server.
 * [show] serves a `clarify.request` event, and the status read lists its question from then on.
 */
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class ClarifyComposerTest {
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
    private val holds = CopyOnWriteArrayList<CompletableFuture<() -> MockResponse>>()
    private val frames = LinkedBlockingQueue<Pair<String, String?>>() // an event's body and the pending_controls from it on
    private val seq = AtomicLong(0)
    @Volatile private var pendingJson = "" // what the status read lists as pending_controls

    /** How the server answers the next clarify POST; by default it takes the answer for the question posted, which goes. */
    @Volatile private var onClarify: (RecordedRequest) -> MockResponse = { pendingJson = ""; resolved(posted(it)) }

    @Before
    fun setUp() {
        rule.mainClock.autoAdvance = false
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
        val queue = SendQueue(api, db, { s, r -> f.onRunStarted(s, r) }, System::currentTimeMillis, readImage = { ByteArray(10) }, imageSize = { 10L })
        val repo = ChatRepository(api, db, System::currentTimeMillis, queue)
        f = RunFollower(api, db, repo, scope, delayMs = { delay(minOf(it, 20L)) })
        follower = f
        val composer = Composer(CoroutineScope(SupervisorJob(scope.coroutineContext.job) + Dispatchers.IO))
        connected = Connected(Credentials(server.url("/").toString(), "secret-key"), api, db, repo, queue, f, AtomicBoolean(true), scope, composer)
        routes["POST /v1/runs/$RUN/clarify"] = { onClarify(it) }
        routes["POST /v1/runs/$RUN/stop"] = json(200, """{"run_id":"$RUN","status":"stopping"}""")
    }

    @After
    fun tearDown() {
        holds.forEach { it.complete { MockResponse.Builder().code(500).build() } }
        repeat(4) { frames.put("id: 999\ndata: {\"event\":\"run.completed\",\"seq\":999}\n\n" to null) }
        val jobs = chats.map { it.viewModelScope.coroutineContext.job }
        stores.forEach { it.clear() }
        runBlocking { withTimeout(60_000) { jobs.joinAll() } }
        follower.pauseAll()
        runBlocking { withTimeout(60_000) { scope.coroutineContext.job.cancelAndJoin() } }
        db.close()
        server.close()
        Dispatchers.resetMain()
    }

    // ---- the stand-in server ----

    private fun response(code: Int, body: String) = MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json").build()
    private fun json(code: Int, body: String) = { _: RecordedRequest -> response(code, body) }
    private fun resolved(id: String = "q_a") = response(200, """{"run_id":"$RUN","status":"resolved","prompt_id":"$id"}""")
    private fun posted(r: RecordedRequest) = JSONObject(r.body!!.utf8()).getString("request_id")

    private fun clarify(id: String = "q_a", choices: List<String> = emptyList(), multi: Boolean = false) =
        """{"kind":"clarify","prompt_id":"$id","execution_generation":3,"command":null,"question":"Which folder?",""" +
            """"choices":[${choices.joinToString { JSONObject.quote(it) }}],"multi_select":$multi}"""

    private val twoChoices = listOf("Downloads", "Desktop")

    /** A running run of [KEY] displaying [pending]; its event stream sends what [frames] gets, then drops and resumes. */
    private suspend fun run(pending: String) {
        pendingJson = pending
        routes["GET /v1/runs/$RUN"] = {
            response(200, """{"object":"hermes.run","run_id":"$RUN","status":"running","session_id":"$KEY","admission_id":"adm_1","execution_generation":3,"output":"","pending_controls":[$pendingJson]}""")
        }
        routes["GET /v1/runs/$RUN/events"] = {
            val (body, next) = frames.poll(60, TimeUnit.SECONDS) ?: ("" to null)
            next?.let { pendingJson = it }
            MockResponse.Builder().body(": open\n\n$body").addHeader("Content-Type", "text/event-stream").build()
        }
        follower.resumeAll()
        db.activeRunDao().upsert(ActiveRunEntity(RUN, KEY, null, "running", 1L))
        follower.onRunStarted(KEY, RUN)
        show(pending)
    }

    private fun show(pending: String) {
        val n = seq.incrementAndGet()
        frames.put("id: $n\ndata: {\"event\":\"clarify.request\",\"seq\":$n}\n\n" to pending)
    }

    /** The next clarify POST waits until the test completes the returned future with its response. */
    private fun holdClarify(): CompletableFuture<() -> MockResponse> {
        val f = CompletableFuture<() -> MockResponse>().also { holds += it }
        onClarify = { f.get(60, TimeUnit.SECONDS)() }
        return f
    }

    private fun posts(path: String) = requests.filter { it.method == "POST" && it.target.endsWith(path) }
    private fun answers() = posts("/clarify").map { it.body!!.utf8() }

    // ---- the chat ----

    private fun vm(): ChatViewModel {
        val store = ViewModelStore().also { stores += it }
        return ViewModelProvider.create(store, viewModelFactory { initializer { ChatViewModel(KEY, connected) } })[ChatViewModel::class].also { chats += it }
    }

    private fun composer() = connected.composer.current(KEY)
    private suspend fun rows() = db.pendingSendDao().rows(KEY)

    /** The screen's Send, for the run it shows. */
    private fun ChatViewModel.send() = onSendClick(state.value.live?.runId, state.value.answer?.question)

    /** A user edit of the field as it is now, as the screen makes it. */
    private fun ChatViewModel.type(text: String) = onDraftChange(composer().let { it.answer?.text ?: it.draft }, text)

    private fun draft(text: String) = connected.composer.edit(KEY, composer().draft, text)
    private fun photo() = connected.composer.addImages(KEY, 1).single().also { connected.composer.setImage(it, digest(1)) }

    private suspend fun ChatViewModel.await(condition: (ChatUiState) -> Boolean): ChatUiState =
        withContext(Dispatchers.Default) {
            withTimeoutOrNull(60_000) { state.first(condition) } ?: throw AssertionError("no such state within 60 s; last status ${state.value.status}")
        }

    private suspend fun until(condition: suspend () -> Boolean) = withContext(Dispatchers.Default) { withTimeout(60_000) { while (!condition()) delay(5) } }

    private suspend fun settled() = withContext(Dispatchers.Default) { withTimeout(60_000) { connected.composer.settle() } }

    /** Runs [action] and waits for the view model coroutines it started to end. */
    private suspend fun ViewModel.ended(action: () -> Boolean): Boolean {
        val parent = viewModelScope.coroutineContext.job
        val before = parent.children.toSet()
        val result = action()
        val started: List<Job> = parent.children.filter { it !in before }.toList()
        withContext(Dispatchers.Default) { withTimeout(60_000) { started.joinAll() } }
        settled()
        return result
    }

    /** A chat on this phone whose live run displays [pending], its view model showing the answer buffer. */
    private suspend fun answering(pending: String = clarify(), before: () -> Unit = {}): ChatViewModel =
        chat(pending, before).also { it.await { s -> s.composer == ComposerMode.ANSWER } }

    private suspend fun chat(pending: String, before: () -> Unit): ChatViewModel {
        db.sessionDao().upsert(
            SessionEntity(
                key = KEY, currentId = KEY, lineageIds = "", title = "Plans", pinned = false, archived = false, startedAt = 1.0,
                lastActiveAt = null, messageCount = 0, preview = null, stale = false, existsOnServer = false,
            ),
        )
        before()
        run(pending)
        return vm()
    }

    // ---- the answer and its outcome ----

    @Test
    fun sendAnswersClarify() = runBlocking<Unit> {
        val vm = answering()
        vm.type("Downloads")
        assertTrue(vm.send())
        vm.await { it.answer == null && it.live?.pending == null }
        val body = answers().single()
        assertTrue(body, body.contains("\"request_id\":\"q_a\"") && body.contains("\"execution_generation\":3") && body.contains("\"answer\":\"Downloads\""))
        assertTrue(posts("/steer").isEmpty())
        assertTrue(rows().isEmpty())
    }

    @Test
    fun draftKeptAcrossQuestion() = runBlocking<Unit> {
        val vm = answering(before = { draft("my draft"); photo() })
        assertEquals("", vm.state.value.draft)
        assertTrue(vm.state.value.images.isEmpty())
        vm.type("Downloads")
        assertTrue(vm.send())
        val back = vm.await { it.answer == null && it.live?.pending == null }
        assertEquals("my draft", back.draft)
        assertEquals(listOf(digest(1)), back.images.map { it.digest })
    }

    @Test
    fun newViewModelStartsOnTheAnswer() = runBlocking<Unit> {
        val vm = answering(before = { draft("my draft") })
        vm.type("Downloads")
        val next = vm().state.value
        assertEquals(ComposerMode.ANSWER, next.composer)
        assertEquals("Downloads", next.draft)
    }

    @Test
    fun doubleAnswerSendsOnce() = runBlocking<Unit> {
        val vm = answering()
        vm.type("Downloads")
        val post = holdClarify()
        assertTrue(vm.send())
        assertFalse(vm.send())
        until { posts("/clarify").size == 1 }
        assertFalse(vm.send())
        post.complete { pendingJson = ""; resolved() }
        vm.await { it.answer == null && it.live?.pending == null }
        assertEquals(1, posts("/clarify").size)
    }

    @Test
    fun answer409Expires() = expires(409, "approval_not_pending")

    @Test
    fun answer404Expires() = expires(404, "run_not_found")

    private fun expires(code: Int, error: String) = runBlocking<Unit> {
        val vm = answering(before = { draft("my draft") })
        vm.type("Downloads")
        onClarify = { pendingJson = ""; response(code, """{"error":{"code":"$error"}}""") }
        assertTrue(vm.send())
        val s = vm.await { it.answer == null && it.unsent != null }
        assertEquals("Downloads", s.unsent!!.text)
        assertEquals(ComposeError.ANSWER_EXPIRED, s.unsent!!.error)
        assertEquals("my draft", s.draft)
    }

    @Test
    fun typedAnswerJoinsTheUnsentTextAlreadyThere() = runBlocking<Unit> {
        val vm = answering(before = {
            draft("lost words")
            connected.composer.send(KEY) { _, _ -> error("not stored") }
            runBlocking { settled() }
            draft("later draft")
        })
        vm.type("Desktop")
        val drawn = vm.state.value.answer!!.question
        show("")
        val s = vm.await { it.live?.pending == null && it.answer == null }
        assertFalse("Answer tapped on the field not yet redrawn", vm.onSendClick(RUN, drawn))
        assertEquals("lost words\n\nDesktop", s.unsent?.text)
        assertEquals("later draft", s.draft)
        assertTrue(posts("/clarify").isEmpty())
    }

    @Test
    fun aQuestionThatComesWhileADraftIsStoredGetsItsFieldAfterwards() = runBlocking<Unit> {
        val stored = CompletableDeferred<Unit>()
        val vm = chat(clarify()) {
            draft("on its way")
            connected.composer.send(KEY) { _, _ -> stored.await() }
        }
        val waiting = vm.await { it.live?.pending != null }
        assertNull(waiting.answer)
        assertEquals("on its way", waiting.draft)
        stored.complete(Unit)
        assertEquals("", vm.await { it.composer == ComposerMode.ANSWER }.draft)
    }

    @Test
    fun unclearFailureKeepsAnswerEditable() = runBlocking<Unit> {
        val vm = answering()
        vm.type("Downloads")
        onClarify = json(500, """{"error":{"code":"internal"}}""")
        assertTrue(vm.ended { vm.send() })
        val s = vm.await { !it.sending && it.status == StatusLine.SERVER_ERROR }
        assertEquals("Downloads", s.draft)
        assertEquals(ComposerMode.ANSWER, s.composer)
        onClarify = { pendingJson = ""; resolved() }
        vm.type("Downloads, please")
        assertTrue(vm.send())
        vm.await { it.answer == null && it.live?.pending == null }
        assertTrue(answers().last().contains("\"answer\":\"Downloads, please\""))
    }

    @Test
    fun aNewQuestionWhileSendingGetsItsOwnField() = runBlocking<Unit> {
        val vm = answering()
        vm.type("Downloads")
        val a = holdClarify()
        assertTrue(vm.send())
        until { posts("/clarify").size == 1 }
        show(clarify("q_b"))
        vm.await { it.live?.pending?.requestId == "q_b" }
        a.complete { resolved() }
        val b = vm.await { it.answer?.question?.requestId == "q_b" }
        assertEquals("", b.answer?.text)
        assertFalse(b.sending)
        assertNull(b.unsent)
    }

    /** The answer was taken but the run still reports the question: it is not asked again. */
    @Test
    fun sentQuestionStaysClosed() = runBlocking<Unit> {
        val vm = answering(clarify(choices = twoChoices))
        vm.type("Downloads")
        onClarify = { resolved(posted(it)) }
        assertTrue(vm.ended { vm.send() })
        assertEquals("q_a", vm.await { it.answer == null }.live?.pending?.requestId)
        assertFalse(vm.ended { vm.onClarify(RUN, "q_a", 3, "Desktop"); false })
        assertEquals(1, posts("/clarify").size)
    }

    @Test
    fun queueInAnswerModeSendsNoImages() = runBlocking<Unit> {
        val vm = answering(before = { draft("with photo"); photo() })
        vm.type("/queue later")
        assertTrue(vm.ended { vm.send() })
        val row = rows().single()
        assertEquals("later", row.text)
        assertEquals("", row.images)
        assertEquals("with photo", composer().draft)
        assertEquals("q_a", composer().answer?.question?.requestId) // the question still waits
        assertTrue(posts("/clarify").isEmpty())
    }

    @Test
    fun choiceSendsItsLabelOnce() = runBlocking<Unit> {
        val vm = answering(clarify(choices = twoChoices))
        vm.type("my own words")
        val post = holdClarify()
        vm.onClarify(RUN, "q_a", 3, "Desktop")
        vm.onClarify(RUN, "q_a", 3, "Downloads")
        until { posts("/clarify").size == 1 }
        assertEquals("my own words", vm.state.value.draft) // a choice never edits the field
        post.complete { pendingJson = ""; resolved() }
        vm.await { it.answer == null && it.live?.pending == null }
        val body = answers().single()
        assertTrue(body, body.contains("\"answer\":\"Desktop\""))
    }

    // ---- the hosted screen ----

    private val overlays = Overlays()

    @Composable
    private fun Screen(actions: ChatActions, state: ChatUiState) = ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
        CompositionLocalProvider(LocalAnswerClock provides { rule.mainClock.currentTime }, LocalOverlays provides overlays) {
            ChatScreen(state, actions, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY)
        }
    }

    private fun tick(ms: Long = 16) {
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(ms)
    }

    /** Draws frames until [shown], at most ten. */
    private fun draw(shown: () -> Boolean) {
        repeat(10) {
            if (shown()) return
            tick()
        }
        assertTrue("not drawn within ten frames", shown())
    }

    /** Runs a UI [action] and waits for the view model coroutines it started to end. */
    private fun ChatViewModel.after(action: () -> Unit) = runBlocking<Unit> { ended { action(); true } }

    private fun exists(m: SemanticsMatcher) = rule.onAllNodes(m).fetchSemanticsNodes().isNotEmpty()

    private val answerButton = hasTestTag(SEND_TAG) and hasContentDescription("Answer")
    private fun field() = rule.onNodeWithTag(FIELD_TAG)
    private fun primary() = rule.onNodeWithTag(SEND_TAG)
    private fun fieldText() = field().fetchSemanticsNode().config[SemanticsProperties.EditableText].text
    private fun choice(label: String) = rule.onNode(hasText(label) and hasClickAction())

    /** Hosts the chat answering [pending]; returns once Answer shows. */
    private fun hosted(pending: String = clarify()): ChatViewModel {
        val vm = runBlocking { answering(pending) }
        rule.setContent {
            val state by vm.state.collectAsState()
            Screen(vm, state)
        }
        draw { exists(answerButton) }
        tick()
        return vm
    }

    private fun sentOnce(text: String, request: String) {
        val body = JSONObject(answers().single())
        assertEquals(request, body.getString("request_id"))
        assertEquals(text, body.getString("answer"))
    }

    @Test
    fun answerModeAsksForTheAnswerAndOffersStop() {
        val vm = hosted()
        assertTrue(exists(hasText("Your answer")))
        rule.onNode(hasContentDescription("Add photos")).assertIsNotEnabled()
        primary().assertIsNotEnabled()
        field().performTextInput("Downloads")
        draw { fieldText() == "Downloads" }
        primary().assertIsEnabled()
        tick(400)
        vm.after { rule.onNodeWithTag(STOP_TAG).performClick() }
        assertEquals(1, posts("/stop").size)
        assertTrue(posts("/clarify").isEmpty())
    }

    /** A tap right after the question appears is not meant for it. */
    @Test
    fun choicePressFollowsTheGuard() {
        val vm = hosted(clarify(choices = twoChoices))
        vm.after { choice("Desktop").performClick() }
        assertTrue(posts("/clarify").isEmpty())
        tick(400)
        vm.after { choice("Desktop").performClick() }
        sentOnce("Desktop", "q_a")
    }

    /** A press on A's choice released while B (same labels) is displayed: B never gets it. */
    @Test
    fun choiceForChangedRequestSendsNothing() {
        val vm = hosted(clarify(choices = twoChoices))
        tick(400)
        choice("Desktop").performTouchInput { down(center) }
        show(clarify("q_b", choices = twoChoices))
        runBlocking { vm.await { it.answer?.question?.requestId == "q_b" } }
        repeat(3) { tick() }
        tick(400)
        vm.after { choice("Desktop").performTouchInput { up() } }
        assertTrue(posts("/clarify").isEmpty())
        vm.after { choice("Desktop").performClick() }
        sentOnce("Desktop", "q_b")
    }

    @Test
    fun manyOrMultiSelectChoicesCannotBeTapped() {
        val five = listOf("One", "Two", "Three", "Four", "Five")
        val vm = hosted(clarify(choices = five))
        assertTrue(five.none { exists(hasText(it)) }) // more than four: the field answers
        show(clarify("q_b", choices = twoChoices, multi = true))
        runBlocking { vm.await { it.answer?.question?.requestId == "q_b" && it.live?.pending?.requestId == "q_b" } }
        draw { exists(hasText("Desktop")) }
        assertFalse(exists(hasText("Desktop") and hasClickAction()))
    }

    /** The golden: a question with two choices, a typed answer in the composer. */
    @Test
    fun chat_clarify_answer() {
        rule.mainClock.autoAdvance = true
        val pending = PendingControl("clarify", "q_a", 3, null, "Which folder should I clean up first?", twoChoices)
        val live = LiveReply(RUN, "running", "Checking the folders.", emptyList(), pending, Connection.LIVE)
        val items = listOf(UserMessage("u1", "Clean up my files, please.", false, FIXED_NOW))
        val text = "Downloads, then Desktop"
        val state = ChatUiState(
            KEY, "Files", StatusLine.WORKING, items, ComposerMode.ANSWER, text, "hermes.example", live,
            answer = Answer(Question(RUN, "q_a", 3), text),
        ).withLive { FIXED_NOW }
        rule.shot("chat_clarify_answer") { ChatScreen(state, object : ChatActions {}, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY) }
    }
}
