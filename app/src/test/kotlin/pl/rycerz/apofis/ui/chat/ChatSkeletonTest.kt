package pl.rycerz.apofis.ui.chat

import android.content.Context
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
import mockwebserver3.SocketEffect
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
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.apofis.Connected
import pl.rycerz.apofis.R
import pl.rycerz.apofis.api.HermesApi
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.SessionEntity
import pl.rycerz.apofis.run.RunFollower
import pl.rycerz.apofis.settings.Credentials
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.sync.ChatRepository
import pl.rycerz.apofis.sync.SendQueue
import pl.rycerz.apofis.ui.FIXED_TODAY
import pl.rycerz.apofis.ui.drawnPixels
import pl.rycerz.apofis.ui.theme.ApofisTheme

private const val KEY = "apofis-a"
private const val HISTORY = "/api/sessions/$KEY/messages"

/** The loading skeleton: a real [ChatViewModel] over a local server whose history answer is held. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class ChatSkeletonTest {
    @get:Rule
    val rule = createComposeRule()

    private lateinit var server: MockWebServer
    private lateinit var db: AppDatabase
    private lateinit var connected: Connected
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val routes = ConcurrentHashMap<String, (RecordedRequest) -> MockResponse>()
    private val requests = CopyOnWriteArrayList<RecordedRequest>()
    private val latches = mutableListOf<CountDownLatch>()
    private val stores = mutableListOf<ViewModelStore>()
    private val vms = mutableListOf<ChatViewModel>()
    private val expired = AtomicBoolean(false)
    private val loading = hasContentDescription(ApplicationProvider.getApplicationContext<Context>().getString(R.string.chat_loading))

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
        connected = Connected(Credentials(server.url("/").toString(), "secret-key"), api, db, repo, queue, RunFollower(api, db, repo, scope), AtomicBoolean(true), scope)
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

    private val now = System.currentTimeMillis() / 1000.0
    private val serverRows =
        """{"session_id":"$KEY","data":[{"id":10,"role":"user","content":"hello","timestamp":$now},""" +
            """{"id":11,"role":"assistant","content":"Hello","timestamp":$now}]}"""

    private fun json(body: String, code: Int = 200) =
        { _: RecordedRequest -> MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json").build() }

    private fun gate() = CountDownLatch(1).also { latches += it }

    /** Counts down [arrived] once the request reached its responder, then answers with [answer] once [release] opens. */
    private fun held(release: CountDownLatch, arrived: CountDownLatch, answer: (RecordedRequest) -> MockResponse = json(serverRows)): (RecordedRequest) -> MockResponse = {
        arrived.countDown()
        if (release.await(10, TimeUnit.SECONDS)) {
            answer(it)
        } else {
            expired.set(true)
            MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
        }
    }

    private fun CountDownLatch.reached() = assertTrue("the history request never arrived", await(10, TimeUnit.SECONDS))

    private fun addSession(onServer: Boolean, stale: Boolean = false) = runBlocking {
        db.sessionDao().upsert(
            SessionEntity(
                key = KEY, currentId = KEY, lineageIds = "", title = "Plans", pinned = false, archived = false, startedAt = 1.0,
                lastActiveAt = null, messageCount = 0, preview = null, stale = stale, existsOnServer = onServer,
            ),
        )
    }

    private fun vm(): ChatViewModel {
        val store = ViewModelStore().also { stores += it }
        return ViewModelProvider.create(store, viewModelFactory { initializer { ChatViewModel(KEY, connected) } })[ChatViewModel::class].also { vms += it }
    }

    private fun history() = requests.count { it.target.startsWith(HISTORY) }

    /** The chat screen bound to [vm], as AppNav hosts it. */
    private fun host(vm: ChatViewModel) = rule.setContent {
        ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
            val state by vm.state.collectAsState()
            ChatScreen(state, vm, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY)
        }
    }

    private fun exists(m: SemanticsMatcher) = rule.onAllNodes(m, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(m: SemanticsMatcher) = rule.waitUntil(10_000) { exists(m) }

    private fun waitGone(m: SemanticsMatcher) = rule.waitUntil(10_000) { !exists(m) }

    private fun ChatViewModel.waitState(condition: (ChatUiState) -> Boolean) = rule.waitUntil(10_000) { condition(state.value) }

    @Test
    fun firstFetchShowsSkeleton() {
        addSession(onServer = true) // on the server, nothing stored on this phone
        val release = gate()
        val arrived = gate()
        routes[HISTORY] = held(release, arrived)
        val vm = vm()
        host(vm)
        arrived.reached()
        waitFor(loading)
        assertTrue(vm.state.value.firstLoad)
        assertTrue(vm.state.value.items.isEmpty())
        release.countDown()
        vm.waitState { it.items.isNotEmpty() }
        vm.waitState { !it.firstLoad }
        waitGone(loading)
        assertEquals(1, history())
    }

    /** A stale chat with stored rows is fetched again without the skeleton. */
    @Test
    fun cachedChatNeverShows() {
        addSession(onServer = true)
        routes[HISTORY] = json(serverRows)
        val vm = vm()
        host(vm)
        vm.waitState { it.items.isNotEmpty() && !it.firstLoad } // stored now
        rule.waitUntil(10_000) { vm.opening?.isCompleted == true }
        val release = gate()
        val arrived = gate()
        routes[HISTORY] = held(release, arrived)
        runBlocking { db.sessionDao().upsert(db.sessionDao().get(KEY)!!.copy(stale = true)) } // a refresh saw it change
        arrived.reached()
        rule.waitForIdle()
        assertFalse(vm.state.value.firstLoad)
        assertFalse(exists(loading))
    }

    @Test
    fun failureReplacesWithLoadFailed() {
        // An open chat's failed fetch is not StatusLine.LOAD_FAILED (that is AppNav's drawer load): firstLoad clears, the
        // skeleton goes, the status line shows the failure and the body is the empty list.
        addSession(onServer = true)
        val release = gate()
        val arrived = gate()
        routes[HISTORY] = held(release, arrived, json("""{"error":{"code":"boom"}}""", 500))
        val vm = vm()
        host(vm)
        arrived.reached()
        waitFor(loading)
        release.countDown()
        vm.waitState { it.status == StatusLine.SERVER_ERROR }
        assertFalse(vm.state.value.firstLoad)
        assertTrue(vm.state.value.items.isEmpty())
        waitGone(loading)
        val serverError = ApplicationProvider.getApplicationContext<Context>().getString(R.string.chat_status_server_error)
        rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("status.line") and hasText(serverError)).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun staticUnderReduceMotion() {
        rule.setContent {
            ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
                val chat = ChatUiState(KEY, "Plans", StatusLine.IDLE, emptyList(), ComposerMode.SEND_DISABLED, "", "hermes.example", firstLoad = true)
                ChatScreen(chat, object : ChatActions {}, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY)
            }
        }
        rule.waitForIdle()
        fun bar() = rule.onNode(loading, useUnmergedTree = true).drawnPixels().let { it[it.width / 10, 44].toArgb() }
        rule.mainClock.autoAdvance = false
        val before = bar()
        rule.mainClock.advanceTimeBy(700) // half a pulse, where it would be brightest
        assertEquals(before, bar())
    }
}
