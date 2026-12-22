package pl.rycerz.apofis.ui.drawer

import android.app.Application
import android.content.Intent
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToKeyAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.v2.createComposeRule as createQueuedComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.KeyGenerator
import kotlin.time.Duration
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Call
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.apofis.AppContainer
import pl.rycerz.apofis.Connected
import pl.rycerz.apofis.OPEN_CHAT
import pl.rycerz.apofis.R
import pl.rycerz.apofis.api.HermesApi
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.MessageEntity
import pl.rycerz.apofis.db.SessionEntity
import pl.rycerz.apofis.notify.chatUri
import pl.rycerz.apofis.settings.CredentialStore
import pl.rycerz.apofis.settings.Credentials
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.share.Share
import pl.rycerz.apofis.share.ShareIntent
import pl.rycerz.apofis.sync.ApiOtherReads
import pl.rycerz.apofis.sync.L0
import pl.rycerz.apofis.sync.OtherReadChanged
import pl.rycerz.apofis.sync.OtherRef
import pl.rycerz.apofis.sync.entry
import pl.rycerz.apofis.sync.envelope
import pl.rycerz.apofis.sync.isTemporaryKey
import pl.rycerz.apofis.sync.jsonResponse
import pl.rycerz.apofis.sync.listRow
import pl.rycerz.apofis.sync.otherKey
import pl.rycerz.apofis.sync.page
import pl.rycerz.apofis.sync.withCleanup
import pl.rycerz.apofis.ui.ChatRoute
import pl.rycerz.apofis.ui.chat.ReaderNav
import pl.rycerz.apofis.ui.chat.denied
import pl.rycerz.apofis.ui.chat.reachable
import pl.rycerz.apofis.ui.drawerOf
import pl.rycerz.apofis.ui.image.LocalImageStore
import pl.rycerz.apofis.ui.image.LocalThumbCache
import pl.rycerz.apofis.ui.rememberReaderNav
import pl.rycerz.apofis.ui.theme.ApofisTheme

/**
 * The app's chat route over a real container, connected to a fixture server and an in-memory database, composed as AppNav
 * composes it (one route per connection, unkeyed, with the image locals MainActivity provides). Its drawer is the production
 * factory with a fixed clock; its server records every request and answers each route by method and full target. Unless
 * [substituteHost] is false, the fixture attaches a host of its own, beside the one the drawer attaches while it shows Others.
 */
abstract class ReaderRouteFixture {
    @get:Rule(order = 0)
    val rule: ComposeContentTestRule =
        createQueuedComposeRule(ComposeUiTestConfig(StandardTestDispatcher(TestCoroutineScheduler()), testTimeout = Duration.INFINITE))

    /** The fixture's teardown, inside the composition rule: a teardown failure after a test failure is added to it as suppressed. */
    @get:Rule(order = 1)
    val teardown: TestRule = TestRule { base, _ ->
        object : Statement() {
            override fun evaluate() {
                var failure: Throwable? = null
                try {
                    base.evaluate()
                } catch (t: Throwable) {
                    failure = t
                    throw t
                } finally {
                    try {
                        finish()
                    } catch (c: Throwable) {
                        val first = failure
                        if (first == null) throw c else first.addSuppressed(c)
                    }
                }
            }
        }
    }

    val app: Application = ApplicationProvider.getApplicationContext()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    /** The drawer's clock: its refresh throttle is decided by this fixed value, not by elapsed time. */
    var clock = 1_764_500_000_000L

    lateinit var server: MockWebServer
    lateinit var db: AppDatabase
    private val drawerJobs = ConcurrentHashMap.newKeySet<Job>()
    private var detachedCleanly = false
    private val roomPool = Executors.newFixedThreadPool(4)
    private val pendingRoomWork = AtomicInteger()
    private val roomFailure = AtomicReference<Throwable?>(null)

    // Count submissions through return, including work enqueued by a running transaction.
    private val roomWork = Executor { command ->
        pendingRoomWork.incrementAndGet()
        try {
            roomPool.execute {
                try {
                    command.run()
                } catch (t: Throwable) {
                    roomFailure.compareAndSet(null, t)
                    throw t
                } finally {
                    pendingRoomWork.decrementAndGet()
                }
            }
        } catch (t: Throwable) {
            pendingRoomWork.decrementAndGet()
            roomFailure.compareAndSet(null, t)
            throw t
        }
    }
    private var current by mutableStateOf<AppContainer?>(null)
    var container: AppContainer
        get() = checkNotNull(current) { "setup: no container" }
        set(value) {
            current = value
        }

    /** Answers by method and full target, query included; any other request is answered 500. */
    val routes = ConcurrentHashMap<String, (RecordedRequest) -> MockResponse>()

    /** Every request as "<METHOD> <target>", in dispatch recording order. */
    val requests = CopyOnWriteArrayList<String>()

    private val recordLock = Any()

    /** All requests in dispatch recording order, including unmatched requests, with method, full target and body. */
    val sent = CopyOnWriteArrayList<RecordedRequest>()

    /** The request index of the settled snapshot: where the test's phase starts, for both lists. */
    var phaseStart = 0

    /** False stands for AppNav showing another screen (Settings or Connect) in place of the chat route. */
    var onChat by mutableStateOf(true)
    val navs = HashMap<Long, ReaderNav>()
    private val owners = ConcurrentHashMap<Long, ViewModelStoreOwner>()
    private var mounted by mutableStateOf(true)
    private var ownOnly = false
    private var detached = false
    private val gates = CopyOnWriteArrayList<CountDownLatch>()

    open val substituteHost: Boolean = true

    /** Per connection generation: the last connectivity value the fixture's host took from container.online, recorded after the host applied it. */
    val hostOnline = ConcurrentHashMap<Long, MutableStateFlow<Boolean?>>()

    /** Per connection generation: the host the fixture attaches itself; empty when [substituteHost] is false. */
    val hostJobs = ConcurrentHashMap<Long, Job>()

    val url: String get() = server.url("/").toString()

    companion object {
        /** The named real-time window of the second-page detector. */
        const val SECOND_PAGE_WINDOW_MS = 5_000L

        /** The named real-time window in which a held call's cancellation must be seen. */
        const val CANCEL_WINDOW_MS = 5_000L
    }

    @Before
    fun setUpFixture() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                synchronized(recordLock) {
                    sent.add(request)
                    requests.add("${request.method} ${request.target}")
                }
                return routes["${request.method} ${request.target}"]?.invoke(request) ?: MockResponse.Builder().code(500).build()
            }
        }
        server.start()
        val builder = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries()
        configureDatabase(builder)
        db = builder.setQueryExecutor(roomWork).setTransactionExecutor(roomWork).build()
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        container = newContainer()
        routes[L0] = { jsonResponse(page(listOf(listRow("apofis-a", source = "api_server", title = "Garden plans"), listRow("tip-f", title = "Backup notes")))) }
        routes["GET " + readTarget(0)] = { jsonResponse(fixturePage()) }
    }

    protected open fun configureDatabase(builder: RoomDatabase.Builder<AppDatabase>) {}

    fun newContainer() = AppContainer(app, CredentialStore(app) { key }) { db }

    // ---- server answers

    fun msg(id: Long, role: String, content: String): String = buildJsonObject {
        put("id", id)
        put("role", role)
        put("content", content)
        put("timestamp", 1.0)
    }.toString()

    fun messagesPage(rows: List<String>) = """{"session_id":"tip-f","data":[${rows.joinToString(",")}]}"""

    /** The fixture page: rows 1 to 4 with their own ids. */
    fun fixturePage() = messagesPage(
        listOf(
            msg(1, "user", "Show the chart\n\n[Image attached at: /x/api_0123456789abcdef0123456789abcdef.jpg]\n[screenshot]"),
            msg(2, "assistant", "Saved it.\nMEDIA:/tmp/chart.png"),
            msg(3, "user", "Thanks"),
            msg(4, "assistant", "- first\n- second\n\nSee https://example.com/notes for more."),
        ),
    )

    fun listRoute(vararg rows: String) {
        routes[L0] = { jsonResponse(page(rows.toList())) }
    }

    /** The list with the other client's chat alone, so a fresh phone seeds no own destination. */
    fun blankList() = listRoute(listRow("tip-f", title = "Backup notes"))

    fun readTarget(offset: Int) =
        "/api/sessions/tip-f/messages?limit=500&offset=$offset&order=oldest&include_compacted=true"

    // ---- seeds

    suspend fun seedChat(key: String, archived: Boolean = false, message: Boolean = false) {
        db.sessionDao().upsert(
            SessionEntity(
                key = key, currentId = key, lineageIds = "", title = "t $key", pinned = false, archived = archived, startedAt = 1.0,
                lastActiveAt = 2.0, messageCount = 1, preview = "p", stale = false, existsOnServer = true,
            ),
        )
        if (message) db.messageDao().insertAll(listOf(MessageEntity(key, 0, 1, "user", null, "hello", null, null, null, null, 1.0, null)))
    }

    /** The own archived chat's exact read, matching its seed. */
    fun archivedRoute() {
        routes["GET /api/sessions/apofis-arch"] = { jsonResponse(envelope(listRow("apofis-arch", source = "api_server", title = "t apofis-arch", archived = true))) }
    }

    // ---- the container and its connections

    /** [block] on a Default worker, bounded at 10 s of real time; only for work independent of Main. */
    fun <T> bounded(block: suspend () -> T): T = runBlocking { withContext(Dispatchers.Default) { withTimeout(10_000) { block() } } }

    /** A bounded route wait on the Robolectric test thread, the composition clock running and Android's main looper pumped at each look. */
    fun waitRoute(condition: () -> Boolean) {
        rule.waitUntil(10_000L) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            condition()
        }
    }

    /** [waitRoute] with its timeout named. */
    fun waitFor(message: String, condition: () -> Boolean) {
        try {
            waitRoute(condition)
        } catch (e: ComposeTimeoutException) {
            throw AssertionError(message, e)
        }
    }

    /** Connects to the fixture server, then [seed]s, then stores [lastChat]; the connection gets the fixture's host. */
    fun connect(lastChat: String? = null, seed: suspend () -> Unit = {}) {
        bounded {
            container.connect(Credentials(url, "key-1"))
            seed()
            lastChat?.let {
                container.preferences.lastChat = it
                container.connected()!!.fresh = false // that chat was opened
            }
        }
        if (substituteHost) startHost(current(), container)
    }

    fun current(): Connected = checkNotNull(container.connection.value) { "setup: not connected" }

    fun startHost(conn: Connected, c: AppContainer = container) {
        check(substituteHost && hostJobs[conn.generation]?.isCompleted != false) { "setup: unexpected fixture host" }
        val seen = MutableStateFlow<Boolean?>(null).also { hostOnline[conn.generation] = it }
        hostJobs[conn.generation] = c.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            conn.others.host(c.online.transform { emit(it); seen.value = it })
        }
    }

    fun ownerOf(conn: Connected): ViewModelStoreOwner = owners.getOrPut(conn.generation) {
        object : ViewModelStoreOwner {
            override val viewModelStore = ViewModelStore()
        }
    }

    /** The route as AppNav composes it; the content is conditional on [mounted] and follows [container]. */
    fun compose() = rule.setContent {
        if (mounted) {
            ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
                val c = current
                val conn = c?.connection?.collectAsState()?.value
                if (c != null && conn != null) {
                    var taps by remember(conn) { mutableIntStateOf(0) }
                    val drawer = if (ownOnly) {
                        val prefs = container.preferences
                        androidx.lifecycle.viewmodel.compose.viewModel<DrawerViewModel>(viewModelStoreOwner = ownerOf(conn)) {
                            DrawerViewModel(conn, lastChat = prefs.lastChat, onSelected = { if (conn.isOpen) prefs.lastChat = it }, now = { clock })
                        }
                    } else {
                        drawerOf(c, conn, ownerOf(conn), now = { clock }) // the production factory with the fixture's fixed clock, so later drawer changes reach this fixture unedited
                    }
                    drawerJobs.add(drawer.viewModelScope.coroutineContext.job)
                    LaunchedEffect(drawer) { c.consumeTaps(conn, drawer::selectTapped) { taps++ } }
                    if (onChat) {
                        CompositionLocalProvider(LocalImageStore provides c.imageStore, LocalThumbCache provides conn.thumbs) {
                            ChatRoute(c, conn, ownerOf(conn), taps, {}, {}, reader = rememberReaderNav(conn).also { navs[conn.generation] = it })
                        }
                    } else {
                        Text("elsewhere")
                    }
                }
            }
        }
    }

    /** [compose] with a drawer that offers own chats only, built at the same site. */
    fun composeOwnOnly() {
        ownOnly = true
        compose()
    }

    fun drawer(): DrawerViewModel = ViewModelProvider.create(owners.getValue(current().generation).viewModelStore)[DrawerViewModel::class]

    fun nav(): ReaderNav = navs.getValue(current().generation)

    fun dump(db: AppDatabase) = pl.rycerz.apofis.sync.dump(db)

    /** What a phase must leave as it was. */
    data class RouteSnapshot(val dump: Map<String, List<String>>, val lastChat: String?, val selected: String?, val draft: String?, val phaseStart: Int)

    fun snapshot(): RouteSnapshot {
        phaseStart = synchronized(recordLock) { sent.size }
        val selected = drawer().selected.value
        return RouteSnapshot(dump(db), container.preferences.lastChat, selected, selected?.let { container.composer.current(it).draft }, phaseStart)
    }

    /** Refreshes the list while Main can resume an own chat holding the repository lock, then returns the handle for [id]. */
    fun refOf(id: String): OtherRef {
        val conn = current()
        val started = System.nanoTime()
        val listed = container.scope.async {
            conn.repo.refreshSessions()
            entry(conn.others, id).ref
        }
        try {
            waitFor("setup: the list refresh did not finish") { listed.isCompleted }
            val ref = bounded { listed.await() }
            assertTrue("setup: the list refresh did not finish", System.nanoTime() - started < TimeUnit.SECONDS.toNanos(10))
            return ref
        } finally {
            listed.cancel()
        }
    }

    fun waitSelected(): String {
        waitFor("setup: the drawer selected no chat") { runCatching { drawer().selected.value != null }.getOrDefault(false) }
        return checkNotNull(drawer().selected.value)
    }

    fun string(id: Int): String = app.getString(id)

    fun count(matcher: SemanticsMatcher, unmerged: Boolean = false) = rule.onAllNodes(matcher, useUnmergedTree = unmerged).fetchSemanticsNodes().size

    fun displayed(matcher: SemanticsMatcher, unmerged: Boolean = false) =
        rule.onNode(matcher, useUnmergedTree = unmerged).isDisplayed()

    fun textOf(node: SemanticsNode): String = node.config.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text }.orEmpty()

    val marked: SemanticsMatcher get() = hasText("Read only", substring = true) and isHeading()

    /** The header's Back. */
    fun back() = rule.onNode(hasContentDescription(string(R.string.back)) and hasClickAction())

    // ---- the held read

    /** The held offset-0 answer: its entry, release and finish, a start stamp, and a sticky failure. */
    inner class Gate {
        val entered = CountDownLatch(1)
        val released = CountDownLatch(1).also { gates += it }
        val finished = CountDownLatch(1)
        private val entry = AtomicBoolean(false)
        private val failure = AtomicReference<String?>(null)
        @Volatile private var startedAt = 0L
        @Volatile private var releasedAt = 0L

        fun answer(response: () -> MockResponse): (RecordedRequest) -> MockResponse = {
            try {
                startedAt = System.nanoTime()
                entry.set(true)
                entered.countDown()
                if (!released.await(10, TimeUnit.SECONDS)) failure.compareAndSet(null, "the hold expired")
                response()
            } catch (t: Throwable) {
                failure.compareAndSet(null, t.toString())
                throw t
            } finally {
                entered.countDown()
                finished.countDown()
            }
        }

        val holding: Boolean get() = released.count == 1L && failure.get() == null

        /** Releases first, then requires entry, a release within 10 s of the handler's start, the handler finished and no expiry or failure. */
        fun releaseAndCheck() {
            releasedAt = System.nanoTime()
            released.countDown()
            val done = finished.await(10, TimeUnit.SECONDS)
            val ok = entry.get() && releasedAt - startedAt < TimeUnit.SECONDS.toNanos(10) && done && failure.get() == null
            if (!ok) println("gate timing: entered=${entry.get()} start=$startedAt released=$releasedAt finished=$done failure=${failure.get()}")
            assertTrue("setup: the held response was not released", ok)
        }
    }

    fun runningReads(offset: Int): List<Call> {
        val api = ApiOtherReads::class.java.getDeclaredField("api").apply { isAccessible = true }.get(container.connection.value!!.otherReads) as HermesApi
        val client = HermesApi::class.java.getDeclaredField("client").apply { isAccessible = true }.get(api) as OkHttpClient
        return client.dispatcher.runningCalls().filter {
            val r = it.request()
            r.method == "GET" && r.url.encodedPath + "?" + r.url.encodedQuery == readTarget(offset)
        }
    }

    fun heldCall(offset: Int): Call {
        val held = runningReads(offset)
        assertEquals("setup: the held request is not one running call", 1, held.size)
        assertFalse("setup: the held request was cancelled before the departure", held.single().isCanceled())
        return held.single()
    }

    fun inWindow(ms: Long, seen: () -> Boolean): Boolean {
        val start = System.nanoTime()
        val limit = TimeUnit.MILLISECONDS.toNanos(ms)
        var found = false
        waitRoute {
            found = seen()
            val elapsed = System.nanoTime() - start
            if (elapsed >= TimeUnit.SECONDS.toNanos(10) || (found && elapsed > limit)) {
                throw AssertionError("setup: the signal check overran its window")
            }
            found || elapsed >= limit
        }
        return found
    }

    fun cancelledWithin(call: Call): Boolean {
        val cancelled = inWindow(CANCEL_WINDOW_MS) { call.isCanceled() }
        if (!cancelled) {
            assertTrue(
                "setup: the held call was no longer running at the deadline",
                runningReads(0).singleOrNull() === call && !call.isCanceled(),
            )
        }
        return cancelled
    }

    fun secondPage() = inWindow(SECOND_PAGE_WINDOW_MS) {
        "GET " + readTarget(500) in requests.drop(phaseStart)
    }

    // ---- teardown

    private fun awaitCleanup(message: String, done: () -> Boolean) {
        val start = System.nanoTime()
        waitFor(message) { done() }
        assertTrue(message, System.nanoTime() - start < TimeUnit.SECONDS.toNanos(10))
    }

    /** Ends one graph. The next graph can reuse the database and its workers. */
    fun detach() {
        if (detached) return
        detached = true
        detachedCleanly = false
        val c = current
        val failures = ArrayList<Throwable>()
        fun step(action: () -> Unit) {
            try {
                action()
            } catch (t: Throwable) {
                failures += t
            }
        }
        step { gates.forEach { it.countDown() } }
        step {
            rule.runOnUiThread { mounted = false }
            rule.waitForIdle()
        }
        val graph = c?.scope?.coroutineContext?.job
        step { check(drawerJobs.size == owners.size) { "teardown: missing or replaced drawer job" } }
        owners.values.forEach { owner -> step { owner.viewModelStore.clear() } }
        owners.clear()
        step { c?.connection?.value?.close() }
        step { graph?.cancel() }
        step {
            awaitCleanup("teardown: a cleared drawer's work did not end") { drawerJobs.all { it.isCompleted } }
        }
        if (graph != null) step {
            awaitCleanup("teardown: the container's work did not end") { graph.isCompleted }
        }
        step {
            val idle = CompletableFuture.runAsync { pl.rycerz.apofis.push.Wake.idle() }
            awaitCleanup("teardown: wake requests did not finish") { idle.isDone }
            idle.join()
        }
        step {
            awaitCleanup("teardown: Room work did not finish") { pendingRoomWork.get() == 0 }
        }
        detachedCleanly = failures.isEmpty()
        if (detachedCleanly) drawerJobs.clear()
        hostJobs.clear()
        hostOnline.clear()
        navs.clear()
        failures.firstOrNull()?.let { first ->
            failures.drop(1).forEach { first.addSuppressed(it) }
            throw first
        }
    }

    /** Makes [next] the fixture's container, which [detach] ends from now on, even when its load fails; the content stays unmounted until [remount]. */
    fun adopt(next: AppContainer) {
        container = next
        detached = false
    }

    /** Mounts the content again, the test's one composition, now following the adopted container. */
    fun remount() {
        rule.runOnUiThread { mounted = true }
        rule.waitForIdle()
    }

    fun finish() {
        val failures = ArrayList<Throwable>()
        fun step(action: () -> Unit) {
            try {
                action()
            } catch (t: Throwable) {
                failures += t
            }
        }
        step { if (current != null) detach() }
        step { roomPool.shutdown() }
        step {
            awaitCleanup("teardown: the Room executor did not stop") { roomPool.isTerminated }
        }
        step {
            if (::db.isInitialized) {
                check(current == null || detachedCleanly) { "teardown: unsafe database close after incomplete detach" }
                check(roomPool.isTerminated && pendingRoomWork.get() == 0 && roomFailure.get() == null) {
                    "teardown: unsafe database close after unfinished or failed Room work"
                }
                val closed = CompletableFuture.runAsync { db.close() }
                awaitCleanup("teardown: the database did not close") { closed.isDone }
                closed.join()
            }
        }
        step { if (::server.isInitialized) server.close() }
        step { roomFailure.get()?.let { throw AssertionError("teardown: Room work failed or was rejected", it) } }
        failures.firstOrNull()?.let { first ->
            failures.drop(1).forEach { first.addSuppressed(it) }
            throw first
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37])
class OtherRouteTest : ReaderRouteFixture() {
    private val held = Gate()

    /**
     * What the serving checks of one connection compare: the owning container, the connection, the handle, and the fixture's
     * host job with its record, captured once, after that host applied a real online value from container.online.
     */
    private inner class Serving(val conn: Connected, val ref: OtherRef, message: String = "setup: the fixture's host received no online state") {
        val c = container
        val job = hostJobs.getValue(conn.generation)
        val seen = hostOnline.getValue(conn.generation)

        init {
            waitFor(message) { seen.value == true || !job.isActive }
            assertTrue(message, seen.value == true && job.isActive)
        }

        /** The same container with the same current open graph, a live offer, and the same active fixture job with its record true. */
        fun live() = container === c && c.connection.value === conn && conn.isOpen && !ref.lease.retired &&
            hostJobs[conn.generation] === job && job.isActive && hostOnline[conn.generation] === seen && seen.value == true

        fun check(message: String = "setup: the graph answers") = assertTrue(message, live())
    }

    /** One real question in the owning container [c]; [expected] is the answer required. No retry of a false decision. */
    private fun decision(c: AppContainer, conn: Connected, ref: OtherRef, expected: Boolean, message: String) {
        val answer = c.scope.async { conn.others.admission.confirm(ref, ref.lease) }
        try {
            waitRoute { answer.isCompleted }
            if (expected) assertTrue(message, bounded { answer.await() }) else assertFalse(message, bounded { answer.await() })
        } finally {
            answer.cancel()
        }
    }

    /** The serving checks around the single bounded affirmative. */
    private fun affirm(graph: Serving, message: String = "setup: the graph answers") {
        graph.check(message)
        decision(graph.c, graph.conn, graph.ref, true, message)
        graph.check(message)
    }

    /** Opens the handle's page on Main, serving checked just before, and waits for its first answer, the displayed paragraph of the fixture page, serving checked there. */
    private fun openAndRead(graph: Serving): ReaderNav.Page {
        graph.check()
        rule.runOnUiThread { nav().open(graph.ref) }
        val page = checkNotNull(nav().reading) { "setup: the page did not open" }
        waitFor("setup: the reader showed no first answer") { displayed(hasTestTag("reply:r4/b1/c0"), unmerged = true) }
        graph.check()
        return page
    }

    /** The fresh phone's own temporary chat: the toggle on its never-created chat, holding [draft] when one is given. */
    private fun temporaryChat(draft: String?): String {
        val blank = waitSelected()
        waitFor("setup: the fresh phone's chat offers no temporary toggle") {
            drawer().newChatButton.value.let { it.key == blank && it.state == NewChatState.TEMPORARY_OFF }
        }
        rule.runOnUiThread { drawer().newChat(drawer().newChatButton.value) }
        waitFor("setup: the toggle opened no temporary chat") { drawer().selected.value.let { it != null && it != blank && isTemporaryKey(it) } }
        val own = checkNotNull(drawer().selected.value)
        if (draft != null) {
            container.composer.edit(own, draft, container.composer.current(own).revision)
            waitFor("setup: the draft was not kept") { container.composer.current(own).draft == draft }
        }
        return own
    }

    private fun leaveBack() {
        back().performClick()
        waitFor("setup: Back did not leave the page") { nav().reading == null && count(marked) == 0 }
    }

    @Test
    fun openAndBackKeepTheOwnTemporaryDraft() {
        blankList()
        connect()
        compose()
        val own = temporaryChat("keep me")
        val conn = current()
        val ref = refOf("tip-f")
        val graph = Serving(conn, ref)
        affirm(graph)
        val snap = snapshot()
        openAndRead(graph)
        assertEquals("the reader page did not open", 1, count(hasText("Backup notes", substring = true) and isHeading()))
        assertEquals("the own chat stayed composed under the reader", 0, count(hasTestTag("chat.key:$own"), unmerged = true))
        val d = drawer()
        leaveBack()
        assertEquals("Back changed the own selection", own, drawer().selected.value)
        assertNotNull("the own chat's row left Room", bounded { db.sessionDao().get(own) })
        assertEquals("the own draft changed", "keep me", container.composer.current(own).draft)
        assertNotNull("a leave of the own chat was running", runBlocking { withContext(Dispatchers.Default) { withTimeoutOrNull(1_000) { d.leavesEnded() } } })
        assertTrue("an own chat was deleted", requests.none { it.startsWith("DELETE ") })
        assertEquals("the reader moved lastChat", snap.lastChat, container.preferences.lastChat)
        assertEquals("the reader wrote to Room", snap.dump, dump(db))
    }

    @Test
    fun openAndBackKeepAPristineBlank() {
        blankList()
        connect()
        compose()
        val blank = waitSelected()
        waitFor("setup: the fresh phone's chat is not a never-created blank") {
            drawer().newChatButton.value.let { it.key == blank && it.state == NewChatState.TEMPORARY_OFF }
        }
        val conn = current()
        val ref = refOf("tip-f")
        val graph = Serving(conn, ref)
        affirm(graph)
        val snap = snapshot()
        assertEquals("setup: the own blank is not selected with an empty draft", listOf(blank, ""), listOf(snap.selected, snap.draft))
        val s = snap.phaseStart
        openAndRead(graph)
        assertEquals("the reader page did not open", 1, count(hasText("Backup notes", substring = true) and isHeading()))
        assertEquals("the own chat stayed composed under the reader", 0, count(hasTestTag("chat.key:$blank"), unmerged = true))
        val d = drawer()
        leaveBack()
        assertEquals("Back changed the own selection", blank, drawer().selected.value)
        assertNotNull("the own blank's row left Room", bounded { db.sessionDao().get(blank) })
        assertEquals("the reader changed the own blank's draft", snap.draft, container.composer.current(blank).draft)
        val leaves = container.scope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) { d.leavesEnded() }
        val noLeave = leaves.isCompleted && !leaves.isCancelled
        leaves.cancel()
        assertTrue("a leave of the own chat was in flight after Back", noLeave)
        assertEquals("the reader made other requests", listOf("GET " + readTarget(0)), requests.drop(s))
        assertEquals("the reader moved lastChat", snap.lastChat, container.preferences.lastChat)
        assertEquals("the reader wrote to Room", snap.dump, dump(db))
        assertEquals(
            "the request record lacks the read's method, target or body",
            listOf("GET /api/sessions/tip-f/messages?limit=500&offset=0&order=oldest&include_compacted=true" to ""),
            sent.drop(s).map { "${it.method} ${it.target}" to it.body?.utf8().orEmpty() },
        )
    }

    /** Opens the drawer panel and joins the refresh its opening starts. */
    private fun openPanel() {
        val d = drawer()
        val previous = d.refreshJob
        rule.onNode(hasContentDescription(string(R.string.drawer_open)) and hasClickAction()).performClick()
        waitFor("setup: the drawer's refresh did not start") { d.refreshJob != null && d.refreshJob !== previous }
        val refresh = checkNotNull(d.refreshJob)
        waitFor("setup: the drawer's refresh did not finish") { refresh.isCompleted }
        bounded { refresh.join() }
        assertTrue(
            "setup: the drawer's refresh failed",
            drawer() === d && d.refreshJob === refresh && refresh.isCompleted && !refresh.isCancelled && !d.refreshFailed.value,
        )
    }

    private fun panelOpen() =
        displayed(hasText(string(R.string.drawer_archived)) and hasClickAction()) &&
            count(hasTestTag("drawer.panel") and SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss)) == 1

    @Test
    fun backReturnsToArchived() {
        archivedRoute()
        connect(seed = { seedChat("apofis-arch", archived = true) })
        compose()
        waitSelected()
        openPanel()
        waitFor("setup: the drawer shows no Archived row") { panelOpen() }
        rule.onNode(hasText(string(R.string.drawer_archived)) and hasClickAction()).performClick()
        waitFor("setup: Archived did not open") { displayed(hasText(string(R.string.archived_title))) }
        val conn = current()
        val ref = refOf("tip-f")
        val graph = Serving(conn, ref)
        affirm(graph)
        openAndRead(graph)
        leaveBack()
        waitFor("Back did not return to Archived") { displayed(hasText(string(R.string.archived_title))) }
    }

    // ---- the place in the list

    private val panel = hasTestTag("drawer.panel")
    private val firstRow = hasText("Filler 0") and hasClickAction()
    private val farRow = hasText("Backup notes") and hasClickAction()

    /** The list with tip-f after forty more recent chats of other clients: its row comes last, several screens below the first. */
    private fun longList(archived: Boolean) = listRoute(
        *Array(40) { listRow("cli_$it", title = "Filler $it", pinned = archived, archived = archived, lastActive = 100.0 - it) },
        listRow("tip-f", title = "Backup notes", pinned = archived, archived = archived),
    )

    private fun openArchived() {
        waitFor("setup: the drawer shows no Archived row") { panelOpen() }
        rule.onNode(hasText(string(R.string.drawer_archived)) and hasClickAction()).performClick()
        waitFor("setup: Archived did not open") { displayed(hasText(string(R.string.archived_title))) }
    }

    /** Scrolls [list] from its top to tip-f's row, taps the row itself, waits for its page and leaves the page by Back. */
    private fun readTheFarRowAndGoBack(list: SemanticsMatcher) {
        waitFor("setup: the list does not start at its first row") { displayed(firstRow) }
        rule.onNode(list).performScrollToKey(otherKey("tip-f"))
        rule.waitForIdle()
        assertTrue("setup: the list is not scrolled to the far row alone", displayed(farRow) && !displayed(firstRow))
        rule.onNode(farRow).performClick()
        waitFor("setup: the tapped row's page was not shown") { displayed(hasTestTag("reply:r4/b1/c0"), unmerged = true) }
        leaveBack()
    }

    @Test
    fun backKeepsThePlaceInTheDrawer() {
        longList(archived = false)
        connect()
        compose()
        waitSelected()
        openPanel()
        readTheFarRowAndGoBack(hasScrollToKeyAction() and hasAnyAncestor(panel))
        waitFor("setup: Back did not return to the open panel") { count(panel and SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss)) == 1 }
        assertTrue("the drawer lost its place", displayed(farRow and hasAnyAncestor(panel)))
    }

    /** Archived keeps its place while a page covers it, and starts at its top once it was left. */
    @Test
    fun backKeepsThePlaceInArchived() {
        longList(archived = true)
        connect()
        compose()
        waitSelected()
        openPanel()
        openArchived()
        readTheFarRowAndGoBack(hasScrollToKeyAction())
        waitFor("setup: Back did not return to Archived") { displayed(hasText(string(R.string.archived_title))) }
        assertTrue("Archived lost its place", displayed(farRow))
        back().performClick()
        openArchived()
        assertTrue("Archived opened anew does not start at its top", displayed(firstRow))
    }

    /** A search typed while the drawer is scrolled down shows its newest hits, not the old place among them. */
    @Test
    fun aSearchInAScrolledDrawerStartsAtItsFirstHit() {
        longList(archived = false)
        connect()
        compose()
        waitSelected()
        openPanel()
        waitFor("setup: the list does not start at its first row") { displayed(firstRow) }
        rule.onNode(hasScrollToKeyAction() and hasAnyAncestor(panel)).performScrollToKey(otherKey("tip-f"))
        rule.waitForIdle()
        assertTrue("setup: the list is not scrolled to the far row alone", displayed(farRow) && !displayed(firstRow))
        rule.onNode(hasSetTextAction() and hasAnyAncestor(panel)).performTextInput("Filler")
        waitFor("setup: the forty hits did not arrive") { drawer().rows.value.filterIsInstance<DrawerRow.Other>().map { it.title } == List(40) { "Filler $it" } }
        rule.waitForIdle()
        assertTrue("the search does not start at its first hit", displayed(firstRow and hasAnyAncestor(panel)))
    }

    /** A notification tap for [key] at the current epoch, as the notifier builds it. */
    private fun tapIntent(key: String) = Intent(Intent.ACTION_VIEW, chatUri(container.epoch(), key)).setClassName(app, OPEN_CHAT)

    @Test
    fun aNotificationTapLeavesTheReader() {
        listRoute(listRow("apofis-b", source = "api_server", title = "t apofis-b"), listRow("tip-f", title = "Backup notes"))
        connect()
        compose()
        waitSelected()
        bounded { seedChat("apofis-b", message = true) }
        val conn = current()
        val ref = refOf("tip-f")
        val graph = Serving(conn, ref)
        affirm(graph)
        openAndRead(graph)
        assertTrue("setup: the notification tap was refused", bounded { container.openChat(tapIntent("apofis-b")) })
        waitFor("setup: the notification tap selected nothing") { drawer().selected.value == "apofis-b" }
        rule.waitForIdle()
        assertEquals("a notification tap left the reader open", 0, count(hasText("Read only", substring = true)))
        assertEquals("a notification tap did not show its chat", "apofis-b", drawer().selected.value)
        waitFor("a notification tap did not show its chat") { nav().reading == null && displayed(hasTestTag("chat.key:apofis-b"), unmerged = true) }
    }

    @Test
    fun aPendingShareReturnsToTheOwnContext() {
        blankList()
        connect()
        compose()
        val own = temporaryChat(null)
        val conn = current()
        val ref = refOf("tip-f")
        val graph = Serving(conn, ref)
        affirm(graph)
        openAndRead(graph)
        container.readSharedItems = { Share(0, "Notes to keep", emptyList(), emptySet()) }
        container.offerShare(ShareIntent.Text("read by the hook"))
        bounded { container.pendingShare.first { it != null } }
        rule.waitForIdle()
        assertEquals("a share was offered behind the reader", 0, count(hasText("Read only", substring = true)))
        waitFor("the share did not show over the own chat with its warning") { displayed(hasText(string(R.string.share_deletes_temporary))) }
        rule.onNode(hasText(string(R.string.share_accept)) and hasClickAction()).performClick()
        waitFor("the share's Accept opened no fresh own chat holding the text") {
            drawer().selected.value.let { it != null && it != own && container.composer.current(it).draft == "Notes to keep" }
        }
    }

    @Test
    fun freshStartupOpensOwnHistoryAndReadsNoOther() {
        listRoute(
            listRow("apofis-a", source = "api_server", title = "t apofis-a"),
            listRow("tip-f", title = "Backup notes"),
            listRow("apofis-x", source = "cli", title = "Other notes"),
        )
        connect(lastChat = "apofis-a", seed = { seedChat("apofis-a") })
        compose()
        assertEquals("setup: the original own chat was not selected", "apofis-a", waitSelected())
        val conn = current()
        val ref = refOf("tip-f")
        val graph = Serving(conn, ref)
        affirm(graph)
        openAndRead(graph)
        detach()
        val start = requests.size
        val next = newContainer()
        adopt(next)
        assertEquals("the reader changed the saved own chat", "apofis-a", next.preferences.lastChat)
        val conn2 = checkNotNull(bounded { next.load() }) { "setup: the fresh container loaded no connection" }
        if (substituteHost) startHost(conn2, next)
        remount()
        waitFor("setup: the fresh start opened no own history") { runCatching { drawer().selected.value == "apofis-a" }.getOrDefault(false) }
        val forbidden = setOf("/api/sessions/tip-f/messages", "/api/sessions/apofis-x/messages")
        fun readOther() = requests.drop(start).any { it.substringAfter(' ').substringBefore('?') in forbidden }
        assertEquals("a fresh start opened a reader page", 0, count(hasText("Read only", substring = true)))
        assertFalse("a fresh start read another client's chat", readOther())
        val ownChat = hasTestTag("chat.key:apofis-a")
        waitFor("setup: the fresh own chat did not appear") { displayed(ownChat, unmerged = true) }
        assertTrue("a fresh start opened a reader page", container === next && current() === conn2 && conn2.isOpen && nav().reading == null)
        val started = System.nanoTime()
        val listed = next.scope.async {
            conn2.repo.refreshSessions()
            entry(conn2.others, "tip-f")
        }
        try {
            waitFor("setup: the list refresh did not finish") { listed.isCompleted }
            bounded { listed.await() }
            assertTrue("setup: the list refresh did not finish", System.nanoTime() - started < TimeUnit.SECONDS.toNanos(10))
        } finally {
            listed.cancel()
        }
        val quiet = System.nanoTime()
        waitRoute { System.nanoTime() - quiet >= 300_000_000L }
        assertEquals("a refresh opened a reader page", 0, count(hasText("Read only", substring = true)))
        assertFalse("a fresh start read another client's chat", readOther())
        assertTrue(
            "a refresh displaced the own chat",
            container === next && current() === conn2 && conn2.isOpen && nav().reading == null &&
                drawer().selected.value == "apofis-a" && displayed(ownChat, unmerged = true),
        )
        assertFalse("a fresh start read another client's chat", readOther())
    }

    @Test
    fun aSwitchGivesTheNewConnectionNoReader() {
        connect()
        compose()
        waitSelected()
        val conn = current()
        val oldRef = refOf("tip-f")
        val graph = Serving(conn, oldRef)
        affirm(graph)
        openAndRead(graph)
        val old = nav()
        val p = requests.size
        bounded { container.connect(Credentials(url, "key-2")) }
        val newConn = current()
        if (substituteHost) startHost(newConn, container)
        waitFor("setup: the new connection got no route") { navs.containsKey(newConn.generation) }
        assertTrue("the new connection got the old reader state", nav() !== old)
        assertTrue("a reader page survived the switch", nav().reading == null && count(hasText("Read only", substring = true)) == 0)
        rule.runOnUiThread { old.open(oldRef) }
        rule.waitForIdle()
        assertEquals("a stale handle opened a page", 0, count(hasText("Read only", substring = true)))
        decision(container, newConn, oldRef, false, "an old handle reached the new graph")
        val thrown = bounded { runCatching { newConn.otherReads.page(oldRef, oldRef.lease, 0, 1_000) }.exceptionOrNull() }
        assertTrue("an old handle reached the new graph", thrown === OtherReadChanged)
        val quiet = System.nanoTime()
        waitRoute { System.nanoTime() - quiet >= 300_000_000L }
        assertTrue("a read crossed the switch", requests.drop(p).none { it.substringAfter(' ').substringBefore('?') == "/api/sessions/tip-f/messages" })
    }

    // ---- the held reads

    /** What the held reads keep from their shared setup: the serving graph with its handle, and the settled snapshot. */
    private class HeldPhase(val graph: Serving, val snap: RouteSnapshot)

    private fun heldSetup(seed: () -> Unit = {}): HeldPhase {
        routes["GET " + readTarget(0)] = held.answer { jsonResponse(messagesPage((1..500).map { msg(it.toLong(), "user", "m$it") })) }
        routes["GET " + readTarget(500)] = { jsonResponse(messagesPage(listOf(msg(501, "user", "m501")))) }
        connect()
        compose()
        waitSelected()
        seed()
        val conn = current()
        val ref = refOf("tip-f")
        val graph = Serving(conn, ref)
        affirm(graph)
        return HeldPhase(graph, snapshot())
    }

    /** Opens the page on Main, then everything up to the stimulus: the held entry, its one GET, the open page with its mark. */
    private fun openHeld(phase: HeldPhase): Pair<ReaderNav.Page, Call> {
        phase.graph.check()
        rule.runOnUiThread { nav().open(phase.graph.ref) }
        val page = checkNotNull(nav().reading) { "setup: the page did not open" }
        waitFor("setup: the first page was never requested") { held.entered.count == 0L }
        phase.graph.check()
        assertEquals("setup: the held phase made other requests", listOf("GET " + readTarget(0)), requests.drop(phase.snap.phaseStart))
        assertTrue("setup: the page changed before the departure", nav().reading === page && page.life.isOpen)
        assertEquals("setup: the page shows no marked heading", 1, count(marked))
        assertTrue("setup: the hold expired or was released", held.holding)
        return page to heldCall(0)
    }

    /** After a departure: the page gone with its lifetime ended, the graph and offer unchanged, then the cancellation once. */
    private fun departed(phase: HeldPhase, page: ReaderNav.Page, call: Call, gone: () -> Boolean): Boolean {
        waitFor("setup: the departure did not dispose the page") { gone() && count(marked) == 0 }
        assertFalse("setup: the departure left the page lifetime open", page.life.isOpen)
        assertTrue("setup: the departure ended the graph or the offer", phase.graph.live())
        val cancelled = cancelledWithin(call)
        assertTrue("setup: the departure ended the graph or the offer", phase.graph.live())
        assertTrue("setup: the hold expired or was released", held.holding)
        return cancelled
    }

    /** What a departure must leave as it was, after the held response was released. */
    private fun assertUntouchedAfter(phase: HeldPhase, closed: String) {
        assertEquals("the reader wrote to Room", phase.snap.dump, dump(db))
        assertEquals("the reader moved lastChat", phase.snap.lastChat, container.preferences.lastChat)
        val selected = drawer().selected.value
        assertEquals("the reader changed the own chat", phase.snap.selected to phase.snap.draft, selected to selected?.let { container.composer.current(it).draft })
        assertTrue(closed, count(hasText("Read only", substring = true)) == 0 && count(hasText("m1")) == 0)
    }

    @Test
    fun aHeldReadEndsOnBack() {
        blankList()
        val phase = heldSetup()
        withCleanup({
            val (page, call) = openHeld(phase)
            back().performClick()
            val cancelled = departed(phase, page, call) { nav().reading == null }
            assertTrue("the page kept its request open after Back", cancelled)
        }) {
            held.releaseAndCheck()
        }
        assertFalse("the reader read on after Back", secondPage())
        assertUntouchedAfter(phase, "the reader showed something after it closed")
        assertEquals("the held read made other requests", listOf("GET " + readTarget(0)), requests.drop(phase.snap.phaseStart))
    }

    @Test
    fun aHeldReadEndsWhenTheRouteIsReplaced() {
        blankList()
        val phase = heldSetup()
        lateinit var old: ReaderNav
        withCleanup({
            val (page, call) = openHeld(phase)
            old = nav()
            rule.runOnUiThread { onChat = false }
            val cancelled = departed(phase, page, call) { displayed(hasText("elsewhere")) }
            assertTrue("the page kept its request open after the route left", cancelled)
        }) {
            held.releaseAndCheck()
        }
        assertFalse("the reader read on after the route left", secondPage())
        assertUntouchedAfter(phase, "the reader showed something after it closed")
        rule.runOnUiThread { onChat = true }
        waitFor("the route brought the old page back") { navs[phase.graph.conn.generation] !== old && count(hasContentDescription(string(R.string.drawer_open))) > 0 }
        assertTrue("the route brought the old page back", nav() !== old && nav().reading == null && count(hasText("Read only", substring = true)) == 0)
        assertEquals("the held read made other requests", listOf("GET " + readTarget(0)), requests.drop(phase.snap.phaseStart))
    }

    @Test
    fun aHeldReadEndsOnANotificationTap() {
        listRoute(listRow("apofis-b", source = "api_server", title = "t apofis-b"), listRow("tip-f", title = "Backup notes"))
        val phase = heldSetup { bounded { seedChat("apofis-b", message = true) } }
        withCleanup({
            val (page, call) = openHeld(phase)
            assertTrue("setup: the notification tap was refused", bounded { container.openChat(tapIntent("apofis-b")) })
            val cancelled = departed(phase, page, call) { nav().reading == null }
            assertTrue("the page kept its request open after a notification tap", cancelled)
        }) {
            held.releaseAndCheck()
        }
        assertFalse("the reader read on after a notification tap", secondPage())
        assertEquals("the notification tap did not select and store its chat", "apofis-b" to "apofis-b", drawer().selected.value to container.preferences.lastChat)
        assertEquals("the reader wrote to Room", phase.snap.dump, dump(db))
        assertTrue("the reader showed something after it closed", count(hasText("Read only", substring = true)) == 0 && count(hasText("m1")) == 0)
        assertEquals("the held read made other requests", listOf("GET " + readTarget(0)), requests.drop(phase.snap.phaseStart))
    }

    @Test
    fun theRouteHandsTheReaderNoWriteCapability() {
        connect()
        compose()
        waitSelected()
        val conn = current()
        refOf("tip-f")
        assertEquals("the admission reaches a write capability", emptyList<String>(), denied(reachable(conn.others.admission, "admission")))
        assertEquals("the read source reaches a write capability", emptyList<String>(), denied(reachable(conn.otherReads, "source")))
        val reads = conn.otherReads
        val issuer = ApiOtherReads::class.java.getDeclaredField("issuer").apply { isAccessible = true }.get(reads)
        assertTrue("the read source is bound to another graph", reads is ApiOtherReads && issuer === conn.others.issuer)
        val nav = File("src/main/kotlin/pl/rycerz/apofis/ui/AppNav.kt").readText().replace(Regex("/\\*[\\s\\S]*?\\*/"), " ").replace(Regex("//[^\n]*"), "")
        assertTrue("ChatRoute's reader default is not per connection", "reader: ReaderNav = rememberReaderNav(conn)" in nav && "remember(conn) { ReaderNav() }" in nav)
        assertTrue("the page attaches no admission host", "conn.others.host(container.online)" in nav)
        assertTrue("ChatRoute hands the reader something else", "OtherReaderPage(page, conn.others.admission, conn.otherReads, container.online," in nav)
    }

    @Test
    fun aHeldReadContinuesWithoutDismissal() {
        blankList()
        val phase = heldSetup()
        withCleanup({
            val (page, call) = openHeld(phase)
            assertFalse("setup: the held request ended without a departure", cancelledWithin(call))
            phase.graph.check()
            assertTrue("setup: the page left without a departure", nav().reading === page && page.life.isOpen)
            assertTrue("setup: the held request ended without a departure", runningReads(0).singleOrNull() === call && !call.isCanceled())
        }) {
            held.releaseAndCheck()
        }
        assertTrue("setup: page 2 is reachable through this route", secondPage())
        waitFor("setup: page 2 was not shown") { count(hasText("m501")) > 0 }
        rule.onNodeWithText("m501").assertIsDisplayed()
        assertEquals("the held read made other requests", listOf("GET " + readTarget(0), "GET " + readTarget(500)), requests.drop(phase.snap.phaseStart))
    }

    // ---- a denied page and its recovery

    /** The denied page holds the generic failure under the neutral marked header, and nothing else to act on. */
    private fun assertDenied(conn: Connected, ref: OtherRef, page: ReaderNav.Page) {
        assertTrue("setup: the denied page is not open", nav().reading === page && page.life.isOpen)
        val headers = rule.onAllNodes(marked).fetchSemanticsNodes()
        assertTrue(
            "a denied page lost its neutral header",
            headers.size == 1 && textOf(headers.single()).contains("Conversation") && count(hasText("Backup notes", substring = true), unmerged = true) == 0,
        )
        val tags = listOf("user:", "reply:", "step:", "attachment:", "notice:")
        val row = SemanticsMatcher("a transcript row") { n -> n.config.getOrNull(SemanticsProperties.TestTag)?.let { t -> tags.any { t.startsWith(it) } } == true }
        val transcript = hasText("Thanks", substring = true) or hasText("example.com", substring = true) or hasText("Show the chart", substring = true)
        val back = hasContentDescription(string(R.string.back)) and hasClickAction()
        val nothingElse = displayed(hasText(string(R.string.chat_load_failed_text))) &&
            count(hasText(string(R.string.chat_load_retry)), unmerged = true) == 0 &&
            count(hasContentDescription(string(R.string.chat_copy)), unmerged = true) == 0 &&
            count(transcript, unmerged = true) == 0 && count(row, unmerged = true) == 0 &&
            count(hasClickAction()) == 1 && count(back) == 1 && count(hasClickAction(), unmerged = true) == count(back, unmerged = true) &&
            count(SemanticsMatcher.keyIsDefined(SemanticsActions.CopyText), unmerged = true) == 0 &&
            count(SemanticsMatcher.keyIsDefined(SemanticsActions.SetSelection), unmerged = true) == 0 &&
            count(SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick), unmerged = true) == 0
        assertTrue("a denied page showed more than the generic failure", nothingElse)
        fun texts(unmerged: Boolean) = rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text) or SemanticsMatcher.keyIsDefined(SemanticsProperties.EditableText), useUnmergedTree = unmerged)
            .fetchSemanticsNodes().flatMap { n -> n.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + listOfNotNull(n.config.getOrNull(SemanticsProperties.EditableText)?.text) }
            .toSet()
        fun descriptions(unmerged: Boolean) = rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ContentDescription), useUnmergedTree = unmerged)
            .fetchSemanticsNodes().flatMap { it.config[SemanticsProperties.ContentDescription] }.toSet()
        val allowed = setOf(string(R.string.chat_conversation), string(R.string.chat_read_only), string(R.string.chat_load_failed_text))
        assertEquals("a denied page showed text besides its neutral header and the generic failure", listOf(allowed, allowed), listOf(texts(false), texts(true)))
        val backOnly = setOf(string(R.string.back))
        assertEquals("a denied page described more than its Back", listOf(backOnly, backOnly), listOf(descriptions(false), descriptions(true)))
        assertTrue("setup: the denial retired the offer", !ref.lease.retired && bounded { conn.others.admission.watch(ref).first() } != null)
    }

    private fun deniedPageRecovers(archived: Boolean) {
        blankList()
        archivedRoute()
        connect(seed = { seedChat("apofis-arch", archived = true) })
        composeOwnOnly()
        waitSelected()
        openPanel()
        waitFor("setup: the drawer shows no Archived shortcut") { panelOpen() }
        if (archived) {
            rule.onNode(hasText(string(R.string.drawer_archived)) and hasClickAction()).performClick()
            waitFor("setup: Archived did not open") { displayed(hasText(string(R.string.archived_title))) }
        }
        val conn = current()
        val ref = refOf("tip-f")
        val first = Serving(conn, ref)
        affirm(first)
        val snap = snapshot()
        // The deliberate unserved interval: the fixture's host ends, so the page's first question finds no host.
        assertTrue(
            "setup: the fixture's host did not end",
            runBlocking { withContext(Dispatchers.Default) { withTimeoutOrNull(10_000) { first.job.cancelAndJoin() } } } != null,
        )
        assertTrue("setup: the graph still serves", container === first.c && first.c.connection.value === conn && conn.isOpen && !ref.lease.retired)
        decision(first.c, conn, ref, false, "setup: the graph still serves")
        rule.runOnUiThread { nav().open(ref) }
        val page = checkNotNull(nav().reading) { "setup: the page did not open" }
        waitFor("setup: the denied page did not show the generic failure") { nav().reading === page && displayed(hasText(string(R.string.chat_load_failed_text))) }
        assertDenied(conn, ref, page)
        startHost(conn)
        val second = Serving(conn, ref, "setup: the offer did not recover")
        affirm(second, "setup: the offer did not recover")
        val quiet = System.nanoTime()
        waitRoute { System.nanoTime() - quiet >= 300_000_000L }
        assertEquals("a denied page read again by itself", emptyList<String>(), requests.drop(snap.phaseStart))
        assertDenied(conn, ref, page)
        val onClick = back().assertIsDisplayed().fetchSemanticsNode().config[SemanticsActions.OnClick].action
        assertNotNull("setup: the header's Back offers no click action", onClick)
        rule.runOnUiThread {
            val clicked = onClick!!()
            assertTrue("Back left the denied page open", clicked && nav().reading == null && !page.life.isOpen)
        }
        waitFor("setup: the marked heading stayed after Back") { count(marked) == 0 }
        if (archived) {
            waitFor("Back from a denied page did not return to Archived") { displayed(hasText(string(R.string.archived_title))) }
        } else {
            waitFor("Back from a denied page did not return to the open panel") { panelOpen() }
        }
        affirm(second, "setup: the offer is not live after Back")
        assertEquals("a denied page read again by itself", emptyList<String>(), requests.drop(snap.phaseStart))
        second.check("setup: the offer is not live after Back")
        rule.runOnUiThread { nav().open(ref) }
        val fresh = checkNotNull(nav().reading) { "setup: the fresh page did not open" }
        assertTrue("a fresh open could not read the still offered chat", fresh !== page && fresh.ref === ref && fresh.life.isOpen)
        waitFor("a fresh open could not read the still offered chat") {
            displayed(hasTestTag("reply:r4/b1/c0"), unmerged = true) && count(marked and hasText("Backup notes", substring = true)) == 1
        }
        second.check("setup: the offer is not live after Back")
        assertEquals("a fresh open made other requests", listOf("GET " + readTarget(0)), requests.drop(snap.phaseStart))
        assertEquals("the reader wrote to Room", snap.dump, dump(db))
        val selected = drawer().selected.value
        assertEquals("the reader changed the own chat", listOf(snap.selected, snap.lastChat, snap.draft), listOf(selected, container.preferences.lastChat, selected?.let { container.composer.current(it).draft }))
    }

    @Test
    fun aDeniedPageGoesBackAndAFreshOpenReads() = deniedPageRecovers(archived = true)

    @Test
    fun aDeniedPageGoesBackToTheOpenPanelAndAFreshOpenReads() = deniedPageRecovers(archived = false)
}
