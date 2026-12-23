package pl.rycerz.apofis.ui.chat

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.hasAnyAncestor
import pl.rycerz.apofis.sync.SendError
import pl.rycerz.apofis.chat.ReplyOutcome
import pl.rycerz.apofis.chat.SendState
import pl.rycerz.apofis.chat.UserMessage
import mockwebserver3.SocketEffect
import org.junit.Assert.assertFalse
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isRoot
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onChildren
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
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
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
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
import pl.rycerz.apofis.api.ApprovalChoice
import pl.rycerz.apofis.api.ChatModel
import pl.rycerz.apofis.api.HermesApi
import pl.rycerz.apofis.api.ModelOptions
import pl.rycerz.apofis.api.PendingControl
import pl.rycerz.apofis.api.ProviderModels
import pl.rycerz.apofis.api.buildRunBody
import pl.rycerz.apofis.api.fixture
import pl.rycerz.apofis.chat.AssistantReply
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.SessionEntity
import pl.rycerz.apofis.db.choice
import pl.rycerz.apofis.run.Connection
import pl.rycerz.apofis.run.LiveReply
import pl.rycerz.apofis.run.RunFollower
import pl.rycerz.apofis.settings.Credentials
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.sync.ChatRepository
import pl.rycerz.apofis.sync.SendQueue
import pl.rycerz.apofis.ui.FIXED_NOW
import pl.rycerz.apofis.ui.FIXED_TODAY
import pl.rycerz.apofis.ui.theme.ApofisTheme
import pl.rycerz.apofis.ui.theme.Haptics
import pl.rycerz.apofis.ui.theme.LocalHaptics
import pl.rycerz.apofis.ui.theme.ViewHaptics

private const val KEY = "apofis-a"
private const val OPTIONS = "/api/model/options"
private const val HISTORY = "/api/sessions/$KEY/messages"

/**
 * The model and reasoning sheets on the hosted chat screen, driven by a real [ChatViewModel] over an in-memory
 * database and a local server: what they show, what a pick stores (on this phone only), and which late answers are
 * dropped. The last two cases host the screen on a plain state for the answer guard and the chrome counters.
 */
@OptIn(ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class ModelSheetTest {
    @get:Rule
    val rule = createComposeRule()

    private lateinit var server: MockWebServer
    private lateinit var db: AppDatabase
    private lateinit var connected: Connected
    private val open = AtomicBoolean(true)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val routes = ConcurrentHashMap<String, (RecordedRequest) -> MockResponse>()
    private val requests = CopyOnWriteArrayList<RecordedRequest>()
    private val latches = mutableListOf<CountDownLatch>()
    private val stores = mutableListOf<ViewModelStore>()
    private val vms = mutableListOf<ChatViewModel>()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher()) // view model work runs at once, as in ChatViewModelTest
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                return routes[request.target.substringBefore('?')]?.invoke(request) ?: MockResponse.Builder().code(500).build()
            }
        }
        server.start()
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val api = HermesApi(server.url("/").toString(), "secret-key")
        val queue = SendQueue(api, db, { _, _ -> }, System::currentTimeMillis) // no run is followed here
        val repo = ChatRepository(api, db, System::currentTimeMillis, queue)
        val follower = RunFollower(api, db, repo, scope)
        connected = Connected(Credentials(server.url("/").toString(), "secret-key"), api, db, repo, queue, follower, open, scope)
    }

    @After
    fun tearDown() {
        try {
            latches.forEach { it.countDown() }
            val jobs = vms.map { it.viewModelScope.coroutineContext.job }
            stores.forEach { it.clear() }
            runBlocking { withTimeout(60_000) { jobs.joinAll() } }
            runBlocking { withTimeout(60_000) { scope.coroutineContext.job.cancelAndJoin() } }
            db.close()
            server.close()
            assertFalse("a held answer was never released by its test", expired.get())
        } finally {
            Dispatchers.resetMain()
        }
    }

    private val expired = AtomicBoolean(false)

    /**
     * Answers [body] once [release] opens, after counting down [arrived] from inside (so the test knows this very request
     * reached its responder); a gate that expires answers nothing (the connection drops) and fails the test.
     */
    private fun held(release: CountDownLatch, body: String, arrived: CountDownLatch? = null): (RecordedRequest) -> MockResponse = {
        arrived?.countDown()
        if (release.await(10, TimeUnit.SECONDS)) {
            json(body)(it)
        } else {
            expired.set(true)
            MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
        }
    }

    private fun gate() = CountDownLatch(1).also { latches += it }

    /** One more state emission, written straight to the row, so a later assert reads a state built after everything before. */
    private fun ChatViewModel.settle(key: String = KEY) {
        val title = "settled ${System.nanoTime()}"
        runBlocking { db.sessionDao().upsert(db.sessionDao().get(key)!!.copy(title = title)) }
        rule.waitUntil(10_000) { state.value.title == title }
    }

    private fun ChatViewModel.loading() = (state.value.sheet as? ChoiceSheet.Model)?.let { it.options == null && !it.failed } == true

    /** Runs [action] and waits for the view model coroutines it started (a pick's write, a request). */
    private fun ChatViewModel.andWait(action: () -> Unit) = runBlocking { withTimeout(10_000) { launchedBy(action).joinAll() } }

    private fun json(body: String, code: Int = 200) =
        { _: RecordedRequest -> MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json").build() }

    private val minimal =
        """{"providers":[{"slug":"alpha","name":"Alpha Inc","models":["alpha-large","alpha-small"],"usage":{"used":1},""" +
            """"capabilities":{"alpha-large":{"can_disable_reasoning":false},"alpha-small":{"reasoning":false}}},{"slug":"beta","models":["beta-1"]}],""" +
            """"model":"alpha-large","provider":"alpha"}"""

    private fun addSession(choice: ChatModel = ChatModel(), key: String = KEY, onServer: Boolean = false, active: Double? = null) = runBlocking {
        db.sessionDao().upsert(
            SessionEntity(
                key = key, currentId = key, lineageIds = "", title = "Plans", pinned = false, archived = false, startedAt = 1.0,
                lastActiveAt = active, messageCount = 0, preview = null, stale = false, existsOnServer = onServer,
                model = choice.model, provider = choice.provider, reasoning = choice.reasoning, fast = choice.fast,
            ),
        )
    }

    private fun stored(key: String = KEY) = runBlocking { db.sessionDao().get(key)!!.choice() }

    private fun vm(key: String = KEY): ChatViewModel {
        val store = ViewModelStore().also { stores += it }
        return ViewModelProvider.create(store, viewModelFactory { initializer { ChatViewModel(key, connected) } })[ChatViewModel::class].also { vms += it }
    }

    @Composable
    private fun Themed(content: @Composable () -> Unit) =
        ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false, content = content)

    /** The chat screen bound to [vm], as AppNav hosts it; [haptics] replaces the theme's feedback. */
    private fun host(vm: ChatViewModel, haptics: Haptics? = null) = rule.setContent {
        Themed {
            val screen = @Composable {
                val state by vm.state.collectAsState()
                ChatScreen(state, vm, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY)
            }
            if (haptics == null) screen() else CompositionLocalProvider(LocalHaptics provides haptics) { screen() }
        }
    }

    private fun exists(m: SemanticsMatcher) = rule.onAllNodes(m).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(m: SemanticsMatcher) = rule.waitUntil(10_000) { exists(m) }

    private fun waitGone(m: SemanticsMatcher) = rule.waitUntil(10_000) { !exists(m) }

    /** A page's rows and headings from top to bottom. */
    private fun rows(page: String) = rule.onNode(hasTestTag(page)).onChildren().fetchSemanticsNodes().filter { SemanticsProperties.Text in it.config }.sortedBy { it.boundsInRoot.top }

    private fun listed(page: String = "model.menu") = rows(page).map { it.config[SemanticsProperties.Text].joinToString() }

    private fun selected() = rule.onAllNodes(isSelected()).fetchSemanticsNodes().map { it.config[SemanticsProperties.Text].joinToString() }

    private fun optionRequests() = requests.count { it.target.startsWith(OPTIONS) }

    /** The coroutines [action] launched in the view model that are still running (the request or the write it started). */
    private fun ChatViewModel.launchedBy(action: () -> Unit): List<Job> {
        val before = viewModelScope.coroutineContext.job.children.toSet()
        action()
        return viewModelScope.coroutineContext.job.children.filter { it !in before }.toList()
    }

    @Test
    fun theMenuStartsWithTheDefaultAndChecksTheChoice() {
        addSession(ChatModel("beta-1", "beta"))
        addSession(ChatModel("gone-1", "signed-out"), key = "apofis-b") // used by another chat; its provider is not set up any more
        routes[OPTIONS] = json(minimal)
        val vm = vm()
        host(vm)
        rule.waitUntil(10_000) { vm.state.value.choice.model == "beta-1" }
        vm.openModelSheet()
        waitFor(hasText("Alpha Large"))
        assertEquals(listOf("Model", "Alpha Large, Server default", "Beta 1, beta", "Alpha Small, Alpha Inc", "Thinking, Server default", "More models"), listed())
        assertEquals(listOf("Beta 1, beta"), selected())
        assertTrue(exists(hasText("Model") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)))
        runBlocking { connected.repo.setChoice(KEY, ChatModel()) }
        rule.waitUntil(10_000) { vm.state.value.choice == ChatModel() } // the check reads the state, not the row
        rule.waitForIdle()
        assertEquals(listOf("Alpha Large, Server default"), selected())
        rule.onNodeWithText("More models").performClick()
        assertEquals("the default's provider first", listOf("Alpha Inc, 2", "Alpha Large", "Alpha Small", "beta, 1", "Beta 1"), listed("model.list"))
        assertEquals("the default is marked among all of them too", listOf("Alpha Large"), selected())
    }

    @Test
    fun usedModelsComeByTheLatestActivityEachOnce() {
        addSession(ChatModel("m", "a"), key = "apofis-1", active = 5.0)
        addSession(ChatModel("m", "b"), key = "apofis-2", active = 9.0)
        addSession(ChatModel("m", "a"), key = "apofis-3", active = 20.0)
        addSession(ChatModel("new", "a"), key = "apofis-4") // never active: by its start
        addSession(ChatModel(reasoning = "high"), key = "apofis-5", active = 30.0) // the server's default
        assertEquals(listOf("a m", "b m", "a new"), runBlocking { db.sessionDao().usedModels() }.map { "${it.provider} ${it.model}" })
    }

    @Test
    fun pickStoresLocallyOnly() {
        addSession(ChatModel(reasoning = "high", fast = true))
        routes[OPTIONS] = json(minimal)
        val vm = vm()
        host(vm)
        vm.openModelSheet()
        waitFor(hasText("Alpha Large"))
        rule.onNodeWithText("More models").performClick()
        vm.andWait { rule.onNodeWithText("Beta 1").performClick() } // the write has ended: a request it made would be recorded
        waitGone(hasText("Beta 1")) // the sheet closes on a pick
        assertEquals(ChatModel("beta-1", "beta", "high", true), stored())
        assertNull(vm.state.value.sheet)
        assertEquals(listOf(OPTIONS), requests.map { it.target.substringBefore('?') }) // the list, and nothing for the pick
    }

    @Test
    fun theSearchFindsByNameIdAndProvider() {
        addSession()
        routes[OPTIONS] = json(minimal)
        val vm = vm()
        host(vm)
        vm.openModelSheet()
        waitFor(hasText("Alpha Large"))
        rule.onNodeWithText("More models").performClick()
        val search = rule.onNode(hasContentDescription("Search models"))
        for ((query, found) in listOf(
            "SMALL" to listOf("Alpha Inc, 1", "Alpha Small"), "beta-1" to listOf("beta, 1", "Beta 1"), "inc large" to listOf("Alpha Inc, 1", "Alpha Large"), "gamma" to listOf("No model with this name"),
        )) {
            search.performTextReplacement(query)
            rule.waitForIdle()
            assertEquals(query, found, listed("model.list"))
        }
        rule.runOnUiThread { topDialog().onBackPressedDispatcher.onBackPressed() } // Back leads to the menu, not out of the sheet
        rule.waitForIdle()
        assertTrue(exists(hasTestTag("model.menu")))
    }

    private fun topDialog() = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.activity.ComponentDialog

    @Test
    fun theThinkingLevelsFitTheModel() {
        addSession()
        routes[OPTIONS] = json(minimal)
        val vm = vm()
        host(vm)
        vm.openModelSheet()
        waitFor(hasText("Alpha Large"))
        rule.onNodeWithText("Thinking").performClick()
        assertEquals("alpha-large cannot stop thinking", listOf("Thinking", "Server default", "Low", "Medium", "High", "Extra high", "Max"), listed("thinking.list"))
        vm.andWait { rule.onNodeWithText("Extra high").performClick() }
        rule.waitUntil(10_000) { vm.state.value.choice.reasoning == "xhigh" }
        rule.waitForIdle()
        assertTrue("back in the menu: ${listed()}", "Thinking, Extra high" in listed())
        assertEquals(ChatModel(reasoning = "xhigh"), stored())
        vm.andWait { rule.onNodeWithText("Alpha Small").performClick() } // cannot think: the level stays stored and is not offered
        rule.waitUntil(10_000) { vm.state.value.choice.model == "alpha-small" }
        vm.openModelSheet()
        waitFor(hasText("Not available"))
        rule.onNodeWithText("Thinking").assertIsNotEnabled()
        assertEquals(ChatModel("alpha-small", "alpha", "xhigh"), stored())
    }

    @Test
    fun reasoningPick() {
        addSession(ChatModel("alpha-large", "alpha"))
        val vm = vm()
        host(vm)
        vm.openReasoningSheet()
        waitFor(hasText("Medium"))
        assertEquals(listOf("Server default"), selected())
        rule.onNodeWithText("High").performClick()
        waitGone(hasText("Medium"))
        rule.waitUntil(10_000) { stored() == ChatModel("alpha-large", "alpha", "high") }
        rule.waitUntil(10_000) { vm.state.value.choice.reasoning == "high" }
        vm.openReasoningSheet()
        waitFor(hasText("Medium"))
        assertEquals(listOf("High"), selected())
        rule.onNodeWithText("Off").performClick()
        rule.waitUntil(10_000) { stored().reasoning == "none" }
        vm.openReasoningSheet()
        waitFor(hasText("Medium"))
        vm.andWait { rule.onNodeWithText("Server default").performClick() }
        assertEquals(ChatModel("alpha-large", "alpha"), stored())
        assertTrue(requests.isEmpty())
    }

    @Test
    fun fastToggles() {
        addSession(ChatModel("alpha-large", "alpha"))
        val vm = vm()
        vm.andWait { vm.toggleFast() } // unset counts as off
        assertEquals(ChatModel("alpha-large", "alpha", fast = true), stored())
        vm.andWait { vm.toggleFast() }
        assertEquals(ChatModel("alpha-large", "alpha", fast = false), stored())
        vm.toggleFast()
        vm.andWait { vm.toggleFast() } // two at once cancel out: each flips the row the one before wrote
        assertEquals(ChatModel("alpha-large", "alpha", fast = false), stored())
        assertTrue(requests.isEmpty())
    }

    @Test
    fun toggleFlipsTheStoredRowBeforeTheStateLoads() {
        addSession(ChatModel(fast = true))
        val vm = vm()
        assertEquals("the state has not loaded the row yet", ChatModel(), vm.state.value.choice)
        vm.andWait { vm.toggleFast() }
        assertEquals(ChatModel(fast = false), stored())
    }

    @Test
    fun failureShowsRetryAndDefaultStaysSelectable() {
        addSession(ChatModel("alpha-small", "alpha"))
        val calls = AtomicInteger()
        routes[OPTIONS] = { if (calls.getAndIncrement() < 2) MockResponse.Builder().code(500).build() else json(minimal)(it) }
        val vm = vm()
        host(vm)
        vm.openModelSheet()
        waitFor(hasText("Could not load models"))
        assertEquals("the default and the chat's own model", listOf("Server default", "Alpha Small, alpha"), listed().slice(1..2))
        rule.onNodeWithText("More models").assertIsNotEnabled()
        vm.andWait { rule.onAllNodes(hasText("Server default"))[0].performClick() }
        assertEquals(ChatModel(), stored())
        assertNull(vm.state.value.sheet)
        vm.openModelSheet()
        waitFor(hasText("Could not load models"))
        rule.onNodeWithText("Try again").performClick()
        waitFor(hasText("Alpha Large"))
        assertTrue(!exists(hasText("Could not load models")))
        assertEquals(3, optionRequests())
        vm.closeSheet()
        routes[OPTIONS] = json("{", 200) // malformed: also a failure, but a list is known now
        vm.andWait { vm.openModelSheet() }
        waitFor(hasText("Alpha Large"))
        assertTrue(!exists(hasText("Could not load models")))
    }

    @Test
    fun typingNamesTheDefaultWithOneRequest() {
        addSession()
        val answer = gate()
        routes[OPTIONS] = held(answer, minimal)
        val vm = vm()
        host(vm)
        assertTrue(!exists(hasTestTag(MODEL_TAG)))
        rule.onNode(hasTestTag(FIELD_TAG)).performClick()
        waitFor(hasTestTag(MODEL_TAG) and hasText("Server default"))
        answer.countDown()
        waitFor(hasTestTag(MODEL_TAG) and hasText("Alpha Large"))
        vm.andWait { vm.loadModels() }
        assertEquals(1, optionRequests())
        rule.onNode(hasTestTag(MODEL_TAG)).performClick()
        waitFor(hasTestTag("model.menu"))
    }

    @Test
    fun lateOptionsAfterSwitchDropped() {
        quietChat()
        val release = gate()
        val arrived = CountDownLatch(1)
        routes[OPTIONS] = held(release, minimal, arrived)
        val vm = vm()
        val fetch = heldFetch(vm, arrived)
        open.set(false) // a server or key switch closed this connection: its generation is over
        release.countDown()
        runBlocking { withTimeout(10_000) { fetch.join() } }
        vm.settle()
        assertTrue("the old generation's list never shows: ${vm.state.value.sheet}", vm.loading())
        vm.andWait { vm.pickModel("alpha", "alpha-large") } // a pick in the old generation stores nothing
        assertEquals(ChatModel(), stored())
    }

    /** Opens the model sheet with its request held: returns the request's coroutine once the loading sheet shows and the GET arrived. */
    private fun heldFetch(vm: ChatViewModel, arrived: CountDownLatch): Job {
        // Quiesced first: the chat's one history check has been launched (its GET arrived), and nothing launches another,
        // so the open below launches exactly the request.
        rule.waitUntil(10_000) { vm.state.value.loaded && requests.any { it.target.startsWith(HISTORY) } }
        val fetch = vm.launchedBy { vm.openModelSheet() }.single()
        rule.waitUntil(10_000) { arrived.count == 0L && vm.loading() }
        return fetch
    }

    /** A chat on the server with an empty history: opening it makes one observable history GET. */
    private fun quietChat() {
        addSession(onServer = true)
        routes[HISTORY] = json("""{"session_id":"$KEY","data":[]}""")
    }

    @Test
    fun lateOptionsAfterCloseDropped() {
        quietChat()
        val release = gate()
        val arrived = CountDownLatch(1)
        routes[OPTIONS] = held(release, minimal, arrived)
        val vm = vm()
        val fetch = heldFetch(vm, arrived)
        vm.closeSheet()
        release.countDown()
        runBlocking { withTimeout(10_000) { fetch.join() } }
        vm.settle()
        assertNull(vm.state.value.sheet)
    }

    @Test
    fun aSecondOpenWhileLoadingShowsItsOwnList() {
        quietChat()
        val release = gate()
        val arrivedA = CountDownLatch(1)
        val calls = AtomicInteger()
        val a = held(release, """{"providers":[{"slug":"p","models":["from-a"]}],"model":"d","provider":"p"}""", arrivedA) // signals once it holds request A
        routes[OPTIONS] = { if (calls.getAndIncrement() == 0) a(it) else json("""{"providers":[{"slug":"p","models":["from-b"]}],"model":"d","provider":"p"}""")(it) }
        val vm = vm()
        host(vm)
        val fetchA = heldFetch(vm, arrivedA)
        vm.openModelSheet() // again, while the first is loading
        waitFor(hasText("From B"))
        release.countDown() // the first answer, released afterwards, changes nothing
        runBlocking { withTimeout(10_000) { fetchA.join() } }
        vm.settle()
        assertTrue(exists(hasText("From B")))
        assertTrue(!exists(hasText("From A")))
    }

    @Test
    fun lateOptionsAfterChatChangeDropped() {
        quietChat()
        val release = gate()
        val arrived = CountDownLatch(1)
        routes[OPTIONS] = held(release, minimal, arrived)
        val a = vm()
        val fetch = heldFetch(a, arrived)
        stores.single().clear() // another chat opened: AppNav clears the view model of the chat it leaves
        release.countDown()
        runBlocking { withTimeout(10_000) { fetch.join() } }
        assertTrue("the request ended with its chat", fetch.isCancelled)
    }

    @Test
    fun missingStoredChoiceStillSent() {
        val retired = ChatModel("retired-model", "alpha")
        addSession(retired, onServer = true)
        routes[OPTIONS] = json(minimal)
        routes["/api/sessions/$KEY/messages"] = json("""{"session_id":"$KEY","data":[]}""")
        routes["/v1/runs"] = json(fixture("run_start.json"), 202)
        val vm = vm()
        host(vm)
        rule.waitUntil(10_000) { vm.state.value.choice == retired }
        vm.openModelSheet()
        waitFor(hasText("Alpha Large"))
        assertEquals(emptyList<String>(), selected()) // not in the list: nothing checked, not even the default
        vm.closeSheet()
        runBlocking { connected.repo.send(KEY, "hi") }
        assertEquals(buildRunBody(KEY, "hi", choice = retired), requests.single { it.target == "/v1/runs" }.body!!.utf8())
    }

    @Test
    fun sheetScrollsWhenLong() {
        addSession()
        val providers = (0 until 40).joinToString(",") { p -> """{"slug":"p$p","models":[${(0 until 25).joinToString(",") { "\"p$p-m$it\"" }}]}""" }
        routes[OPTIONS] = json("""{"providers":[$providers]}""")
        val vm = vm()
        host(vm)
        vm.openModelSheet()
        rule.waitUntil(10_000) { vm.state.value.models != null }
        rule.onNodeWithText("More models").performClick()
        waitFor(hasText("P0 M0"))
        val composed = rule.onAllNodes(hasText(" M", substring = true)).fetchSemanticsNodes().size
        assertTrue("only what is on screen is composed: $composed of 1000", composed in 1..24) // one provider holds 25
        rule.onNode(hasTestTag("model.list")).performScrollToNode(hasText("P39 M24"))
        rule.onNodeWithText("P39 M24").assertIsDisplayed().performClick()
        rule.waitUntil(10_000) { stored() == ChatModel("p39-m24", "p39") }
    }

    @Test
    fun anotherSearchStartsAtItsFirstHit() {
        addSession()
        fun models(prefix: String) = (0 until 40).joinToString(",") { "\"$prefix-$it\"" }
        routes[OPTIONS] = json("""{"providers":[{"slug":"b","models":[${models("red")},${models("blue")}]},{"slug":"a","models":[${models("blue")}]}],"model":"red-0","provider":"b"}""")
        val vm = vm()
        host(vm)
        vm.openModelSheet()
        rule.waitUntil(10_000) { vm.state.value.models != null }
        rule.onNodeWithText("More models").performClick()
        rule.onNode(hasTestTag("model.list")).performScrollToNode(hasText("Blue 9"))
        val search = rule.onNode(hasContentDescription("Search models"))
        for ((query, first) in listOf("a blue" to "a, 40", "blue" to "b, 40", "red" to "b, 40")) { // the hits of the second stand above those of the first
            search.performTextReplacement(query)
            rule.waitForIdle()
            assertEquals(query, first, listed("model.list").first())
            assertTrue("${listed("model.list")}", listed("model.list")[1].endsWith(" 0"))
        }
    }

    @Test
    fun modelsWithOneNameShowTheirIds() {
        addSession()
        routes[OPTIONS] = json("""{"providers":[{"slug":"local","models":["one/qwen3-8b","two/qwen3-8b","one/other"]}],"model":"one/other","provider":"local"}""")
        val vm = vm()
        host(vm)
        vm.openModelSheet()
        waitFor(hasText("Other"))
        assertEquals(listOf("Other, Server default", "Qwen 3 8B, one/qwen3-8b", "Qwen 3 8B, two/qwen3-8b"), listed().slice(1..3))
        rule.onNodeWithText("More models").performClick()
        rule.waitForIdle()
        assertEquals(listOf("local, 3", "Qwen 3 8B, one/qwen3-8b", "Qwen 3 8B, two/qwen3-8b", "Other"), listed("model.list"))
    }

    @Test
    fun oneHapticPerPick() {
        addSession()
        routes[OPTIONS] = json(minimal)
        val calls = CopyOnWriteArrayList<Int>()
        val vm = vm()
        host(vm, ViewHaptics({ calls += it; true }, { true }))
        vm.openModelSheet()
        waitFor(hasText("Alpha Small"))
        rule.onNodeWithText("Alpha Small").performClick()
        waitGone(hasText("Alpha Small"))
        assertEquals(1, calls.size)
        vm.openReasoningSheet()
        waitFor(hasTestTag("thinking.list"))
        assertEquals("alpha-small cannot think", listOf("Thinking", "Server default"), listed("thinking.list"))
        rule.onNodeWithText("Server default").performClick()
        waitGone(hasTestTag("thinking.list"))
        assertEquals(2, calls.size)
    }

    @Test
    fun theMarkFollowsTheProviderAndARepeatedModelShowsOnce() {
        addSession(ChatModel("shared", "beta"))
        routes[OPTIONS] = json("""{"providers":[{"slug":"alpha","models":["shared"]},{"slug":"beta","models":["shared","shared","n"]},{"slug":"beta","models":["shared"]}]}""")
        val vm = vm()
        host(vm)
        rule.waitUntil(10_000) { vm.state.value.choice.provider == "beta" }
        vm.openModelSheet()
        rule.waitUntil(10_000) { vm.state.value.models != null }
        rule.onNodeWithText("More models").performClick()
        waitFor(hasText("N"))
        assertEquals(listOf("alpha, 1", "Shared", "beta, 2", "Shared", "N"), listed("model.list"))
        assertEquals("one row, the one under beta", listOf(3), rows("model.list").mapIndexedNotNull { i, row -> i.takeIf { row.config.getOrElse(SemanticsProperties.Selected) { false } } })
    }

    @Test
    fun dismissingWhileCoveredClosesTheSheet() {
        addSession()
        routes[OPTIONS] = json(minimal)
        val vm = vm()
        var covered by mutableStateOf(false)
        rule.setContent {
            Themed {
                val state by vm.state.collectAsState()
                ChatScreen(state, vm, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY, covered = covered, coveredNow = { covered })
            }
        }
        vm.openModelSheet()
        waitFor(hasText("Alpha Large"))
        covered = true // the drawer came out over the chat with the sheet already showing
        rule.waitForIdle()
        val roots = rule.onAllNodes(isRoot())
        roots[roots.fetchSemanticsNodes().size - 1].performTouchInput { click(Offset(centerX, 10f)) } // a tap on its scrim
        rule.waitUntil(10_000) { vm.state.value.sheet == null }
        covered = false
        rule.waitForIdle()
        assertTrue(!exists(hasText("Alpha Large")))
        assertNull(vm.state.value.sheet)
    }

    // ---- the screen on a plain state ----


    /** Each matching node's label: its text, else its content description. */
    private fun labels(m: SemanticsMatcher) = rule.onAllNodes(m).fetchSemanticsNodes().map {
        it.config.getOrElse(SemanticsProperties.Text) { emptyList() }.joinToString().ifEmpty { it.config.getOrElse(SemanticsProperties.ContentDescription) { emptyList() }.joinToString() }
    }

    /** M3: what the screen offers for a run that failed after its message was delivered, and for a refused send. */
    @Test
    fun aFailedRunOffersNothingAndARefusedSendOffersRetryAndRemove() {
        val items = listOf(
            UserMessage("u1", "hi", false, FIXED_NOW),
            AssistantReply("r1", emptyList(), "", FIXED_NOW, outcome = ReplyOutcome.FAILED),
            UserMessage("p1", "refused", false, FIXED_NOW, SendState.FAILED, "k1", error = SendError.HTTP_ERROR, attempted = false),
        )
        var shown by mutableStateOf(items.take(1)) // the delivered message alone, then with the failed reply, then the refused send alone
        rule.setContent { Themed { ChatScreen(ChatUiState("k", "Chat", StatusLine.IDLE, shown, ComposerMode.SEND_DISABLED, ""), object : ChatActions {}, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY) } }
        val before = labels(hasClickAction()).sorted()
        shown = items.take(2)
        rule.waitForIdle()
        rule.onNodeWithText("The reply failed").assertExists()
        assertEquals("the failed, empty reply adds its notice and no control", before, labels(hasClickAction()).sorted())
        shown = items.drop(2)
        rule.waitForIdle()
        assertEquals("the refused send offers exactly Retry and Remove", listOf("Remove message", "Retry"), labels(hasClickAction() and hasAnyAncestor(hasTestTag("user:p1"))).sorted())
    }

    private val approval = PendingControl("approval", "ctl_1", 1, "rm -rf ~/old", null)
    private val live = LiveReply("run_1", "running", "Checking.", emptyList(), approval, Connection.LIVE)
    private val chat = ChatUiState(
        "k", "Chat", StatusLine.WORKING, withLive(listOf(AssistantReply("r0", emptyList(), "Earlier.", FIXED_NOW)), live) { FIXED_NOW },
        ComposerMode.STOP, "", "hermes.example", live,
    )
    private val options = ModelOptions("alpha-large", "alpha", listOf(ProviderModels("alpha", listOf("alpha-large", "alpha-small"))))

    private fun tick(ms: Long) {
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(ms)
    }

    @Test
    fun aPressBegunBeforeTheModelSheetAnswersNothing() = pressAcross(ChoiceSheet.Model())

    @Test
    fun aPressBegunBeforeTheReasoningSheetAnswersNothing() = pressAcross(ChoiceSheet.Reasoning)

    private fun pressAcross(sheet: ChoiceSheet) {
        val approvals = ArrayList<ApprovalChoice>()
        val actions = object : ChatActions {
            override fun onApproval(runId: String, requestId: String, executionGeneration: Long, choice: ApprovalChoice) {
                approvals += choice
            }
        }
        rule.mainClock.autoAdvance = false
        var ui by mutableStateOf(chat)
        rule.setContent {
            Themed {
                CompositionLocalProvider(LocalAnswerClock provides { rule.mainClock.currentTime }) {
                    ChatScreen(ui, actions, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY)
                }
            }
        }
        tick(1_000)
        rule.onNodeWithText("Allow once").performTouchInput { down(center) } // well after the interval
        tick(50)
        ui = ui.copy(sheet = sheet)
        tick(48)
        assertEquals(1, rule.onAllNodes(isDialog()).fetchSemanticsNodes().size)
        ui = ui.copy(sheet = null)
        tick(48)
        rule.onNodeWithText("Allow once").performTouchInput { up() }
        tick(16)
        assertTrue("$approvals", approvals.isEmpty())
        rule.onNodeWithText("Allow once").performClick() // a press after the sheet is answered: closing restarts nothing
        assertEquals(listOf(ApprovalChoice.ONCE), approvals)
    }

    @Test
    fun theChromeStaysWhileASheetChanges() {
        var ui by mutableStateOf(chat)
        rule.setContent { Themed { ChatScreen(ui, object : ChatActions {}, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY) } }
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
        val frames = { n: Int -> repeat(n) { Snapshot.sendApplyNotifications(); rule.mainClock.advanceTimeByFrame() } }
        frames(5)
        val bar = ChromeProbe.barCompositions
        var bottom = ChromeProbe.bottomCompositions
        var chosen = ui.choice
        val body = ChromeProbe.bodyCompositions
        val root = ChromeProbe.rootMeasures
        for (next in listOf(
            ui.copy(sheet = ChoiceSheet.Model()),
            ui.copy(sheet = ChoiceSheet.Model(options)),
            ui.copy(sheet = ChoiceSheet.Model(options), choice = ChatModel("alpha-small", "alpha")),
            ui.copy(sheet = ChoiceSheet.Reasoning, choice = ChatModel("alpha-small", "alpha", "low")),
            ui.copy(sheet = null, choice = ChatModel("alpha-small", "alpha", "low", true)),
        )) {
            ui = next
            frames(5)
            assertEquals("header recomposed by $next", bar, ChromeProbe.barCompositions)
            // The model button names the choice: the composer follows a change of it, and nothing else here.
            if (next.choice == chosen) assertEquals("composer recomposed by $next", bottom, ChromeProbe.bottomCompositions)
            chosen = next.choice
            bottom = ChromeProbe.bottomCompositions
            assertEquals("transcript recomposed by $next", body, ChromeProbe.bodyCompositions)
            assertEquals("root measured by $next", root, ChromeProbe.rootMeasures)
        }
    }
}
