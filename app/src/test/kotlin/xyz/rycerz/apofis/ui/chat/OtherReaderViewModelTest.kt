package xyz.rycerz.apofis.ui.chat

import android.content.Context
import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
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
import mockwebserver3.SocketEffect
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import xyz.rycerz.apofis.api.HermesApi
import xyz.rycerz.apofis.chat.UserMessage
import xyz.rycerz.apofis.db.AppDatabase
import xyz.rycerz.apofis.db.SessionEntity
import xyz.rycerz.apofis.sync.ApiOtherReads
import xyz.rycerz.apofis.sync.ChatRepository
import xyz.rycerz.apofis.sync.Hold
import xyz.rycerz.apofis.sync.L0
import xyz.rycerz.apofis.sync.OtherAdmission
import xyz.rycerz.apofis.sync.OtherEntry
import xyz.rycerz.apofis.sync.OtherIndex
import xyz.rycerz.apofis.sync.OtherReadSource
import xyz.rycerz.apofis.sync.OtherRef
import xyz.rycerz.apofis.sync.countingClient
import xyz.rycerz.apofis.sync.dump
import xyz.rycerz.apofis.sync.entry
import xyz.rycerz.apofis.sync.envelope
import xyz.rycerz.apofis.sync.joinWithin10s
import xyz.rycerz.apofis.sync.jsonResponse
import xyz.rycerz.apofis.sync.listRow
import xyz.rycerz.apofis.sync.page
import xyz.rycerz.apofis.sync.quiet300ms
import xyz.rycerz.apofis.sync.serverError
import xyz.rycerz.apofis.sync.stop
import xyz.rycerz.apofis.sync.withCleanup
import xyz.rycerz.apofis.sync.within10s

/** The name of the worker shared by a reader graph's Room executors. */
private const val QUERY_THREAD = "reader-graph-queries"

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class OtherReaderViewModelTest {
    /**
     * One graph shaped as the index's refresh tests build it, over its own client: its server records every request as
     * "<METHOD> <target>" and answers an unrouted one 500; its own in-memory database, index and repository. Its Room executors share one test thread, one task at a time in the order queued, and counts each own-claims read
     * (SELECT * FROM SessionEntity) begun there.
     */
    private class ReaderGraph(client: OkHttpClient) : AutoCloseable {
        val requests = CopyOnWriteArrayList<String>()
        val routes = ConcurrentHashMap<String, (RecordedRequest) -> MockResponse>()
        private val server = MockWebServer()
        @Volatile private var queryWorker: Thread? = null
        private val queries = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue<Runnable>()) { task ->
            Thread(task, QUERY_THREAD).apply { isDaemon = true }.also { queryWorker = it }
        }
        private val drawerMark = ThreadLocal<Boolean>()
        private val drawerRead = CountDownLatch(1)

        /** Own-claims reads begun on the query thread, whoever asked. */
        val ownReads = AtomicInteger()
        val db: AppDatabase = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(queries)
            .setTransactionExecutor(queries)
            .setQueryCallback(Executor { it.run() }.asCoroutineDispatcher(), RoomDatabase.QueryCallback { sql, _ ->
                // Called on the thread that runs the statement, just before it.
                if (sql.trim() == "SELECT * FROM SessionEntity" && Thread.currentThread() === queryWorker) {
                    ownReads.incrementAndGet()
                    if (drawerMark.get() == true) drawerRead.countDown()
                }
            })
            .build()
        val open = AtomicBoolean(true)
        val idx = OtherIndex(db)
        val url: String
        val api: HermesApi
        val repo: ChatRepository

        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val target = "${request.method} ${request.target}"
                    requests.add(target)
                    return routes[target]?.invoke(request) ?: serverError()
                }
            }
            server.start()
            url = server.url("/").toString()
            api = HermesApi(url, "secret-key", client)
            repo = ChatRepository(api, db, now = { 1_000L }, active = open::get, others = idx)
        }

        /** Answers [target] with [body] from now on. */
        fun route(target: String, body: String) {
            routes[target] = { jsonResponse(body) }
        }

        /** The mark of the drawer collector's coroutines: carried down to the query thread, where its host's reads are told apart. */
        fun drawer(): CoroutineContext = drawerMark.asContextElement(true)

        /** Runs one task on the query thread behind every task queued there so far; returns the own-claims reads counted inside it. */
        suspend fun queuedReads(): Int {
            val behind = queries.submit(Callable { ownReads.get() })
            return withContext(Dispatchers.IO) {
                try {
                    behind.get(10, TimeUnit.SECONDS)
                } catch (e: TimeoutException) {
                    throw AssertionError("setup: the query thread did not drain", e)
                }
            }
        }

        /**
         * Waits up to 10 s of real time for the drawer collector's host to begin its first own-claims read on the query thread,
         * then [queuedReads]: that read has ended, and so has every task queued before it.
         */
        suspend fun afterFirstDrawerRead(waiting: CountDownLatch? = null): Int {
            val started = withContext(Dispatchers.IO) {
                waiting?.countDown()
                drawerRead.await(10, TimeUnit.SECONDS)
            }
            assertTrue("setup: the collector's host never read the own claims", started)
            return queuedReads()
        }

        override fun close() {
            db.close()
            server.close()
            queries.shutdown()
        }
    }

    /** Counts its dispatches and records, inside each block as it runs, whether that is on the main looper; runs on Default. */
    private class CountingDispatcher : CoroutineDispatcher() {
        val count = AtomicInteger()
        val onMain = AtomicInteger()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            count.incrementAndGet()
            Dispatchers.Default.dispatch(context, Runnable {
                if (Looper.myLooper() == Looper.getMainLooper()) onMain.incrementAndGet()
                block.run()
            })
        }
    }

    /**
     * A mapping context that holds each block until [release], at most 10 s of real time, then runs it; the wait is on an IO
     * thread, so no Default worker is blocked. Entered and finished signals as a held route has.
     */
    private class HeldMapping : CoroutineDispatcher() {
        private val entered = CountDownLatch(1)
        private val released = CountDownLatch(1)
        private val finished = CountDownLatch(1)
        private val expired = AtomicBoolean(false)

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            Dispatchers.IO.dispatch(context, Runnable {
                try {
                    entered.countDown()
                    if (!released.await(10, TimeUnit.SECONDS)) expired.set(true)
                    block.run()
                } finally {
                    finished.countDown()
                }
            })
        }

        suspend fun awaitEntered(): Boolean = withContext(Dispatchers.IO) { entered.await(10, TimeUnit.SECONDS) }

        fun release() = released.countDown()

        /** After [release]: the held block ran and its wait did not time out. */
        suspend fun assertFinished() {
            assertTrue("setup: the held mapping never finished", withContext(Dispatchers.IO) { finished.await(10, TimeUnit.SECONDS) })
            assertFalse("setup: the held mapping timed out", expired.get())
        }
    }

    /**
     * A Main dispatcher that only queues: the test runs its tasks one at a time, or until none is left or a condition holds,
     * each pump bounded by 10 s of real time, checked before every task.
     */
    private class QueueMain : CoroutineDispatcher() {
        private val tasks = LinkedBlockingDeque<Runnable>()
        private val deadline = TimeUnit.SECONDS.toNanos(10)
        val queued: Int get() = tasks.size
        override fun dispatch(context: CoroutineContext, block: Runnable) { tasks.add(block) }

        /** Runs the oldest queued task, if there is one; true when one ran. */
        fun runOne(): Boolean = tasks.poll()?.also { it.run() } != null

        /** Runs queued tasks until none is left; fails with [message] once 10 s of real time have passed. */
        fun runQueued(message: String) {
            val end = System.nanoTime() + deadline
            while (true) {
                if (end - System.nanoTime() <= 0) throw AssertionError(message)
                (tasks.poll() ?: return).run()
            }
        }

        /** Runs queued tasks, waiting for new ones, until [done]; fails with [message] once 10 s of real time have passed. */
        fun drainUntil(message: String, done: () -> Boolean) {
            val end = System.nanoTime() + deadline
            while (!done()) {
                val left = end - System.nanoTime()
                if (left <= 0) throw AssertionError(message)
                (tasks.poll(left, TimeUnit.NANOSECONDS) ?: throw AssertionError(message)).run()
            }
        }
    }

    private val counted = ConcurrentHashMap<String, AtomicLong>()
    private val graphs = mutableListOf<ReaderGraph>()
    private val store = ViewModelStore()
    private val online = MutableStateFlow(true)
    private val scope = CoroutineScope(SupervisorJob())
    private val holds = CopyOnWriteArrayList<Hold>()
    private val vmJobs = CopyOnWriteArrayList<Job>()
    private var made = 0
    private lateinit var g: ReaderGraph
    private lateinit var hostJob: Job
    private lateinit var refF: OtherRef
    private lateinit var reads: ApiOtherReads
    private lateinit var setup: Map<String, List<String>>

    /** The setup's own server-backed chat, listed again unchanged by every later refresh, and the Other it offers. */
    private val ownRow = listRow("apofis-a", source = "api_server", title = "Garden plans")
    private val tipRow = listRow("tip-f", title = "Backup notes")

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        g = graph(countingClient(counted))
        hostJob = scope.launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { g.idx.host(online) }
        runBlocking {
            g.route(L0, page(listOf(ownRow, tipRow)))
            g.repo.refreshSessions()
            refF = withContext(Dispatchers.Default) { entry(g.idx, "tip-f") }.ref
        }
        reads = ApiOtherReads(g.api, g.idx.issuer)
        g.requests.clear()
        counted.clear()
        setup = dump(g.db)
    }

    @After
    fun tearDown() {
        try {
            holds.forEach { it.release() }
            store.clear()
            runBlocking {
                for (job in vmJobs) assertTrue("teardown: a view model's work did not end", joinWithin10s(job))
                assertTrue("teardown: the host did not end", within10s { hostJob.cancelAndJoin() })
            }
        } finally {
            scope.cancel()
            graphs.forEach { it.close() }
            Dispatchers.resetMain()
        }
    }

    private fun graph(client: OkHttpClient = HermesApi.defaultClient()) = ReaderGraph(client).also { graphs += it }

    private fun vm(
        ref: OtherRef = refF,
        admission: OtherAdmission = g.idx.admission,
        source: OtherReadSource = reads,
        online: Flow<Boolean> = this.online,
        mapping: CoroutineContext = Dispatchers.Default,
        life: ReadLife = ReadLife(),
    ): OtherReaderViewModel =
        ViewModelProvider.create(store, viewModelFactory { initializer { OtherReaderViewModel(ref, admission, source, online, mapping, life) } })
            .get("reader${made++}", OtherReaderViewModel::class)
            .also { vmJobs += it.viewModelScope.coroutineContext.job }

    private fun row(id: Int, text: String = "m$id") = """{"id":$id,"role":"user","content":"$text","timestamp":1.0}"""

    /** [n] user rows m<i> from [from], as the server sends them. */
    private fun rows(n: Int, from: Int = 1): List<String> = (from until from + n).map { row(it) }

    /** A messages page of [rows], answered for [sessionId]. */
    private fun messages(rows: List<String>, sessionId: String = "tip-f") = """{"session_id":"$sessionId","data":[${rows.joinToString(",")}]}"""

    /** The reader's GET of the listed tip at [offset]. */
    private fun target(offset: Int) = "GET /api/sessions/tip-f/messages?limit=500&offset=$offset&order=oldest&include_compacted=true"

    /** A held route, released in the teardown whatever happened. */
    private fun hold() = Hold().also { holds += it }

    /** The texts of a shown body's items, or null for any other body. */
    private fun texts(body: ReaderBody) = (body as? ReaderBody.Shown)?.items?.map { (it as UserMessage).text }

    /** The first state of [vm] that satisfies [p], within 10 s of real time; [message] when none came. */
    private suspend fun until(vm: OtherReaderViewModel, message: String, p: (ReaderUiState) -> Boolean): ReaderUiState {
        var got: ReaderUiState? = null
        assertTrue(message, within10s { got = vm.state.first { p(it) } })
        return got!!
    }

    /** The bound of the two long reads: 100 sequential pages, each with two decisions. */
    private suspend fun within60s(condition: suspend () -> Unit): Boolean =
        withContext(Dispatchers.Default) { withTimeoutOrNull(60_000) { condition(); true } } == true

    /** Collect [vm]'s projected states eagerly until stopped. StateFlow can conflate emissions. */
    private fun CoroutineScope.record(vm: OtherReaderViewModel, into: MutableList<ReaderUiState>): Job =
        launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) { vm.state.collect { into += it } }

    /** Runs [main]'s current tasks until [done], bounded by 10 s of real time; fails with [message] at the bound. */
    private fun runMain(main: TestDispatcher, message: String, done: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!done()) {
            if (end - System.nanoTime() <= 0) throw AssertionError(message)
            main.scheduler.runCurrent()
        }
    }

    /**
     * The own row the raw insert writes, as an empty database of its own stores it: derived from its columns, never from the
     * graph.
     */
    private suspend fun claimRow(lineage: String): String {
        val expectedDb = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            expectedDb.sessionDao().upsert(SessionEntity("apofis-c", "apofis-c", lineage, null, false, false, 1.0, null, 0, null, false, false))
            return dump(expectedDb).getValue("SessionEntity").single()
        } finally {
            expectedDb.close()
        }
    }

    /** One raw write through the open helper commits outside Room's own transactions: no invalidation refresh starts. */
    private fun insertClaim(lineage: String) = g.db.openHelper.writableDatabase.execSQL(
        "INSERT INTO SessionEntity ([key], currentId, lineageIds, title, pinned, archived, startedAt, lastActiveAt, " +
            "messageCount, preview, stale, existsOnServer, hidden, createStarted) " +
            "VALUES ('apofis-c', 'apofis-c', '$lineage', NULL, 0, 0, 1.0, NULL, 0, NULL, 0, 0, 0, 0)",
    )

    /** The queueing tests' teardown, with [queue] still installed as Main; Main is restored whatever the drain does. */
    private suspend fun drainAndRestore(queue: QueueMain) {
        try {
            store.clear()
            assertTrue("teardown: the host did not end", within10s { hostJob.cancelAndJoin() })
            queue.runQueued("teardown: the cleared view model's work did not drain")
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun aShortHistoryShows() = runBlocking<Unit> {
        g.route(target(0), messages(rows(3)))
        val vm = vm()
        assertTrue("setup: the read did not end", joinWithin10s(vm.attempt!!))
        val shown = until(vm, "a short history was not shown") { it.body is ReaderBody.Shown }
        assertEquals("a short history was not shown", "Backup notes" to 3, shown.title to (shown.body as ReaderBody.Shown).items.size)
        assertEquals("a short history made other requests", listOf(target(0)), g.requests.toList())
        assertEquals("the reader wrote to Room", setup, dump(g.db))
    }

    @Test
    fun aMultiPageHistoryShows() = runBlocking<Unit> {
        g.route(target(0), messages(rows(500)))
        g.route(target(500), messages(rows(500, from = 501)))
        g.route(target(1000), messages(rows(7, from = 1001)))
        val vm = vm()
        assertTrue("setup: the read did not end", joinWithin10s(vm.attempt!!))
        val shown = until(vm, "a multi-page history was not shown") { it.body is ReaderBody.Shown }
        assertEquals("a multi-page history was not read page by page", listOf(target(0), target(500), target(1000)), g.requests.toList())
        assertEquals("a multi-page history was not shown whole", 1007, (shown.body as ReaderBody.Shown).items.size)
        assertEquals("the reader wrote to Room", setup, dump(g.db))
    }

    @Test
    fun theExactLimitNeedsAShortFinalPage() = runBlocking<Unit> {
        g.route(target(0), messages(rows(500)))
        g.route(target(500), messages(emptyList()))
        val vm = vm()
        assertTrue("setup: the read did not end", joinWithin10s(vm.attempt!!))
        assertEquals("a full page ended the read", listOf(target(0), target(500)), g.requests.toList())
        val shown = until(vm, "the exact limit was not shown") { it.body is ReaderBody.Shown }
        assertEquals("the exact limit was not shown whole", 500, (shown.body as ReaderBody.Shown).items.size)
        assertEquals("the reader wrote to Room", setup, dump(g.db))
    }

    @Test
    fun fortyNineThousandNineHundredNinetyNineRowsFinish() = runBlocking<Unit> {
        for (p in 0 until 99) g.routes[target(p * 500)] = { jsonResponse(messages(rows(500, from = p * 500 + 1))) }
        g.routes[target(49_500)] = { jsonResponse(messages(rows(499, from = 49_501))) }
        val vm = vm()
        assertTrue("setup: the read did not end", within60s { vm.attempt!!.join() })
        assertEquals("49,999 rows were not read in 100 pages", (0 until 100).map { target(it * 500) }, g.requests.toList())
        val shown = until(vm, "49,999 rows were not shown") { it.body is ReaderBody.Shown }
        assertEquals("49,999 rows were not shown whole", 49_999, (shown.body as ReaderBody.Shown).items.size)
        assertEquals("the reader wrote to Room", setup, dump(g.db))
    }

    @Test
    fun fiftyThousandRowsIsABoundedError() = runBlocking<Unit> {
        for (p in 0 until 100) g.routes[target(p * 500)] = { jsonResponse(messages(rows(500, from = p * 500 + 1))) }
        g.routes[target(50_000)] = { jsonResponse(messages(rows(1, from = 50_001))) } // a misplaced bound would get an answer
        val vm = vm()
        assertTrue("setup: the read did not end", within60s { vm.attempt!!.join() })
        assertEquals("a 101st page was requested", (0 until 100).map { target(it * 500) }, g.requests.toList())
        until(vm, "fifty thousand rows were not a bounded error") { it.body == ReaderBody.TooLarge }
        assertEquals("the reader wrote to Room", setup, dump(g.db))
    }

    @Test
    fun aTipChangeEndsTheReadWithoutOutput() = runBlocking<Unit> {
        g.route(target(0), messages(rows(500)))
        g.route(target(500), messages(rows(500, from = 501), sessionId = "tip-g"))
        g.route(target(1000), messages(rows(1, from = 1001)))
        val vm = vm()
        assertTrue("setup: the read did not end", joinWithin10s(vm.attempt!!))
        val ended = until(vm, "setup: the read never ended") { it.body != ReaderBody.Loading }
        assertEquals("a tip change did not end the read", ReaderUiState("Backup notes", ReaderBody.Failed(ReadFailure.CHANGED)), ended)
        assertFalse("a tip change withdrew the offer, so Retry is not offered", refF.lease.retired)
        assertEquals("a tip change read on", listOf(target(0), target(500)), g.requests.toList())
        assertEquals("the reader wrote to Room", setup, dump(g.db))
    }

    @Test
    fun theBudgetIsTheWholeRead() = runBlocking<Unit> {
        val first = messages(rows(500))
        val budget = first.toByteArray().size + 1_000L
        g.route(target(0), first)
        g.route(target(500), messages((501..510).map { row(it, "y".repeat(2_000)) }))
        val result = readOther(refF, ReadTag(1, refF.lease, ReadLife()), g.idx.admission, reads, Dispatchers.Default, budget = budget)
        assertEquals("the budget was not the whole read", ReaderBody.TooLarge, result)
        assertEquals("the second page was not requested", listOf(target(0), target(500)), g.requests.toList())
        val second = counted[target(500)]?.get() ?: throw AssertionError("setup: no byte counter for the second page")
        assertTrue("the second page was read past the budget left", second <= 1_001 + 8_192)
        assertTrue("the second page was not read up to the budget left", second >= 1_001)
        assertEquals("the reader wrote to Room", setup, dump(g.db))
    }

    @Test
    fun duplicateItemKeysAreRefused() = runBlocking<Unit> {
        g.route(target(0), messages(listOf(row(7), row(7))))
        val vm = vm()
        assertTrue("setup: the read did not end", joinWithin10s(vm.attempt!!))
        val ended = until(vm, "setup: the read never ended") { it.body != ReaderBody.Loading }
        assertEquals("duplicate item keys were shown", ReaderBody.Failed(ReadFailure.SERVER), ended.body)
        assertEquals("the reader wrote to Room", setup, dump(g.db))
    }

    @Test
    fun errorsMapAndNeverRetry() = runBlocking<Unit> {
        // One recorded request is one client attempt: this client never retries a failed connection.
        val noRetry = HermesApi(g.url, "secret-key", HermesApi.defaultClient().newBuilder().retryOnConnectionFailure(false).build())
        val source = ApiOtherReads(noRetry, g.idx.issuer)
        for (reason in listOf(ReadFailure.KEY_REJECTED, ReadFailure.GONE, ReadFailure.SERVER, ReadFailure.UNREACHABLE)) {
            g.routes[target(0)] = {
                when (reason) {
                    ReadFailure.KEY_REJECTED -> MockResponse.Builder().code(401).build()
                    ReadFailure.GONE -> MockResponse.Builder().code(404).build()
                    ReadFailure.SERVER -> MockResponse.Builder().code(500).build()
                    else -> MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                }
            }
            g.requests.clear()
            val vm = vm(source = source)
            assertTrue("setup: the read did not end", joinWithin10s(vm.attempt!!))
            val ended = until(vm, "setup: the read never ended") { it.body != ReaderBody.Loading }
            assertEquals("an error did not map to $reason", ReaderBody.Failed(reason), ended.body)
            assertEquals("an error was retried", listOf(target(0)), g.requests.toList())
            quiet300ms()
            assertEquals("an error was retried", listOf(target(0)), g.requests.toList())
        }
        assertEquals("the reader wrote to Room", setup, dump(g.db))
    }

    @Test
    fun aLoadedPageIsClearedOffline() = runBlocking<Unit> {
        g.route(target(0), messages(rows(3)))
        val vm = vm()
        assertTrue("setup: the read did not end", joinWithin10s(vm.attempt!!))
        until(vm, "setup: the page never showed") { it.body is ReaderBody.Shown }
        online.value = false
        val offline = within10s { vm.state.first { it.title == "" && it.body == ReaderBody.Offline } }
        assertTrue("an offline page did not show Offline", offline)
        vm.retry()
        assertEquals("an offline page read again", listOf(target(0)), g.requests.toList())
        online.value = true
        quiet300ms()
        assertEquals("a reconnect read the transcript again", listOf(target(0)) to ReaderBody.Offline, g.requests.toList() to vm.state.value.body)
        assertEquals("the reader wrote to Room", setup, dump(g.db))
    }

    @Test
    fun aHeldPageIsClearedOffline() = runBlocking<Unit> {
        val hold = hold()
        g.routes[target(0)] = hold.answer { jsonResponse(messages(rows(500))) }
        g.route(target(500), messages(rows(1, from = 501)))
        val vm = vm()
        val seen = CopyOnWriteArrayList<ReaderUiState>()
        val collector = record(vm, seen)
        var heldAttempt: Job? = null
        withCleanup({
            assertTrue("setup: the first page was never requested", hold.awaitEntered())
            val attempt = vm.attempt!!
            heldAttempt = attempt
            online.value = false
            assertTrue("an offline page did not show Offline", within10s { vm.state.first { it.body == ReaderBody.Offline } })
            // Observed while the route's 10 s hold is still active, so the hold cannot end the attempt first.
            assertTrue("an offline page kept its request open", withContext(Dispatchers.Default) { withTimeoutOrNull(5_000) { attempt.join(); true } } == true)
            hold.release()
            hold.assertFinished()
            assertEquals("an offline page read on", listOf(target(0)), g.requests.toList())
            assertTrue("an offline page showed its transcript", seen.none { it.body is ReaderBody.Shown } && vm.state.value.body !is ReaderBody.Shown)
            assertEquals("the reader wrote to Room", setup, dump(g.db))
        }) {
            hold.release()
            withCleanup({
                heldAttempt?.let { job ->
                    withCleanup({ hold.assertFinished() }) {
                        assertTrue("setup: the held attempt did not end", joinWithin10s(job))
                    }
                }
            }) { stop(collector, "the state collector") }
        }
    }

    @Test
    fun anOfflineOpenReadsNothing() = runBlocking<Unit> {
        g.route(target(0), messages(rows(3)))
        online.value = false
        val vm = vm()
        until(vm, "an offline open did not show Offline") { it.body == ReaderBody.Offline }
        quiet300ms()
        assertEquals("an offline open read", emptyList<String>(), g.requests.toList())
        assertEquals("the reader wrote to Room", setup, dump(g.db))
    }

    @Test
    fun aHeldPageAcrossASwitchShowsNothing() = runBlocking<Unit> {
        val hold = hold()
        g.routes[target(0)] = hold.answer { jsonResponse(messages(rows(500))) }
        g.route(target(500), messages(rows(1, from = 501)))
        val vm = vm()
        val seen = CopyOnWriteArrayList<ReaderUiState>()
        val collector = record(vm, seen)
        withCleanup({
            assertTrue("setup: the first page was never requested", hold.awaitEntered())
            g.idx.close()
            store.clear()
            hold.release()
            hold.assertFinished()
            assertTrue("setup: the cleared view model's attempt did not end", joinWithin10s(vm.attempt!!))
            assertEquals("a switched page read on", listOf(target(0)), g.requests.toList())
            assertTrue("a switched page showed its transcript", seen.none { it.body is ReaderBody.Shown } && vm.state.value.body !is ReaderBody.Shown)
            assertEquals("the reader wrote to Room", setup, dump(g.db))
        }) {
            hold.release()
            stop(collector, "the state collector")
        }
    }

    @Test
    fun aHeldPageAcrossACloseWithoutClearingShowsNothing() = runBlocking<Unit> {
        val hold = hold()
        g.routes[target(0)] = hold.answer { jsonResponse(messages(rows(500))) }
        g.route(target(500), messages(rows(1, from = 501)))
        val vm = vm()
        withCleanup({
            assertTrue("setup: the first page was never requested", hold.awaitEntered())
            g.idx.close()
            hold.release()
            hold.assertFinished()
            assertTrue("setup: the attempt did not end", joinWithin10s(vm.attempt!!))
            until(vm, "a closed graph's page was not withdrawn") { it.title == "" && it.body == ReaderBody.Withdrawn }
            assertEquals("a closed graph's page read on", listOf(target(0)), g.requests.toList())
            assertEquals("the reader wrote to Room", setup, dump(g.db))
        }) { hold.release() }
    }

    @Test
    fun aDisappearanceWhileHeldPublishesNothing() = runBlocking<Unit> {
        val mapping = CountingDispatcher()
        val hold = hold()
        g.routes[target(0)] = hold.answer { jsonResponse(messages(rows(3))) }
        val vm = vm(mapping = mapping)
        withCleanup({
            assertTrue("setup: the first page was never requested", hold.awaitEntered())
            g.route(L0, page(listOf(ownRow)))
            g.repo.refreshSessions()
            hold.release()
            hold.assertFinished()
            assertTrue("setup: the attempt did not end", joinWithin10s(vm.attempt!!))
            until(vm, "a disappeared offer was not withdrawn") { it.title == "" && it.body == ReaderBody.Withdrawn }
            assertEquals("a disappeared offer read on", listOf(target(0), L0), g.requests.toList())
            assertEquals("bytes read under a lost admission were mapped", 0, mapping.count.get())
            assertEquals("the reader wrote to Room", setup, dump(g.db))
        }) { hold.release() }
    }

    @Test
    fun aConflictWhileOpenDropsTheShownItems() = runBlocking<Unit> {
        g.route(target(0), messages(rows(3)))
        val vm = vm()
        assertTrue("setup: the read did not end", joinWithin10s(vm.attempt!!))
        until(vm, "setup: the page never showed") { it.body is ReaderBody.Shown }
        val disputed = listOf(listRow("tip-f", title = "Backup notes", root = "R1"), listRow("tip-f", title = "Backup notes", root = "R2"))
        g.route(L0, page(listOf(ownRow) + disputed))
        g.repo.refreshSessions()
        until(vm, "a disputed offer kept its transcript") { it.title == "" && it.body == ReaderBody.Withdrawn }
        quiet300ms()
        assertEquals("a disputed offer read again", listOf(target(0), L0), g.requests.toList())
        assertEquals("the reader wrote to Room", setup, dump(g.db))
    }

    @Test
    fun sameIdDifferentGraph() = runBlocking<Unit> {
        val b = graph()
        val hostB = scope.launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { b.idx.host(MutableStateFlow(true)) }
        withCleanup({
            b.route(L0, page(listOf(tipRow)))
            b.repo.refreshSessions()
            assertNotSame("setup: graph B did not offer a tip-f of its own", refF, withContext(Dispatchers.Default) { entry(b.idx, "tip-f") }.ref)
            b.requests.clear()
            val vm = vm(admission = b.idx.admission, source = ApiOtherReads(b.api, b.idx.issuer))
            until(vm, "another graph admitted an old handle") { it.title == "" && it.body == ReaderBody.Withdrawn }
            quiet300ms()
            assertEquals("an old handle made a request to another graph", emptyList<String>(), b.requests.toList())
            assertEquals("the reader wrote to Room", setup, dump(g.db))
        }) { stop(hostB, "graph B's host") }
    }

    @Test
    fun aSupersededAttemptPublishesNothing() = runBlocking<Unit> {
        val hold = hold()
        val held = hold.answer { jsonResponse(messages(listOf(row(1, "old")))) }
        val calls = AtomicInteger()
        // Each request is served on its own connection: attempt 1's is held, attempt 2's answers at once.
        g.routes[target(0)] = { request -> if (calls.incrementAndGet() == 1) held(request) else jsonResponse(messages(listOf(row(1, "new")))) }
        val vm = vm()
        val seen = CopyOnWriteArrayList<ReaderUiState>()
        val collector = record(vm, seen)
        withCleanup({
            assertTrue("setup: attempt 1 never requested its page", hold.awaitEntered())
            val first = vm.attempt!!
            vm.retry()
            assertTrue("setup: attempt 2 did not end", joinWithin10s(vm.attempt!!))
            hold.release()
            hold.assertFinished()
            withContext(Dispatchers.Default) { withTimeout(10_000) { first.join() } }
            quiet300ms()
            assertTrue("a superseded attempt published", seen.none { texts(it.body) == listOf("old") })
            assertEquals("the newer attempt is not shown", listOf("new"), texts(vm.state.value.body))
            assertEquals("the reader wrote to Room", setup, dump(g.db))
        }) {
            hold.release()
            stop(collector, "the state collector")
        }
    }

    @Test
    fun reopenShowsNewlyAppendedText() = runBlocking<Unit> {
        g.route(target(0), messages(listOf(row(1, "one"))))
        val first = vm()
        assertTrue("setup: the first read did not end", joinWithin10s(first.attempt!!))
        val one = until(first, "the first open was not shown") { it.body is ReaderBody.Shown }
        assertEquals("the first open was not shown", listOf("one"), texts(one.body))
        store.clear()
        g.route(L0, page(listOf(ownRow, tipRow)))
        g.repo.refreshSessions()
        quiet300ms()
        assertEquals("a refresh read the transcript", listOf(target(0), L0), g.requests.toList())
        g.route(target(0), messages(listOf(row(1, "one"), row(2, "two"))))
        val second = vm()
        assertTrue("setup: the second read did not end", joinWithin10s(second.attempt!!))
        val both = until(second, "a reopen did not show the appended text") { it.body is ReaderBody.Shown }
        assertEquals("a reopen did not show the appended text", listOf("one", "two"), texts(both.body))
        assertEquals("a reopen made other requests", listOf(target(0), L0, target(0)), g.requests.toList())
        assertEquals("the reader wrote to Room", setup, dump(g.db))
    }

    @Test
    fun mappingRunsOffMain() = runBlocking<Unit> {
        val mapping = CountingDispatcher()
        g.route(target(0), messages(rows(3)))
        val vm = vm(mapping = mapping)
        assertTrue("setup: the read did not end", joinWithin10s(vm.attempt!!))
        until(vm, "setup: the page never showed") { it.body is ReaderBody.Shown }
        assertTrue("the mapping context was never used", mapping.count.get() >= 1)
        assertEquals("mapping ran on the main looper", 0, mapping.onMain.get())
        assertEquals("the reader wrote to Room", setup, dump(g.db))
    }

    @Test
    fun aHeldReaderPageBlocksNoOwnWrite() = runBlocking<Unit> {
        val hold = hold()
        g.routes[target(0)] = hold.answer { jsonResponse(messages(rows(3))) }
        val patches = CopyOnWriteArrayList<String>()
        g.routes["PATCH /api/sessions/apofis-a"] = { request ->
            patches += request.body?.utf8().orEmpty()
            jsonResponse(envelope(listRow("apofis-a", source = "api_server", title = "Garden plans 2")))
        }
        val renamed = setup + ("SessionEntity" to setup.getValue("SessionEntity").map { line ->
            if (line.startsWith("key=apofis-a|")) line.replace("|title=Garden plans|", "|title=Garden plans 2|") else line
        }.sorted())
        assertEquals("setup: the expected rename changes not exactly one row", 1, (renamed.getValue("SessionEntity") - setup.getValue("SessionEntity").toSet()).size)
        val vm = vm()
        withCleanup({
            assertTrue("setup: the reader's page was never requested", hold.awaitEntered())
            assertTrue("an own write waited for the reader", within10s { g.repo.rename("apofis-a", "Garden plans 2") })
            assertEquals("an own write waited for the reader", 1, g.requests.count { it == "PATCH /api/sessions/apofis-a" })
            assertEquals("an own write waited for the reader", listOf("""{"title":"Garden plans 2"}"""), patches.toList())
            assertEquals("an own write waited for the reader", "Garden plans 2", g.db.sessionDao().get("apofis-a")?.title)
            hold.release()
            hold.assertFinished()
            assertTrue("setup: the reader's attempt did not end", joinWithin10s(vm.attempt!!))
            assertEquals("the reader wrote to Room", renamed, dump(g.db))
        }) { hold.release() }
    }

    @Test
    fun aContinuedChatIsRefusedOnEveryOpen() = runBlocking<Unit> {
        val hold = hold()
        val held = hold.answer { jsonResponse(messages(rows(1), sessionId = "tip-f-cont")) }
        val calls = AtomicInteger()
        // The first GET answers at once; the retried one is held until its Loading has been seen.
        g.routes[target(0)] = { request -> if (calls.incrementAndGet() == 1) jsonResponse(messages(rows(1), sessionId = "tip-f-cont")) else held(request) }
        val vm = vm()
        var heldAttempt: Job? = null
        withCleanup({
            assertTrue("setup: the read did not end", joinWithin10s(vm.attempt!!))
            val first = until(vm, "setup: the read never ended") { it.body != ReaderBody.Loading }
            assertEquals("a resolved id was shown", ReaderBody.Failed(ReadFailure.CHANGED), first.body)
            assertEquals("the reader followed a resolved id", listOf(target(0)), g.requests.toList())
            val firstAttempt = vm.attempt!!
            vm.retry()
            val retried = vm.attempt!!
            assertNotSame("a retry reused the old attempt", firstAttempt, retried)
            assertTrue("setup: the retried page was never requested", hold.awaitEntered())
            heldAttempt = retried
            assertEquals("a retry kept the old failure", ReaderBody.Loading, vm.state.value.body)
            assertFalse("setup: the retried read ended while held", retried.isCompleted)
            hold.release()
            hold.assertFinished()
            assertTrue("setup: the retried read did not end", joinWithin10s(retried))
            val again = until(vm, "setup: the retried read never ended") { it.body != ReaderBody.Loading }
            assertEquals("a resolved id was shown", ReaderBody.Failed(ReadFailure.CHANGED), again.body)
            assertEquals("the reader followed a resolved id", listOf(target(0), target(0)), g.requests.toList())
            quiet300ms()
            assertEquals("a refused chat was read again", listOf(target(0), target(0)), g.requests.toList())
            assertEquals("the reader wrote to Room", setup, dump(g.db))
        }) {
            hold.release()
            heldAttempt?.let { job ->
                withCleanup({ hold.assertFinished() }) {
                    assertTrue("setup: the retried read did not end", joinWithin10s(job))
                }
            }
        }
    }

    @Test
    fun aClaimCommittedBeforeOpenIsNeverRead() = runBlocking<Unit> {
        g.route(target(0), messages(rows(3)))
        val latest = MutableStateFlow<List<OtherEntry>>(emptyList())
        val collector = launch(Dispatchers.Default + g.drawer(), start = CoroutineStart.UNDISPATCHED) { g.idx.shown(flowOf(true)).collect { latest.value = it } }
        withCleanup({
            val expected = setup + ("SessionEntity" to (setup.getValue("SessionEntity") + claimRow("tip-f")).sorted())
            assertTrue("setup: the collector never held the offer", within10s { latest.first { rows -> rows.any { it.ref === refF } } })
            val readsBefore = g.afterFirstDrawerRead()
            insertClaim("tip-f")
            quiet300ms()
            assertTrue("setup: the notification was parked", latest.value.any { it.ref === refF } && !refF.lease.retired)
            val vm = vm()
            assertTrue("setup: the initial attempt did not end", joinWithin10s(vm.attempt!!))
            assertEquals("setup: an own-claims read ran after the raw write", readsBefore, g.ownReads.get())
            quiet300ms()
            assertEquals("a claim committed before the open was read", emptyList<String>(), g.requests.toList())
            until(vm, "a claim committed before the open was not withdrawn") { it.body == ReaderBody.Withdrawn }
            assertEquals("setup: an own-claims read ran after the raw write", readsBefore, g.ownReads.get())
            assertEquals("the reader wrote to Room", expected, dump(g.db))
        }) { stop(collector, "the collector") }
    }

    @Test
    fun aDisjointClaimStillReads() = runBlocking<Unit> {
        g.route(target(0), messages(rows(3)))
        val latest = MutableStateFlow<List<OtherEntry>>(emptyList())
        val collector = launch(Dispatchers.Default + g.drawer(), start = CoroutineStart.UNDISPATCHED) { g.idx.shown(flowOf(true)).collect { latest.value = it } }
        withCleanup({
            val expected = setup + ("SessionEntity" to (setup.getValue("SessionEntity") + claimRow("x_9")).sorted())
            assertTrue("setup: the collector never held the offer", within10s { latest.first { rows -> rows.any { it.ref === refF } } })
            val readsBefore = g.afterFirstDrawerRead()
            insertClaim("x_9")
            quiet300ms()
            assertTrue("setup: the notification was parked", latest.value.any { it.ref === refF } && !refF.lease.retired)
            val vm = vm()
            assertTrue("setup: the read did not end", joinWithin10s(vm.attempt!!))
            assertEquals("setup: an own-claims read ran after the raw write", readsBefore, g.ownReads.get())
            until(vm, "a disjoint claim stopped the read") { it.body is ReaderBody.Shown }
            assertEquals("a disjoint claim stopped the read", listOf(target(0)), g.requests.toList())
            assertEquals("setup: an own-claims read ran after the raw write", readsBefore, g.ownReads.get())
            assertEquals("the reader wrote to Room", expected, dump(g.db))
        }) { stop(collector, "the collector") }
    }

    @Test
    fun aClaimCommittedWhileAFullPageIsHeldStopsTheRead() = runBlocking<Unit> {
        val hold = hold()
        g.routes[target(0)] = hold.answer { jsonResponse(messages(rows(500))) }
        g.route(target(500), messages(rows(1, from = 501)))
        val latest = MutableStateFlow<List<OtherEntry>>(emptyList())
        val collector = launch(Dispatchers.Default + g.drawer(), start = CoroutineStart.UNDISPATCHED) { g.idx.shown(flowOf(true)).collect { latest.value = it } }
        val seen = CopyOnWriteArrayList<ReaderUiState>()
        var recorder: Job? = null
        withCleanup({
            val expected = setup + ("SessionEntity" to (setup.getValue("SessionEntity") + claimRow("tip-f")).sorted())
            assertTrue("setup: the collector never held the offer", within10s { latest.first { rows -> rows.any { it.ref === refF } } })
            val vm = vm()
            recorder = record(vm, seen)
            assertTrue("setup: the first page was never requested", hold.awaitEntered())
            val readsBefore = g.afterFirstDrawerRead()
            insertClaim("tip-f")
            quiet300ms()
            assertTrue("setup: the notification was parked", latest.value.any { it.ref === refF } && !refF.lease.retired)
            hold.release()
            hold.assertFinished()
            assertTrue("setup: the attempt did not end", joinWithin10s(vm.attempt!!))
            assertEquals("setup: an own-claims read ran after the raw write", readsBefore, g.ownReads.get())
            assertEquals("a claim committed while held read on", listOf(target(0)), g.requests.toList())
            until(vm, "a claim committed while held was not withdrawn") { it.body == ReaderBody.Withdrawn }
            assertTrue("a claim committed while held showed its transcript", seen.none { it.body is ReaderBody.Shown } && vm.state.value.body !is ReaderBody.Shown)
            assertEquals("setup: an own-claims read ran after the raw write", readsBefore, g.ownReads.get())
            assertEquals("the reader wrote to Room", expected, dump(g.db))
        }) {
            hold.release()
            recorder?.let { stop(it, "the state collector") }
            stop(collector, "the collector")
        }
    }

    @Test
    fun aClaimCommittedWhileAShortPageIsHeldMapsNothing() = runBlocking<Unit> {
        val mapping = CountingDispatcher()
        val hold = hold()
        g.routes[target(0)] = hold.answer { jsonResponse(messages(rows(3))) }
        val latest = MutableStateFlow<List<OtherEntry>>(emptyList())
        val collector = launch(Dispatchers.Default + g.drawer(), start = CoroutineStart.UNDISPATCHED) { g.idx.shown(flowOf(true)).collect { latest.value = it } }
        withCleanup({
            val expected = setup + ("SessionEntity" to (setup.getValue("SessionEntity") + claimRow("tip-f")).sorted())
            assertTrue("setup: the collector never held the offer", within10s { latest.first { rows -> rows.any { it.ref === refF } } })
            val vm = vm(mapping = mapping)
            assertTrue("setup: the first page was never requested", hold.awaitEntered())
            val readsBefore = g.afterFirstDrawerRead()
            insertClaim("tip-f")
            quiet300ms()
            assertTrue("setup: the notification was parked", latest.value.any { it.ref === refF } && !refF.lease.retired)
            hold.release()
            hold.assertFinished()
            assertTrue("setup: the held attempt did not end", joinWithin10s(vm.attempt!!))
            assertEquals("setup: an own-claims read ran after the raw write", readsBefore, g.ownReads.get())
            assertEquals("mapped after a denial", 0, mapping.count.get())
            until(vm, "a claim committed while held was not withdrawn") { it.body == ReaderBody.Withdrawn }
            assertEquals("setup: an own-claims read ran after the raw write", readsBefore, g.ownReads.get())
            assertEquals("the reader wrote to Room", expected, dump(g.db))
        }) {
            hold.release()
            stop(collector, "the collector")
        }
    }

    @Test
    fun aDelayedFirstSampleHoldsBackTheRawWrite() = runBlocking<Unit> {
        val latest = MutableStateFlow<List<OtherEntry>>(emptyList())
        // Started only once the write is waiting: its host's first own-claims read is delayed on purpose.
        val collector = launch(Dispatchers.Default + g.drawer(), start = CoroutineStart.LAZY) { g.idx.shown(flowOf(true)).collect { latest.value = it } }
        val waiting = CountDownLatch(1)
        val write = async(Dispatchers.Default) {
            val readsBefore = g.afterFirstDrawerRead(waiting)
            insertClaim("tip-f")
            readsBefore
        }
        withCleanup({
            val expected = setup + ("SessionEntity" to (setup.getValue("SessionEntity") + claimRow("tip-f")).sorted())
            assertTrue("setup: the write did not reach the first sample wait", withContext(Dispatchers.IO) { waiting.await(10, TimeUnit.SECONDS) })
            quiet300ms()
            assertFalse("the raw write ran before the delayed first sample", write.isCompleted)
            assertEquals("the raw write ran before the delayed first sample", setup, dump(g.db))
            collector.start()
            var readsBefore = -1
            assertTrue("setup: the write behind the first sample never ran", within10s { readsBefore = write.await() })
            assertTrue("setup: the collector never held the offer", within10s { latest.first { rows -> rows.any { it.ref === refF } } })
            quiet300ms()
            assertTrue("a delayed first sample read the raw write", latest.value.any { it.ref === refF } && !refF.lease.retired)
            assertEquals("setup: an own-claims read ran after the raw write", readsBefore, g.ownReads.get())
            assertEquals("the reader wrote to Room", expected, dump(g.db))
        }) {
            withCleanup({ stop(write, "the pending write") }) { stop(collector, "the collector") }
        }
    }

    @Test
    fun anOwnClaimsReadAfterTheRawWriteIsCounted() = runBlocking<Unit> {
        val expected = setup + ("SessionEntity" to (setup.getValue("SessionEntity") + claimRow("tip-f")).sorted())
        val readsBefore = g.queuedReads()
        insertClaim("tip-f")
        val latest = MutableStateFlow<List<OtherEntry>>(emptyList())
        // Attached only after the write: its first own-claims read comes after it, as a late sample would.
        val collector = launch(Dispatchers.Default + g.drawer(), start = CoroutineStart.UNDISPATCHED) { g.idx.shown(flowOf(true)).collect { latest.value = it } }
        withCleanup({
            val traced = g.afterFirstDrawerRead()
            assertTrue("setup: the late first sample did not withdraw the claimed offer", within10s { g.idx.admission.watch(refF).first { it == null } })
            assertTrue("setup: the late sample left the lease live", refF.lease.retired)
            assertTrue("an own-claims read after the raw write was not counted", traced > readsBefore)
            assertEquals("the reader wrote to Room", expected, dump(g.db))
        }) { stop(collector, "the collector") }
    }

    @Test
    fun aClaimCommittedWhileAChangedTipIsHeldIsWithdrawn() = runBlocking<Unit> {
        val hold = hold()
        g.routes[target(0)] = hold.answer { jsonResponse(messages(rows(3), sessionId = "tip-g")) }
        val latest = MutableStateFlow<List<OtherEntry>>(emptyList())
        val collector = launch(Dispatchers.Default + g.drawer(), start = CoroutineStart.UNDISPATCHED) { g.idx.shown(flowOf(true)).collect { latest.value = it } }
        val seen = CopyOnWriteArrayList<ReaderUiState>()
        var recorder: Job? = null
        withCleanup({
            val expected = setup + ("SessionEntity" to (setup.getValue("SessionEntity") + claimRow("tip-f")).sorted())
            assertTrue("setup: the collector never held the offer", within10s { latest.first { rows -> rows.any { it.ref === refF } } })
            val vm = vm()
            recorder = record(vm, seen)
            assertTrue("setup: the first page was never requested", hold.awaitEntered())
            val readsBefore = g.afterFirstDrawerRead()
            insertClaim("tip-f")
            quiet300ms()
            assertTrue("setup: the notification was parked", latest.value.any { it.ref === refF } && !refF.lease.retired)
            hold.release()
            hold.assertFinished()
            assertTrue("setup: the held attempt did not end", joinWithin10s(vm.attempt!!))
            assertEquals("setup: an own-claims read ran after the raw write", readsBefore, g.ownReads.get())
            until(vm, "a changed tip under a claim was not withdrawn") { it.title == "" && it.body == ReaderBody.Withdrawn }
            assertTrue("a changed tip under a claim showed its error", seen.none { it.body is ReaderBody.Failed } && vm.state.value.body !is ReaderBody.Failed)
            assertEquals("a changed tip under a claim read on", listOf(target(0)), g.requests.toList())
            assertEquals("setup: an own-claims read ran after the raw write", readsBefore, g.ownReads.get())
            assertEquals("the reader wrote to Room", expected, dump(g.db))
        }) {
            hold.release()
            recorder?.let { stop(it, "the state collector") }
            stop(collector, "the collector")
        }
    }

    @Test
    fun aDisjointClaimKeepsAChangedTipError() = runBlocking<Unit> {
        val hold = hold()
        g.routes[target(0)] = hold.answer { jsonResponse(messages(rows(3), sessionId = "tip-g")) }
        val latest = MutableStateFlow<List<OtherEntry>>(emptyList())
        val collector = launch(Dispatchers.Default + g.drawer(), start = CoroutineStart.UNDISPATCHED) { g.idx.shown(flowOf(true)).collect { latest.value = it } }
        withCleanup({
            val expected = setup + ("SessionEntity" to (setup.getValue("SessionEntity") + claimRow("x_9")).sorted())
            assertTrue("setup: the collector never held the offer", within10s { latest.first { rows -> rows.any { it.ref === refF } } })
            val vm = vm()
            assertTrue("setup: the first page was never requested", hold.awaitEntered())
            val readsBefore = g.afterFirstDrawerRead()
            insertClaim("x_9")
            quiet300ms()
            assertTrue("setup: the notification was parked", latest.value.any { it.ref === refF } && !refF.lease.retired)
            hold.release()
            hold.assertFinished()
            assertTrue("setup: the held attempt did not end", joinWithin10s(vm.attempt!!))
            assertEquals("setup: an own-claims read ran after the raw write", readsBefore, g.ownReads.get())
            val ended = until(vm, "a disjoint claim lost a changed tip's error") { it.body != ReaderBody.Loading }
            assertEquals("a disjoint claim lost a changed tip's error", ReaderUiState("Backup notes", ReaderBody.Failed(ReadFailure.CHANGED)), ended)
            assertFalse("a disjoint claim withdrew the offer", refF.lease.retired)
            assertEquals("a disjoint claim read on", listOf(target(0)), g.requests.toList())
            assertEquals("setup: an own-claims read ran after the raw write", readsBefore, g.ownReads.get())
            assertEquals("the reader wrote to Room", expected, dump(g.db))
        }) {
            hold.release()
            stop(collector, "the collector")
        }
    }

    @Test
    fun aClaimCommittedWhileDuplicateKeysAreMappedIsWithdrawn() = runBlocking<Unit> {
        val mapping = HeldMapping()
        g.route(target(0), messages(listOf(row(7), row(7))))
        val latest = MutableStateFlow<List<OtherEntry>>(emptyList())
        val collector = launch(Dispatchers.Default + g.drawer(), start = CoroutineStart.UNDISPATCHED) { g.idx.shown(flowOf(true)).collect { latest.value = it } }
        val seen = CopyOnWriteArrayList<ReaderUiState>()
        var recorder: Job? = null
        withCleanup({
            val expected = setup + ("SessionEntity" to (setup.getValue("SessionEntity") + claimRow("tip-f")).sorted())
            assertTrue("setup: the collector never held the offer", within10s { latest.first { rows -> rows.any { it.ref === refF } } })
            val vm = vm(mapping = mapping)
            recorder = record(vm, seen)
            assertTrue("setup: the mapping never started", mapping.awaitEntered())
            val readsBefore = g.afterFirstDrawerRead()
            insertClaim("tip-f")
            quiet300ms()
            assertTrue("setup: the notification was parked", latest.value.any { it.ref === refF } && !refF.lease.retired)
            mapping.release()
            mapping.assertFinished()
            assertTrue("setup: the attempt did not end", joinWithin10s(vm.attempt!!))
            assertEquals("setup: an own-claims read ran after the raw write", readsBefore, g.ownReads.get())
            until(vm, "a claim committed during mapping was not withdrawn") { it.title == "" && it.body == ReaderBody.Withdrawn }
            assertTrue("a claim committed during mapping showed its error", seen.none { it.body is ReaderBody.Failed } && vm.state.value.body !is ReaderBody.Failed)
            assertEquals("a claim committed during mapping read on", listOf(target(0)), g.requests.toList())
            assertEquals("setup: an own-claims read ran after the raw write", readsBefore, g.ownReads.get())
            assertEquals("the reader wrote to Room", expected, dump(g.db))
        }) {
            mapping.release()
            recorder?.let { stop(it, "the state collector") }
            stop(collector, "the collector")
        }
    }

    @Test
    fun aDisjointClaimKeepsTheDuplicateKeyError() = runBlocking<Unit> {
        val mapping = HeldMapping()
        g.route(target(0), messages(listOf(row(7), row(7))))
        val latest = MutableStateFlow<List<OtherEntry>>(emptyList())
        val collector = launch(Dispatchers.Default + g.drawer(), start = CoroutineStart.UNDISPATCHED) { g.idx.shown(flowOf(true)).collect { latest.value = it } }
        withCleanup({
            val expected = setup + ("SessionEntity" to (setup.getValue("SessionEntity") + claimRow("x_9")).sorted())
            assertTrue("setup: the collector never held the offer", within10s { latest.first { rows -> rows.any { it.ref === refF } } })
            val vm = vm(mapping = mapping)
            assertTrue("setup: the mapping never started", mapping.awaitEntered())
            val readsBefore = g.afterFirstDrawerRead()
            insertClaim("x_9")
            quiet300ms()
            assertTrue("setup: the notification was parked", latest.value.any { it.ref === refF } && !refF.lease.retired)
            mapping.release()
            mapping.assertFinished()
            assertTrue("setup: the attempt did not end", joinWithin10s(vm.attempt!!))
            assertEquals("setup: an own-claims read ran after the raw write", readsBefore, g.ownReads.get())
            val ended = until(vm, "a disjoint claim lost the duplicate key error") { it.body != ReaderBody.Loading }
            assertEquals("a disjoint claim lost the duplicate key error", ReaderUiState("Backup notes", ReaderBody.Failed(ReadFailure.SERVER)), ended)
            assertFalse("a disjoint claim withdrew the offer", refF.lease.retired)
            assertEquals("a disjoint claim read on", listOf(target(0)), g.requests.toList())
            assertEquals("setup: an own-claims read ran after the raw write", readsBefore, g.ownReads.get())
            assertEquals("the reader wrote to Room", expected, dump(g.db))
        }) {
            mapping.release()
            stop(collector, "the collector")
        }
    }

    @Test
    fun aHeldPageOmittedAndReofferedShowsNothing() = runBlocking<Unit> {
        val main = StandardTestDispatcher()
        Dispatchers.setMain(main)
        val hold = hold()
        val entered = AtomicBoolean(false)
        val held = hold.answer { jsonResponse(messages(rows(500))) }
        g.routes[target(0)] = { request ->
            entered.set(true)
            held(request)
        }
        g.route(target(500), messages(rows(1, from = 501)))
        val vm = vm()
        val seen = CopyOnWriteArrayList<ReaderUiState>()
        val collector = record(vm, seen)
        withCleanup({
            runMain(main, "setup: page 1 was never held") { entered.get() }
            // Main is not run inside this block, so no collector of the view model runs between the two publications.
            withContext(Dispatchers.Default) {
                g.route(L0, page(listOf(ownRow)))
                g.repo.refreshSessions()
                g.route(L0, page(listOf(ownRow, tipRow)))
                g.repo.refreshSessions()
            }
            hold.release()
            hold.assertFinished()
            val attempt = vm.attempt!!
            runMain(main, "setup: the held attempt never completed") { attempt.isCompleted }
            main.scheduler.runCurrent()
            assertEquals("a reoffer revived a held read", listOf(target(0), L0, L0), g.requests.toList())
            assertEquals("a reoffer revived a held read", ReaderBody.Withdrawn, vm.state.value.body)
            assertTrue("a reoffer revived a held read", seen.none { it.body is ReaderBody.Shown })
            assertNotSame("a reoffer kept the old handle", refF, withContext(Dispatchers.Default) { entry(g.idx, "tip-f") }.ref)
            assertEquals("the reader wrote to Room", setup, dump(g.db))
        }) {
            hold.release()
            stop(collector, "the state collector")
            store.clear()
            runMain(main, "teardown: the cleared view model's work did not drain") { vmJobs.all { it.isCompleted } }
        }
    }

    @Test
    fun aShownPageChangedSourceIsWithdrawn() = runBlocking<Unit> {
        g.route(target(0), messages(rows(3)))
        val vm = vm()
        assertTrue("setup: the read did not end", joinWithin10s(vm.attempt!!))
        until(vm, "setup: the page never showed") { it.body is ReaderBody.Shown }
        g.route(L0, page(listOf(ownRow, listRow("tip-f", source = "tui", title = "Backup notes"))))
        g.repo.refreshSessions()
        until(vm, "a changed source kept the transcript") { it.title == "" && it.body == ReaderBody.Withdrawn }
        quiet300ms()
        assertEquals("a changed source read again", listOf(target(0), L0), g.requests.toList())
        assertEquals("the reader wrote to Room", setup, dump(g.db))
    }

    @Test
    fun aMetadataOnlyRefreshKeepsTheShownPage() = runBlocking<Unit> {
        g.route(target(0), messages(rows(3)))
        val vm = vm()
        assertTrue("setup: the read did not end", joinWithin10s(vm.attempt!!))
        val before = until(vm, "setup: the page never showed") { it.body is ReaderBody.Shown }
        g.route(L0, page(listOf(ownRow, listRow("tip-f", title = "Backup notes 2", lastActive = 3.0))))
        g.repo.refreshSessions()
        val after = until(vm, "a metadata change withdrew the page") { it.title == "Backup notes 2" }
        assertSame("a metadata change withdrew the page", (before.body as ReaderBody.Shown).items, (after.body as? ReaderBody.Shown)?.items)
        quiet300ms()
        assertEquals("a metadata change withdrew the page", listOf(target(0), L0), g.requests.toList())
        assertEquals("the reader wrote to Room", setup, dump(g.db))
    }

    @Test
    fun aWithdrawalCancelsTheHeldAttempt() = runBlocking<Unit> {
        val hold = hold()
        g.routes[target(0)] = hold.answer { jsonResponse(messages(rows(500))) }
        g.route(target(500), messages(rows(1, from = 501)))
        val vm = vm()
        var heldAttempt: Job? = null
        withCleanup({
            assertTrue("setup: the first page was never requested", hold.awaitEntered())
            val attempt = vm.attempt!!
            heldAttempt = attempt
            g.route(L0, page(listOf(ownRow)))
            g.repo.refreshSessions()
            // Observed while the route's 10 s hold is still active, so the hold cannot end the attempt first.
            val joined = withContext(Dispatchers.Default) { withTimeoutOrNull(5_000) { attempt.join(); true } } == true
            assertTrue("a withdrawn page kept its request open", joined)
            vm.retry()
            quiet300ms()
            assertEquals("a withdrawn page read again", listOf(target(0), L0), g.requests.toList())
            assertEquals("the reader wrote to Room", setup, dump(g.db))
        }) {
            hold.release()
            hold.assertFinished()
            heldAttempt?.let { assertTrue("setup: the held attempt did not end", joinWithin10s(it)) }
        }
    }

    @Test
    fun aDeniedPageNeverReadsAgain() = runBlocking<Unit> {
        g.route(target(0), messages(rows(3)))
        assertTrue("setup: the host did not end", within10s { hostJob.cancelAndJoin() })
        val vm = vm()
        assertTrue("setup: the unserved open did not end", joinWithin10s(vm.attempt!!))
        until(vm, "setup: the unserved open was not denied") { it.title == "" && it.body == ReaderBody.Withdrawn }
        hostJob = scope.launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { g.idx.host(online) }
        assertTrue("setup: the denied offer was not retained", g.idx.admission.watch(refF).first() != null && !refF.lease.retired)
        val served = withContext(Dispatchers.Default) { withTimeoutOrNull(10_000) { g.idx.admission.confirm(refF, refF.lease) } }
        assertTrue("setup: the reattached host does not admit the offer", served == true)
        val denied = vm.attempt
        vm.retry()
        assertSame("a denied page started another attempt", denied, vm.attempt)
        quiet300ms()
        assertEquals("a denied page read again", emptyList<String>(), g.requests.toList())
        assertEquals("the reader wrote to Room", setup, dump(g.db))
    }

    @Test
    fun aNewPageReadsAnOfferAnEarlierPageWasDenied() = runBlocking<Unit> {
        g.route(target(0), messages(rows(3)))
        assertTrue("setup: the host did not end", within10s { hostJob.cancelAndJoin() })
        val denied = vm()
        assertTrue("setup: the unserved open did not end", joinWithin10s(denied.attempt!!))
        until(denied, "setup: the unserved open was not denied") { it.title == "" && it.body == ReaderBody.Withdrawn }
        hostJob = scope.launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { g.idx.host(online) }
        val reopened = vm()
        assertTrue("setup: the new page's read did not end", joinWithin10s(reopened.attempt!!))
        val shown = until(reopened, "a new page could not read a still offered chat") { it.body is ReaderBody.Shown }
        assertEquals("a new page could not read a still offered chat", "Backup notes" to 3, shown.title to (shown.body as ReaderBody.Shown).items.size)
        assertFalse("a denial retired the offer", refF.lease.retired)
        assertEquals("a new page made other requests", listOf(target(0)), g.requests.toList())
        assertEquals("the reader wrote to Room", setup, dump(g.db))
    }

    @Test
    fun anEndedPageLifetimePublishesNothing() = runBlocking<Unit> {
        val life = ReadLife()
        val hold = hold()
        g.routes[target(0)] = hold.answer { jsonResponse(messages(rows(3))) }
        val vm = vm(life = life)
        val seen = CopyOnWriteArrayList<ReaderUiState>()
        val collector = record(vm, seen)
        withCleanup({
            assertTrue("setup: the first page was never requested", hold.awaitEntered())
            life.end()
            hold.release()
            hold.assertFinished()
            assertTrue("setup: the attempt did not end", joinWithin10s(vm.attempt!!))
            quiet300ms()
            assertTrue("an ended page published", seen.none { it.body is ReaderBody.Shown } && vm.state.value.body !is ReaderBody.Shown)
            assertEquals("an ended page read on", listOf(target(0)), g.requests.toList())
            assertEquals("the reader wrote to Room", setup, dump(g.db))
        }) {
            hold.release()
            stop(collector, "the state collector")
        }
    }

    @Test
    fun anOpenPageLifetimePublishesItsPage() = runBlocking<Unit> {
        val hold = hold()
        g.routes[target(0)] = hold.answer { jsonResponse(messages(rows(3))) }
        val vm = vm()
        val seen = CopyOnWriteArrayList<ReaderUiState>()
        val collector = record(vm, seen)
        withCleanup({
            assertTrue("setup: the first page was never requested", hold.awaitEntered())
            hold.release()
            hold.assertFinished()
            assertTrue("setup: the attempt did not end", joinWithin10s(vm.attempt!!))
            quiet300ms()
            val shown = vm.state.value.body
            assertTrue("an open page's publication was not recorded", shown is ReaderBody.Shown && seen.any { it.body === shown })
            assertEquals("an open page read on", listOf(target(0)), g.requests.toList())
            assertEquals("the reader wrote to Room", setup, dump(g.db))
        }) {
            hold.release()
            stop(collector, "the state collector")
        }
    }

    @Test
    fun anEndedPageRequestsNoFurtherPage() = runBlocking<Unit> {
        val life = ReadLife()
        val hold = hold()
        g.routes[target(0)] = hold.answer { jsonResponse(messages(rows(500))) }
        g.route(target(500), messages(rows(1, from = 501))) // a valid second page: only the ended lifetime can stop it
        val vm = vm(life = life)
        val seen = CopyOnWriteArrayList<ReaderUiState>()
        val collector = record(vm, seen)
        withCleanup({
            assertTrue("setup: the first page was never requested", hold.awaitEntered())
            val ended = vm.attempt!!
            life.end()
            hold.release()
            hold.assertFinished()
            assertTrue("setup: the attempt did not end", joinWithin10s(ended))
            assertTrue("setup: the host ended", hostJob.isActive)
            assertFalse("setup: the lease ended", refF.lease.retired)
            assertEquals("an ended page requested another page", listOf(target(0)), g.requests.toList())
            vm.retry()
            assertSame("an ended page started another attempt", ended, vm.attempt)
            quiet300ms()
            assertEquals("an ended page read again", listOf(target(0)), g.requests.toList())
            assertTrue("an ended page showed its first page", seen.none { it.body is ReaderBody.Shown } && vm.state.value.body !is ReaderBody.Shown)
            assertEquals("the reader wrote to Room", setup, dump(g.db))
        }) {
            hold.release()
            stop(collector, "the state collector")
        }
    }

    @Test
    fun anOpenPageReadsOnAfterAHeldFullPage() = runBlocking<Unit> {
        val hold = hold()
        g.routes[target(0)] = hold.answer { jsonResponse(messages(rows(500))) }
        g.route(target(500), messages(rows(1, from = 501)))
        val vm = vm()
        withCleanup({
            assertTrue("setup: the first page was never requested", hold.awaitEntered())
            val attempt = vm.attempt!!
            hold.release()
            hold.assertFinished()
            assertTrue("setup: the attempt did not end", joinWithin10s(attempt))
            assertEquals("an open page did not read on", listOf(target(0), target(500)), g.requests.toList())
            val shown = until(vm, "an open page did not show its read") { it.body is ReaderBody.Shown }
            assertEquals("an open page did not show its read", 501, (shown.body as ReaderBody.Shown).items.size)
            assertEquals("the reader wrote to Room", setup, dump(g.db))
        }) { hold.release() }
    }

    @Test
    fun anObservedLossDeniesActionsBeforeTheRepaint() = runBlocking<Unit> {
        val queue = QueueMain()
        Dispatchers.setMain(queue)
        withCleanup({
            g.route(target(0), messages(rows(3)))
            val vmOnline = MutableStateFlow(true)
            val vm = vm(online = vmOnline)
            queue.drainUntil("setup: the page never showed") { vm.state.value.body is ReaderBody.Shown }
            val old = vm.state.value.body
            queue.runQueued("setup: the shown page's work did not drain")
            vmOnline.value = false
            assertEquals("setup: the loss woke more than the view model's collector", 1, queue.queued)
            assertTrue("setup: the view model's collector did not run", queue.runOne())
            assertSame("setup: the projection repainted before the check", old, vm.state.value.body)
            assertTrue("setup: the lease ended before the check", (old as ReaderBody.Shown).tag.live)
            assertEquals("the offline observer left its old body actionable", ReaderUiState("", ReaderBody.Withdrawn), vm.actionState())
            queue.drainUntil("the page never showed Offline") { vm.state.value.body == ReaderBody.Offline }
            assertEquals("the reader wrote to Room", setup, dump(g.db))
        }) { drainAndRestore(queue) }
    }

    @Test
    fun aRetryDeniesTheOldBodyBeforeTheRepaint() = runBlocking<Unit> {
        val queue = QueueMain()
        Dispatchers.setMain(queue)
        withCleanup({
            g.route(target(0), messages(rows(3)))
            val vmOnline = MutableStateFlow(true)
            val vm = vm(online = vmOnline)
            queue.drainUntil("setup: the page never showed") { vm.state.value.body is ReaderBody.Shown }
            val old = vm.state.value.body
            queue.runQueued("setup: the shown page's work did not drain")
            vm.retry()
            assertSame("setup: the projection repainted before the check", old, vm.state.value.body)
            assertTrue("setup: the lease ended before the check", (old as ReaderBody.Shown).tag.live)
            assertEquals("a retry left its old body actionable", ReaderUiState("", ReaderBody.Withdrawn), vm.actionState())
            assertEquals("the reader wrote to Room", setup, dump(g.db))
        }) { drainAndRestore(queue) }
    }

    @Test
    fun aLivePageActsOnItsShownBody() = runBlocking<Unit> {
        val queue = QueueMain()
        Dispatchers.setMain(queue)
        withCleanup({
            g.route(target(0), messages(rows(3)))
            val vmOnline = MutableStateFlow(true)
            val vm = vm(online = vmOnline)
            queue.drainUntil("setup: the page never showed") { vm.state.value.body is ReaderBody.Shown }
            val old = vm.state.value.body
            queue.runQueued("setup: the shown page's work did not drain")
            assertEquals("a live page's action state is not its shown state", "Backup notes" to true, vm.actionState().let { it.title to (it.body === old) })
            assertEquals("the reader wrote to Room", setup, dump(g.db))
        }) { drainAndRestore(queue) }
    }
}
