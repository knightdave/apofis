package xyz.rycerz.apofis.ui.drawer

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
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.awaitAll
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.launch
import xyz.rycerz.apofis.chat.Composer
import xyz.rycerz.apofis.chat.ComposerNote
import xyz.rycerz.apofis.chat.NoteKind
import xyz.rycerz.apofis.api.ChatModel
import xyz.rycerz.apofis.api.fixture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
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
import androidx.room.RoomDatabase
import kotlinx.coroutines.Job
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
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import xyz.rycerz.apofis.Connected
import xyz.rycerz.apofis.api.HermesApi
import xyz.rycerz.apofis.db.ActiveRunEntity
import xyz.rycerz.apofis.db.SessionListing
import xyz.rycerz.apofis.db.AgentFileEntity
import xyz.rycerz.apofis.db.AppDatabase
import xyz.rycerz.apofis.db.ImageBindingEntity
import xyz.rycerz.apofis.db.MessageEntity
import xyz.rycerz.apofis.db.NoticeOutboxEntity
import xyz.rycerz.apofis.db.NoticeStateEntity
import xyz.rycerz.apofis.db.PendingSendEntity
import xyz.rycerz.apofis.db.ReplyOutcomeEntity
import xyz.rycerz.apofis.db.SessionEntity
import xyz.rycerz.apofis.run.RunFollower
import xyz.rycerz.apofis.sync.ListRead
import xyz.rycerz.apofis.settings.Credentials
import xyz.rycerz.apofis.settings.Preferences
import xyz.rycerz.apofis.sync.ChatRepository
import xyz.rycerz.apofis.sync.SendQueue
import xyz.rycerz.apofis.sync.isBeingDeleted
import xyz.rycerz.apofis.sync.withRepositoryLock

/** The bound of every hold a test of this class acquires: 10 s of real time (the milestone's rule). */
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
    private val store = ViewModelStore()
    private val clock = AtomicLong(1_800_000_000_000L)

    /** The database file [build] opened, when the test asked for one on disk; else null (an in-memory database). */
    private var fileName: String? = null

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

    /**
     * The graph under test; [queryContext], when given, runs Room's queries and invalidation checks (see [onTestScheduler]);
     * [file], when given, is a database file on disk, which [restart] opens again.
     */
    private fun build(queryContext: CoroutineContext? = null, file: String? = fileName, query: RoomDatabase.QueryCallback? = null) {
        fileName = file
        db = (if (file == null) Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java)
            else Room.databaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java, file))
            .allowMainThreadQueries()
            .apply {
                if (queryContext != null) setQueryCoroutineContext(queryContext)
                if (query != null) setQueryCallback(java.util.concurrent.Executor { it.run() }.asCoroutineDispatcher(), query)
            }
            .build()
        val api = HermesApi(server.url("/").toString(), "secret-key")
        lateinit var f: RunFollower
        val queue = SendQueue(api, db, { s, r -> f.onRunStarted(s, r) }, clock::get, {})
        val repo = ChatRepository(api, db, clock::get, queue)
        f = RunFollower(api, db, repo, scope, delayMs = { delay(minOf(it, 20L)) })
        follower = f
        connected = Connected(Credentials(server.url("/").toString(), "secret-key"), api, db, repo, queue, f, AtomicBoolean(true), scope)
    }

    private var scheduler: TestCoroutineScheduler? = null

    /**
     * Room's queries and invalidation checks and the view models' Main work all run on this test's scheduler, so
     * [TestScope.advanceUntilIdle] returns only once a write has been delivered to every observer. Call first.
     */
    private fun TestScope.onTestScheduler() {
        scheduler = testScheduler
        val onScheduler = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(onScheduler)
        db.close()
        build(onScheduler)
    }

    @After
    fun tearDown() {
        parks.forEach { it.release.complete(Unit) } // B2H: every park a test armed is released, whatever happened
        assertFalse("a held response timed out", gaveUp.get())
        val scopes = created.map { it.viewModelScope.coroutineContext.job }
        store.clear()
        scheduler?.advanceUntilIdle() // after onTestScheduler the view models end only when that scheduler runs
        runBlocking { withTimeout(60_000) { scopes.joinAll() } } // the view models' work ends before Room closes
        follower.pauseAll()
        runBlocking { withTimeout(60_000) { scope.coroutineContext.job.cancelAndJoin() } }
        db.close()
        fileName?.let { ApplicationProvider.getApplicationContext<Context>().deleteDatabase(it) } // a file of this test only
        server.close()
        Dispatchers.resetMain()
    }

    private val saved = CopyOnWriteArrayList<String>()

    private val gaveUp = AtomicBoolean(false)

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

    /** [awaitRelease] for a hold that is taken on the test scheduler: awaited from [Dispatchers.Default], so the bound is real. */
    private suspend fun awaitReleaseOffTheScheduler(gate: CompletableDeferred<Unit>) = withContext(Dispatchers.Default) { awaitRelease(gate) }

    private val created = CopyOnWriteArrayList<DrawerViewModel>()

    /**
     * [onSelected]: the sink of each new selection (the restart tests of #107 pass their own); [reads]: the drawer's read
     * source; B2H's tests pass their decorator, every other call the production read.
     */
    private fun vm(
        lastChat: String? = null,
        onSelected: (String) -> Unit = { saved += it },
        reads: ((Flow<Unit>, () -> Long) -> Flow<ListRead>)? = null,
    ): DrawerViewModel = ViewModelProvider.create(
        store,
        viewModelFactory {
            initializer {
                DrawerViewModel(connected, lastChat = lastChat, onSelected = onSelected, now = clock::get, zone = { ZoneOffset.UTC }, reads = reads ?: connected.repo::listReads)
            }
        },
    ).get(DrawerViewModel::class).also { created += it }

    private fun ok(body: String = "{}") = { _: RecordedRequest -> MockResponse.Builder().code(200).body(body).addHeader("Content-Type", "application/json").build() }

    private fun listing(vararg keys: String) = ok(
        """{"object":"list","data":[""" + keys.joinToString(",") {
            """{"id":"$it","source":"api_server","title":"Kept","pinned":false,"archived":false,"hidden":false,""" +
                """"started_at":1.0,"last_active":1.0,"message_count":2,"preview":null,"_lineage_root_id":null}"""
        } + """],"has_more":false}""",
    )

    private suspend fun <T> StateFlow<T>.await(condition: (T) -> Boolean): T =
        withContext(Dispatchers.Default) { withTimeout(60_000) { first(condition) } }

    private suspend fun addSession(key: String, title: String, onServer: Boolean = true, active: Double = clock.get() / 1000.0) =
        db.sessionDao().upsert(
            SessionEntity(
                key = key, currentId = key, lineageIds = "", title = title, pinned = false, archived = false, startedAt = active,
                lastActiveAt = active, messageCount = 2, preview = null, stale = false, existsOnServer = onServer,
            ),
        )

    private fun List<DrawerRow>.chats() = filterIsInstance<DrawerRow.Chat>()

    /**
     * A test must not end while the drawer's refresh still runs: tearing down under it made every later test in this
     * class that waits for a database-driven reaction time out (seen in fix round 2). Joins the refresh's own job.
     */
    private suspend fun refreshDone(vm: DrawerViewModel) =
        withContext(Dispatchers.Default) { withTimeout(60_000) { vm.refreshJob?.join() } }

    private fun Composer.edit(key: String, text: String) = edit(key, text, current(key).revision)

    private fun sessionsListed() = requests.count { it.target.startsWith("/api/sessions?") }

    /** Room's chat keys now. */
    private suspend fun keys(): Set<String> = db.sessionDao().all().mapTo(HashSet()) { it.key }

    /** The keys of the chat rows of one published row list. */
    private fun List<DrawerRow>.shown(): Set<String> = chats().mapTo(HashSet()) { it.key }

    /** Every park armed in this test (B2H): tearDown releases each, so no held delivery outlives the test. */
    private val parks = CopyOnWriteArrayList<Park>()

    /** One held list result of [ParkedReads] (B2H): [read] is the result held, [reached] completes once it is held, [release] lets it go on. */
    class Park {
        @Volatile var read: ListRead? = null
        val reached = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
    }

    /**
     * The drawer's read source as a test decorator (B2H, review 3 I04). It delegates to that exact production function
     * ([source]) and forwards every result unaltered: [completed] counts the list reads that completed, [agains] the
     * values of `again` the production read received (the initial one included), [delivered] holds every result forwarded,
     * in order. [park] arms the next result: it is saved into the [Park] and signalled, then held only by suspending this
     * flow until the park is released, so no Room connection, transaction or thread is held while a delivery is parked.
     */
    private inner class ParkedReads(private val source: (Flow<Unit>, () -> Long) -> Flow<ListRead>) : (Flow<Unit>, () -> Long) -> Flow<ListRead> {
        val completed = AtomicInteger()
        val agains = AtomicInteger()
        val delivered = CopyOnWriteArrayList<ListRead>()
        private val arms = ConcurrentLinkedQueue<Park>()

        override fun invoke(again: Flow<Unit>, stamp: () -> Long): Flow<ListRead> =
            source(again.onEach { agains.incrementAndGet() }, stamp).onEach { r ->
                completed.incrementAndGet()
                arms.poll()?.let { p ->
                    p.read = r
                    p.reached.complete(Unit)
                    p.release.await()
                }
                delivered += r
            }

        fun park(): Park = Park().also {
            arms += it
            parks += it
        }
    }

    /** One settled moment of a C3 sequence (W04): the open chat, Room's chat keys and the chats the drawer listed. */
    private data class Seen(val step: String, val selected: String?, val keys: Set<String>, val shown: Set<String>)

    /** Lets every coroutine of the test's scheduler run (Room's work too, after onTestScheduler), then records and prints (I02: an early stop keeps what was seen). */
    private suspend fun TestScope.seen(step: String, vm: DrawerViewModel): Seen {
        advanceUntilIdle()
        return Seen(step, vm.selected.value, keys(), vm.rows.value.shown()).also { println("W04 seen $it") }
    }

    /** F3, first sequence (W04): own chat a; New; a again; New. Every settle is recorded; Room and the list are scored apart. */
    @Test
    fun newThenAnotherChatThenNew() = runTest {
        onTestScheduler()
        val a = "apofis-a"
        addSession(a, "Trip to Lisbon")
        val vm = vm()
        val start = seen("start", vm)
        assertEquals("setup: the own chat opens", a, start.selected)
        val b = vm.onNewChat()
        val first = seen("new", vm)
        assertEquals("setup: New opened the key it returned", b, first.selected)
        assertNotEquals("setup: New left a", a, b)
        vm.onSelect(a)
        val back = seen("back to a", vm)
        assertEquals("setup: a is open again", a, back.selected)
        val c = vm.onNewChat()
        val again = seen("new again", vm)
        assertEquals("setup: New opened the key it returned", c, again.selected)
        assertNotEquals("setup: New left a", a, c)
        assertTrue("setup: no request at all", requests.isEmpty())
        val log = listOf(start, first, back, again)
        // Room and identity; B2N converts the lines marked REUSE.
        assertEquals(setOf(a), start.keys)
        assertEquals(setOf(a, b), first.keys)
        assertEquals(setOf(a, b), back.keys)
        assertNotEquals("base: the second New mints another chat", b, c) // REUSE: assertEquals("the second New reuses the first blank", b, c)
        assertEquals(setOf(a, b, c), again.keys) // REUSE: assertEquals(setOf(a, b), again.keys)
        // History (B2H): only the own chat is listed; the blanks New opened hold nothing, so each is a placeholder.
        assertEquals(setOf(a), start.shown)
        assertEquals(setOf(a), first.shown)
        assertEquals(setOf(a), back.shown)
        assertEquals(setOf(a), again.shown)
    }

    /** B2H (inventory row 2, replacing W04's `deletingTheOpenBlankChat`, whose stimulus no longer exists): an untouched open blank has no row, so no prompt can name it. */
    @Test
    fun thePristineOpenChatHasNoRowAndNoDelete() = runTest {
        onTestScheduler()
        val vm = vm()
        advanceUntilIdle()
        val e = vm.selected.value!!
        assertEquals("the open blank has no row", emptySet<String>(), vm.rows.value.shown())
        vm.onDeleteRequest(e)
        assertNull("the Delete request of an unlisted blank opens nothing", vm.prompt.value)
        vm.onLongPress(e)
        assertNull("the long press of an unlisted blank opens nothing", vm.prompt.value)
        vm.onRenameRequest(e)
        assertNull("the rename request of an unlisted blank opens nothing", vm.prompt.value)
        assertEquals("no prompt changed Room", setOf(e), keys())
        assertTrue("no request at all", requests.isEmpty())
    }

    @Test
    fun refreshFailureKeepsCache() = runTest {
        addSession("apofis-a", "Garden plans")
        val vm = vm()
        vm.rows.await { rows -> rows.chats().any { it.key == "apofis-a" } }

        vm.onOpen() // the list request answers 500
        vm.refreshFailed.await { it }
        assertEquals(listOf("Garden plans"), vm.rows.value.chats().map { it.title })
        assertEquals(1, sessionsListed())

        clock.addAndGet(29_999)
        vm.onOpen() // just under 30 s since the last attempt: throttled, decided without any coroutine
        assertEquals(1, sessionsListed())

        clock.addAndGet(1)
        vm.onOpen() // exactly 30 s: refreshes again
        withContext(Dispatchers.Default) { withTimeout(60_000) { while (sessionsListed() < 2) delay(5) } }
        refreshDone(vm)
        assertEquals(2, sessionsListed())
    }

    @Test
    fun newChatReusesEmptyLocalChat() = runTest {
        val vm = vm()
        val first = vm.selected.await { it != null }!! // no chats: a new local one is opened
        assertEquals(first, vm.onNewChat())
        assertFalse(db.sessionDao().get(first)!!.existsOnServer)

        db.pendingSendDao().upsert(PendingSendEntity("p1", first, "hello", "{}", clock.get(), "queued", null, null))
        val second = vm.onNewChat()
        assertNotEquals(first, second)
        assertEquals(second, vm.selected.value)
        assertTrue(requests.isEmpty()) // a local chat makes no request
    }

    @Test
    fun rapidNewChatCreatesOneChat() = runTest {
        addSession("apofis-a", "Trip to Lisbon")
        val vm = vm()
        vm.selected.await { it == "apofis-a" }
        val keys = withContext(Dispatchers.Default) {
            List(5) { async { vm.onNewChat() } }.awaitAll()
        }
        assertEquals(1, keys.toSet().size)
        assertEquals(2, db.sessionDao().all().size)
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

        vm.confirmDelete(prompt.token)
        val next = vm.selected.await { it != "apofis-a" }!!
        vm.prompt.await { it == null }
        assertNull(db.sessionDao().get("apofis-a"))
        assertFalse(db.sessionDao().get(next)!!.existsOnServer)
        assertEquals("", connected.composer.current("apofis-a").draft)
    }

    @Test
    fun deleteNeedsTheOpenPromptsToken() = runTest {
        addSession("apofis-a", "Trip to Lisbon")
        addSession("apofis-b", "Bike repair")
        routes["DELETE /api/sessions/apofis-a"] = ok("""{"object":"hermes.session.deleted","id":"apofis-a","deleted":true}""")
        routes["DELETE /api/sessions/apofis-b"] = ok("""{"object":"hermes.session.deleted","id":"apofis-b","deleted":true}""")
        val vm = vm()
        vm.rows.await { it.chats().size == 2 }

        vm.confirmDelete(1) // nothing open
        vm.onDeleteRequest("apofis-a")
        val forA = vm.prompt.value!!.token
        vm.dismiss(forA)
        assertNull(vm.prompt.value)
        vm.confirmDelete(forA) // dismissed
        vm.onDeleteRequest("apofis-b")
        val forB = vm.prompt.value!!
        vm.confirmDelete(forA) // a confirmation for A while B is open
        vm.dismiss(forA) // does not close B's dialog either
        assertEquals(forB, vm.prompt.value)
        assertTrue(requests.none { it.method == "DELETE" })

        vm.confirmDelete(forB.token)
        vm.prompt.await { it == null }
        assertEquals(listOf("DELETE /api/sessions/apofis-b"), requests.map { "${it.method} ${it.target}" })
        assertTrue(db.sessionDao().get("apofis-a") != null)
    }

    @Test
    fun runStartedAfterTheDialogOpenedNeedsAnotherConfirm() = runTest {
        addSession("apofis-a", "Trip to Lisbon")
        routes["DELETE /api/sessions/apofis-a"] = ok("""{"object":"hermes.session.deleted","id":"apofis-a","deleted":true}""")
        routes["POST /v1/runs/run_a/stop"] = ok("""{"run_id":"run_a","status":"stopping"}""")
        routes["POST /v1/runs/run_b/stop"] = ok("""{"run_id":"run_b","status":"stopping"}""")
        val vm = vm()
        vm.rows.await { it.chats().isNotEmpty() }
        vm.onDeleteRequest("apofis-a")
        val prompt = vm.prompt.value!!
        assertFalse(prompt.running)

        db.activeRunDao().upsert(ActiveRunEntity("run_a", "apofis-a", null, "running", 1L))
        db.activeRunDao().upsert(ActiveRunEntity("run_b", "apofis-a", null, "queued", 2L))
        vm.confirmDelete(prompt.token)
        val shown = vm.prompt.await { it?.running == true && !it.busy }!!
        assertTrue(requests.isEmpty()) // nothing stopped or deleted before the user saw the warning
        assertNotEquals(prompt.token, shown.token) // the warning is a new prompt
        vm.confirmDelete(prompt.token) // the confirmation given before the warning counts for nothing
        assertEquals(shown, vm.prompt.value)
        assertTrue(requests.isEmpty())

        vm.confirmDelete(shown.token)
        vm.prompt.await { it == null }
        assertEquals(
            listOf("POST /v1/runs/run_a/stop", "POST /v1/runs/run_b/stop", "DELETE /api/sessions/apofis-a"),
            requests.map { "${it.method} ${it.target}" },
        )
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
        vm.confirmDelete(vm.prompt.value!!.token)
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
        vm.confirmDelete(vm.prompt.value!!.token)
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

    // ---- #107: the Delete of a chat that was never sent waits for no request; a cancelled action retires ----

    /** The requests that reached the server so far, as "METHOD /path" (the query string left out). */
    private fun calls() = requests.map { "${it.method} ${it.target.substringBefore('?')}" }

    /** A server's answer to DELETE of [id]: the chat is gone there. */
    private fun deleted(id: String) = ok("""{"object":"hermes.session.deleted","id":"$id","deleted":true}""")

    /** A server's answer to GET of the chat [id]. */
    private fun session(id: String, title: String, archived: Boolean = false) = ok(
        """{"object":"hermes.session","session":{"id":"$id","source":"api_server","title":"$title","pinned":false,""" +
            """"archived":$archived,"hidden":false,"started_at":1.0,"last_active":1.0,"message_count":2,"preview":null,""" +
            """"_lineage_root_id":null}}""",
    )

    /** The job of the one action started since [observers] was taken. */
    private fun actionStartedBy(parent: Job, observers: Set<Job>): Job =
        parent.children.filter { it !in observers }.toList().also { assertEquals("exactly one action started", 1, it.size) }.single()

    /** The open never-sent chat of an otherwise empty phone, with Room's reads settled; with [draft], a draft typed on it. */
    private suspend fun TestScope.openBlank(vm: DrawerViewModel, draft: Boolean = true): String {
        advanceUntilIdle()
        return requireNotNull(vm.selected.value).also {
            if (draft) connected.composer.edit(it, "A draft")
            advanceUntilIdle()
        }
    }

    /**
     * A draft on the never-sent chat [key], and the drawer's list caught up: the drawer lists a blank that holds a
     * draft and offers its Delete (an untouched blank is no history row).
     */
    private suspend fun drafted(vm: DrawerViewModel, key: String) {
        connected.composer.edit(key, "A draft")
        vm.rows.await { it.chats().any { c -> c.key == key } }
    }

    /**
     * The drawer opens while its refresh is held inside its answer to [route] (the list GET, or the detail GET of an
     * archived chat the list leaves out); [setup] runs first, on the scheduler. The open never-sent chat holds a draft,
     * so it is a history row with a Delete (an untouched blank is neither: [anUndraftedOpenBlankGetsNoPromptWhileTheListIsHeld]).
     * With the refresh still held, the Delete of the open never-sent chat is confirmed through the long press and must
     * have ended: prompt closed, no action in flight, the old chat gone and one replacement open, stored and editable,
     * no request but the refresh's own. The replacement is a blank nothing was typed on, so until its first edit it is
     * no history row either (B2H); from that edit on it is listed. Then the refresh completes and [after] sees what it
     * left: the prompt stays closed, no action is in flight, and the replacement, which holds a draft, is still listed.
     */
    private suspend fun TestScope.deleteWhileTheRefreshIsHeld(
        setup: suspend () -> Unit,
        route: String,
        answer: (RecordedRequest) -> MockResponse,
        after: suspend (old: String, next: String, vm: DrawerViewModel) -> Unit,
    ) {
        onTestScheduler()
        setup()
        val vm = vm()
        val old = openBlank(vm)
        assertFalse(db.sessionDao().get(old)!!.let { it.existsOnServer || it.createStarted })
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        routes[route] = { request ->
            entered.countDown()
            release.hold()
            answer(request)
        }
        lateinit var next: String
        try {
            vm.onOpen()
            advanceUntilIdle()
            // Waited off the test thread: the refresh runs on the test scheduler, which must stay free to reach the held request.
            withContext(Dispatchers.Default) { assertTrue("the refresh's request arrived ($route)", entered.await(10, TimeUnit.SECONDS)) }
            vm.onLongPress(old)
            val sheet = requireNotNull(vm.prompt.value)
            assertEquals("the long press opens the blank's sheet", PromptKind.ACTIONS, sheet.kind)
            assertEquals(old, sheet.key)
            vm.openDelete(sheet.token)
            val dialog = requireNotNull(vm.prompt.value)
            assertEquals("Delete opens the confirmation", PromptKind.DELETE, dialog.kind)
            assertEquals(old, dialog.key)
            vm.confirmDelete(dialog.token)
            advanceUntilIdle()
            assertNull("the Delete dialog closed while the refresh was still held", vm.prompt.value)
            assertEquals("no action is in flight", 0, vm.busyActions())
            assertFalse("the selection lock is still held", vm.selectionLockHeld)
            assertFalse("a delete mark is left", isBeingDeleted(old))
            next = requireNotNull(vm.selected.value)
            assertNotEquals("a distinct replacement is open", old, next)
            assertEquals("the replacement selection was saved", next, saved.lastOrNull())
            // B2H: an untouched blank is no history row. Nothing is listed here: the deleted chat is gone and its replacement holds nothing yet.
            assertEquals("no history row: the deleted chat is gone and the replacement is an untouched blank", emptySet<String>(), vm.rows.value.shown())
            assertNull("the old chat is gone", db.sessionDao().get(old))
            val drawn = connected.composer.current(next).revision // the replacement's field is drawn now
            connected.composer.edit(next, "Replacement draft", drawn) // its first keystroke, on the revision its field was drawn from
            advanceUntilIdle()
            assertEquals("the replacement is listed from its first edit on", setOf(next), vm.rows.value.shown())
            assertEquals("the replacement's composer takes an edit", "Replacement draft", connected.composer.current(next).draft)
        } finally {
            release.countDown()
        }
        // The refresh that held the repository ends on the replacement: nothing of it is undone or added.
        withContext(Dispatchers.Default) { withTimeout(10_000) { requireNotNull(vm.refreshJob).join() } }
        advanceUntilIdle()
        assertFalse("the refresh completed successfully", vm.refreshFailed.value)
        assertNull("the Delete dialog stays closed after the refresh", vm.prompt.value)
        assertEquals("no action is in flight after the refresh", 0, vm.busyActions())
        assertEquals("the replacement is still the open chat after the refresh", next, vm.selected.value)
        assertEquals("the replacement's first keystroke survives the late refresh", "Replacement draft", connected.composer.current(next).draft)
        assertTrue("the replacement, which holds a draft, is listed after the refresh", next in vm.rows.value.shown())
        after(old, next, vm)
    }

    @Test
    fun openDrawerDeleteCompletesWhileTheListIsHeld() = runTest {
        deleteWhileTheRefreshIsHeld({}, "GET /api/sessions", listing()) { old, next, vm ->
            assertEquals(next, vm.selected.value)
            assertEquals("only the replacement is stored", setOf(next), keys())
            assertEquals("Replacement draft", connected.composer.current(next).draft)
            assertEquals(listOf("GET /api/sessions"), calls()) // no create, no run, no DELETE
        }
    }

    /**
     * Issue 107 on this tree, the owner's own stimulus under contention: the open blank nothing was typed on. It has no
     * composer entry, so the publisher leaves it out of the rows and out of every prompt (contract 7). While the drawer's
     * own list GET is held, the long press, the Delete request and the accessibility actions open nothing, start nothing
     * and change nothing; after the release the blank is still open, still unlisted, and the stored selection is what it
     * was. No request but the GET is made, so there is no Delete dialog here that could stay busy. The actionable case
     * under contention, a drafted blank, is [openDrawerDeleteCompletesWhileTheListIsHeld]. On the #107 branch alone every
     * row was listed and this blank had a Delete: there the test was anUndraftedOpenBlankIsDeletedWhileTheListIsHeld,
     * whose first assertion (the blank has its row) is false on this tree. A device reproduction of the owner's report is
     * not established by either (after B2H that interaction no longer exists for an undrafted chat; a phone check must
     * type a draft first).
     */
    @Test
    fun anUndraftedOpenBlankGetsNoPromptWhileTheListIsHeld() = runTest {
        onTestScheduler()
        val vm = vm()
        val old = openBlank(vm, draft = false)
        assertEquals("an undrafted blank is not listed", emptySet<String>(), vm.rows.value.shown())
        assertTrue("... and has no composer record", old !in connected.composer.keys)
        val stored = saved.toList() // the selection stored so far
        assertEquals("setup: the blank is the open chat", old, vm.selected.value)
        assertEquals("setup: and its key was stored as the selection", old, stored.lastOrNull())
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        routes["GET /api/sessions"] = { request ->
            entered.countDown()
            release.hold()
            listing()(request)
        }
        try {
            vm.onOpen()
            advanceUntilIdle()
            // Waited off the test thread: the refresh runs on the test scheduler, which must stay free to reach the held request.
            withContext(Dispatchers.Default) { assertTrue("the refresh's request arrived", entered.await(10, TimeUnit.SECONDS)) }
            val original = requireNotNull(db.sessionDao().get(old))
            vm.onLongPress(old)
            assertNull("the long press of an undrafted blank opens nothing while the list is held", vm.prompt.value)
            vm.onDeleteRequest(old)
            assertNull("the Delete request of an undrafted blank opens nothing while the list is held", vm.prompt.value)
            vm.onPin(old, true)
            vm.onArchive(old, true)
            advanceUntilIdle()
            assertNull("no prompt opened, so none is busy", vm.prompt.value)
            assertEquals("no action is in flight", 0, vm.busyActions())
            assertEquals("the selection lock is free", false, vm.selectionLockHeld)
            assertEquals("nothing of the blank changed", original, db.sessionDao().get(old))
            assertEquals("the blank is still the open chat", old, vm.selected.value)
            assertEquals("the stored selection is unchanged", stored, saved.toList())
            assertEquals("still no history row while the list is held", emptySet<String>(), vm.rows.value.shown())
            assertEquals(listOf("GET /api/sessions"), calls()) // no create, no run, no DELETE
        } finally {
            release.countDown()
        }
        withContext(Dispatchers.Default) { withTimeout(10_000) { requireNotNull(vm.refreshJob).join() } }
        advanceUntilIdle()
        assertFalse("the refresh completed successfully", vm.refreshFailed.value)
        assertNull("no prompt after the refresh", vm.prompt.value)
        assertEquals("no action is in flight after the refresh", 0, vm.busyActions())
        assertEquals("the blank is still unlisted", emptySet<String>(), vm.rows.value.shown())
        assertEquals(setOf(old), keys())
        assertEquals("the blank is still the open chat after the refresh", old, vm.selected.value)
        assertEquals("the stored selection is still what it was", stored, saved.toList())
        assertEquals(listOf("GET /api/sessions"), calls())
    }

    @Test
    fun openDrawerDeleteCompletesWhileARetainedDetailGetIsHeld() = runTest {
        routes["GET /api/sessions"] = listing() // the list leaves the archived chat out: the refresh reads it by id
        deleteWhileTheRefreshIsHeld(
            setup = {
                addSession("apofis-old", "Archived on the server")
                db.sessionDao().upsert(db.sessionDao().get("apofis-old")!!.copy(archived = true))
            },
            route = "GET /api/sessions/apofis-old",
            answer = session("apofis-old", "Archived on the server", archived = true),
        ) { old, next, vm ->
            assertEquals(next, vm.selected.value)
            assertEquals(setOf("apofis-old", next), keys())
            assertEquals("Archived on the server", db.sessionDao().get("apofis-old")!!.title)
            assertEquals("Replacement draft", connected.composer.current(next).draft)
            assertEquals(listOf("GET /api/sessions", "GET /api/sessions/apofis-old"), calls())
        }
    }

    /** Room's read of every chat row ([SessionDao.all]); in a drawer refresh it runs twice, the second time for the composer. */
    private val allSessions = "SELECT * FROM SessionEntity"

    /**
     * The test's Main for [aRefreshThatReadItsKeysBeforeTheDeleteKeepsTheReplacementsFirstEdit]. Every coroutine of the view
     * model runs on the test scheduler. Room uses a separate dispatcher on that scheduler, so its work runs only
     * after the submitting Main step yields. Returning from the key read must therefore dispatch back through Main.
     * Once [arm] was called for a job, that job's next resumption is held back until [release]: the coroutine then stands
     * between two of its own steps, on no thread and holding nothing of the database. Other coroutines are not held, and
     * after [release] that job's later resumptions run at once (the first draft kept it armed: the refresh's resumption
     * after its own Room read in `reconcile` was held a second time until the watchdog's bound, and the test failed at
     * "the park reached its bound" although every assertion on the behaviour had passed, `del-fix1-green`).
     */
    private class ParkingMain(private val onScheduler: CoroutineDispatcher) : CoroutineDispatcher() {
        private val gate = Any()
        private var armed = false
        private var watched: Job? = null
        private var held: Pair<CoroutineContext, Runnable>? = null

        /** Counted down once a resumption is held. */
        val parked = CountDownLatch(1)

        /** Set when the hold reached its bound, which the test reads as its own failure. */
        val timedOut = AtomicBoolean()

        fun arm(job: Job) = synchronized(gate) {
            watched = job
            armed = true
        }

        /** Lets a held resumption run (once) and holds nothing more from then on; nothing runs when none is held. */
        fun release() {
            synchronized(gate) {
                armed = false
                val (context, block) = held ?: return
                held = null
                onScheduler.dispatch(context, block)
            }
        }

        /** Holds nothing more from now on, whatever is armed. */
        fun disarm() = synchronized(gate) { armed = false }

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            val hold = synchronized(gate) {
                if (armed && held == null && context[Job] === watched) {
                    held = context to block
                    true
                } else {
                    false
                }
            }
            if (hold) parked.countDown() else onScheduler.dispatch(context, block)
        }
    }

    /**
     * Astra first review, finding 1. After its requests a refresh reads every chat key and hands the set to the composer,
     * which forgets the idle revisions of the keys it did not read. On the head under review that read and that pruning
     * were two steps of one coroutine with a resumption between them, and the local Delete takes no repository lock, so
     * it can replace the open never-sent chat in exactly that gap: the chat screen draws the replacement's field on a
     * fresh revision, then the stale key set (read before the replacement existed) prunes that revision, and the user's
     * first edit, sent with the drawn revision, is dropped as stale.
     *
     * Deterministic here without a hook: Room's second read of all rows arms [ParkingMain], which then holds the
     * refresh's next resumption, the one after that read, while the Delete replaces the chat and the field is drawn
     * (`Composer.current(next).revision` is what the chat screen's field is drawn from and sends each edit with). On the
     * fixed tree the held resumption comes after the refresh's key-read transaction has committed, and on the head under
     * review after its bare read, so on neither does the refresh hold a database transaction there: the Delete is never
     * made to wait for it. Red on the head under review at "the replacement's first edit".
     */
    @Test
    fun aRefreshThatReadItsKeysBeforeTheDeleteKeepsTheReplacementsFirstEdit() = runTest {
        val parking = ParkingMain(StandardTestDispatcher(testScheduler))
        val keyReads = AtomicInteger()
        val watched = AtomicReference<Job?>()
        db.close()
        build(queryContext = StandardTestDispatcher(testScheduler), query = RoomDatabase.QueryCallback { sql, _ ->
            // The refresh's second read of all rows: the one whose keys reach the composer.
            if (sql == allSessions && watched.get() != null && keyReads.incrementAndGet() == 2) watched.get()?.let { parking.arm(it) }
        })
        scheduler = testScheduler
        Dispatchers.setMain(parking)
        routes["GET /api/sessions"] = listing()
        val vm = vm()
        val old = vm.selected.await { it != null }!!
        drafted(vm, old)
        vm.onOpen()
        watched.set(vm.refreshJob)
        // The bound of the park, counted from the park: after 10 s the refresh is let go and the test fails by that.
        val watchdog = scope.launch {
            parking.parked.await(HOLD_MS, TimeUnit.MILLISECONDS)
            delay(HOLD_MS)
            parking.timedOut.set(true)
            parking.release()
        }
        try {
            // Waited off the test thread: the refresh runs on the test scheduler, behind the parking dispatcher.
            withContext(Dispatchers.Default) { assertTrue("the refresh reached the resumption after its key read", parking.parked.await(HOLD_MS, TimeUnit.MILLISECONDS)) }
            advanceUntilIdle()
            assertFalse("the refresh stands between two of its steps", vm.refreshJob!!.isCompleted)
            vm.onLongPress(old)
            vm.openDelete(requireNotNull(vm.prompt.value).token)
            vm.confirmDelete(requireNotNull(vm.prompt.value).token)
            // Waited off the test thread and bounded: a delete that needs the repository lock (the task base, the scaffold)
            // waits for the parked refresh, which holds it, so this is where such a tree is red; the park is let go in the finally.
            val replaced = withContext(Dispatchers.Default) { withTimeoutOrNull(HOLD_MS) { vm.selected.first { it != old }; true } }
            assertTrue(
                "the Delete replaced the chat while the refresh stood between its steps (one that needs the repository lock waits for the parked refresh)",
                replaced == true,
            )
            val next = requireNotNull(vm.selected.value)
            advanceUntilIdle()
            assertNull("the Delete dialog closed while the refresh stood parked", vm.prompt.value)
            assertEquals("no action is in flight", 0, vm.busyActions())
            assertEquals("only the replacement is stored", setOf(next), keys())
            assertEquals("the replacement selection was saved", next, saved.lastOrNull())
            val drawn = connected.composer.current(next).revision // the replacement's field is drawn now
            assertFalse("the refresh stayed parked until the field was drawn", parking.timedOut.get())
            parking.release()
            advanceUntilIdle()
            refreshDone(vm)
            advanceUntilIdle()
            assertFalse("the refresh completed successfully", vm.refreshFailed.value)
            assertEquals(listOf("GET /api/sessions"), calls()) // the refresh's own request, and nothing else
            connected.composer.edit(next, "First keystroke", drawn)
            assertEquals(
                "the replacement's first edit, made on the revision its field was drawn from, applies",
                "First keystroke", connected.composer.current(next).draft,
            )
        } finally {
            watchdog.cancel()
            parking.disarm()
            parking.release() // on a failure too: the refresh must be able to end before the tear-down joins it
        }
        assertFalse("the park reached its bound", parking.timedOut.get())
    }

    /**
     * Astra first review, finding 1, the ordering itself. The refresh's second read of all rows is gated where Room runs
     * it (the query callback runs before the statement, on the thread about to execute it), and the Delete of the open
     * never-sent chat is confirmed while the gate is held. With the read and the composer's pruning in one Room
     * transaction, that transaction holds the database's write lock, so the Delete's own transaction waits for it: the
     * dialog stays open and busy, the old chat stays open and no mark is set. Once the gate opens the refresh prunes the
     * keys it read, which are those from before the replacement, and the Delete replaces the chat; the replacement's first
     * edit applies. Read apart from the pruning (the head under review), the gate holds no transaction, so the Delete
     * runs through it and closes its dialog: the red. The gate is released in the finally without waiting for the Delete
     * first, so the fixed tree's transaction is never made to wait for this test.
     */
    @Test
    fun theLocalDeleteWaitsForTheRefreshThatPrunesTheComposer() = runTest {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val keyReads = AtomicInteger()
        db.close()
        build(query = RoomDatabase.QueryCallback { sql, _ ->
            if (sql == allSessions && keyReads.incrementAndGet() == 2) { // the refresh's second read of all rows
                entered.countDown()
                release.hold()
            }
        })
        routes["GET /api/sessions"] = listing()
        val vm = vm()
        val old = vm.selected.await { it != null }!!
        drafted(vm, old)
        vm.onOpen()
        try {
            assertTrue("the refresh reached its key read", entered.await(HOLD_MS, TimeUnit.SECONDS))
            vm.onDeleteRequest(old)
            vm.confirmDelete(requireNotNull(vm.prompt.value).token)
            withContext(Dispatchers.Default) { delay(300) } // a named negative wait
            assertNotNull("the Delete waits for the refresh that is reading its keys: its dialog is still open", vm.prompt.value)
            assertTrue("... and the dialog is busy", vm.prompt.value!!.busy)
            assertEquals("the old chat is still the open one", old, vm.selected.value)
            assertEquals("one action is in flight", 1, vm.busyActions())
            assertFalse("a delete mark is left", isBeingDeleted(old))
            assertEquals(listOf("GET /api/sessions"), calls())
        } finally {
            release.countDown()
        }
        vm.prompt.await { it == null }
        refreshDone(vm)
        val next = requireNotNull(vm.selected.value)
        assertNotEquals(old, next)
        assertNull(db.sessionDao().get(old))
        assertEquals("only the replacement is stored", setOf(next), keys())
        assertEquals("the replacement selection was saved", next, saved.lastOrNull())
        assertEquals("no action is in flight", 0, vm.busyActions())
        assertFalse("the refresh completed successfully", vm.refreshFailed.value)
        assertEquals(listOf("GET /api/sessions"), calls()) // the refresh's own request, and nothing else
        val drawn = connected.composer.current(next).revision // the replacement's field is drawn now
        connected.composer.edit(next, "First keystroke", drawn)
        assertEquals(
            "the replacement's first edit, made on the revision its field was drawn from, applies",
            "First keystroke", connected.composer.current(next).draft,
        )
    }

    @Test
    fun aNeverSentChatThatIsNotOpenIsDeletedLocallyToo() = runTest {
        onTestScheduler()
        addSession("apofis-a", "Open one")
        val other = connected.repo.createLocalSession() // a never-sent chat that is not the open one
        connected.composer.edit(other, "A draft")
        val vm = vm(lastChat = "apofis-a")
        advanceUntilIdle()
        assertEquals("apofis-a", vm.selected.value)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        routes["GET /api/sessions"] = { request ->
            entered.countDown()
            release.hold()
            listing("apofis-a")(request)
        }
        try {
            vm.onOpen()
            advanceUntilIdle()
            assertTrue("drawer list GET arrived", entered.await(10, TimeUnit.SECONDS))
            vm.onLongPress(other)
            vm.openDelete(requireNotNull(vm.prompt.value).token)
            vm.confirmDelete(requireNotNull(vm.prompt.value).token)
            advanceUntilIdle()
            assertNull("the Delete dialog closed while the list was still held", vm.prompt.value)
            assertNull("the other chat is gone", db.sessionDao().get(other))
            assertEquals("a chat that was not open is not replaced", setOf("apofis-a"), keys())
            assertEquals("apofis-a", vm.selected.value)
        } finally {
            release.countDown()
        }
        withContext(Dispatchers.Default) { withTimeout(10_000) { requireNotNull(vm.refreshJob).join() } }
        advanceUntilIdle()
        assertFalse(vm.refreshFailed.value)
        assertEquals(setOf("apofis-a"), keys())
    }

    @Test
    fun cancellingTheDeleteBeforeItsBodyStartsRetiresIt() = runTest {
        onTestScheduler()
        val vm = vm()
        val old = openBlank(vm)
        val original = requireNotNull(db.sessionDao().get(old))
        vm.onDeleteRequest(old)
        val token = requireNotNull(vm.prompt.value).token
        val parent = vm.viewModelScope.coroutineContext.job
        val observers = parent.children.toSet()
        vm.confirmDelete(token)
        assertEquals(1, vm.busyActions())
        assertTrue(requireNotNull(vm.prompt.value).busy)
        val action = actionStartedBy(parent, observers)
        action.cancel() // the drawer's owner cancels the action before the scheduler ran one line of its body
        advanceUntilIdle()
        assertTrue(action.isCompleted)
        assertTrue("the drawer itself is alive", parent.isActive)
        assertFalse("a cancelled action left its Delete dialog busy", requireNotNull(vm.prompt.value).busy)
        assertEquals("a cancelled action is retired once", 0, vm.busyActions())
        assertEquals(setOf(old), keys())
        assertEquals(old, vm.selected.value)
        assertEquals(original, db.sessionDao().get(old))
        assertEquals("A draft", connected.composer.current(old).draft)
        vm.dismiss(token) // idle again: it can be dismissed...
        assertNull(vm.prompt.value)
        // ... and asked again: the second confirmation deletes the chat.
        vm.onDeleteRequest(old)
        vm.confirmDelete(requireNotNull(vm.prompt.value).token)
        advanceUntilIdle()
        val next = requireNotNull(vm.selected.value)
        assertNotEquals(old, next)
        assertEquals(setOf(next), keys())
        assertNull(vm.prompt.value)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun cancellingTheDeleteWaitingForTheSelectionLockRetiresIt() = runTest {
        onTestScheduler()
        val vm = vm()
        val first = openBlank(vm)
        // A share's fresh chat holds the selection lock while its draft is filled (the hold is bounded and released below).
        val parked = CompletableDeferred<Unit>()
        val filling = async { vm.openFreshChatIf(first, { true }) { awaitReleaseOffTheScheduler(parked) } }
        var token = 0L // the Delete dialog's, confirmed again below once it is idle
        try {
            advanceUntilIdle()
            val old = requireNotNull(vm.selected.value) // the fresh chat: open, and never sent
            assertNotEquals(first, old)
            connected.composer.edit(old, "A draft")
            advanceUntilIdle()
            vm.onDeleteRequest(old)
            token = requireNotNull(vm.prompt.value).token
            val parent = vm.viewModelScope.coroutineContext.job
            val observers = parent.children.toSet()
            vm.confirmDelete(token)
            advanceUntilIdle()
            assertTrue("the confirmation waits for the selection lock", requireNotNull(vm.prompt.value).busy)
            assertEquals(1, vm.busyActions())
            val action = actionStartedBy(parent, observers)
            assertTrue(action.isActive)
            action.cancel()
            advanceUntilIdle()
            assertTrue(action.isCompleted)
            assertFalse("a cancelled action left its Delete dialog busy", requireNotNull(vm.prompt.value).busy)
            assertEquals(0, vm.busyActions())
        } finally {
            parked.complete(Unit) // on every exit: the share's fill never outlives the test
        }
        filling.await()
        val old = requireNotNull(vm.selected.value) // the fresh chat: still open, and never sent
        assertEquals(setOf(first, old), keys())
        assertEquals(old, vm.selected.value)
        vm.confirmDelete(token) // the same dialog, idle again
        advanceUntilIdle()
        assertNull(vm.prompt.value)
        val next = requireNotNull(vm.selected.value)
        assertNotEquals(old, next)
        assertEquals(setOf(first, next), keys())
        assertTrue(requests.isEmpty())
    }

    @Test
    fun cancellingTheDeleteWhileItCommitsStillReplacesTheChat() = runTest {
        db.close()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val deleting = CompletableDeferred<String>()
        build(query = RoomDatabase.QueryCallback { sql, args ->
            // deleteRow has returned. This callback runs inline before the next cascade statement.
            if (sql.startsWith("DELETE FROM MessageEntity") && db.inTransaction()) {
                deleting.complete(args.single().toString())
                entered.countDown()
                release.hold()
            }
        })
        val vm = vm()
        val old = vm.selected.await { it != null }!!
        drafted(vm, old)
        vm.onDeleteRequest(old)
        val parent = vm.viewModelScope.coroutineContext.job
        val observers = parent.children.toSet()
        lateinit var action: Job
        try {
            vm.confirmDelete(requireNotNull(vm.prompt.value).token)
            assertTrue("cascade never reached its second delete", entered.await(10, TimeUnit.SECONDS))
            assertEquals(old, deleting.await())
            action = actionStartedBy(parent, observers)
            action.cancel()
        } finally {
            release.countDown()
        }
        withContext(Dispatchers.Default) {
            withTimeout(10_000) { action.join() }
            assertFalse("a cancelled action left its Delete dialog busy", vm.prompt.value?.busy == true)
            val closed = kotlinx.coroutines.withTimeoutOrNull(10_000) {
                vm.prompt.first { it == null }
                true
            }
            if (closed != true) {
                val oldRow = db.sessionDao().get(old)
                throw AssertionError(
                    "Delete prompt stayed open after cancellation: prompt=${vm.prompt.value}, " +
                        "oldRow=$oldRow, selected=${vm.selected.value}, composerKeys=${connected.composer.keys}, " +
                        "activeActions=${vm.busyActions()}, storedKeys=${keys()}",
                )
            }
        }
        val next = requireNotNull(vm.selected.value)
        assertNotEquals(old, next)
        assertNull(db.sessionDao().get(old))
        assertEquals("the committed replacement is the only selected and stored chat", setOf(next), keys())
        assertEquals(0, vm.busyActions())
        // A Room emission can be reconciling the replacement under the selection mutex.
        // Reopening the same chat proves the next selection can acquire it and finish.
        val reopened = withContext(Dispatchers.Default) {
            withTimeoutOrNull(10_000) { vm.selectTapped(next) { true } }
        }
        assertEquals("the replacement can be reopened after the cancelled Delete", true, reopened)
        assertEquals(next, vm.reopened.value?.key)
        connected.composer.edit(next, "Replacement draft")
        assertEquals("Replacement draft", connected.composer.current(next).draft)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun aCancelledDeleteInFlightLeavesItsDialogDismissible() = runTest {
        addSession("apofis-a", "Trip to Lisbon")
        val gate = CountDownLatch(1)
        routes["DELETE /api/sessions/apofis-a"] = { gate.hold(); deleted("apofis-a")(it) }
        val vm = vm()
        vm.rows.await { it.chats().isNotEmpty() }
        vm.onDeleteRequest("apofis-a")
        val token = requireNotNull(vm.prompt.value).token
        val parent = vm.viewModelScope.coroutineContext.job
        val observers = parent.children.toSet()
        vm.confirmDelete(token)
        withContext(Dispatchers.Default) { withTimeout(60_000) { while (requests.none { it.method == "DELETE" }) delay(5) } }
        assertTrue(isBeingDeleted("apofis-a"))
        val action = actionStartedBy(parent, observers)
        try {
            action.cancel() // the drawer's owner cancels the action while its DELETE waits for the answer
        } finally {
            gate.countDown()
        }
        withContext(Dispatchers.Default) { withTimeout(60_000) { action.join() } }
        withContext(Dispatchers.Default) { withTimeout(60_000) { while (isBeingDeleted("apofis-a")) delay(5) } }
        assertFalse("a cancelled action left its Delete dialog busy", vm.prompt.value?.busy == true)
        assertEquals("the same dialog, idle", token, vm.prompt.value?.token)
        vm.dismiss(token)
        assertNull(vm.prompt.value)
        assertNotNull("nothing local was deleted", db.sessionDao().get("apofis-a"))
        assertEquals("apofis-a", vm.selected.value)
        assertEquals(listOf("DELETE /api/sessions/apofis-a"), calls())
    }

    /**
     * Astra first review, finding 2, the refusals a test can reach: a token the flow no longer shows (its dialog was
     * dismissed, or a newer prompt replaced it), a prompt of another kind, and a token already busy start no action and
     * delete nothing, and the open prompt stays as it was; the live token is claimed once and its action runs once. A
     * control, green before and after the fix.
     *
     * The refusal on the retry of a failed compare-and-set is not reached here: another writer would have to change the
     * flow inside `act`'s own evaluation, which no test controls. The reset of `started` at every evaluation is carried
     * from the B2H tree and has no witness of its own.
     */
    @Test
    fun aStaleTokenOrAnotherKindStartsNoAction() = runTest {
        onTestScheduler()
        val vm = vm()
        val old = openBlank(vm)
        val original = requireNotNull(db.sessionDao().get(old))
        vm.onDeleteRequest(old)
        val dismissed = requireNotNull(vm.prompt.value).token
        vm.dismiss(dismissed)
        vm.onLongPress(old)
        val sheet = requireNotNull(vm.prompt.value)
        assertEquals(PromptKind.ACTIONS, sheet.kind)
        val parent = vm.viewModelScope.coroutineContext.job
        val observers = parent.children.toSet()
        vm.confirmDelete(dismissed) // the dialog that was dismissed
        vm.confirmRename(sheet.token, "Named") // the sheet is not a rename dialog...
        vm.confirmDelete(sheet.token) // ...nor a delete dialog
        assertEquals("a stale token or another kind starts no action", 0, vm.busyActions())
        assertEquals("the open prompt is untouched", sheet, vm.prompt.value)
        advanceUntilIdle()
        assertTrue("no coroutine was launched", parent.children.none { it !in observers })
        assertEquals("the chat is untouched", original, db.sessionDao().get(old))
        assertEquals(setOf(old), keys())
        assertEquals(old, vm.selected.value)
        assertTrue(requests.isEmpty())
        vm.openDelete(sheet.token)
        val dialog = requireNotNull(vm.prompt.value)
        vm.confirmDelete(dialog.token)
        assertEquals("the live token is claimed", 1, vm.busyActions()) // the claim is synchronous; the action is in flight until the scheduler runs
        assertTrue(requireNotNull(vm.prompt.value).busy)
        vm.confirmDelete(dialog.token)
        assertEquals("a busy token is not claimed twice", 1, vm.busyActions())
        advanceUntilIdle()
        val next = requireNotNull(vm.selected.value)
        assertNotEquals(old, next)
        assertEquals(setOf(next), keys())
        assertNull(vm.prompt.value)
        assertEquals("one action ran and was retired", 0, vm.busyActions())
        assertTrue(requests.isEmpty())
    }

    /**
     * Astra first review, finding 2, the token ownership of the retirement. An action cancelled while its request waits
     * ends without an outcome, and the handler that retires it releases only the busy state of its own token's prompt: a
     * newer prompt open at that moment, busy with an action of its own, stays busy until that action ends. The newer
     * action is a second Delete: it waits for the selection lock, which the cancelled one holds until its cleanup has run
     * (`ChatRepository.endDelete` takes the repository lock), so the retirement is observed before the second request goes
     * out, by order and not by timing. A pin cannot be the newer action: it holds the repository lock while its PATCH is
     * out, and the cancelled Delete's cleanup waits for that same lock, so the cancelled action cannot end while a pin's
     * request is out (the first draft of this test assumed it could and was red at "the cancelled action ended"). The
     * cancelled request's gate opens right after the cancel, as in [aCancelledDeleteInFlightLeavesItsDialogDismissible]:
     * a cancelled call ends with its answer here. Green before the fix as well (the head under review had no handler);
     * it is the witness of the handler's token check (a break: the check removed).
     */
    @Test
    fun aCancelledActionsRetirementLeavesANewerBusyPromptAlone() = runTest {
        addSession("apofis-a", "Trip to Lisbon")
        addSession("apofis-b", "Bike repair", active = clock.get() / 1000.0 - 60)
        val firstGate = CountDownLatch(1)
        val secondGate = CountDownLatch(1)
        routes["DELETE /api/sessions/apofis-a"] = { firstGate.hold(); deleted("apofis-a")(it) }
        routes["DELETE /api/sessions/apofis-b"] = { secondGate.hold(); deleted("apofis-b")(it) }
        val vm = vm()
        vm.rows.await { it.chats().isNotEmpty() }
        vm.onDeleteRequest("apofis-a")
        val parent = vm.viewModelScope.coroutineContext.job
        val observers = parent.children.toSet()
        // From the first confirmation on (its request holds the first gate) the finally opens both gates, whatever fails.
        try {
            vm.confirmDelete(requireNotNull(vm.prompt.value).token)
            withContext(Dispatchers.Default) { withTimeout(60_000) { while (requests.none { it.method == "DELETE" }) delay(5) } }
            val action = actionStartedBy(parent, observers)
            assertTrue(action.isActive)
            val first = requireNotNull(vm.prompt.value)
            assertTrue(first.busy)
            vm.onDeleteRequest("apofis-b")
            val claimed = requireNotNull(vm.prompt.value)
            assertNotEquals(first.token, claimed.token)
            assertEquals("apofis-b", claimed.key)
            vm.confirmDelete(claimed.token)
            val second = requireNotNull(vm.prompt.value)
            assertTrue("the second confirmation is busy", second.busy)
            val next = actionStartedBy(parent, observers + action)
            assertTrue("both actions exist before cancellation", action.isActive && next.isActive)
            action.cancel()
            firstGate.countDown()
            withContext(Dispatchers.Default) { withTimeout(10_000) { action.join() } }
            assertEquals("one action is in flight, the newer one", 1, vm.busyActions())
            assertEquals("the newer prompt stays busy while its own action runs", second, vm.prompt.value)
            secondGate.countDown()
            withContext(Dispatchers.Default) { withTimeout(10_000) { next.join() } }
        } finally {
            firstGate.countDown()
            secondGate.countDown()
        }
        assertNull("the newer prompt closed when its own Delete succeeded", vm.prompt.value)
        assertEquals("no action is in flight", 0, vm.busyActions())
        assertNotNull("the first chat is untouched by the cancelled Delete", db.sessionDao().get("apofis-a"))
        assertNull("the second chat is deleted", db.sessionDao().get("apofis-b"))
        assertFalse("no delete mark is left", isBeingDeleted("apofis-a") || isBeingDeleted("apofis-b"))
        assertEquals(listOf("DELETE /api/sessions/apofis-a", "DELETE /api/sessions/apofis-b"), calls())
    }

    @Test
    fun aNeverSentChatWithAQueuedSendIsDeletedByTheOrdinaryPath() = runTest {
        val vm = vm()
        val old = vm.selected.await { it != null }!!
        connected.sendQueue.enqueue(old, "hello") // stored before the Delete: the send's row commits first
        assertEquals(1, db.pendingSendDao().rows(old).size)
        drafted(vm, old)
        val locked = CompletableDeferred<Unit>()
        val held = CompletableDeferred<Unit>()
        val lock = launch(Dispatchers.IO) { withRepositoryLock { locked.complete(Unit); awaitRelease(held) } }
        try {
            locked.await() // held as a refresh holds it: a delete that needs the repository waits for it
            vm.onDeleteRequest(old)
            vm.confirmDelete(requireNotNull(vm.prompt.value).token)
            withContext(Dispatchers.Default) { delay(300) } // a named negative wait
            assertTrue("the Delete dialog is still open: the delete waits for the repository", vm.prompt.value != null)
            assertTrue("... and is busy", vm.prompt.value!!.busy)
            assertNotNull(db.sessionDao().get(old))
            assertEquals(1, db.pendingSendDao().rows(old).size)
            assertEquals(old, vm.selected.value)
        } finally {
            held.complete(Unit)
        }
        withContext(Dispatchers.Default) { withTimeout(60_000) { lock.join() } }
        vm.prompt.await { it == null }
        val next = vm.selected.await { it != old }!!
        assertNull(db.sessionDao().get(old))
        assertEquals("the queued send went with its chat", 0, db.pendingSendDao().rows(old).size)
        assertEquals(setOf(next), keys())
        assertTrue("nothing was sent, created or deleted on the server", requests.isEmpty())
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
        val token = requireNotNull(vm.prompt.value).token
        vm.confirmDelete(token)
        assertEquals(ActionError.FAILED, vm.prompt.await { it?.error != null }!!.error)
        assertNotNull("a refused DELETE keeps the chat", db.sessionDao().get(old))
        assertEquals(old, vm.selected.value)
        assertEquals(listOf("DELETE /api/sessions/$old"), calls())
        vm.confirmDelete(token)
        vm.prompt.await { it == null }
        val next = vm.selected.await { it != old }!!
        assertNull(db.sessionDao().get(old))
        assertEquals(setOf(next), keys())
        assertEquals(listOf("DELETE /api/sessions/$old", "DELETE /api/sessions/$old"), calls())
    }

    @Test
    fun aRunAppearingBeforeTheConfirmTakesTheRunAwarePath() = runTest {
        val vm = vm()
        val old = vm.selected.await { it != null }!!
        drafted(vm, old)
        vm.onDeleteRequest(old)
        val prompt = vm.prompt.value!!
        assertFalse(prompt.running)
        db.activeRunDao().upsert(ActiveRunEntity("run_a", old, null, "running", 1L))
        vm.confirmDelete(prompt.token)
        val shown = vm.prompt.await { it?.running == true && !it.busy }!! // a new prompt: the run was not mentioned
        assertNotEquals(prompt.token, shown.token)
        assertTrue("nothing was stopped or deleted before the user saw the warning", requests.isEmpty())
        assertNotNull(db.sessionDao().get(old))
        routes["POST /v1/runs/run_a/stop"] = ok("""{"run_id":"run_a","status":"stopping"}""")
        vm.confirmDelete(shown.token)
        vm.prompt.await { it == null }
        val next = vm.selected.await { it != old }!!
        assertNull(db.sessionDao().get(old))
        assertEquals(setOf(next), keys())
        assertEquals(listOf("POST /v1/runs/run_a/stop"), calls()) // stopped, then deleted here: never sent, so no DELETE
    }

    @Test
    fun aSendStoredAfterTheLocalDeleteFindsNoChat() = runTest {
        val vm = vm()
        val old = vm.selected.await { it != null }!!
        val composer = connected.composer
        composer.edit(old, "hello")
        // Drafted before the wait: an undrafted blank is no history row on the B2H tree (the integration keeps this order).
        vm.rows.await { it.chats().any { c -> c.key == old } }
        val parked = CompletableDeferred<Unit>()
        val claiming = CompletableDeferred<Unit>()
        val send = composer.sendWithImages(old) { t, _ ->
            claiming.complete(Unit)
            awaitRelease(parked) // the send reaches the repository once the test lets it, or when the hold's bound passes
            connected.repo.send(old, t)
        }!!
        lateinit var next: String
        try {
            claiming.await()
            assertTrue(composer.current(old).sending)
            vm.onDeleteRequest(old)
            vm.confirmDelete(requireNotNull(vm.prompt.value).token)
            vm.prompt.await { it == null }
            next = vm.selected.await { it != old }!!
            assertNull(db.sessionDao().get(old))
            assertEquals(setOf(next), keys())
        } finally {
            parked.complete(Unit)
        }
        withContext(Dispatchers.Default) { withTimeout(60_000) { send.join() } }
        assertEquals("no orphan pending row", 0, db.pendingSendDao().rows(old).size)
        assertEquals("no create, no run, no DELETE", emptyList<String>(), calls())
        assertFalse("the failed send brought no entry back", old in composer.keys)
        assertEquals("", composer.current(next).draft)
        assertEquals(0, vm.busyActions())
    }

    /** The database becomes a file on disk: the graph can be closed and opened again on the same rows ([restart]). */
    private fun restartable(name: String) {
        db.close()
        build(file = name)
    }

    /** The process restarted: every view model ends, the connection's database closes and a new graph opens the same file. */
    private fun restart() {
        val name = requireNotNull(fileName) { "restart needs a file-backed database" }
        val scopes = created.map { it.viewModelScope.coroutineContext.job }
        store.clear()
        runBlocking { withTimeout(60_000) { scopes.joinAll() } }
        follower.pauseAll()
        db.close()
        build(file = name)
    }

    /** The selection's collector stored [key] through the real preference path. */
    private suspend fun stored(prefs: Preferences, key: String) =
        withContext(Dispatchers.Default) { withTimeout(60_000) { while (prefs.lastChat != key) delay(5) } }

    @Test
    fun afterARestartTheOpenReplacementIsRestoredFromTheStoredKey() = runTest {
        restartable("restart-restore.db")
        val prefs = Preferences(ApplicationProvider.getApplicationContext())
        prefs.lastChat = null
        val vm = vm(onSelected = { prefs.lastChat = it }) // the app's drawer stores each selection as this one does
        val old = vm.selected.await { it != null }!!
        stored(prefs, old)
        drafted(vm, old)
        vm.onDeleteRequest(old)
        vm.confirmDelete(requireNotNull(vm.prompt.value).token)
        vm.prompt.await { it == null }
        val next = vm.selected.await { it != old }!!
        stored(prefs, next)
        restart()
        val again = vm(lastChat = prefs.lastChat, onSelected = { prefs.lastChat = it })
        assertEquals("the replacement is open again", next, again.selected.await { it != null })
        assertEquals(setOf(next), keys())
        assertTrue(requests.isEmpty())
    }

    @Test
    fun aRestartOnAStaleStoredKeyMakesNoSecondReplacement() = runTest {
        restartable("restart-stale.db")
        val prefs = Preferences(ApplicationProvider.getApplicationContext())
        prefs.lastChat = null
        val vm = vm(onSelected = { prefs.lastChat = it })
        val old = vm.selected.await { it != null }!! // an empty phone: a fresh blank is open
        stored(prefs, old)
        drafted(vm, old)
        addSession("apofis-a", "Older chat", active = clock.get() / 1000.0 - 60) // another chat, older than any blank
        vm.rows.await { it.chats().size == 2 }
        vm.onDeleteRequest(old)
        vm.confirmDelete(requireNotNull(vm.prompt.value).token)
        vm.prompt.await { it == null }
        val next = vm.selected.await { it != old }!!
        // The process died between the database commit and the preference write: the stored key is the deleted chat's.
        prefs.lastChat = old
        restart()
        val again = vm(lastChat = prefs.lastChat, onSelected = { prefs.lastChat = it })
        assertEquals("a stored key that names a chat gone opens the newest chat, the replacement", next, again.selected.await { it != null })
        assertEquals("no second replacement was made", setOf("apofis-a", next), keys())
        stored(prefs, next)
    }

    @Test
    fun aRenameAndAChoiceChangeAfterTheDeleteStoreNothing() = runTest {
        val vm = vm()
        val old = vm.selected.await { it != null }!!
        drafted(vm, old)
        // First order: a rename lands, then the chat is deleted with its title.
        connected.repo.rename(old, "Named blank") // never sent: no request
        assertEquals("Named blank", db.sessionDao().get(old)!!.title)
        vm.onDeleteRequest(old)
        vm.confirmDelete(requireNotNull(vm.prompt.value).token)
        vm.prompt.await { it == null }
        val next = vm.selected.await { it != old }!!
        assertNull(db.sessionDao().get(old))
        assertEquals(setOf(next), keys())
        // Second order: a rename and a choice change that find the chat gone write nothing back.
        connected.repo.rename(old, "Late title")
        connected.repo.setChoice(old, ChatModel(model = "m"))
        assertNull("a rename of the deleted chat stored nothing", db.sessionDao().get(old))
        assertEquals(setOf(next), keys())
        assertTrue(requests.isEmpty())
    }

    @Test
    fun sendFailingAfterTheChatWasDeletedLeavesNoEntry() = runTest {
        addSession("apofis-a", "Trip to Lisbon")
        routes["DELETE /api/sessions/apofis-a"] = ok("""{"object":"hermes.session.deleted","id":"apofis-a","deleted":true}""")
        val vm = vm()
        vm.rows.await { it.chats().isNotEmpty() }
        val composer = connected.composer
        composer.edit("apofis-a", "hello")
        val stored = CompletableDeferred<Unit>()
        val send = composer.sendWithImages("apofis-a") { t, _ -> stored.await(); connected.repo.send("apofis-a", t) }!!
        vm.onDeleteRequest("apofis-a")
        vm.confirmDelete(vm.prompt.value!!.token)
        vm.prompt.await { it == null }
        assertNull(db.sessionDao().get("apofis-a"))

        stored.complete(Unit) // the send reaches the repository only now and finds no chat
        withContext(Dispatchers.Default) { withTimeout(60_000) { send.join() } }
        assertFalse("apofis-a" in composer.keys)
    }

    @Test
    fun refreshDropsIdleComposerRecordsOfChatsDeletedOnTheServer() = runTest {
        val gone = List(1000) { "apofis-r$it" }
        gone.forEach { addSession(it, "Old") }
        addSession("apofis-kept", "Kept", active = clock.get() / 1000.0 + 60) // the newest: selected, and still listed
        val composer = connected.composer
        gone.forEach { composer.current(it) } // each was drawn once: it has an idle record
        composer.edit("apofis-r0", "not stored")
        composer.sendWithImages("apofis-r0") { _, _ -> throw IllegalStateException("not stored") }!!.join()
        routes["GET /api/sessions"] = listing("apofis-kept")
        val vm = vm()
        vm.selected.await { it == "apofis-kept" }

        vm.onOpen()

        withContext(Dispatchers.Default) { withTimeout(60_000) { while (composer.idleKeys.any { it in gone }) delay(5) } }
        assertTrue(composer.idleKeys.none { it in gone })
        assertNull(db.sessionDao().get("apofis-r1"))
        assertEquals("not stored", composer.current("apofis-r0").unsent?.text) // text is never dropped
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
        vm.archive(vm.prompt.value!!.token, true)
        vm.selected.await { it != "apofis-a" }
        assertEquals("pack the charger", connected.composer.current("apofis-a").draft)
    }

    @Test
    fun selectingAGoneOrHiddenChatIsIgnored() = runTest {
        addSession("apofis-a", "Open one")
        addSession("apofis-b", "Evicted", active = clock.get() / 1000.0 - 60)
        addSession("apofis-c", "Hidden", active = clock.get() / 1000.0 - 120)
        val vm = vm()
        vm.selected.await { it == "apofis-a" }
        db.sessionDao().deleteRow("apofis-b") // removed while its row was still drawn
        db.sessionDao().upsert(db.sessionDao().get("apofis-c")!!.copy(hidden = true))
        vm.onSelect("apofis-b")
        vm.onSelect("apofis-c")
        vm.onSelect("apofis-a") // serialized after the two above
        vm.reopened.await { it?.key == "apofis-a" }!!.key
        assertEquals("apofis-a", vm.selected.value)
    }

    @Test
    fun hiddenOpenChatIsReplaced() = runTest {
        addSession("apofis-a", "Kept for unsent work")
        val vm = vm()
        vm.selected.await { it == "apofis-a" }
        db.sessionDao().upsert(db.sessionDao().get("apofis-a")!!.copy(hidden = true))
        val next = vm.selected.await { it != "apofis-a" }!!
        assertFalse(db.sessionDao().get(next)!!.existsOnServer)
    }

    @Test
    fun hiddenOpenChatIsReplacedWhileTheListStaysEmpty() = runTest {
        // The open chat is archived, so the visible list is empty before and after it is hidden: an empty list equal to
        // the drawer's starting value must still count as a change of the list.
        addSession("apofis-a", "Archived and open")
        db.sessionDao().upsert(db.sessionDao().get("apofis-a")!!.copy(archived = true))
        val vm = vm(lastChat = "apofis-a")
        vm.selected.await { it == "apofis-a" }
        db.sessionDao().upsert(db.sessionDao().get("apofis-a")!!.copy(hidden = true))
        val next = vm.selected.await { it != "apofis-a" }!!
        assertFalse(db.sessionDao().get(next)!!.existsOnServer)
    }

    @Test
    fun deletedArchivedSelectionReplaced() = runTest {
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
        addSession("apofis-h", "Hidden")
        db.sessionDao().upsert(db.sessionDao().get("apofis-h")!!.copy(hidden = true))
        val vm = vm()
        val open = vm.selected.await { it != null }!!
        saved.clear()

        assertFalse(vm.selectTapped("apofis-b") { false }) // switched away before the selection
        assertFalse(vm.selectTapped("apofis-h") { true }) // hidden after the tap
        assertEquals(open, vm.selected.value)
        // Nothing stored for the next drawer to restore (the initial selection's own write may land late, so only the
        // tapped keys are checked).
        assertTrue(saved.none { it == "apofis-b" || it == "apofis-h" })

        assertTrue(vm.selectTapped("apofis-b") { true })
        assertEquals("apofis-b", vm.selected.value)
        assertEquals("apofis-b", saved.last())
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
    fun failedStopKeepsTheChat() = runTest {
        addSession("apofis-a", "Trip to Lisbon")
        db.activeRunDao().upsert(ActiveRunEntity("run_a", "apofis-a", null, "running", 1L))
        routes["DELETE /api/sessions/apofis-a"] = ok("""{"object":"hermes.session.deleted","id":"apofis-a","deleted":true}""") // the stop answers 500
        val vm = vm()
        vm.rows.await { it.chats().any { c -> c.running } }
        vm.onDeleteRequest("apofis-a")
        val prompt = vm.prompt.value!!
        assertTrue(prompt.running)
        vm.confirmDelete(prompt.token)
        assertEquals(ActionError.FAILED, vm.prompt.await { it?.error != null }!!.error)
        assertTrue(requests.none { it.method == "DELETE" })
        assertTrue(db.sessionDao().get("apofis-a") != null)
    }

    @Test
    fun failedActionShowsInlineError() = runTest {
        addSession("apofis-a", "Trip to Lisbon") // the delete request answers 500
        val vm = vm()
        vm.rows.await { it.chats().isNotEmpty() }
        vm.onDeleteRequest("apofis-a")
        vm.confirmDelete(vm.prompt.value!!.token)
        assertEquals(ActionError.FAILED, vm.prompt.await { it?.error != null }!!.error)
        assertEquals(listOf("apofis-a"), vm.rows.value.chats().map { it.key })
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
        vm.confirmDelete(vm.prompt.value!!.token)
        assertEquals(ActionError.FAILED, vm.prompt.await { it?.error != null }!!.error)
        assertTrue(requests.any { it.method == "DELETE" })
        assertTrue(db.sessionDao().get("apofis-a") != null)
    }

    @Test
    fun lateCompletionLeavesANewerPromptAlone() = runTest {
        addSession("apofis-a", "Trip to Lisbon")
        addSession("apofis-b", "Bike repair")
        val gate = CountDownLatch(1)
        routes["PATCH /api/sessions/apofis-a"] = { gate.hold(); MockResponse.Builder().code(500).build() }
        val vm = vm()
        vm.rows.await { it.chats().size == 2 }
        vm.onPin("apofis-a", true) // an accessibility action: runs at once in its own prompt
        withContext(Dispatchers.Default) { withTimeout(60_000) { while (requests.none { it.method == "PATCH" }) delay(5) } }
        vm.onDeleteRequest("apofis-b")
        val forB = vm.prompt.value!!
        assertEquals(1, vm.busyActions()) // the pin is still waiting for its answer
        gate.countDown()
        withContext(Dispatchers.Default) { withTimeout(60_000) { while (vm.busyActions() > 0) delay(5) } }
        assertEquals(forB, vm.prompt.value)
    }

    @Test
    fun selectionFollowsAChatRemovedByRefresh() = runTest {
        addSession("apofis-a", "Gone on the server")
        addSession("apofis-b", "Still there", active = clock.get() / 1000.0 - 60)
        routes["GET /api/sessions"] = listing("apofis-b")
        val vm = vm()
        vm.selected.await { it == "apofis-a" }
        vm.onOpen()
        val next = vm.selected.await { it != "apofis-a" }!!
        assertNotEquals("apofis-b", next)
        assertFalse(db.sessionDao().get(next)!!.existsOnServer)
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
        assertTrue("apofis-a" in saved)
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
    fun anActionsSheetClosesWhenARefreshRemovesItsChat() = runTest {
        addSession("apofis-a", "Gone on the server")
        addSession("apofis-b", "Still there", active = clock.get() / 1000.0 - 60)
        routes["GET /api/sessions"] = listing("apofis-b")
        val vm = vm()
        vm.rows.await { it.chats().size == 2 }
        vm.onLongPress("apofis-a")
        assertEquals("apofis-a", vm.prompt.value!!.key)
        vm.onOpen()
        vm.prompt.await { it == null }
        refreshDone(vm)
    }

    @Test
    fun aRefreshLeavesTheSheetOfAChatThatIsStillThere() = runTest {
        addSession("apofis-a", "Gone on the server")
        addSession("apofis-b", "Still there", active = clock.get() / 1000.0 - 60)
        routes["GET /api/sessions"] = listing("apofis-b")
        val vm = vm()
        vm.rows.await { it.chats().size == 2 }
        vm.onLongPress("apofis-b")
        val forB = vm.prompt.value!!
        vm.onOpen()
        vm.rows.await { it.chats().none { c -> c.key == "apofis-a" } }
        withContext(Dispatchers.Default) { withTimeout(60_000) { while (vm.selected.value == "apofis-a") delay(5) } }
        refreshDone(vm)
        assertEquals(forB, vm.prompt.value)
    }

    @Test
    fun archivingTheChatOfAnOpenSheetDoesNotCloseIt() = runTest {
        onTestScheduler()
        addSession("apofis-a", "Kept")
        val vm = vm()
        vm.rows.await { it.chats().size == 1 }
        vm.selected.await { it == "apofis-a" } // else a start that still looks for a chat would make a local one
        vm.onLongPress("apofis-a")
        val prompt = vm.prompt.value!!
        db.sessionDao().upsert(db.sessionDao().get("apofis-a")!!.copy(archived = true)) // archived elsewhere: still here
        vm.rows.await { it.chats().isEmpty() }
        advanceUntilIdle() // the archive has reached every observer, the prompt's row watcher included
        assertEquals(prompt, vm.prompt.value)
    }

    // ---- fix round 2: any removal closes an idle sheet, whoever refreshed ----

    @Test
    fun aSheetClosesWhenItsChatIsRemovedWithoutTheDrawerRefreshing() = runTest {
        addSession("apofis-a", "Removed by a refresh elsewhere")
        addSession("apofis-b", "Open", active = clock.get() / 1000.0 - 60)
        val vm = vm()
        vm.rows.await { it.chats().size == 2 }
        vm.onLongPress("apofis-a")
        db.sessionDao().delete("apofis-a") // a run-completion or foreground refresh removed it; onOpen is never called
        vm.prompt.await { it == null }
        // Hidden counts as gone too.
        vm.onLongPress("apofis-b")
        db.sessionDao().upsert(db.sessionDao().get("apofis-b")!!.copy(hidden = true))
        vm.prompt.await { it == null }
    }

    @Test
    fun aNewerSheetIsNotClosedForTheChatOfAnOlderOne() = runTest {
        addSession("apofis-a", "Old sheet")
        addSession("apofis-b", "New sheet", active = clock.get() / 1000.0 - 60)
        val gate = CountDownLatch(1)
        routes["PATCH /api/sessions/apofis-a"] = { gate.hold(); MockResponse.Builder().code(500).build() }
        val vm = vm()
        vm.rows.await { it.chats().size == 2 }
        vm.onLongPress("apofis-a")
        vm.pin(vm.prompt.value!!.token, true) // a's action is in flight
        try {
            withContext(Dispatchers.Default) { withTimeout(60_000) { while (requests.none { it.method == "PATCH" }) delay(5) } }
            db.sessionDao().delete("apofis-a")
            vm.prompt.await { it?.key == "apofis-a" && it.gone } // a's watch has delivered its result
            vm.onLongPress("apofis-b") // b's prompt replaces it
        } finally {
            gate.countDown()
        }
        val forB = vm.prompt.value!!
        assertEquals("apofis-b", forB.key)
        // a's late outcome (its failure) arrives for a token that is no longer shown: b's prompt stays as it was.
        withContext(Dispatchers.Default) { withTimeout(60_000) { while (vm.busyActions() > 0) delay(5) } }
        assertEquals(forB, vm.prompt.value)
    }

    @Test
    fun aRefreshLeavesTheNewerSheetOpenAfterClosingTheOld() = runTest {
        addSession("apofis-a", "Gone on the server")
        addSession("apofis-b", "Still there", active = clock.get() / 1000.0 - 60)
        routes["GET /api/sessions"] = listing("apofis-b")
        val vm = vm()
        vm.rows.await { it.chats().size == 2 }
        vm.onLongPress("apofis-a")
        vm.onOpen()
        vm.prompt.await { it == null }
        refreshDone(vm) // the commit closes the sheet before the refresh ends; an open during it would be dropped
        // A newer prompt for a chat that is still there stays open through the next refresh.
        vm.onLongPress("apofis-b")
        val forB = vm.prompt.value!!
        clock.addAndGet(60_000)
        vm.onOpen()
        withContext(Dispatchers.Default) { withTimeout(60_000) { while (sessionsListed() < 2) delay(5) } }
        vm.rows.await { it.chats().any { c -> c.key == "apofis-b" } }
        refreshDone(vm)
        assertEquals(forB, vm.prompt.value)
    }

    @Test
    fun aBusySheetWhoseChatGoesAwayKeepsItsOutcomeButOffersNothingMore() = runTest {
        addSession("apofis-a", "Pinned while removed")
        val gate = CountDownLatch(1)
        routes["PATCH /api/sessions/apofis-a"] = { gate.hold(); MockResponse.Builder().code(500).build() }
        val vm = vm()
        vm.rows.await { it.chats().size == 1 }
        vm.onLongPress("apofis-a")
        val token = vm.prompt.value!!.token
        vm.pin(token, true)
        try {
            withContext(Dispatchers.Default) { withTimeout(60_000) { while (requests.none { it.method == "PATCH" }) delay(5) } }
            db.sessionDao().delete("apofis-a") // removed while the pin is in flight
            vm.prompt.await { it?.gone == true }
            assertTrue(vm.prompt.value!!.busy)
        } finally {
            gate.countDown()
        }
        val shown = vm.prompt.await { it != null && !it.busy && it.error != null }!!
        assertTrue("the failure stays visible, with nothing more to do", shown.gone)
        vm.archive(token, true) // offers nothing more: ignored
        assertEquals(shown, vm.prompt.value)
    }

    // ---- B2H: history shows no blank chat ----

    /**
     * Step 0 of B2H (review 3 I04), with real executors: B1's production read through the decorator holds no Room
     * connection while a delivery is parked, so a queued send commits meanwhile; the parked result is forwarded unaltered
     * and the commit's invalidation gives one later read, begun after the commit, that shows the pending row.
     */
    @Test
    fun aParkedDeliveryLetsTheQueueCommit() = runTest {
        val k = connected.repo.createLocalSession()
        val reads = ParkedReads(connected.repo::listReads)
        val p = reads.park()
        val stamps = AtomicLong()
        val results = Channel<ListRead>(Channel.UNLIMITED)
        // No view model exists in this test, so no other list read runs.
        val collector = launch(Dispatchers.Default) { reads(emptyFlow()) { stamps.incrementAndGet() }.collect { results.send(it) } }
        try {
            suspend fun next(what: String): ListRead =
                withContext(Dispatchers.Default) { withTimeoutOrNull(10_000) { results.receive() } }.also { assertNotNull("$what: no result arrived", it) }!!
            assertNotNull("setup: the first result was parked", withContext(Dispatchers.Default) { withTimeoutOrNull(10_000) { p.reached.await() } })
            assertEquals("setup: the parked result shows k pristine", true, p.read!!.pristineOf(k))
            // SendQueue.store commits in a Room transaction; the decorator holds no connection.
            assertNotNull(
                "the queued send committed while the delivery was parked",
                withContext(Dispatchers.Default) { withTimeoutOrNull(10_000) { connected.sendQueue.enqueue(k, "t") } },
            )
            p.release.complete(Unit)
            val old = next("the parked result")
            assertSame("the parked result is forwarded unaltered", p.read, old)
            assertEquals("the old flag", true, old.pristineOf(k))
            // The commit's invalidation arrived while the delivery was parked: the conflated trigger gives one read that
            // begins after the release, which follows the commit.
            val later = next("a later result")
            assertTrue("a later stamp: ${later.stamp} after ${old.stamp}", later.stamp > old.stamp)
            assertEquals("the pending flag of a later read", false, later.pristineOf(k))
        } finally {
            collector.cancel()
            p.release.complete(Unit)
        }
    }

    /**
     * B2H (inventory row 2): the Delete of a drafted local chat sends nothing and lands on a fresh blank, which has no row
     * itself; nothing identical to the deleted chat is listed.
     */
    @Test
    fun deletingADraftedLocalChatLandsOnAnUnlistedBlank() = runTest {
        onTestScheduler()
        val vm = vm()
        advanceUntilIdle()
        val e = vm.selected.value!!
        connected.composer.edit(e, "half a thought")
        advanceUntilIdle()
        assertEquals("setup: the drafted blank is listed", setOf(e), vm.rows.value.shown())
        vm.onDeleteRequest(e)
        val prompt = vm.prompt.value
        assertNotNull("setup: the Delete dialog opened", prompt)
        assertEquals("setup: the Delete dialog", PromptKind.DELETE, prompt!!.kind)
        assertEquals("setup: for e", e, prompt.key)
        vm.confirmDelete(prompt.token)
        advanceUntilIdle()
        val next = vm.selected.value!!
        assertNotEquals("setup: a distinct replacement is open", e, next)
        assertNull("setup: the dialog closed", vm.prompt.value)
        assertNull("setup: e is gone", db.sessionDao().get(e))
        assertEquals("setup: only the replacement is stored", setOf(next), keys())
        assertTrue("setup: no request at all, so no DELETE", requests.isEmpty())
        assertEquals("no identical row replaces the deleted chat", emptyList<DrawerRow.Chat>(), vm.rows.value.chats())
        assertEquals("the deleted chat's field is empty", "", connected.composer.current(e).draft)
    }

    /** Contract 2: the first character lists a background blank by the composer alone, with no list read. */
    @Test
    fun aFirstCharacterListsABackgroundBlankWithoutAListRead() = runTest {
        onTestScheduler()
        val reads = ParkedReads(connected.repo::listReads) // no park armed
        addSession("apofis-a", "Trip to Lisbon")
        val vm = vm(lastChat = "apofis-a", reads = reads)
        advanceUntilIdle()
        assertEquals("setup: the titled chat opens", "apofis-a", vm.selected.value)
        val composer = connected.composer
        val k = connected.repo.createLocalSession()
        advanceUntilIdle()
        assertFalse("an untouched blank is not listed", k in vm.rows.value.shown())
        val n = reads.completed.get()
        assertTrue("setup: the publisher has completed list reads: $n", n > 0)
        composer.edit(k, " ", composer.current(k).revision)
        advanceUntilIdle()
        assertTrue("one space lists it", k in vm.rows.value.shown())
        assertEquals("listed by the composer alone, with no list read", n, reads.completed.get())
        assertEquals("the selection stays on the open chat", "apofis-a", vm.selected.value)
        // The same with the no-break space (the six ASCII characters of the escape) on a second blank.
        val k2 = connected.repo.createLocalSession()
        advanceUntilIdle()
        assertFalse("an untouched blank is not listed (second)", k2 in vm.rows.value.shown())
        val n2 = reads.completed.get()
        composer.edit(k2, "\u00A0", composer.current(k2).revision)
        advanceUntilIdle()
        assertTrue("a no-break space lists it", k2 in vm.rows.value.shown())
        assertEquals("listed by the composer alone, with no list read (second)", n2, reads.completed.get())
        assertEquals("the selection stays on the open chat", "apofis-a", vm.selected.value)
        // A third blank, never observed: in production an edit of an unobserved key is never accepted, so a first
        // change of such a key is a photo, a note, a question or a move.
        val k3 = connected.repo.createLocalSession()
        advanceUntilIdle()
        assertFalse("an untouched blank is not listed (third)", k3 in vm.rows.value.shown())
        val n3 = reads.completed.get()
        composer.addImages(k3, 1)
        advanceUntilIdle()
        assertTrue("a photo on a never-observed blank lists it", k3 in vm.rows.value.shown())
        assertEquals("listed by the composer alone, with no list read (third)", n3, reads.completed.get())
    }

    /** Contract 3: losing the last protection hides the chat by a list read that began after the loss; the selection stays. */
    @Test
    fun clearingTheLastProtectionHidesTheChatWithoutClosingIt() = runTest {
        onTestScheduler()
        val vm = vm()
        advanceUntilIdle()
        val e = vm.selected.value!!
        val composer = connected.composer
        // First the open blank.
        composer.edit(e, "x")
        advanceUntilIdle()
        assertTrue("setup: a draft lists it", e in vm.rows.value.shown())
        val before = keys()
        composer.edit(e, "")
        advanceUntilIdle()
        assertFalse("hidden again once nothing protects it", e in vm.rows.value.shown())
        assertEquals("the open chat stays open", e, vm.selected.value)
        assertEquals("the clear changed no chat", before, keys())
        assertTrue("no pending row", db.pendingSendDao().rows(e).isEmpty())
        // Then an unselected blank.
        addSession("apofis-a", "Trip", active = clock.get() / 1000.0 - 60)
        vm.onSelect("apofis-a")
        advanceUntilIdle()
        assertEquals("setup: another chat is open", "apofis-a", vm.selected.value)
        val k = connected.repo.createLocalSession()
        composer.edit(k, "x")
        advanceUntilIdle()
        assertTrue("setup: a draft lists it (unselected)", k in vm.rows.value.shown())
        val before2 = keys()
        composer.edit(k, "")
        advanceUntilIdle()
        assertFalse("hidden again once nothing protects it (unselected)", k in vm.rows.value.shown())
        assertEquals("the selection does not change", "apofis-a", vm.selected.value)
        assertEquals("the clear changed no chat", before2, keys())
        assertTrue("no pending row", db.pendingSendDao().rows(k).isEmpty())
    }

    /**
     * Order 1 (review 3 I04): a list read that began before the store committed the queued send cannot hide the chat;
     * one begun after the loss lists it by its pending row. The staged markers tell a stale arrival (marker 1 only), a
     * later query start (marker 2 parked) and an actual later publication (marker 2 shown) apart.
     */
    @Test
    fun aStaleListReadCannotHideADraftOnItsWayToTheQueue() = runTest {
        onTestScheduler()
        val reads = ParkedReads(connected.repo::listReads)
        addSession("apofis-a", "Trip to Lisbon")
        val vm = vm(lastChat = "apofis-a", reads = reads)
        advanceUntilIdle()
        assertEquals("setup: the titled chat opens", "apofis-a", vm.selected.value)
        val composer = connected.composer
        val k = connected.repo.createLocalSession()
        composer.edit(k, "hello")
        advanceUntilIdle()
        assertTrue("setup: a draft-only listing of k", k in vm.rows.value.shown() && reads.delivered.lastOrNull()?.pristineOf(k) == true && db.pendingSendDao().rows(k).isEmpty())
        val seen = published(vm)
        val p1 = reads.park()
        val p2 = reads.park()
        try {
            addSession("apofis-m1", "Marker 1") // a change, so a list read begins, showing marker 1 and k pristine
            advanceUntilIdle()
            assertTrue("setup: a read showing marker 1 and k pristine is parked", p1.reached.isCompleted && p1.read!!.has("apofis-m1") && p1.read!!.pristineOf(k) == true)
            val againBefore = reads.agains.get()
            val send = composer.sendWithImages(k) { t, _ -> connected.sendQueue.enqueue(k, t); stored() }!!
            // An independent bounded real watchdog for that foreign work; meanwhile runTest runs the scheduler's tasks.
            withContext(Dispatchers.Default) { withTimeout(10_000) { send.join() } }
            advanceUntilIdle()
            assertTrue("setup: the pending row committed and the field emptied", db.pendingSendDao().rows(k).size == 1 && !composer.isProtected(k))
            assertTrue("setup: the loss asked for a read", reads.agains.get() > againBefore)
            assertTrue("the chat left the list when its draft moved to the queue", k in vm.rows.value.shown())
            addSession("apofis-m2", "Marker 2") // after the loss
            advanceUntilIdle()
            p1.release.complete(Unit)
            advanceUntilIdle() // only the old result is delivered; the next one is parked by p2
            assertTrue("setup: the old result was published", "apofis-m1" in vm.rows.value.shown() && "apofis-m2" !in vm.rows.value.shown())
            assertTrue("a list read begun before the store hid the chat", k in vm.rows.value.shown())
            assertTrue("setup: a result begun after the loss is parked", p2.reached.isCompleted && p2.read!!.stamp > p1.read!!.stamp && p2.read!!.has("apofis-m2") && p2.read!!.pristineOf(k) == false)
            p2.release.complete(Unit)
            advanceUntilIdle()
            assertTrue("setup: the later result was published", "apofis-m2" in vm.rows.value.shown())
            assertTrue("listed by a read begun after the loss", k in vm.rows.value.shown())
            assertTrue("published without k: $seen", seen.none { k !in it })
        } finally {
            p1.release.complete(Unit)
            p2.release.complete(Unit)
        }
    }

    /**
     * Order 2 (review 3 I04; the ruling's second order, held as a control): a read that began after the commit but before
     * the field emptied lists the chat by its pending row, and the loss still asks for a read of its own.
     */
    @Test
    fun aListReadBeforeTheStoreLeavesTheQueuedChatListed() = runTest {
        onTestScheduler()
        val reads = ParkedReads(connected.repo::listReads)
        addSession("apofis-a", "Trip to Lisbon")
        val vm = vm(lastChat = "apofis-a", reads = reads)
        advanceUntilIdle()
        assertEquals("setup: the titled chat opens", "apofis-a", vm.selected.value)
        val composer = connected.composer
        val k = connected.repo.createLocalSession()
        composer.edit(k, "hello")
        advanceUntilIdle()
        assertTrue("setup: a draft-only listing of k", k in vm.rows.value.shown() && reads.delivered.lastOrNull()?.pristineOf(k) == true && db.pendingSendDao().rows(k).isEmpty())
        val seen = published(vm)
        val p1 = reads.park()
        val committed = CompletableDeferred<Unit>()
        val storedGate = CompletableDeferred<Unit>()
        try {
            addSession("apofis-m1", "Marker 1")
            advanceUntilIdle()
            assertTrue("setup: a read showing marker 1 and k pristine is parked", p1.reached.isCompleted && p1.read!!.has("apofis-m1") && p1.read!!.pristineOf(k) == true)
            val send = composer.sendWithImages(k) { t, _ -> connected.sendQueue.enqueue(k, t); committed.complete(Unit); storedGate.await(); stored() }!!
            withContext(Dispatchers.Default) { withTimeout(10_000) { committed.await() } } // the pending row committed; the draft is still protected
            addSession("apofis-m2", "Marker 2") // after the commit
            advanceUntilIdle()
            p1.release.complete(Unit)
            advanceUntilIdle() // the old result, then a read begun after the commit and marker 2, unparked
            assertTrue("setup: the rows include marker 2 from a read with k pending", "apofis-m2" in vm.rows.value.shown() && reads.delivered.last().has("apofis-m2") && reads.delivered.last().pristineOf(k) == false)
            assertTrue("listed while the composer still holds it", k in vm.rows.value.shown())
            val againBefore = reads.agains.get()
            val completedBefore = reads.completed.get()
            storedGate.complete(Unit)
            withContext(Dispatchers.Default) { withTimeout(10_000) { send.join() } }
            advanceUntilIdle()
            assertTrue("setup: the field emptied", !composer.isProtected(k))
            assertTrue("the loss asked for a read", reads.agains.get() > againBefore)
            assertTrue("a read completed after the loss", reads.completed.get() > completedBefore)
            assertTrue("listed after the field emptied", k in vm.rows.value.shown())
            assertTrue("published without k: $seen", seen.none { k !in it })
        } finally {
            p1.release.complete(Unit)
            storedGate.complete(Unit)
        }
    }

    /** One protection of B1's matrix (I07): [on] establishes it on the chat, [off] removes it where a removal exists. */
    private data class Guard(val name: String, val on: suspend (String) -> Unit, val off: (suspend (String) -> Unit)?)

    /**
     * Every composer guard and every Room guard that keeps a blank listed (B2H; I07's integration twin of B1's matrices,
     * which are the full proof of each factor). Each composer guard uses the fixture's composer; the local rows make no
     * request. Ids are derived from the chat's key, which is minted once per guard.
     */
    private fun guards(): List<Guard> {
        val composer = connected.composer
        val repo = connected.repo
        fun pending(k: String) = PendingSendEntity("p-$k", k, "hello", "{}", clock.get(), "queued", null, null)
        fun message(k: String) = MessageEntity(
            sessionKey = k, position = 0, id = 1, role = "user", displayKind = null, content = "hello", reasoning = null, toolCallsJson = null,
            toolCallId = null, toolName = null, timestamp = 0.0, finishReason = null,
        )
        fun run(k: String) = ActiveRunEntity("run:$k", k, null, "running", 1L)
        fun outcome(k: String) = ReplyOutcomeEntity(k, 1, "x", null)
        fun binding(k: String) = ImageBindingEntity(k, 1, "digest")
        fun file(k: String) = AgentFileEntity(k, 1, "picture.png", "digest")
        fun outbox(k: String) = NoticeOutboxEntity("run:$k", k, "run:$k", 1L, "finished", 1L, 1L)
        fun state(k: String) = NoticeStateEntity(k, 1L, 1L, "run:$k", "finished", "event:$k")
        return listOf(
            Guard("space draft", on = { k -> composer.edit(k, " ", composer.current(k).revision) }, off = { k -> composer.edit(k, "", composer.current(k).revision) }),
            Guard("no-break space draft", on = { k -> composer.edit(k, "\u00A0", composer.current(k).revision) }, off = { k -> composer.edit(k, "", composer.current(k).revision) }),
            Guard("processing photo", on = { k -> composer.addImages(k, 1) }, off = { k -> composer.removeImage(k, composer.current(k).images.single().id) }),
            Guard("note", on = { k -> composer.setNote(k, ComposerNote(NoteKind.FAST_ON)) }, off = { k -> composer.setNote(k, null) }),
            Guard(
                "unsent text",
                on = { k ->
                    composer.edit(k, "half")
                    withContext(Dispatchers.Default) { withTimeout(10_000) { composer.sendWithImages(k) { _, _ -> throw IllegalStateException("not stored") }!!.join() } }
                },
                off = { k -> composer.discard(k, composer.current(k).unsent!!.id) },
            ),
            Guard("blank answer", on = { k -> composer.showQuestion(k, "run-1", "req-1", 1) }, off = { k -> composer.showQuestion(k, null, null, 1) }),
            Guard("queued send", on = { k -> db.pendingSendDao().upsert(pending(k)) }, off = { k -> db.pendingSendDao().delete("p-$k") }),
            Guard("message row at count zero", on = { k -> db.messageDao().insertAll(listOf(message(k))) }, off = { k -> db.sessionDao().deleteMessages(k) }),
            Guard("active run", on = { k -> db.activeRunDao().upsert(run(k)) }, off = { k -> db.activeRunDao().delete("run:$k") }),
            Guard("reply outcome", on = { k -> db.replyOutcomeDao().upsert(outcome(k)) }, off = { k -> db.sessionDao().deleteReplyOutcomes(k) }),
            Guard("image binding", on = { k -> db.imageBindingDao().upsert(binding(k)) }, off = { k -> db.imageBindingDao().delete(k, 1) }),
            Guard("agent file", on = { k -> db.agentFileDao().insert(file(k)) }, off = { k -> db.agentFileDao().deleteIf(k, 1, "picture.png", "digest") }),
            Guard("notice outbox", on = { k -> db.noticeOutboxDao().upsert(outbox(k)) }, off = { k -> db.noticeOutboxDao().delete(1L, "run:$k") }),
            Guard("notice state", on = { k -> db.noticeStateDao().upsert(state(k)) }, off = { k -> db.noticeStateDao().clear() }),
            Guard("local title", on = { k -> repo.rename(k, "Notes") }, off = null),
            Guard("model choice", on = { k -> repo.setChoice(k, ChatModel("m")) }, off = { k -> repo.setChoice(k, ChatModel()) }),
            Guard("pin", on = { k -> repo.setPinned(k, true) }, off = { k -> repo.setPinned(k, false) }),
        )
    }

    /**
     * I07: each protection alone lists a blank with its four actions; removing it hides the chat again and closes its
     * idle prompt. Visibility never writes Room.
     */
    @Test
    fun everyProtectionListsABlankWithActionsAndItsRemovalHidesItAgain() = runTest {
        onTestScheduler()
        addSession("apofis-a", "Trip to Lisbon")
        val vm = vm(lastChat = "apofis-a")
        advanceUntilIdle()
        assertEquals("setup: the titled chat opens", "apofis-a", vm.selected.value)
        for ((name, on, off) in guards()) {
            val k = connected.repo.createLocalSession()
            advanceUntilIdle()
            assertFalse("$name: an untouched blank is not listed", k in vm.rows.value.shown())
            val before = keys() // the exact key set: apofis-a and the blanks made so far
            on(k)
            advanceUntilIdle()
            assertTrue("$name: setup, the guard is established", connected.composer.isProtected(k) || !db.sessionDao().listing().single { it.session.key == k }.pristine)
            assertTrue("$name: a protected blank is listed", k in vm.rows.value.shown())
            vm.onLongPress(k)
            assertEquals("$name: its actions", PromptKind.ACTIONS, vm.prompt.value?.kind)
            assertEquals("$name: its actions are for k", k, vm.prompt.value?.key)
            assertEquals("$name: visibility never changes Room", before, keys())
            val token = vm.prompt.value!!.token
            if (off != null) {
                off(k)
                advanceUntilIdle()
                assertFalse("$name: hidden again", k in vm.rows.value.shown())
                assertNull("$name: its idle prompt closed", vm.prompt.value)
                assertEquals("$name: removing the guard changes no chat", before, keys())
            } else {
                vm.dismiss(token)
            }
        }
    }

    /** Contract 5: the search matches stored titles; drafts are not searched. */
    @Test
    fun searchMatchesTitlesNotDrafts() = runTest {
        onTestScheduler()
        addSession("apofis-a", "Trip to Lisbon")
        val vm = vm()
        advanceUntilIdle()
        assertEquals("setup: the titled chat opens", "apofis-a", vm.selected.value)
        val k = connected.repo.createLocalSession()
        connected.composer.edit(k, "Lisbon notes")
        advanceUntilIdle()
        assertEquals(setOf("apofis-a", k), vm.rows.value.shown())
        vm.onQuery("Lisbon")
        advanceUntilIdle()
        assertEquals(setOf("apofis-a"), vm.rows.value.shown())
        vm.onQuery("notes")
        advanceUntilIdle()
        assertEquals(emptySet<String>(), vm.rows.value.shown())
        vm.onQuery("")
        advanceUntilIdle()
        assertEquals(setOf("apofis-a", k), vm.rows.value.shown())
    }

    /** Contract 6: only populated groups have headers; an untouched blank leaves none. */
    @Test
    fun aPlaceholderLeavesNoHeaderBehind() = runTest {
        onTestScheduler()
        val vm = vm()
        advanceUntilIdle()
        val e = vm.selected.value!!
        assertEquals(emptyList<DrawerRow>(), vm.rows.value)
        connected.composer.edit(e, "half")
        advanceUntilIdle()
        assertEquals(listOf(DrawerRow.Header(GroupLabel.Today), DrawerRow.Chat(e, "", selected = true, running = false, needsInput = false)), vm.rows.value)
        connected.composer.edit(e, "")
        advanceUntilIdle()
        assertEquals(emptyList<DrawerRow>(), vm.rows.value)
    }

    @Test
    fun aPublishedPlaceholderRefusesActionsFromAStaleArchivedRow() = runTest {
        onTestScheduler()
        val key = connected.repo.createLocalSession()
        val ordinary = db.sessionDao().get(key)!!
        db.sessionDao().upsert(ordinary.copy(archived = true))
        addSession("apofis-current", "Current")
        val current = db.sessionDao().get("apofis-current")!!
        val reads = Channel<ListRead>(Channel.UNLIMITED)
        val vm = vm(lastChat = current.key) { _, _ -> reads.receiveAsFlow() }
        reads.send(ListRead(1L, listOf(SessionListing(current, false))))
        advanceUntilIdle()
        assertTrue("the archived observer has the row", vm.archived.value.any { it.key == key })
        vm.onDeleteRequest(key)
        val prompt = vm.prompt.value!!
        assertEquals(PromptKind.DELETE, prompt.kind)
        vm.dismiss(prompt.token)

        // The ordinary observer sees unarchive before the Archived observer delivers its next list.
        reads.send(ListRead(2L, listOf(SessionListing(current, false), SessionListing(ordinary, true))))
        advanceUntilIdle()
        assertTrue("the Archived snapshot still contains the key", vm.archived.value.any { it.key == key })
        vm.onDeleteRequest(key)
        assertNull("an Archived snapshot cannot authorize Delete for a known placeholder", vm.prompt.value)
        vm.onPin(key, true)
        advanceUntilIdle()
        assertFalse("a stale Archived action cannot pin the blank", db.sessionDao().get(key)!!.pinned)
    }

    /** Contract 7: no prompt or action names an unlisted blank, through the long press or the accessibility paths. */
    @Test
    fun noPromptOrActionForAnUnlistedBlank() = runTest {
        onTestScheduler()
        addSession("apofis-a", "Trip to Lisbon")
        val vm = vm(lastChat = "apofis-a")
        advanceUntilIdle()
        assertEquals("setup: the titled chat opens", "apofis-a", vm.selected.value)
        val k = connected.repo.createLocalSession()
        advanceUntilIdle()
        val row = db.sessionDao().get(k)
        vm.onLongPress(k)
        assertNull("the long press of an unlisted blank opens nothing", vm.prompt.value)
        vm.onRenameRequest(k)
        assertNull("the rename request of an unlisted blank opens nothing", vm.prompt.value)
        vm.onDeleteRequest(k)
        assertNull("the delete request of an unlisted blank opens nothing", vm.prompt.value)
        vm.onPin(k, true)
        assertNull("the pin of an unlisted blank opens nothing", vm.prompt.value)
        vm.onArchive(k, true)
        assertNull("the archive of an unlisted blank opens nothing", vm.prompt.value)
        advanceUntilIdle()
        assertEquals("the accessibility paths changed nothing", row, db.sessionDao().get(k))
        assertTrue("no request at all", requests.isEmpty())
    }

    /**
     * Review 3 I03, the delayed-delivery fixture of I04: while the first projection is parked, a raw row grants no prompt
     * and no startup selection is shown (contract 11); once it is published, the listed twin takes all four actions and a
     * placeholder takes none.
     */
    @Test
    fun aPendingProjectionGrantsNoAction() = runTest {
        onTestScheduler()
        addSession("apofis-a", "Trip")
        val k = connected.repo.createLocalSession()
        val reads = ParkedReads(connected.repo::listReads)
        val p = reads.park() // the first result
        val vm = vm(lastChat = "apofis-a", reads = reads)
        try {
            advanceUntilIdle() // the raw sessions observer has delivered both rows; the first projection is parked
            suspend fun refused(call: String, request: () -> Unit) {
                request()
                assertNull("a raw row whose projection is pending gets no prompt: $call", vm.prompt.value)
                advanceUntilIdle()
            }
            refused("onLongPress") { vm.onLongPress(k) }
            refused("onRenameRequest") { vm.onRenameRequest(k) }
            refused("onDeleteRequest") { vm.onDeleteRequest(k) }
            refused("onPin") { vm.onPin(k, true) }
            refused("onArchive") { vm.onArchive(k, true) }
            vm.onLongPress("apofis-a")
            assertNull("unknown refuses: a titled row too until the first projection is published", vm.prompt.value)
            advanceUntilIdle()
            assertEquals("setup: Room unchanged", setOf("apofis-a", k), keys())
            assertFalse("setup: nothing pinned or archived", db.sessionDao().get(k)!!.let { it.pinned || it.archived })
            assertTrue("no request at all", requests.isEmpty())
            assertNull("no startup selection is shown before the first projection", vm.selected.value)
            assertTrue("setup (checked after the refusals, so commit 1 fails at the behaviour): the first projection was parked", p.reached.isCompleted)
            p.release.complete(Unit)
            advanceUntilIdle()
            assertEquals("the startup selection is shown once the first projection is published", "apofis-a", vm.selected.value)
            vm.onLongPress("apofis-a")
            assertEquals(PromptKind.ACTIONS, vm.prompt.value?.kind)
            assertEquals("apofis-a", vm.prompt.value?.key)
            vm.dismiss(vm.prompt.value!!.token)
            vm.onLongPress(k)
            assertNull("a placeholder gets no prompt", vm.prompt.value)
            // The listed drafted twin with all four actions. promptFor reads no raw list, so a raw observer that lags
            // cannot refuse the listed twin (by construction; no raw-lag park exists, and none is added).
            connected.composer.edit(k, "half")
            advanceUntilIdle()
            assertTrue("setup: the drafted twin is listed", k in vm.rows.value.shown())
            vm.onRenameRequest(k)
            assertEquals(PromptKind.RENAME, vm.prompt.value?.kind)
            assertEquals("the rename is for the twin", k, vm.prompt.value?.key)
            vm.dismiss(vm.prompt.value!!.token)
            vm.onDeleteRequest(k)
            assertEquals(PromptKind.DELETE, vm.prompt.value?.kind)
            assertEquals("the delete is for the twin", k, vm.prompt.value?.key)
            vm.dismiss(vm.prompt.value!!.token)
            vm.onPin(k, true)
            advanceUntilIdle()
            assertTrue("Pin acts on the listed twin", db.sessionDao().get(k)!!.pinned)
            vm.onArchive(k, true)
            advanceUntilIdle()
            assertTrue("Archive acts on the listed twin", db.sessionDao().get(k)!!.archived)
            assertTrue("no request (local rows)", requests.isEmpty())
        } finally {
            p.release.complete(Unit)
        }
    }

    /** Review 3 I03: prior visibility is kept across a loss only for a chat the preceding projection actually listed. */
    @Test
    fun aClearedDraftNeverListedStaysUnlisted() = runTest {
        onTestScheduler()
        val reads = ParkedReads(connected.repo::listReads)
        addSession("apofis-a", "Trip to Lisbon")
        val vm = vm(lastChat = "apofis-a", reads = reads)
        advanceUntilIdle()
        assertEquals("setup: the titled chat opens", "apofis-a", vm.selected.value)
        val p1 = reads.park()
        val p2 = reads.park()
        try {
            val k = connected.repo.createLocalSession() // a change: the read that first shows k begins and is parked by p1
            advanceUntilIdle()
            connected.composer.edit(k, "x")
            advanceUntilIdle() // k held, but the published read predates it, so it is not listed
            connected.composer.edit(k, "")
            advanceUntilIdle() // the loss: k was not in the preceding projection, so it gets no retained visibility, only a fresh read, which p2 parks
            p1.release.complete(Unit)
            advanceUntilIdle()
            assertFalse("a chat never listed is not listed by a read older than its cleared draft", k in vm.rows.value.shown())
            vm.onLongPress(k)
            assertNull("and gets no prompt", vm.prompt.value)
            assertTrue("setup (checked after the behaviour): the read that first showed k pristine was parked and released", p1.read?.pristineOf(k) == true)
            p2.release.complete(Unit)
            advanceUntilIdle()
            assertFalse("still unlisted after a read begun after the loss", k in vm.rows.value.shown())
            assertTrue("no request at all", requests.isEmpty())
        } finally {
            p1.release.complete(Unit)
            p2.release.complete(Unit)
        }
    }

    /** Contract 7: an idle prompt for a chat that becomes a placeholder closes in the step that publishes the rows; its token is spent. */
    @Test
    fun anOpenDeleteDialogClosesWhenItsChatBecomesAPlaceholder() = runTest {
        onTestScheduler()
        addSession("apofis-a", "Trip to Lisbon")
        val vm = vm(lastChat = "apofis-a")
        advanceUntilIdle()
        assertEquals("setup: the titled chat opens", "apofis-a", vm.selected.value)
        val k = connected.repo.createLocalSession()
        connected.composer.edit(k, "half")
        advanceUntilIdle()
        assertTrue("setup: the drafted blank is listed", k in vm.rows.value.shown())
        vm.onDeleteRequest(k)
        val prompt = vm.prompt.value!!
        val token = prompt.token
        assertEquals("setup: the Delete dialog", PromptKind.DELETE, prompt.kind)
        connected.composer.edit(k, "")
        advanceUntilIdle()
        assertNull("the Delete dialog of a chat that became a blank closed", vm.prompt.value)
        // The stale token after this last clear: it reopens nothing and deletes nothing.
        vm.openDelete(token)
        assertNull("the stale token reopens nothing", vm.prompt.value)
        vm.confirmDelete(token)
        advanceUntilIdle()
        assertNotNull("the stale token deletes nothing", db.sessionDao().get(k))
        assertTrue("no request at all", requests.isEmpty())
    }

    /** A listed blank opens like any chat and shows its draft. */
    @Test
    fun openingAListedBlankShowsItsDraft() = runTest {
        onTestScheduler()
        addSession("apofis-a", "Trip to Lisbon")
        val vm = vm(lastChat = "apofis-a")
        advanceUntilIdle()
        assertEquals("setup: the titled chat opens", "apofis-a", vm.selected.value)
        val k = connected.repo.createLocalSession()
        connected.composer.edit(k, "half")
        advanceUntilIdle()
        assertTrue("setup: the drafted blank is listed", k in vm.rows.value.shown())
        vm.onSelect(k)
        advanceUntilIdle()
        assertEquals("the drafted blank opens", k, vm.selected.value)
        assertEquals("half", connected.composer.current(k).draft)
    }

    /** Contract 8 (review 3 I08; proof by break 6): reconcile and load use usable(), a Room read, never the listed rows. */
    @Test
    fun neitherASearchNorTheFilterReplacesTheOpenChat() = runTest {
        onTestScheduler()
        val vm = vm()
        advanceUntilIdle()
        val e = vm.selected.value!!
        assertEquals("setup: e is open on the empty query", e, vm.selected.value)
        vm.onQuery("zzz")
        advanceUntilIdle()
        addSession("apofis-x", "Other", active = clock.get() / 1000.0 - 60) // a list change, which reconcile's collector of repo.sessions() receives
        advanceUntilIdle()
        assertEquals("selected == e: neither the search nor the filter replaces the open chat", e, vm.selected.value)
        assertEquals(setOf(e, "apofis-x"), keys()) // nothing minted
    }

    /** Contract 9: listing makes no composer record per row; only the open chat's own bar collector observes its key. */
    @Test
    fun listingMakesNoComposerRecordPerRow() = runTest {
        onTestScheduler()
        repeat(200) { addSession("apofis-t$it", "Titled $it", active = clock.get() / 1000.0 - it) }
        repeat(20) { connected.repo.createLocalSession() }
        val vm = vm()
        advanceUntilIdle()
        assertEquals("setup: every chat is stored", 220, keys().size)
        assertEquals("no idle record but the open chat's", emptySet<String>(), connected.composer.idleKeys - setOfNotNull(vm.selected.value))
        assertEquals("no composer record at all", emptySet<String>(), connected.composer.keys)
    }

    /** F2-p: a share's fresh chat is listed only once it holds something; the blank it replaced is never listed. */
    @Test
    fun aShareNeverListsItsFreshChatBeforeItHoldsSomething() = runTest {
        onTestScheduler()
        val vm = vm()
        advanceUntilIdle()
        val e = vm.selected.value!!
        val seen = published(vm)
        val filling = CompletableDeferred<String>()
        val release = CompletableDeferred<Unit>()
        launch { vm.openFreshChatIf(e, { true }) { k -> filling.complete(k); release.await(); connected.composer.edit(k, "shared") } }
        val k: String
        try {
            advanceUntilIdle()
            assertTrue("the share fill callback started", filling.isCompleted)
            k = filling.await()
            assertEquals("nothing is listed while the share fills", emptySet<String>(), vm.rows.value.shown())
        } finally {
            release.complete(Unit)
        }
        advanceUntilIdle()
        assertEquals(setOf(k), vm.rows.value.shown())
        assertTrue("the old blank was listed: $seen", seen.none { e in it })
    }

    /** Records every list the drawer publishes from now on (B2H; evidence only, since emissions come from several threads). */
    private fun TestScope.published(vm: DrawerViewModel): CopyOnWriteArrayList<Set<String>> {
        val seen = CopyOnWriteArrayList<Set<String>>()
        backgroundScope.launch(Dispatchers.Unconfined) { vm.rows.collect { seen += it.shown() } }
        return seen
    }
}

/** B2H test helpers: whether a list read holds the row of [key], and that row's pristine flag (null when it does not). */
private fun ListRead.has(key: String) = rows.any { it.session.key == key }

private fun ListRead.pristineOf(key: String) = rows.firstOrNull { it.session.key == key }?.pristine
