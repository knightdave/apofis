package pl.rycerz.apofis.ui.drawer

import android.content.Context
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.time.ZoneOffset
import kotlin.coroutines.CoroutineContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.launch
import pl.rycerz.apofis.chat.Composer
import pl.rycerz.apofis.chat.NoteKind
import pl.rycerz.apofis.chat.ComposerNote
import pl.rycerz.apofis.api.fixture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.joinAll
import androidx.lifecycle.viewModelScope
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import pl.rycerz.apofis.Connected
import pl.rycerz.apofis.api.HermesApi
import pl.rycerz.apofis.db.ActiveRunEntity
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.PendingSendEntity
import pl.rycerz.apofis.db.SessionEntity
import pl.rycerz.apofis.run.RunFollower
import pl.rycerz.apofis.settings.Credentials
import pl.rycerz.apofis.sync.ChatRepository
import pl.rycerz.apofis.sync.SendQueue
import pl.rycerz.apofis.sync.newSessionId
import pl.rycerz.apofis.sync.isBeingDeleted
import pl.rycerz.apofis.sync.withRepositoryLock

/** The bound of every hold a test of this class acquires: 10 s of real time. */
private const val HOLD_MS = 10_000L

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class DrawerViewModelTest {
    private lateinit var server: MockWebServer
    private lateinit var db: AppDatabase
    private lateinit var connected: Connected
    private lateinit var follower: RunFollower
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val routes = ConcurrentHashMap<String, (RecordedRequest) -> MockResponse>()
    private val requests = CopyOnWriteArrayList<RecordedRequest>()
    private val clock = AtomicLong(1_800_000_000_000L)
    private val saved = CopyOnWriteArrayList<String>()
    private val gaveUp = AtomicBoolean(false)
    private var scheduler: TestCoroutineScheduler? = null
    private val store = ViewModelStore()
    private val stores = CopyOnWriteArrayList<ViewModelStore>()
    private val created = CopyOnWriteArrayList<DrawerViewModel>()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                return routes["${request.method} ${request.target.substringBefore('?')}"]?.invoke(request)
                    ?: MockResponse.Builder().code(500).build()
            }
        }
        server.start()
        build()
    }

    /** The graph under test; [queryContext], when given, runs Room's queries and invalidation checks. */
    private fun build(queryContext: CoroutineContext? = null) {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .apply {
                if (queryContext != null) setQueryCoroutineContext(queryContext)
            }
            .build()
        val api = HermesApi(server.url("/").toString(), "secret-key")
        lateinit var f: RunFollower
        val queue = SendQueue(api, db, { s, r -> f.onRunStarted(s, r) }, clock::get, {})
        val open = AtomicBoolean(true)
        val repo = ChatRepository(api, db, clock::get, queue, active = open::get)
        f = RunFollower(api, db, repo, scope, delayMs = { delay(minOf(it, 20L)) })
        follower = f
        connected = Connected(Credentials(server.url("/").toString(), "secret-key"), api, db, repo, queue, f, open, scope)
    }

    /** Room and the view models' Main work run on this test's scheduler, so advanceUntilIdle sees every write delivered. Call first. */
    private fun TestScope.onTestScheduler() {
        scheduler = testScheduler
        val onScheduler = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(onScheduler)
        db.close()
        build(onScheduler)
    }

    @After
    fun tearDown() {
        val scopes = created.map { it.viewModelScope.coroutineContext.job }
        stores.forEach { it.clear() }
        scheduler?.advanceUntilIdle() // after onTestScheduler the view models end only when that scheduler runs
        runBlocking { withTimeout(60_000) { scopes.joinAll() } } // the view models' work ends before Room closes
        follower.pauseAll()
        runBlocking { withTimeout(60_000) { scope.coroutineContext.job.cancelAndJoin() } }
        db.close()
        server.close()
        Dispatchers.resetMain()
        assertFalse("a held response timed out", gaveUp.get())
    }

    private fun vm(
        lastChat: String? = null,
        on: Connected = connected,
        into: ViewModelStore = store,
    ): DrawerViewModel = ViewModelProvider.create(
        into.also { stores.addIfAbsent(it) },
        viewModelFactory {
            initializer { DrawerViewModel(on, lastChat = lastChat, onSelected = { saved += it }, now = clock::get, zone = { ZoneOffset.UTC }) }
        },
    ).get(DrawerViewModel::class).also { created += it }

    private val t get() = clock.get() / 1000.0 - 600

    private suspend fun addBlank(started: Double) = newSessionId().also { key ->
        db.sessionDao().upsert(SessionEntity(key = key, currentId = key, lineageIds = "", title = null,
            pinned = false, archived = false, startedAt = started, lastActiveAt = null, messageCount = 0,
            preview = null, stale = false, existsOnServer = false))
    }

    private suspend fun addSession(key: String, title: String, onServer: Boolean = true, active: Double = clock.get() / 1000.0, readOnly: Boolean = false) =
        db.sessionDao().upsert(
            SessionEntity(
                key = key, currentId = key, lineageIds = "", title = title, pinned = false, archived = false, startedAt = active,
                lastActiveAt = active, messageCount = 2, preview = null, stale = false, existsOnServer = onServer, readOnly = readOnly,
            ),
        )

    private fun ok(body: String = "{}") = { _: RecordedRequest -> MockResponse.Builder().code(200).body(body).addHeader("Content-Type", "application/json").build() }

    private fun listing(vararg keys: String) = ok(
        """{"object":"list","data":[""" + keys.joinToString(",") {
            """{"id":"$it","source":"api_server","title":"Kept","pinned":false,"archived":false,"hidden":false,""" +
                """"started_at":1.0,"last_active":1.0,"message_count":2,"preview":null,"_lineage_root_id":null}"""
        } + """],"has_more":false}""",
    )

    private suspend fun <T> StateFlow<T>.await(condition: (T) -> Boolean): T =
        withContext(Dispatchers.Default) { withTimeout(60_000) { first(condition) } }

    private fun List<DrawerRow>.chats() = filterIsInstance<DrawerRow.Chat>()

    /**
     * A test must not end while the drawer's refresh still runs: tearing down under it made every later test in this
     * class that waits for a database-driven reaction time out (observed). Joins the refresh's own job.
     */
    private suspend fun refreshDone(vm: DrawerViewModel) =
        withContext(Dispatchers.Default) { withTimeout(60_000) { vm.refreshJob?.join() } }

    private fun Composer.edit(key: String, text: String) = edit(key, current(key).draft, text)

    /** Room's chat keys now. */
    private suspend fun keys(): Set<String> = db.sessionDao().all().mapTo(HashSet()) { it.key }

    /** The keys of the chat rows of one published row list. */
    private fun List<DrawerRow>.shown(): Set<String> = chats().mapTo(HashSet()) { it.key }

    /** Holds a response until the test opens the gate; a timeout never answers normally and fails the test. */
    private fun CountDownLatch.hold() {
        if (!await(10, TimeUnit.SECONDS)) {
            gaveUp.set(true)
            throw IllegalStateException("a held response timed out")
        }
    }

    /**
     * Awaits the release [gate] where a real dispatcher runs, never on the test scheduler: a hold bounded to 10 s of real
     * time, so one whose release never comes ends by itself and fails the test by its own message, apart from any assertion.
     */
    private suspend fun awaitRelease(gate: CompletableDeferred<Unit>) {
        check(withTimeoutOrNull(HOLD_MS) { gate.await(); true } == true) { "a hold was never released" }
    }

    /** The requests that reached the server so far, as "METHOD /path" (the query string left out). */
    private fun calls() = requests.map { "${it.method} ${it.target.substringBefore('?')}" }

    /** A server's answer to DELETE of [id]: the chat is gone there. */
    private fun deleted(id: String) = ok("""{"object":"hermes.session.deleted","id":"$id","deleted":true}""")

    private fun confirm(vm: DrawerViewModel, victim: String) {
        vm.onDeleteRequest(victim)
        assertEquals(victim, vm.prompt.value?.key)
        vm.confirmDelete()
    }

    /**
     * A draft on the never-sent chat [key], and the drawer's list caught up: the drawer lists a blank that holds a
     * draft and offers its Delete (an untouched blank is no history row).
     */
    private suspend fun drafted(vm: DrawerViewModel, key: String) {
        connected.composer.edit(key, "A draft")
        vm.rows.await { it.chats().any { c -> c.key == key } }
    }

    @Test
    fun restoresTheLastChatWhenItExists() = runTest {
        addSession("apofis-a", "Newest")
        addSession("apofis-b", "Older", active = clock.get() / 1000.0 - 600)
        assertEquals("apofis-b", vm(lastChat = "apofis-b").selected.await { it != null })
        store.clear()
        assertEquals("apofis-a", vm(lastChat = "apofis-gone").selected.await { it != null })
        // Stored by a collector of the selection, which may run just after the selection was published.
        withContext(Dispatchers.Default) { withTimeout(60_000) { while ("apofis-a" !in saved) delay(5) } }
    }

    /** The first list refresh can store the history before the drawer reads it: that must not decide the first chat. */
    @Test
    fun aFreshConnectionStartsWithANewChat() = runTest {
        onTestScheduler()
        addSession("apofis-a", "Trip", active = t)
        connected.fresh = true
        val vm = vm("apofis-a") // stored before the switch; the same server can have it under another address
        advanceUntilIdle()
        val first = vm.selected.value!!
        assertEquals("the first chat is new", listOf(first), db.sessionDao().pristineKeys())
        assertEquals(setOf("apofis-a", first), keys())
        val later = vm(into = ViewModelStore())
        advanceUntilIdle()
        assertEquals("only the first chat of the connection", "apofis-a", later.selected.value)
    }

    @Test
    fun startupPrefersAChatToGoOnWithOverANewerBlankOrReadOnlyOne() = runTest {
        onTestScheduler()
        addSession("apofis-a", "Trip", active = t - 600)
        addSession("tg", "Backup notes", active = t - 60, readOnly = true)
        addBlank(t)
        val vm = vm()
        advanceUntilIdle()
        assertEquals("history first", "apofis-a", vm.selected.value)
    }

    /** A slow server, or one that does not answer, holds the list and with it the repository lock for as long as it likes. */
    @Test
    fun newChatWaitsForNoRequest() = runTest {
        addSession("apofis-a", "Trip to Lisbon")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        routes["GET /api/sessions"] = { request -> entered.countDown(); release.hold(); listing("apofis-a")(request) }
        val vm = vm("apofis-a")
        vm.selected.await { it == "apofis-a" }
        try {
            vm.onOpen() // the drawer opens and refreshes its list
            assertTrue("setup: the list request arrived", withContext(Dispatchers.Default) { entered.await(10, TimeUnit.SECONDS) })
            vm.newChat()
            assertNotNull("a new chat waited for the list", withContext(Dispatchers.Default) { withTimeoutOrNull(3_000) { vm.selected.first { it != "apofis-a" } } })
            assertEquals("setup: the list is still held", 1L, release.count)
        } finally {
            release.countDown()
            refreshDone(vm)
        }
    }

    @Test
    fun newChatReusesOnlyAnEmptyChat() = runTest {
        val vm = vm()
        val first = vm.selected.await { it != null }!! // no chats: a new local one is opened
        assertEquals(first, vm.onNewChat())
        connected.composer.setNote(first, ComposerNote(NoteKind.SPEECH_NOTHING))
        assertEquals("a note alone holds nothing", first, vm.onNewChat())
        assertNull("the old note", connected.composer.current(first).note)

        connected.composer.edit(first, "half a thought")
        val second = vm.onNewChat()
        assertNotEquals("a drafted chat was reused", first, second)

        db.pendingSendDao().upsert(PendingSendEntity("p1", second, "hello", "{}", clock.get(), "queued", null, null))
        val third = vm.onNewChat()
        assertNotEquals("a chat with a waiting message was reused", second, third)
        assertEquals(third, vm.selected.value)
        assertTrue(requests.isEmpty()) // a local chat makes no request
    }

    @Test
    fun tappingTheOpenChatOpensItAgain() = runTest {
        addSession("apofis-a", "Open one")
        val vm = vm()
        vm.selected.await { it == "apofis-a" }
        vm.onSelect("apofis-a")
        assertEquals("apofis-a", vm.reopened.await { it?.key == "apofis-a" }!!.key)
    }

    @Test
    fun anOpenChatDeletedElsewhereIsReplaced() = runTest {
        addSession("apofis-a", "Archived and open")
        db.sessionDao().upsert(db.sessionDao().get("apofis-a")!!.copy(archived = true))
        val vm = vm(lastChat = "apofis-a")
        vm.selected.await { it == "apofis-a" }
        routes["GET /api/sessions"] = listing() // the list never holds archived chats
        routes["GET /api/sessions/apofis-a"] = { MockResponse.Builder().code(404).build() } // deleted on another client
        // As the container refreshes, not through the drawer's own refresh, which reconciles after it anyway.
        connected.repo.refreshSessions()
        assertNull(db.sessionDao().get("apofis-a"))
        val next = vm.selected.await { it != "apofis-a" }!!
        assertFalse(db.sessionDao().get(next)!!.existsOnServer) // a new local chat
        assertTrue(requests.none { it.method == "DELETE" }) // not a leave: no request for the old chat
    }

    @Test
    fun notificationTapSelectsOnlyWhileItsGraphIsCurrent() = runTest {
        addSession("apofis-a", "Open one")
        addSession("apofis-b", "Tapped")
        val vm = vm("apofis-a")
        vm.selected.await { it == "apofis-a" }
        assertFalse(vm.selectTapped("apofis-b") { false }) // switched away before the selection
        assertEquals("apofis-a", vm.selected.value)
        assertFalse("apofis-b" in saved)

        assertTrue(vm.selectTapped("apofis-b") { true })
        assertEquals("apofis-b", vm.selected.value)
        assertEquals("apofis-b", saved.last())
    }

    @Test
    fun aShareLandsOnceInAnEmptyChatAndKeepsADraftedOne() = runTest {
        val vm = vm()
        val e = vm.selected.await { it != null }!!
        assertNull(vm.openFreshChatIf(e, { false }) { error("lost claim filled") })
        assertEquals(e, vm.openFreshChatIf(e, { true }) { connected.composer.edit(it, "shared") }) // an untouched one is new
        val k = vm.openFreshChatIf(e, { true }) { connected.composer.edit(it, "more") }!!
        assertEquals(k, vm.selected.value)
        assertEquals("shared", connected.composer.current(e).draft)
        assertEquals("more", connected.composer.current(k).draft)
    }

    @Test
    fun deleteOpenChatSwitchesToNew() = runTest {
        addSession("apofis-a", "Trip to Lisbon")
        routes["DELETE /api/sessions/apofis-a"] = ok("""{"object":"hermes.session.deleted","id":"apofis-a","deleted":true}""")
        val vm = vm()
        vm.selected.await { it == "apofis-a" }
        vm.rows.await { it.chats().isNotEmpty() }
        connected.composer.edit("apofis-a", "half a thought")
        vm.onDeleteRequest("apofis-a")
        val prompt = vm.prompt.value!!
        assertEquals(PromptKind.DELETE, prompt.kind)

        vm.confirmDelete()
        val next = vm.selected.await { it != "apofis-a" }!!
        vm.prompt.await { it == null }
        assertNull(db.sessionDao().get("apofis-a"))
        assertFalse(db.sessionDao().get(next)!!.existsOnServer)
        assertEquals("", connected.composer.current("apofis-a").draft)
    }

    @Test
    fun aRunThatStartsUnderTheOpenDialogShowsThereAndIsStopped() = runTest {
        addSession("apofis-a", "Trip to Lisbon")
        routes["DELETE /api/sessions/apofis-a"] = deleted("apofis-a")
        routes["POST /v1/runs/run_a/stop"] = ok("""{"run_id":"run_a","status":"stopping"}""")
        val vm = vm()
        vm.rows.await { it.chats().isNotEmpty() }
        vm.onDeleteRequest("apofis-a")
        assertFalse(vm.prompt.value!!.running)

        db.activeRunDao().upsert(ActiveRunEntity("run_a", "apofis-a", null, "running", 1L))
        vm.prompt.await { it?.running == true }
        vm.confirmDelete()
        vm.prompt.await { it == null }
        assertEquals(listOf("POST /v1/runs/run_a/stop", "DELETE /api/sessions/apofis-a"), calls())
    }

    @Test
    fun failedStopKeepsTheChat() = runTest {
        addSession("apofis-a", "Trip to Lisbon")
        db.activeRunDao().upsert(ActiveRunEntity("run_a", "apofis-a", null, "running", 1L))
        routes["DELETE /api/sessions/apofis-a"] = ok("""{"object":"hermes.session.deleted","id":"apofis-a","deleted":true}""") // the stop answers 500
        val vm = vm()
        vm.rows.await { it.chats().any { c -> c.running } }
        vm.onDeleteRequest("apofis-a")
        val prompt = vm.prompt.value!!
        assertTrue(prompt.running)
        vm.confirmDelete()
        assertEquals(ActionError.FAILED, vm.prompt.await { it?.error != null }!!.error)
        assertTrue(requests.none { it.method == "DELETE" })
        assertTrue(db.sessionDao().get("apofis-a") != null)
    }

    @Test
    fun proxyNotFoundPageKeepsTheChat() = runTest {
        addSession("apofis-a", "Trip to Lisbon")
        routes["DELETE /api/sessions/apofis-a"] = {
            MockResponse.Builder().code(404).body("<html><body>Not Found</body></html>").addHeader("Content-Type", "text/html").build()
        }
        val vm = vm()
        vm.rows.await { it.chats().isNotEmpty() }
        vm.onDeleteRequest("apofis-a")
        vm.confirmDelete()
        assertEquals(ActionError.FAILED, vm.prompt.await { it?.error != null }!!.error)
        assertTrue(requests.any { it.method == "DELETE" })
        assertTrue(db.sessionDao().get("apofis-a") != null)
    }

    @Test
    fun queuedSendWaitsForTheDeleteAndGoesOutWhenItFails() = runTest {
        addSession("apofis-a", "Trip to Lisbon")
        db.pendingSendDao().upsert(PendingSendEntity("p1", "apofis-a", "hello", "{}", clock.get(), "queued", null, null))
        val gate = CountDownLatch(1)
        routes["DELETE /api/sessions/apofis-a"] = { gate.hold(); MockResponse.Builder().code(500).build() }
        routes["POST /v1/runs"] = ok("""{"run_id":"run_1","status":"started","replayed":false}""")
        val vm = vm()
        vm.rows.await { it.chats().isNotEmpty() }
        vm.onDeleteRequest("apofis-a")
        vm.confirmDelete()
        withContext(Dispatchers.Default) { withTimeout(60_000) { while (requests.none { it.method == "DELETE" }) delay(5) } }

        val drain = launch(Dispatchers.IO) { connected.sendQueue.drain() } // a send attempt racing the delete
        gate.countDown()
        assertEquals(ActionError.FAILED, vm.prompt.await { it?.error != null }!!.error)
        withContext(Dispatchers.Default) { withTimeout(60_000) { drain.join() } }
        // The racing attempt started nothing; the drain after the failed delete sends the waiting message.
        withContext(Dispatchers.Default) { withTimeout(60_000) { while (requests.none { it.target == "/v1/runs" }) delay(5) } }
        val order = requests.map { "${it.method} ${it.target}" }
        assertTrue(order.indexOf("DELETE /api/sessions/apofis-a") < order.indexOf("POST /v1/runs"))
        assertEquals(1, order.count { it == "POST /v1/runs" })
    }

    @Test
    fun cancelledDeleteWaitingForTheLockLeavesTheChatUsable() = runTest {
        addSession("apofis-a", "Trip to Lisbon")
        db.activeRunDao().upsert(ActiveRunEntity("run_a", "apofis-a", null, "running", 1L))
        val gate = CountDownLatch(1)
        routes["POST /v1/runs/run_a/stop"] = { gate.hold(); MockResponse.Builder().code(401).build() }
        routes["POST /v1/runs"] = ok("""{"run_id":"run_1","status":"started","replayed":false}""")
        val vm = vm()
        vm.rows.await { it.chats().any { c -> c.running } }
        vm.onDeleteRequest("apofis-a")
        vm.confirmDelete()
        withContext(Dispatchers.Default) { withTimeout(60_000) { while (requests.none { it.target == "/v1/runs/run_a/stop" }) delay(5) } }
        assertTrue(isBeingDeleted("apofis-a"))

        val held = CompletableDeferred<Unit>()
        val locked = CompletableDeferred<Unit>()
        val lock = launch(Dispatchers.IO) { withRepositoryLock { locked.complete(Unit); awaitRelease(held) } }
        locked.await() // the delete's cleanup will have to wait for this
        gate.countDown() // the stop is refused; the delete goes on to its cleanup, which waits for the lock
        follower.credentialsRejected.await { it } // recorded as the refusal returns, just before the cleanup starts
        store.clear() // the drawer goes away while its delete cleans up
        held.complete(Unit)
        lock.join()

        withContext(Dispatchers.Default) { withTimeout(60_000) { while (isBeingDeleted("apofis-a")) delay(5) } }
        assertTrue(db.sessionDao().get("apofis-a") != null)
        // The chat can start runs again.
        db.activeRunDao().delete("run_a")
        db.pendingSendDao().upsert(PendingSendEntity("p1", "apofis-a", "hello", "{}", clock.get(), "queued", null, null))
        connected.sendQueue.drain()
        assertEquals(1, requests.count { it.target == "/v1/runs" })
    }

    @Test
    fun aCreateStartedChatIsDeletedOnlyAfterItsServerDelete() = runTest {
        val vm = vm()
        val old = vm.selected.await { it != null }!!
        db.sessionDao().upsert(db.sessionDao().get(old)!!.copy(createStarted = true)) // its create may have reached the server
        val refusals = AtomicLong()
        routes["DELETE /api/sessions/$old"] = { request ->
            if (refusals.getAndIncrement() == 0L) MockResponse.Builder().code(500).build() else deleted(old)(request)
        }
        drafted(vm, old)
        vm.onDeleteRequest(old)
        vm.confirmDelete()
        assertEquals(ActionError.FAILED, vm.prompt.await { it?.error != null }!!.error)
        assertNotNull("a refused DELETE keeps the chat", db.sessionDao().get(old))
        assertEquals(old, vm.selected.value)
        assertEquals(listOf("DELETE /api/sessions/$old"), calls())
        vm.confirmDelete() // again, from the dialog that shows the error
        vm.prompt.await { it == null }
        val next = vm.selected.await { it != old }!!
        assertNull(db.sessionDao().get(old))
        assertEquals(setOf(next), keys())
        assertEquals(listOf("DELETE /api/sessions/$old", "DELETE /api/sessions/$old"), calls())
    }

    /** The Delete of a chat the server never saw waits for no request, not even the list the drawer is loading. */
    @Test
    fun aNeverSentChatIsDeletedWhileTheListIsHeld() = runTest {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        routes["GET /api/sessions"] = { request -> entered.countDown(); release.hold(); listing()(request) }
        val vm = vm()
        val old = vm.selected.await { it != null }!!
        drafted(vm, old)
        vm.onOpen()
        try {
            assertTrue("setup: the list request arrived", withContext(Dispatchers.Default) { entered.await(10, TimeUnit.SECONDS) })
            confirm(vm, old)
            vm.prompt.await { it == null }
            assertNotEquals(old, vm.selected.value)
            assertNull(db.sessionDao().get(old))
            assertEquals("setup: the list is still held", 1L, release.count)
            assertEquals(listOf("GET /api/sessions"), calls())
        } finally {
            release.countDown()
            refreshDone(vm)
        }
    }

    @Test
    fun archiveKeepsTheDraft() = runTest {
        addSession("apofis-a", "Trip to Lisbon")
        routes["PATCH /api/sessions/apofis-a"] = ok(fixture("session_patch_archived.json"))
        connected.composer.edit("apofis-a", "pack the charger")
        val vm = vm()
        vm.selected.await { it == "apofis-a" }
        vm.rows.await { it.chats().isNotEmpty() } // the sheet is built from the loaded list
        vm.onLongPress("apofis-a")
        vm.archive(true)
        vm.selected.await { it != "apofis-a" }
        assertEquals("pack the charger", connected.composer.current("apofis-a").draft)
    }

    @Test
    fun aBusyPromptTakesNothingElseAndShowsItsOwnFailure() = runTest {
        addSession("apofis-a", "Trip to Lisbon")
        addSession("apofis-b", "Bike repair")
        val gate = CountDownLatch(1)
        routes["PATCH /api/sessions/apofis-a"] = { gate.hold(); MockResponse.Builder().code(500).build() }
        val vm = vm()
        vm.rows.await { it.chats().size == 2 }
        vm.onPin("apofis-a", true) // an accessibility action: runs at once in its own prompt
        withContext(Dispatchers.Default) { withTimeout(60_000) { while (requests.none { it.method == "PATCH" }) delay(5) } }
        vm.pin(true)
        vm.dismiss()
        vm.onDeleteRequest("apofis-b")
        vm.onPin("apofis-b", true)
        assertEquals("apofis-a", vm.prompt.value?.key)
        gate.countDown()
        assertEquals(PromptKind.ACTIONS, vm.prompt.await { it?.error != null }!!.kind)
        assertEquals(listOf("PATCH /api/sessions/apofis-a"), calls())
    }

    @Test
    fun pinMovesAChatToPinnedAndUnpinAndUnarchiveBringItBack() = runTest {
        addSession("apofis-a", "Older", active = clock.get() / 1000.0 - 600)
        addSession("apofis-b", "Newer")
        var pinned = false
        var archived = false
        routes["PATCH /api/sessions/apofis-a"] = { request ->
            val body = request.body!!.utf8()
            if ("pinned" in body) pinned = "true" in body else archived = "true" in body
            ok(
                """{"object":"hermes.session","session":{"id":"apofis-a","source":"api_server","title":"Older","pinned":$pinned,""" +
                    """"archived":$archived,"hidden":false,"started_at":1.0,"last_active":1.0,"message_count":2}}""",
            )(request)
        }
        val vm = vm("apofis-b")
        fun List<DrawerRow>.top() = take(2).map { (it as? DrawerRow.Header)?.label ?: (it as DrawerRow.Chat).key }
        vm.rows.await { it.chats().size == 2 }
        vm.onPin("apofis-a", true)
        vm.rows.await { it.top() == listOf(GroupLabel.Pinned, "apofis-a") }
        vm.prompt.await { it == null }
        vm.onPin("apofis-a", false)
        vm.rows.await { it.top() == listOf(GroupLabel.Today, "apofis-b") }
        vm.prompt.await { it == null }
        vm.onArchive("apofis-a", true)
        vm.rows.await { it.shown() == setOf("apofis-b") }
        vm.archived.await { it.any { row -> row.key == "apofis-a" } }
        vm.prompt.await { it == null }
        vm.onArchive("apofis-a", false) // from the Archived list
        vm.rows.await { "apofis-a" in it.shown() }
        vm.archived.await { it.isEmpty() }
    }

    @Test
    fun aSheetClosesWhenItsChatIsRemovedWithoutTheDrawerRefreshing() = runTest {
        addSession("apofis-a", "Removed by a refresh elsewhere")
        addSession("apofis-b", "Open", active = clock.get() / 1000.0 - 60)
        val vm = vm()
        vm.rows.await { it.chats().size == 2 }
        vm.onLongPress("apofis-a")
        db.sessionDao().delete("apofis-a") // a run-completion or foreground refresh removed it
        vm.prompt.await { it == null }
    }

    @Test
    fun refreshFailureKeepsCache() = runTest {
        addSession("apofis-a", "Garden plans")
        val vm = vm()
        vm.rows.await { rows -> rows.chats().any { it.key == "apofis-a" } }
        vm.onOpen() // the list request answers 500
        vm.refreshFailed.await { it }
        assertEquals(listOf("Garden plans"), vm.rows.value.chats().map { it.title })
        refreshDone(vm)
    }

    @Test
    fun runningAndNeedsInputFlags() = runTest {
        addSession("apofis-a", "Running one")
        addSession("apofis-b", "Asking one")
        addSession("apofis-c", "Idle one")
        db.activeRunDao().upsert(ActiveRunEntity("run_a", "apofis-a", null, "running", 1L))
        db.activeRunDao().upsert(ActiveRunEntity("run_b", "apofis-b", null, "waiting_for_approval", 2L))
        val vm = vm()
        val chats = vm.rows.await { it.chats().size == 3 && it.chats().any { c -> c.needsInput } }.chats().associateBy { it.key }
        assertTrue(chats.getValue("apofis-a").running)
        assertFalse(chats.getValue("apofis-a").needsInput)
        assertTrue(chats.getValue("apofis-b").needsInput)
        assertFalse(chats.getValue("apofis-b").running)
        assertFalse(chats.getValue("apofis-c").running || chats.getValue("apofis-c").needsInput)
    }

    @Test
    fun searchMatchesTitlesNotDrafts() = runTest {
        onTestScheduler()
        addSession("apofis-a", "Trip to Lisbon")
        val vm = vm()
        advanceUntilIdle()
        val k = connected.repo.reuseOrCreate { true }
        connected.composer.edit(k, "Lisbon notes")
        vm.onQuery("Lisbon")
        advanceUntilIdle()
        assertEquals(setOf("apofis-a"), vm.rows.value.shown())
        vm.onQuery("")
        advanceUntilIdle()
        assertEquals(setOf("apofis-a", k), vm.rows.value.shown())
    }

    @Test
    fun aNewChatIsListedOnlyWhileItHoldsSomething() = runTest {
        onTestScheduler()
        val vm = vm()
        advanceUntilIdle()
        val e = vm.selected.value!!
        assertEquals(emptyList<DrawerRow>(), vm.rows.value) // no row and no header for an untouched one
        connected.composer.edit(e, "half")
        advanceUntilIdle()
        assertEquals(listOf(DrawerRow.Header(GroupLabel.Today), DrawerRow.Chat(e, "", selected = true, running = false, needsInput = false)), vm.rows.value)
        connected.composer.edit(e, "")
        advanceUntilIdle()
        assertEquals(emptyList<DrawerRow>(), vm.rows.value)
        db.pendingSendDao().upsert(PendingSendEntity("p1", e, "hello", "{}", clock.get(), "queued", null, null))
        advanceUntilIdle()
        assertEquals("a waiting message lists it", setOf(e), vm.rows.value.shown())
    }
}
