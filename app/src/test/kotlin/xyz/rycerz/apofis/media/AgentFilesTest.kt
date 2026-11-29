package xyz.rycerz.apofis.media

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.ConcurrentModificationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import okhttp3.EventListener
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import xyz.rycerz.apofis.api.HermesApi
import xyz.rycerz.apofis.db.ActiveRunEntity
import xyz.rycerz.apofis.db.AgentFileEntity
import xyz.rycerz.apofis.db.AppDatabase
import xyz.rycerz.apofis.db.SessionEntity
import xyz.rycerz.apofis.images.ImageFormat
import xyz.rycerz.apofis.images.ImageStore
import xyz.rycerz.apofis.media.AttachmentState.Bound
import xyz.rycerz.apofis.media.AttachmentState.Failed
import xyz.rycerz.apofis.media.AttachmentState.Loading
import xyz.rycerz.apofis.media.AttachmentState.NotPicture
import xyz.rycerz.apofis.media.AttachmentState.Off
import xyz.rycerz.apofis.media.AttachmentState.TooLarge
import xyz.rycerz.apofis.media.AttachmentState.Unavailable
import xyz.rycerz.apofis.sync.ChatRepository
import xyz.rycerz.apofis.sync.withRepositoryLock

private const val CHAT = "apofis-a"
private const val P1 = "/srv/out/chart.png"
private const val DRAIN_CAP = 2_000 // tasks of one drain of the controlled dispatcher: a healthy drain needs a few dozen
private val PNG_SIG = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
private val FULL = AddonLimits(10_485_760, setOf(ImageFormat.PNG, ImageFormat.JPEG, ImageFormat.GIF, ImageFormat.WEBP))

private fun pic(n: Int) = "/srv/out/chart$n.png"
private fun png(tag: String) = PNG_SIG + tag.toByteArray()
private fun jpeg(tag: String) = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()) + tag.toByteArray()
private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

@RunWith(RobolectricTestRunner::class)
class AgentFilesTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val roomPool = Executors.newCachedThreadPool()
    private val roomGate = GatedExecutor(roomPool)
    private val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries()
        .setQueryExecutor(roomGate).setTransactionExecutor(roomGate).build()
    private val tempDir = File(app.filesDir, "agent-files-${System.nanoTime()}").apply { mkdirs() }
    private val clock = AtomicLong(1_000)
    private val puts = AtomicInteger()
    private val store = ImageStore(File(tempDir, "images"), clock::get, beforeRename = { puts.incrementAndGet() })
    private val open = AtomicBoolean(true)
    // Records what would reach the connection scope's handler: nothing may.
    private val uncaught = MutableStateFlow<List<Throwable>>(emptyList())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, t -> uncaught.update { it + t } })
    // HTTP calls the client created, counted before any network I/O (OkHttp creates the listener inside newCall).
    private val calls = AtomicInteger()
    private val rows = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val expired = AtomicBoolean(false)
    private val holds = Collections.synchronizedList(mutableListOf<Hold>())
    private val gates = Collections.synchronizedList(mutableListOf<HookGate>())
    private val pingGates = Collections.synchronizedList(mutableListOf<PingGate>())
    private val instances = mutableListOf<Controlled>() // closed in tearDown
    private val log = MutableStateFlow<List<String>>(emptyList())
    private val inFlight = AtomicInteger()
    private val maxInFlight = AtomicInteger()
    @Volatile private var onPing: () -> MockResponse = { ready() }
    @Volatile private var onFile: (String) -> MockResponse = { p -> answer(p) }
    private val server = MockWebServer()
    private lateinit var api: HermesApi
    private lateinit var files: AgentFiles

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val target = request.url.encodedPath
                return when {
                    request.method == "GET" && target == "/apofis-media/v1/ping" -> {
                        log.update { it + "ping" }
                        onPing()
                    }
                    request.method == "POST" && target == "/apofis-media/v1/file" -> {
                        val p = Json.parseToJsonElement(request.body!!.utf8()).jsonObject["path"]!!.jsonPrimitive.content
                        log.update { it + "file:$p" }
                        maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf)
                        try {
                            onFile(p)
                        } finally {
                            inFlight.decrementAndGet()
                        }
                    }
                    else -> {
                        log.update { it + "other" }
                        MockResponse.Builder().code(500).build()
                    }
                }
            }
        }
        server.start()
        val client = HermesApi.defaultClient().newBuilder().eventListenerFactory { calls.incrementAndGet(); EventListener.NONE }.build()
        api = HermesApi(server.url("/").toString(), "test-key", client)
        files = AgentFiles(api, db, store, scope, isOpen = open::get, now = clock::get)
        runBlocking { addSession() }
    }

    @After
    fun tearDown() {
        holds.forEach { it.release() }
        gates.forEach { it.release() }
        pingGates.forEach { it.release() }
        instances.forEach { it.close() }
        runBlocking {
            withTimeout(10_000) {
                rows.coroutineContext.job.cancelAndJoin()
                scope.coroutineContext.job.cancelAndJoin()
            }
        }
        server.close()
        db.close()
        roomPool.shutdownNow()
        tempDir.deleteRecursively()
        assertFalse("a held answer was released by its 10 s bound", expired.get())
        assertEquals("an exception reached the scope's handler", emptyList<Throwable>(), uncaught.value)
    }

    // ---- fixture ----

    private fun json(code: Int, body: String) =
        MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build()

    private fun error(code: Int, c: String) = json(code, """{"error":{"code":"$c","message":"fixed"}}""")

    private fun bare(code: Int) = MockResponse.Builder().code(code).build()

    private fun picture(bytes: ByteArray, type: String = "image/png") =
        MockResponse.Builder().code(200).addHeader("Content-Type", type).body(Buffer().write(bytes)).build()

    /** The default file answer: a picture whose bytes name the path, so each path has its own digest. */
    private fun answer(p: String) = if (p.endsWith(".jpg")) picture(jpeg(p), "image/jpeg") else picture(png(p))

    private fun ready(maxBytes: Long = 10_485_760, types: String = "\"png\",\"jpeg\",\"gif\",\"webp\"") =
        json(200, """{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":$maxBytes,"types":[$types]}""")

    private suspend fun addSession(to: AppDatabase = db, hidden: Boolean = false) = to.sessionDao().upsert(
        SessionEntity(
            key = CHAT, currentId = CHAT, lineageIds = "", title = null, pinned = false, archived = false,
            startedAt = 1.0, lastActiveAt = null, messageCount = 0, preview = null, stale = false,
            existsOnServer = true, hidden = hidden,
        ),
    )

    private suspend fun bind(messageId: Long, path: String, digest: String) =
        db.agentFileDao().insert(AgentFileEntity(CHAT, messageId, path, digest))

    private suspend fun bind(to: AppDatabase, messageId: Long, path: String, digest: String) =
        to.agentFileDao().insert(AgentFileEntity(CHAT, messageId, path, digest))

    private suspend fun binding(messageId: Long = 1, path: String = P1) = db.agentFileDao().get(CHAT, messageId, path)

    private fun pings() = log.value.count { it == "ping" }

    private fun fileCount(p: String? = null) = log.value.count { if (p == null) it.startsWith("file:") else it == "file:$p" }

    private suspend fun awaitLog(what: (List<String>) -> Boolean) = withTimeout(10_000) { log.first(what) }

    private suspend fun awaitStatus(s: AddonStatus) = withTimeout(10_000) { files.status.first { it == s } }

    private suspend fun awaitLimits(l: AddonLimits?) = withTimeout(10_000) { files.limits.first { it == l } }

    /** The identity's state now, read by a second, short collector while a row keeps the demand. */
    private suspend fun current(key: String = "r1", path: String = P1) =
        withTimeout(10_000) { files.forChat(CHAT).state(key, path).first() }

    /** A named real-time negative wait: nothing reaches the server, and no watched row changes, within 500 ms. */
    private suspend fun quiet(name: String, vararg watched: Row) {
        val requests = log.value.size
        val states = watched.map { it.history.value.size }
        delay(500)
        assertEquals("a request arrived during the negative wait '$name'", requests, log.value.size)
        assertEquals("a state changed during the negative wait '$name'", states, watched.map { it.history.value.size })
    }

    /** A server answer held in the dispatcher until the test releases it, bounded at 10 s. */
    private inner class Hold {
        private val arrived = CompletableDeferred<Unit>()
        private val gate = CountDownLatch(1)

        init {
            holds += this
        }

        fun block() {
            arrived.complete(Unit)
            if (!gate.await(10, TimeUnit.SECONDS)) expired.set(true)
        }

        fun release() = gate.countDown()

        suspend fun arrival() = withTimeout(10_000) { arrived.await() }
    }

    /**
     * A hook barrier for one path, taken once: records the job of the coroutine at the hook's site, signals, and (if
     * [hold]) waits for release. Inside the write shield that job is the shield block's own, which ends before its
     * attempt does: to join an attempt, record it at a hook outside the shield, such as `afterAnswer`.
     */
    private inner class HookGate(private val path: String, private val hold: Boolean = true, private val ignoreCancel: Boolean = false) {
        private val taken = AtomicBoolean(false)
        private val arrived = CompletableDeferred<Unit>()
        private val gate = CompletableDeferred<Unit>()
        @Volatile var job: Job? = null

        init {
            gates += this
        }

        val hook: suspend (String) -> Unit = { p ->
            if (p == path && taken.compareAndSet(false, true)) {
                job = currentCoroutineContext().job
                arrived.complete(Unit)
                if (hold) {
                    val wait = suspend { withTimeoutOrNull(10_000) { gate.await() } ?: expired.set(true) }
                    if (ignoreCancel) withContext(NonCancellable) { wait() } else wait()
                }
            }
        }

        fun release() = gate.complete(Unit)

        /** Whether the hook was reached, whatever drain ran it. */
        fun taken() = arrived.isCompleted

        suspend fun arrival() = withTimeout(10_000) { arrived.await() }

        suspend fun joinAttempt() = withTimeout(10_000) {
            arrived.await()
            job!!.join()
        }
    }

    /** Room's executor: passes every task through, except that [holdNext] holds the next task before it runs. */
    private inner class GatedExecutor(private val base: Executor) : Executor {
        private val next = AtomicReference<Hold?>(null)

        fun holdNext(): Hold = Hold().also { next.set(it) }

        override fun execute(r: Runnable) {
            val hold = next.getAndSet(null)
            base.execute {
                hold?.block()
                r.run()
            }
        }
    }

    private val sqlite get() = db.openHelper.writableDatabase
    private fun sqliteOf(of: AppDatabase) = of.openHelper.writableDatabase

    /** Joins every job that runs in the connection scope now (bounded): the point where none of them is still ending. */
    private suspend fun scopeIdle() = withTimeout(10_000) { scope.coroutineContext.job.children.toList().joinAll() }

    /** The one job the scope gained since [before] was read. */
    private fun addedJob(before: Set<Job>): Job = (scope.coroutineContext.job.children.toSet() - before).single()

    /** One collector of an identity's state, recording every state it sees. */
    private inner class Row(val key: String, val path: String, a: Attachments = files.forChat(CHAT)) {
        val history = MutableStateFlow<List<AttachmentState>>(emptyList())
        private val job = rows.launch { a.state(key, path).collect { s -> history.update { it + s } } }

        suspend fun await(what: (AttachmentState) -> Boolean): AttachmentState =
            withTimeout(10_000) { history.first { h -> h.lastOrNull()?.let(what) == true } }.last()

        suspend fun leave() = withTimeout(10_000) { job.cancelAndJoin() }
    }

    private fun controlled(): Controlled = Controlled()

    /** The private monitor of [f], for a hook to ask whether its own thread holds it; a rename fails the test here. */
    private fun monitorOf(f: AgentFiles): Any = AgentFiles::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(f)!!

    /** A dispatcher the test drains by hand: every task waits until [runAll], so a reserved job is held before entry. */
    private class Manual : CoroutineDispatcher() {
        private val queue = LinkedBlockingQueue<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.add(block)
        }

        /** Runs every queued task, those they queue included. A drain that never goes idle is a restart loop. */
        fun runAll() {
            var run = 0
            while (true) {
                val task = queue.poll() ?: return
                assertTrue("the drain ran $DRAIN_CAP tasks without going idle: a loop", ++run < DRAIN_CAP)
                task.run()
            }
        }

        /** Takes every queued task out of the queue; [giveBack] puts them back, to be run by a later drain. */
        fun park(): List<Runnable> {
            val taken = mutableListOf<Runnable>()
            while (true) {
                val task = queue.poll() ?: break
                taken += task
            }
            return taken
        }

        fun giveBack(tasks: List<Runnable>) {
            tasks.forEach { queue.add(it) }
        }

        /** Waits (bounded) for the one task that real I/O posts, and runs that task alone. */
        suspend fun next() {
            val task = withContext(Dispatchers.IO) { queue.poll(10, TimeUnit.SECONDS) }
            assertNotNull("nothing was scheduled within 10 s", task)
            task!!.run()
        }
    }

    /** A one-shot barrier for the hook after a ping's transport returned: records the job, signals, and holds. */
    private inner class PingGate {
        private val arrived = CompletableDeferred<Unit>()
        private val gate = CompletableDeferred<Unit>()
        @Volatile var job: Job? = null

        init {
            pingGates += this
        }

        val hook: suspend () -> Unit = {
            job = currentCoroutineContext().job
            arrived.complete(Unit)
            // A cancellation must reach the claim, not end the flight inside the hook.
            withContext(NonCancellable) { withTimeoutOrNull(10_000) { gate.await() } ?: expired.set(true) }
        }

        fun release() = gate.complete(Unit)

        suspend fun arrival() = withTimeout(10_000) { arrived.await() }
    }

    /** A second instance whose every coroutine waits for a drain; Room runs inline, so a drain is a real barrier. */
    private inner class Controlled {
        val manual = Manual()
        val scope = CoroutineScope(SupervisorJob() + manual + CoroutineExceptionHandler { _, t -> uncaught.update { it + t } })
        private val direct = Executor { it.run() }
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries()
            .setQueryExecutor(direct).setTransactionExecutor(direct).build()
        val files: AgentFiles
        val a: Attachments

        init {
            instances += this
            runBlocking { addSession(db) }
            files = AgentFiles(api, db, store, scope, isOpen = open::get, now = clock::get)
            a = files.forChat(CHAT)
        }

        /** A collector of this instance; its demand is registered, and everything it reserved started, before this returns. */
        fun row(key: String, path: String, a: Attachments = this.a) = Rec(this, key, path, a).also { runAll() }

        /** Runs until every coroutine waits for real I/O. */
        fun runAll() = manual.runAll()

        /** Takes every queued dispatch out of the queue, so a reserved job is held before entry; [giveBack] drains it. */
        fun park(): List<Runnable> = manual.park()

        fun giveBack(tasks: List<Runnable>) = manual.giveBack(tasks)

        /**
         * After that I/O ended: runs the one task it posted, alone. It steps that continuation for certain only when
         * nothing could have run it since: a drain that ran while an unheld answer was in flight may have run it
         * already. Hold the answer before the drain that starts it, or drain to a condition with [settle]. A call that
         * failed comes back as two dispatches, so a step after its release is certain only once the attempt is held at
         * `afterAnswer`: step what follows that hook.
         */
        suspend fun next() = manual.next()

        /** Drains until [done], also when an earlier drain already ran the task that makes it true. Bounded the same way. */
        suspend fun settle(done: () -> Boolean) = withTimeout(10_000) {
            runAll()
            while (!done()) {
                next()
                runAll()
            }
        }

        /** Drains until [done]: each step first waits for real I/O. The bound is a safety net, never the oracle. */
        suspend fun until(done: () -> Boolean) = withTimeout(10_000) {
            while (!done()) {
                next()
                runAll()
            }
        }

        /** The last collector of [r] leaves, and everything that departure reserved has run. */
        fun leave(r: Rec) {
            r.job.cancel()
            runAll()
        }

        fun close() {
            scope.cancel()
            runAll()
            db.close()
        }
    }

    /** One collector of a [Controlled] instance, recording every state it sees. */
    private inner class Rec(c: Controlled, val key: String, val path: String, a: Attachments) {
        val history = MutableStateFlow<List<AttachmentState>>(emptyList())
        val job = c.scope.launch { a.state(key, path).collect { s -> history.update { it + s } } }
        fun last() = history.value.last()
    }

    // ---- status and identity ----

    @Test
    fun bindingDrawnWithServerGone() = runBlocking {
        onPing = { bare(500) }
        onFile = { bare(500) }
        val d = sha(png("kept"))
        bind(1, P1, d)
        val row = Row("r1", P1)
        assertEquals(Bound(d), row.await { it is Bound })
        assertEquals(emptyList<String>(), log.value)
    }

    @Test
    fun onePingSharedByManyRows() = runBlocking {
        val first = Hold() // held, so no drain can settle the first answer before the five rows are at their wait
        onPing = { first.block(); bare(404) } // NEEDED: Off is published only by the status wait, so each row is at its real wait
        val c = controlled()
        val rs = (1..5).map { c.row("r1", pic(it)) } // five first snapshots, each while the one flight is held
        first.arrival()
        assertEquals(1, calls.get()) // one flight for five rows: each new demand joined the flight that was running
        first.release()
        c.next() // NEEDED settles
        c.runAll()
        rs.forEach { assertEquals(Off, it.last()) }
        val pingHold = Hold()
        onPing = { pingHold.block(); ready() }
        c.files.check()
        c.runAll()
        pingHold.arrival()
        rs.forEach { assertEquals(Loading, it.last()) } // each row now waits on the running ping
        pingHold.release()
        awaitLog { pings() == 2 }
        c.next() // READY settles: five attempts are stamped
        c.runAll()
        c.until { rs.all { it.last() is Bound } }
        rs.forEachIndexed { i, r -> assertEquals(Bound(sha(png(pic(i + 1)))), r.last()) }
        assertEquals(2, pings())
        assertEquals(5, fileCount())
        (1..5).forEach { assertNotNull(c.db.agentFileDao().get(CHAT, 1, pic(it))) }
    }

    @Test
    fun checkJoinsRunningPing() = runBlocking {
        val first = Hold()
        onPing = { first.block(); ready() }
        repeat(3) { files.check() }
        files.checkIfStale()
        first.arrival()
        assertEquals(AddonStatus.UNKNOWN, files.status.value)
        first.release()
        awaitStatus(AddonStatus.READY)
        assertEquals(1, pings())

        val second = Hold()
        onPing = { second.block(); ready() }
        files.check()
        second.arrival()
        repeat(2) { files.check() }
        files.checkIfStale()
        assertEquals(AddonStatus.CHECKING, files.status.value)
        assertNull(files.limits.value)
        second.release()
        awaitStatus(AddonStatus.READY)
        assertEquals(FULL, files.limits.value)
        assertEquals(2, pings())
    }

    /** `checkIfStale()` never duplicates a flight: stale check after stale check against a held one creates no second request. */
    @Test
    fun staleChecksAgainstAHeldFlightCreateOneRequest() = runBlocking {
        val settled = Hold()
        onPing = { settled.block(); ready() }
        val c = controlled()
        c.files.check()
        c.runAll()
        settled.arrival()
        settled.release()
        awaitLog { pings() == 1 }
        c.next() // READY settles
        c.runAll()
        assertEquals(true, c.files.readyNow())
        clock.addAndGet(600_000) // stale: every check below would have to ping
        val stale = Hold()
        onPing = { stale.block(); ready() }
        c.files.checkIfStale()
        c.runAll()
        stale.arrival() // the one flight is held at the server
        val created = calls.get()
        repeat(5) { c.files.checkIfStale() }
        c.runAll()
        assertEquals(created, calls.get()) // no second request, by count on a drained dispatcher
        assertEquals(AddonStatus.CHECKING, c.files.status.value)
        stale.release()
        awaitLog { pings() == 2 }
        c.next() // READY settles
        c.runAll()
        assertEquals(created, calls.get())
        assertEquals(true, c.files.readyNow())
    }

    @Test
    fun resumePingsWhenStale() = runBlocking {
        assertFalse(files.readyNow())
        files.checkIfStale() // UNKNOWN
        awaitStatus(AddonStatus.READY)
        assertEquals(1, pings())
        assertTrue(files.readyNow())

        files.checkIfStale() // a fresh READY: nothing starts
        assertEquals(AddonStatus.READY, files.status.value)

        clock.addAndGet(600_000)
        assertFalse(files.readyNow())
        val stale = Hold()
        onPing = { stale.block(); ready() }
        files.checkIfStale() // stale; the answer is held, so CHECKING cannot have ended yet
        assertEquals(AddonStatus.CHECKING, files.status.value)
        stale.arrival()
        stale.release()
        awaitStatus(AddonStatus.READY)
        assertEquals(2, pings())
        assertTrue(files.readyNow())

        onPing = { bare(500) }
        clock.addAndGet(600_000)
        files.checkIfStale()
        awaitStatus(AddonStatus.ERROR)
        assertEquals(3, pings())
        assertFalse(files.readyNow())
        val again = Hold()
        onPing = { again.block(); bare(500) }
        files.checkIfStale() // ERROR is never fresh: at once again (held, as above)
        assertEquals(AddonStatus.CHECKING, files.status.value)
        again.arrival()
        again.release()
        awaitStatus(AddonStatus.ERROR)
        assertEquals(4, pings())

        onPing = { bare(404) }
        files.checkIfStale()
        awaitStatus(AddonStatus.NEEDED)
        assertEquals(5, pings())
        assertFalse(files.readyNow())
        files.checkIfStale() // a fresh NEEDED: nothing starts
        assertEquals(AddonStatus.NEEDED, files.status.value)
        assertFalse(files.readyNow())
        assertEquals(5, pings())
    }

    @Test
    fun errorShowsFailedWithRetry() = runBlocking {
        val first = Hold()
        onPing = { first.block(); bare(500) } // held, so the drain that starts the demand cannot run the settlement
        val c = controlled()
        val row = c.row("r1", P1)
        first.arrival()
        first.release()
        c.next() // ERROR settles
        c.runAll()
        assertEquals(Failed, row.last())
        assertEquals(1, calls.get()) // the ping only
        val second = Hold()
        onPing = { second.block(); bare(500) }
        c.a.retry("r1", P1)
        c.runAll()
        assertEquals(2, calls.get()) // the retry's own check is a ping, and no file call
        second.arrival() // its answer is held
        assertEquals(Loading, row.last()) // the new Loading, acknowledged before that answer exists
        second.release()
        awaitLog { pings() == 2 }
        c.next() // the second ERROR settles
        c.runAll()
        assertEquals(Failed, row.last()) // the new Failed
        assertEquals(2, calls.get())
        assertEquals(0, fileCount())
        val third = Hold()
        onPing = { third.block(); ready() }
        c.a.retry("r1", P1) // the status is still ERROR: this retry checks the add-on again
        c.runAll()
        assertEquals(3, calls.get()) // a ping, and still no file call
        third.arrival()
        third.release()
        awaitLog { pings() == 3 }
        c.next() // READY settles
        c.runAll()
        assertEquals(4, calls.get()) // now the file call
        c.until { row.last() is Bound }
        assertEquals(Bound(sha(png(P1))), row.last())
        assertEquals(listOf("ping", "ping", "ping", "file:$P1"), log.value)
    }

    @Test
    fun coldOpenPingsThenFetchesOnce() = runBlocking {
        val first = Hold() // held until the collector has recorded Loading: a late one would be shown only the Bound
        onPing = { first.block(); ready() }
        val row = Row("r1", P1)
        assertEquals(Loading, row.await { true })
        first.arrival()
        first.release()
        assertEquals(Bound(sha(png(P1))), row.await { it is Bound })
        assertEquals(Loading, row.history.value.first())
        assertEquals(listOf("ping", "file:$P1"), log.value)
    }

    @Test
    fun neededFetchesNothingUntilCheckAgain() = runBlocking {
        onPing = { bare(404) }
        val row = Row("r1", P1)
        assertEquals(Off, row.await { it != Loading })
        quiet("needed")
        assertEquals(listOf("ping"), log.value)
        onPing = { ready() }
        files.check()
        assertEquals(Bound(sha(png(P1))), row.await { it is Bound })
        assertEquals(listOf("ping", "ping", "file:$P1"), log.value)
    }

    @Test
    fun nonReplyKeyIsNeverFetched() = runBlocking {
        val rs = listOf("local-1", "r", "r1x", "r99999999999999999999").map { Row(it, P1) }
        rs.forEach { r -> assertEquals(r.key, Off, r.await { it != Loading }) }
        quiet("non-reply keys")
        assertEquals(0, fileCount())
    }

    @Test
    fun typeNotNegotiatedIsOff() = runBlocking {
        onPing = { ready(types = "\"png\"") }
        val gif = Row("r1", "/srv/out/anim.gif")
        val pdf = Row("r1", "/srv/out/report.pdf")
        assertEquals(Off, gif.await { it != Loading })
        assertEquals(Off, pdf.await { it != Loading })
        quiet("type not negotiated")
        assertEquals(0, fileCount())
    }

    @Test
    fun oneIdentityOneRequest() = runBlocking {
        val needed = Hold() // held, so neither collector's drain can run the settlement that the next() below steps
        onPing = { needed.block(); bare(404) } // NEEDED first: both collectors reach their real demand before any request exists
        val c = controlled()
        val a = c.row("r1", P1)
        val b = c.row("r1", P1, c.files.forChat(CHAT)) // a second forChat of the same chat
        needed.arrival()
        needed.release()
        c.next() // NEEDED settles
        c.runAll()
        assertEquals(Off, a.last())
        assertEquals(Off, b.last())
        val fileHold = Hold()
        onFile = { p -> fileHold.block(); answer(p) }
        val settled = Hold()
        onPing = { settled.block(); ready() }
        c.files.check()
        c.runAll()
        settled.arrival()
        settled.release()
        c.next() // READY settles: what the two collectors share reserves its work here
        c.runAll()
        assertEquals(3, calls.get()) // two pings and one file call created, before anything is awaited of it
        fileHold.arrival()
        fileHold.release()
        c.until { a.last() is Bound && b.last() is Bound }
        assertEquals(Bound(sha(png(P1))), a.last())
        assertEquals(Bound(sha(png(P1))), b.last())
        assertEquals(1, fileCount())
    }

    @Test
    fun twoRepliesOnePathTwoBindings() = runBlocking {
        val a = Row("r1", P1)
        val b = Row("r2", P1)
        assertEquals(Bound(sha(png(P1))), a.await { it is Bound })
        assertEquals(Bound(sha(png(P1))), b.await { it is Bound })
        assertEquals(2, fileCount(P1))
        assertNotNull(binding(1, P1))
        assertNotNull(binding(2, P1))
    }

    // ---- the queue ----

    /** File answers for [paths] are held until released; every other path is answered at once. */
    private fun heldPaths(vararg paths: String): Map<String, Hold> {
        val held = paths.associateWith { Hold() }
        onFile = { p -> held[p]?.block(); answer(p) }
        return held
    }

    @Test
    fun atMostTwoRequests() = runBlocking {
        val held = heldPaths(pic(1), pic(2), pic(3))
        val third = CompletableDeferred<Unit>()
        files.beforeSlot = { p -> if (p == pic(3)) third.complete(Unit) }
        val r1 = Row("r1", pic(1))
        val r2 = Row("r1", pic(2))
        held.getValue(pic(1)).arrival()
        held.getValue(pic(2)).arrival()
        val r3 = Row("r1", pic(3))
        withTimeout(10_000) { third.await() }
        quiet("third request")
        assertEquals(0, fileCount(pic(3)))
        held.getValue(pic(1)).release()
        held.getValue(pic(3)).arrival()
        held.values.forEach { it.release() }
        listOf(r1, r2, r3).forEach { r -> r.await { it is Bound } }
        assertEquals(2, maxInFlight.get())
    }

    @Test
    fun waiterWhoseRowLeftSendsNothing() = runBlocking {
        val held = heldPaths(pic(1), pic(2), pic(4), pic(5))
        val waiter = HookGate(pic(3), hold = false)
        files.beforeSlot = waiter.hook
        val r1 = Row("r1", pic(1))
        val r2 = Row("r1", pic(2))
        held.getValue(pic(1)).arrival()
        held.getValue(pic(2)).arrival()
        val r3 = Row("r1", pic(3))
        waiter.arrival()
        r3.leave()
        waiter.joinAttempt()
        held.getValue(pic(1)).release()
        held.getValue(pic(2)).release()
        r1.await { it is Bound }
        r2.await { it is Bound }
        assertEquals(0, fileCount(pic(3)))
        Row("r1", pic(4))
        Row("r1", pic(5))
        held.getValue(pic(4)).arrival() // both permits came back
        held.getValue(pic(5)).arrival()
    }

    @Test
    fun waiterThatGainedBindingSendsNothing() = runBlocking {
        val held = heldPaths(pic(1), pic(2), pic(4), pic(5))
        val waiter = HookGate(pic(3), hold = false)
        files.beforeSlot = waiter.hook
        Row("r1", pic(1))
        Row("r1", pic(2))
        held.getValue(pic(1)).arrival()
        held.getValue(pic(2)).arrival()
        val r3 = Row("r1", pic(3))
        waiter.arrival()
        val d = sha(png("bound meanwhile"))
        bind(1, pic(3), d)
        held.getValue(pic(1)).release()
        held.getValue(pic(2)).release()
        assertEquals(Bound(d), r3.await { it is Bound })
        waiter.joinAttempt()
        assertEquals(0, fileCount(pic(3)))
        Row("r1", pic(4))
        Row("r1", pic(5))
        held.getValue(pic(4)).arrival() // the waiter released its permit
        held.getValue(pic(5)).arrival()
    }

    @Test
    fun changedLimitAfterWaitRechecksType() = runBlocking {
        val held = heldPaths(pic(1), pic(2), "/srv/out/p4.jpg", "/srv/out/p5.jpg")
        val waiter = HookGate(pic(3), hold = false)
        files.beforeSlot = waiter.hook
        Row("r1", pic(1))
        Row("r1", pic(2))
        held.getValue(pic(1)).arrival()
        held.getValue(pic(2)).arrival()
        val r3 = Row("r1", pic(3))
        waiter.arrival()
        onPing = { ready(types = "\"jpeg\"") }
        files.check()
        awaitLimits(AddonLimits(10_485_760, setOf(ImageFormat.JPEG)))
        held.getValue(pic(1)).release()
        held.getValue(pic(2)).release()
        assertEquals(Off, r3.await { it != Loading })
        waiter.joinAttempt()
        Row("r1", "/srv/out/p4.jpg")
        Row("r1", "/srv/out/p5.jpg")
        held.getValue("/srv/out/p4.jpg").arrival()
        held.getValue("/srv/out/p5.jpg").arrival()
        assertEquals(0, fileCount(pic(3)))
    }

    // ---- admission: a 200 that must not bind ----

    /** The first file answer gives [first], every later one [later]. */
    private fun firstThen(first: () -> MockResponse, later: () -> MockResponse) {
        val n = AtomicInteger()
        onFile = { if (n.getAndIncrement() == 0) first() else later() }
    }

    @Test
    fun delayedOkAfterLimitChangeBindsNothing() = runBlocking {
        val x = png("x")
        val y = png("y")
        firstThen({ picture(x) }, { picture(y) })
        val gate = HookGate(P1)
        files.afterAnswer = gate.hook
        val row = Row("r1", P1)
        gate.arrival()
        onPing = { ready(maxBytes = 5_000_000) }
        files.check()
        awaitLimits(FULL.copy(maxBytes = 5_000_000))
        gate.release()
        gate.joinAttempt()
        assertEquals(Bound(sha(y)), row.await { it is Bound })
        assertNull(store.file(sha(x)))
        assertEquals(2, fileCount())
    }

    @Test
    fun restoredLimitsStillRefuseOldAttempt() = runBlocking {
        val x = png("x")
        val y = png("y")
        firstThen({ picture(x) }, { picture(y) })
        val gate = HookGate(P1)
        files.afterAnswer = gate.hook
        val row = Row("r1", P1)
        gate.arrival()
        onPing = { ready(types = "\"png\",\"jpeg\"") }
        files.check()
        awaitLimits(AddonLimits(10_485_760, setOf(ImageFormat.PNG, ImageFormat.JPEG)))
        onPing = { ready() }
        files.check()
        awaitLimits(FULL)
        gate.release()
        gate.joinAttempt()
        assertEquals(Bound(sha(y)), row.await { it is Bound })
        assertNull(store.file(sha(x)))
    }

    @Test
    fun expiredStatusAtLockBindsNothing() = runBlocking {
        val x = png("x")
        val y = png("y")
        val second = Hold()
        firstThen({ picture(x) }, { second.block(); picture(y) })
        val answered = HookGate(P1, hold = false)
        files.afterAnswer = answered.hook
        val held = CompletableDeferred<Unit>()
        val locked = CompletableDeferred<Unit>()
        val lock = launch(Dispatchers.IO) {
            withRepositoryLock {
                locked.complete(Unit)
                withTimeoutOrNull(10_000) { held.await() } ?: expired.set(true)
            }
        }
        try {
            withTimeout(10_000) { locked.await() }
            val row = Row("r1", P1)
            answered.arrival() // the commit now queues for the lock
            clock.addAndGet(600_000)
            held.complete(Unit)
            withTimeout(10_000) { lock.join() }
            answered.joinAttempt()
            // The second answer is held at the server, so nothing it brings can be counted yet.
            assertEquals(0, puts.get())
            assertNull(store.file(sha(x)))
            second.arrival()
            assertEquals(listOf("ping", "file:$P1", "ping", "file:$P1"), log.value)
            second.release()
            assertEquals(Bound(sha(y)), row.await { it is Bound })
            assertEquals(1, puts.get())
        } finally {
            held.complete(Unit)
        }
    }

    @Test
    fun delayedOkAfterNewerRetryBindsNothing() = runBlocking {
        val x = png("x")
        val y = png("y")
        val second = Hold()
        firstThen({ picture(x) }, { second.block(); picture(y) })
        val gate = HookGate(P1)
        files.afterAnswer = gate.hook
        val row = Row("r1", P1)
        gate.arrival()
        files.forChat(CHAT).retry("r1", P1)
        second.arrival()
        gate.release()
        gate.joinAttempt()
        assertNull(binding())
        assertNull(store.file(sha(x)))
        second.release()
        assertEquals(Bound(sha(y)), row.await { it is Bound })
        assertEquals(sha(y), binding()?.digest)
    }

    /** A Retry ends the attempt's authority, not its request: the old attempt's job is still active while both answers are held. */
    @Test
    fun retryLeavesTheRunningRequestAlone() = runBlocking {
        val x = png("x")
        val y = png("y")
        val first = Hold()
        val second = Hold()
        firstThen({ first.block(); picture(x) }, { second.block(); picture(y) })
        val order = AtomicInteger()
        val atSlot = CompletableDeferred<Job>()
        val nextAtSlot = CompletableDeferred<Job>()
        files.beforeSlot = { p ->
            if (p == P1) (if (order.incrementAndGet() == 1) atSlot else nextAtSlot).complete(currentCoroutineContext().job)
        }
        val row = Row("r1", P1)
        val old = withTimeout(10_000) { atSlot.await() }
        first.arrival() // the old attempt's answer is held at the server
        files.forChat(CHAT).retry("r1", P1)
        withTimeout(10_000) { nextAtSlot.await() }
        second.arrival() // the retry's own request is held too
        assertEquals(true, old.isActive) // the request of the attempt the retry superseded was not cancelled...
        assertEquals(false, old.isCancelled)
        first.release()
        second.release()
        withTimeout(10_000) { old.join() }
        assertEquals(Bound(sha(y)), row.await { it is Bound }) // ...and commits nothing
        assertNull(store.file(sha(x)))
        assertEquals(sha(y), binding()?.digest)
        assertEquals(2, fileCount(P1))
    }

    @Test
    fun staleFailureAfterNewerBindDeletesNothing() = runBlocking {
        val x = png("x")
        firstThen({ error(404, "file_unavailable") }, { picture(x) })
        val gate = HookGate(P1)
        files.afterAnswer = gate.hook
        val row = Row("r1", P1)
        gate.arrival()
        files.forChat(CHAT).retry("r1", P1)
        assertEquals(Bound(sha(x)), row.await { it is Bound })
        gate.release()
        gate.joinAttempt()
        assertEquals(Bound(sha(x)), current())
        assertFalse(Unavailable in row.history.value)
        assertEquals(sha(x), binding()?.digest)
    }

    @Test
    fun rowLeftBeforeCommitBindsNothing() = runBlocking {
        val gate = HookGate(P1)
        files.afterAnswer = gate.hook
        val row = Row("r1", P1)
        gate.arrival()
        row.leave()
        gate.release()
        gate.joinAttempt()
        assertNull(binding())
        assertEquals(0, puts.get())
    }

    @Test
    fun leaveAndRecollectBindsNothingOld() = runBlocking {
        val x = png("x")
        val y = png("y")
        val second = Hold()
        firstThen({ picture(x) }, { second.block(); picture(y) })
        val gate = HookGate(P1, ignoreCancel = true) // an attempt that did not notice its cancellation
        files.afterAnswer = gate.hook
        val a = Row("r1", P1)
        gate.arrival()
        a.leave()
        val b = Row("r1", P1)
        second.arrival()
        gate.release()
        gate.joinAttempt()
        assertNull(binding())
        assertNull(store.file(sha(x)))
        second.release()
        assertEquals(Bound(sha(y)), b.await { it is Bound })
    }

    @Test
    fun closedConnectionCommitsNothing() = runBlocking {
        val gate = HookGate(P1)
        files.afterAnswer = gate.hook
        Row("r1", P1)
        gate.arrival()
        open.set(false) // the scope stays active: only the open checks can stop it
        gate.release()
        gate.joinAttempt()
        assertNull(binding())
        assertNull(store.file(sha(png(P1))))
        assertEquals(0, puts.get())
    }

    @Test
    fun hiddenOrDeletingChatGetsNoBinding() = runBlocking {
        val hidden = HookGate(P1)
        files.afterAnswer = hidden.hook
        val r1 = Row("r1", P1)
        hidden.arrival()
        addSession(hidden = true)
        hidden.release()
        hidden.joinAttempt()
        quiet("hidden chat")
        assertEquals(Failed, r1.await { it != Loading })
        assertNull(binding(1, P1))
        assertNull(store.file(sha(png(P1))))
        assertEquals(1, fileCount(P1))

        addSession(hidden = false)
        val repo = ChatRepository(api, db)
        val deleting = HookGate(pic(2))
        files.afterAnswer = deleting.hook
        val r2 = Row("r2", pic(2))
        deleting.arrival()
        repo.beginDelete(CHAT)
        try {
            deleting.release()
            deleting.joinAttempt()
            quiet("deleting chat")
            assertEquals(Failed, r2.await { it != Loading })
        } finally {
            repo.endDelete(CHAT)
        }
        assertNull(binding(2, pic(2)))
        assertNull(store.file(sha(png(pic(2)))))
        assertEquals(1, fileCount(pic(2)))
        assertEquals(0, puts.get())
    }

    @Test
    fun existingBindingIsNotReplaced() = runBlocking {
        val z = sha(png("never put"))
        val gate = HookGate(P1)
        files.afterAnswer = gate.hook
        val row = Row("r1", P1)
        gate.arrival()
        bind(1, P1, z)
        gate.release()
        gate.joinAttempt()
        assertEquals(z, binding()?.digest)
        assertNull(store.file(sha(png(P1))))
        assertEquals(0, puts.get())
        assertEquals(Bound(z), row.await { it is Bound })
    }

    /**
     * B06 on its own: the existing-binding lookup of the admission, the read between the session and the final claim.
     * Another writer's binding is in Room, but the watcher's delivery of it is taken out of the queue before it ran and
     * is given back only after the admission. So the entry still knows an absence when the attempt arrives there: the
     * first claim admits it and no revocation refuses it, and only that lookup stands between the old answer and the
     * store.
     */
    @Test
    fun existingBindingIsLookedUpBeforeItsDelivery() = runBlocking {
        val settled = Hold() // held, so the drain that starts the demand cannot run the settlement
        onPing = { settled.block(); ready() }
        val c = controlled()
        val answered = HookGate(P1)
        c.files.afterAnswer = answered.hook
        val r = c.row("r1", P1)
        awaitLog { pings() == 1 }
        settled.arrival()
        settled.release()
        c.next() // READY settles: the attempt is stamped, and nothing else is queued
        c.settle { answered.taken() } // it sent, and its 200 is back: held at the hook
        answered.arrival()
        val x = sha(png(P1)) // what that answer carries
        val z = sha(png("bound meanwhile"))
        bind(c.db, 1, P1, z) // another writer's binding: Room queues the watcher's delivery of it
        val delivery = c.park() // that delivery, held through the admission
        assertFalse("the watcher's delivery of the other writer's binding was not taken out of the queue", delivery.isEmpty())
        val created = calls.get()
        answered.release()
        // The attempt has ended. Its admission was the first claim, the session and the lookup that finds the binding.
        c.until { answered.job!!.isCompleted }
        assertEquals(0, puts.get()) // the answer's bytes were never put...
        assertNull(store.file(x))
        assertEquals(z, c.db.agentFileDao().get(CHAT, 1, P1)?.digest) // ...and the binding is the other writer's
        assertEquals(Bound(z), r.last()) // what the readback's fresh observation shows
        assertFalse(Bound(x) in r.history.value)
        assertEquals(created, calls.get())
        c.giveBack(delivery) // the stale delivery, of a watcher that the readback replaced
        c.runAll()
        assertEquals(Bound(z), r.last())
        assertEquals(1, fileCount())
    }

    // ---- admitted commits ----

    @Test
    fun admittedCommitCompletesWhenRowLeaves() = runBlocking {
        val inside = HookGate(P1)
        files.beforeInsert = inside.hook
        val outer = HookGate(P1, hold = false) // the attempt itself: inside the shield the job is the shield block's own
        files.afterAnswer = outer.hook
        val seen = AtomicReference<Boolean?>(null)
        files.afterInsert = { p -> if (p == P1) seen.set(binding() != null) }
        val row = Row("r1", P1)
        inside.arrival()
        row.leave()
        inside.release()
        outer.joinAttempt()
        assertEquals(true, seen.get())
    }

    @Test
    fun insertFailureGivesFailed() = runBlocking {
        val x = png(P1)
        store.put(x)
        bind(2, P1, sha(x))
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER no_agent_file BEFORE INSERT ON AgentFileEntity BEGIN SELECT RAISE(ABORT, 'test'); END",
        )
        val inserting = HookGate(P1, hold = false) // the outer attempt: it ends after the failure was applied
        files.afterAnswer = inserting.hook
        val r1 = Row("r1", P1)
        val r2 = Row("r2", P1)
        assertEquals(Bound(sha(x)), r2.await { it is Bound })
        inserting.arrival()
        inserting.joinAttempt()
        assertEquals(Failed, current("r1", P1))
        assertNull(binding(1, P1))
        assertEquals(1, fileCount())
        assertNotNull(store.file(sha(x)))
        assertEquals(Bound(sha(x)), r2.await { true })
    }

    // ---- answers ----

    @Test
    fun routeNotFoundRepingsOncePerAttempt() = runBlocking {
        onFile = { bare(404) }
        val row = Row("r1", P1)
        awaitLog { l -> l.count { it == "ping" } >= 2 } // the request, then its one re-ping
        quiet("after the route re-ping") // a second request of the same attempt would arrive here
        assertEquals(Failed, row.await { it != Loading })
        assertEquals(listOf("ping", "file:$P1", "ping"), log.value)
        files.forChat(CHAT).retry("r1", P1)
        awaitLog { it.size == 5 }
        row.await { it == Failed }
        assertEquals(listOf("ping", "file:$P1", "ping", "file:$P1", "ping"), log.value)

        // Variant: a 404 with an unexpected code takes the same route branch.
        onFile = { error(404, "other_code") }
        val r3 = Row("r3", pic(3))
        assertEquals(Failed, r3.await { it != Loading })
        assertEquals(listOf("file:${pic(3)}", "ping"), log.value.takeLast(2))

        // Variant: the re-ping finds the add-on gone.
        onFile = { onPing = { bare(404) }; bare(404) }
        val r2 = Row("r2", pic(2))
        assertEquals(Off, r2.await { it != Loading })
        assertEquals(AddonStatus.NEEDED, files.status.value)
        assertEquals(1, fileCount(pic(2)))
    }

    @Test
    fun tooLargeAndNotPictureNeverRetry() = runBlocking {
        onPing = { ready(maxBytes = 64) }
        onFile = { p ->
            when (p) {
                pic(1) -> error(413, "too_large")
                pic(2) -> error(415, "not_a_picture")
                else -> picture(png("x".repeat(100)))
            }
        }
        val a = Row("r1", pic(1))
        val b = Row("r1", pic(2))
        val c = Row("r1", pic(3))
        awaitLog { fileCount() == 3 } // one request each
        quiet("the first answers") // an automatic retry of a quiet answer would arrive here
        assertEquals(TooLarge, a.await { it != Loading })
        assertEquals(NotPicture, b.await { it != Loading })
        assertEquals(TooLarge, c.await { it != Loading })
        files.check()
        awaitStatus(AddonStatus.READY)
        db.activeRunDao().upsert(ActiveRunEntity("run-1", CHAT, null, "running", 1))
        db.activeRunDao().delete("run-1")
        quiet("quiet answers", a, b, c)
        assertEquals(3, fileCount())
    }

    @Test
    fun nothingRetriesAtRunEnd() = runBlocking {
        onFile = { p -> if (p == pic(1)) error(500, "internal") else error(404, "file_unavailable") }
        val a = Row("r1", pic(1))
        val b = Row("r1", pic(2))
        assertEquals(Failed, a.await { it != Loading })
        assertEquals(Unavailable, b.await { it != Loading })
        db.activeRunDao().upsert(ActiveRunEntity("run-1", CHAT, null, "running", 1))
        db.activeRunDao().delete("run-1")
        quiet("run end", a, b)
        assertEquals(2, fileCount())
        assertEquals(Failed, current("r1", pic(1)))
        assertEquals(Unavailable, current("r1", pic(2)))
    }

    @Test
    fun failureAnswersMapTo53() = runBlocking {
        val answers = mapOf(
            pic(1) to { error(401, "unauthorized") },
            pic(2) to { error(400, "bad_request") },
            pic(3) to { error(500, "internal") },
            pic(4) to { error(503, "busy") },
            pic(5) to { picture(png(pic(5)), "image/jpeg") },
            pic(6) to {
                MockResponse.Builder().code(200).addHeader("Content-Type", "image/png").body(Buffer().write(png("x".repeat(64))))
                    .onResponseBody(SocketEffect.CloseSocket()).build()
            },
        )
        onFile = { p -> answers[p]?.invoke() ?: answer(p) }
        val rs = answers.keys.map { Row("r1", it) }
        val blocker = File(tempDir, "not-a-folder").apply { writeText("x") }
        val unwritable = AgentFiles(api, db, ImageStore(blocker, clock::get), scope, isOpen = open::get, now = clock::get)
        val r7 = Row("r1", pic(7), unwritable.forChat(CHAT))
        (rs + r7).forEach { r -> assertEquals(r.path, Failed, r.await { it != Loading }) }
        assertEquals(emptyList<String>(), db.agentFileDao().digests())
    }

    // ---- repair ----

    @Test
    fun repairWaitsForRetry() = runBlocking {
        // 17 on a drained dispatcher: demand renewed before the tap. The mark holds the row, not a chain that lost
        // its generation: nothing is created for the returned demand.
        val c = controlled()
        val d = sha(png(P1))
        bind(c.db, 1, P1, d)
        val held = c.row("r1", P1)
        assertEquals(Bound(d), held.last())
        c.a.repair("r1", P1, d, c.a.generation("r1", P1))
        c.runAll() // the repair ends and Room has delivered the removal
        assertEquals(Failed, held.last())
        c.leave(held)
        val back = c.row("r1", P1)
        assertEquals(Failed, back.last())
        c.runAll()
        assertEquals(0, calls.get()) // no ping and no request for the returned demand
        val ping = Hold() // the retry's own ping, held, so the drain that starts it cannot run its settlement
        onPing = { ping.block(); ready() }
        c.a.retry("r1", P1)
        c.runAll()
        assertEquals(1, calls.get()) // the retry's own ping
        ping.arrival()
        ping.release()
        awaitLog { pings() == 1 }
        c.until { back.last() is Bound }
        assertEquals(Bound(d), back.last())
        assertEquals(1, fileCount())

        // The same on the instance's own dispatcher, in a named negative window.
        onPing = { ready() }
        val requests = fileCount()
        bind(1, P1, d)
        val row = Row("r1", P1)
        assertEquals(Bound(d), row.await { it is Bound })
        val a = files.forChat(CHAT)
        a.repair("r1", P1, d, a.generation("r1", P1))
        row.await { it == Failed }
        assertNull(binding())
        quiet("after repair", row)
        assertEquals(requests, fileCount())
        a.retry("r1", P1)
        assertEquals(Bound(d), row.await { it is Bound })
        assertEquals(requests + 1, fileCount())
    }

    /** 17 on a drained dispatcher: the mark, not a request that left before a quiet window, is what holds the row. */
    @Test
    fun repairedMarkHoldsTheReturnedDemand() = runBlocking {
        val c = controlled()
        val d = sha(png(P1))
        bind(c.db, 1, P1, d)
        val r = c.row("r1", P1)
        assertEquals(Bound(d), r.last())
        c.a.repair("r1", P1, d, c.a.generation("r1", P1))
        c.runAll() // the repair ends and Room has delivered the removal
        assertEquals(Failed, r.last())
        c.runAll()
        assertEquals(0, calls.get()) // the mark holds: neither a ping nor a request, under an unknown status
        c.leave(r)
        val back = c.row("r1", P1) // 17: demand renewed before the tap
        assertEquals(Failed, back.last())
        c.runAll()
        assertEquals(0, calls.get())
        val ping = Hold() // the retry's own ping, held, so the drain that starts it cannot run its settlement
        onPing = { ping.block(); ready() }
        c.a.retry("r1", P1)
        c.runAll()
        assertEquals(1, calls.get()) // the retry's own ping
        ping.arrival()
        ping.release()
        c.until { back.last() is Bound }
        assertEquals(Bound(d), back.last())
        assertEquals(1, fileCount())
    }

    @Test
    fun repairChecksDigest() = runBlocking {
        val d = sha(png(P1))
        bind(1, P1, d)
        val row = Row("r1", P1)
        assertEquals(Bound(d), row.await { it is Bound })
        val a = files.forChat(CHAT)
        a.repair("r1", P1, sha(png("other")), a.generation("r1", P1))
        quiet("repair with another digest", row)
        assertEquals(d, binding()?.digest)
        assertEquals(Bound(d), current())
    }

    @Test
    fun staleRepairAfterRebindDeletesNothing() = runBlocking {
        val d = sha(png(P1))
        bind(1, P1, d)
        val row = Row("r1", P1)
        assertEquals(Bound(d), row.await { it is Bound })
        val a = files.forChat(CHAT)
        val gA = a.generation("r1", P1) // row A's bound Retry starts
        val gB = a.generation("r1", P1) // row B's bound Retry starts
        assertEquals(gA, gB)
        a.repair("r1", P1, d, gB)
        row.await { it == Failed }
        a.retry("r1", P1)
        assertEquals(Bound(d), row.await { it is Bound }) // the same bytes bound again
        a.repair("r1", P1, d, gA) // row A's late repair
        quiet("stale repair", row)
        assertEquals(d, binding()?.digest)
        assertEquals(Bound(d), current())
    }

    /**
     * 16c: a leaked repair mark hides behind a binding. Removes the binding, so that the mark would show, and returns
     * the digest the demanded row binds next: it fetches again, and Failed is never seen.
     */
    private suspend fun unmasked(row: Row, gone: String): String {
        db.agentFileDao().deleteIf(CHAT, 1, P1, gone)
        val next = row.await { it != Loading && it != Bound(gone) }
        assertTrue("after the binding went: $next", next is Bound)
        assertFalse("a leaked mark showed: $next", Failed in row.history.value)
        return (next as Bound).digest
    }

    @Test
    fun refusedRepairLeavesStateAlone() = runBlocking {
        val fetches = AtomicInteger() // every fetch brings other bytes, so each new binding is a new digest
        onFile = { picture(png("again ${fetches.incrementAndGet()}")) }
        var d = sha(png("kept"))
        bind(1, P1, d)
        val row = Row("r1", P1)
        assertEquals(Bound(d), row.await { it is Bound })
        val a = files.forChat(CHAT)

        // Case one: the connection is closed. The refused repair is joined while it still is: one that starts late
        // would rightly claim once it is open again.
        val closed = a.generation("r1", P1)
        open.set(false)
        val before = scope.coroutineContext.job.children.toSet()
        val refused = withRepositoryLock {
            a.repair("r1", P1, d, closed)
            addedJob(before) // it waits for this lock, so it is still among the scope's children
        }
        withTimeout(10_000) { refused.join() }
        quiet("repair after close", row)
        assertEquals(d, binding()?.digest)
        open.set(true)
        d = unmasked(row, d)

        // Case two: the generation the caller read is gone: the demand left and came back.
        val left = a.generation("r1", P1)
        row.leave()
        val again = Row("r1", P1)
        assertEquals(Bound(d), again.await { it is Bound })
        a.repair("r1", P1, d, left)
        quiet("repair after the demand left", again)
        assertEquals(d, binding()?.digest)
        d = unmasked(again, d)

        // Case three: the current generation with another digest.
        a.repair("r1", P1, sha(png("other")), a.generation("r1", P1))
        quiet("repair with another digest", again)
        assertEquals(d, binding()?.digest)
        d = unmasked(again, d)

        val requests = fileCount()
        a.retry("r1", P1)
        quiet("retry while bound", again)
        assertEquals(requests, fileCount()) // the binding still wins
        assertEquals(d, binding()?.digest)
    }

    @Test
    fun seamRepairStillWorks() = runBlocking {
        val d = sha(png(P1))
        bind(1, P1, d)
        val row = Row("r1", P1)
        assertEquals(Bound(d), row.await { it is Bound })
        files.forChat(CHAT).repair("r1", P1, d)
        row.await { it == Failed }
        assertNull(binding())
        files.forChat(CHAT).retry("r1", P1)
        assertEquals(Bound(d), row.await { it is Bound })
        assertEquals(1, fileCount())
    }

    @Test
    fun offlineRetryKeepsBinding() {
        // Everything of this instance runs on one test dispatcher and Room runs inline, so advanceUntilIdle() is the
        // point where every effect of the retries has happened.
        val direct = Executor { it.run() }
        val offlineDb = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries()
            .setQueryExecutor(direct).setTransactionExecutor(direct).build()
        val dispatcher = StandardTestDispatcher()
        val offlineScope = CoroutineScope(SupervisorJob() + dispatcher + CoroutineExceptionHandler { _, t -> uncaught.update { it + t } })
        try {
            val d = sha(png(P1))
            runBlocking {
                offlineDb.sessionDao().upsert(
                    SessionEntity(
                        key = CHAT, currentId = CHAT, lineageIds = "", title = null, pinned = false, archived = false,
                        startedAt = 1.0, lastActiveAt = null, messageCount = 0, preview = null, stale = false, existsOnServer = true,
                    ),
                )
                offlineDb.agentFileDao().insert(AgentFileEntity(CHAT, 1, P1, d))
            }
            server.close()
            val offline = AgentFiles(api, offlineDb, store, offlineScope, isOpen = open::get, now = clock::get)
            val a = offline.forChat(CHAT)
            val seen = Collections.synchronizedList(mutableListOf<AttachmentState>())
            offlineScope.launch { a.state("r1", P1).collect { seen += it } }
            dispatcher.scheduler.advanceUntilIdle()
            assertEquals(Bound(d), seen.last())
            a.retry("r1", P1)
            a.retry("r1", P1)
            dispatcher.scheduler.advanceUntilIdle()
            assertEquals(d, runBlocking { offlineDb.agentFileDao().get(CHAT, 1, P1) }?.digest)
            assertEquals(Bound(d), seen.last())
            assertEquals(0, calls.get())
        } finally {
            offlineScope.cancel()
            dispatcher.scheduler.advanceUntilIdle()
            offlineDb.close()
        }
    }

    // ---- fix round 1, ruling A: a settled file verdict survives the loss of demand ----

    @Test
    fun returnKeepsFileVerdicts() = runBlocking {
        onPing = { ready(maxBytes = 64) }
        val d6 = sha(png("broken"))
        bind(1, pic(6), d6)
        onFile = { p ->
            when (p) {
                pic(1) -> error(413, "too_large")
                pic(2) -> picture(png("x".repeat(100))) // a 200 over the cap
                pic(3) -> error(415, "not_a_picture")
                pic(4) -> error(404, "file_unavailable")
                else -> error(500, "internal")
            }
        }
        val expected = linkedMapOf(pic(1) to TooLarge, pic(2) to TooLarge, pic(3) to NotPicture, pic(4) to Unavailable, pic(5) to Failed, pic(6) to Failed)
        val first = expected.keys.associateWith { Row("r1", it) }
        assertEquals(Bound(d6), first.getValue(pic(6)).await { it is Bound })
        files.forChat(CHAT).repair("r1", pic(6), d6) // the repaired Failed
        expected.forEach { (p, s) -> assertEquals(p, s, first.getValue(p).await { it != Loading && it !is Bound }) }
        val requests = fileCount()
        first.values.forEach { it.leave() }
        val again = files.forChat(CHAT)
        val back = expected.keys.associateWith { Row("r1", it, again) }
        expected.forEach { (p, s) -> assertEquals(p, s, back.getValue(p).await { true }) } // the first state
        quiet("after the return", *back.values.toTypedArray())
        expected.forEach { (p, s) -> assertEquals(p, listOf(s), back.getValue(p).history.value) } // and the settled one
        assertEquals(requests, fileCount())
    }

    @Test
    fun retryOnFileVerdictWithTwoCollectorsRequestsOnce() = runBlocking {
        val d3 = sha(png("broken"))
        bind(1, pic(3), d3)
        val answered = ConcurrentHashMap<String, AtomicInteger>()
        onFile = { p ->
            val n = answered.getOrPut(p) { AtomicInteger() }.getAndIncrement()
            when {
                n == 0 && p == pic(1) -> error(404, "file_unavailable")
                n == 0 && p == pic(2) -> error(500, "internal")
                else -> answer(p)
            }
        }
        val other = files.forChat(CHAT)
        val a = (1..3).associate { pic(it) to Row("r1", pic(it)) }
        val b = (1..3).associate { pic(it) to Row("r1", pic(it), other) }
        assertEquals(Bound(d3), b.getValue(pic(3)).await { it is Bound })
        other.repair("r1", pic(3), d3)
        val verdicts = mapOf(pic(1) to Unavailable, pic(2) to Failed, pic(3) to Failed)
        verdicts.forEach { (p, s) ->
            assertEquals(p, s, a.getValue(p).await { it != Loading && it !is Bound })
            assertEquals(p, s, b.getValue(p).await { it != Loading && it !is Bound })
        }
        verdicts.keys.forEach { files.forChat(CHAT).retry("r1", it) }
        verdicts.keys.forEach { p ->
            assertEquals(Bound(sha(png(p))), a.getValue(p).await { it is Bound && it != Bound(d3) })
            assertEquals(Bound(sha(png(p))), b.getValue(p).await { it is Bound && it != Bound(d3) })
        }
        quiet("after one retry each", *(a.values + b.values).toTypedArray())
        assertEquals(listOf(2, 2, 1), (1..3).map { fileCount(pic(it)) })
    }

    @Test
    fun bindingWinsOnReturnEvenIfBoundWhileAway() = runBlocking {
        onFile = { error(413, "too_large") }
        val r = Row("r1", P1)
        assertEquals(TooLarge, r.await { it != Loading })
        r.leave()
        val d = sha(png("bound while away"))
        bind(1, P1, d)
        val again = files.forChat(CHAT)
        val back = Row("r1", P1, again)
        assertEquals(Bound(d), back.await { it is Bound })
        quiet("bound on return", back)
        assertEquals(1, fileCount())
        // N2: precedence alone. The kept verdict stays under the binding; a committed repair comes before that verdict.
        // The repair is joined first: Room may report the removal before the repair has committed its mark.
        val done = HookGate(P1, hold = false)
        files.afterDelete = done.hook
        again.repair("r1", P1, d, again.generation("r1", P1))
        done.joinAttempt()
        // Joining the repair flushes nothing of the row's recorder: it may still end at the TooLarge that Room's removal
        // showed before the repair's mark was set. The state is compared as a fresh collection reads it now.
        val mark = withTimeout(10_000) { again.state("r1", P1).first { it !is Bound && it != Loading } }
        assertEquals(Failed, mark) // the mark, not the TooLarge under it
        assertEquals(1, fileCount())
        again.retry("r1", P1) // clears both
        val kept = withTimeout(10_000) { again.state("r1", P1).first { it != Loading } }
        assertEquals(TooLarge, kept) // the verdict was cleared with the mark: this is the new refusal's
        assertEquals(2, fileCount())
    }

    /**
     * T14 (a) and L4: the kept-verdict overlay without a repair and without a Retry. A binding that goes another way
     * uncovers the verdict it hid: the original reason returns, and nothing is requested for it.
     */
    @Test
    fun removedBindingUncoversTheKeptVerdictWithoutARequest() = runBlocking {
        val settled = Hold() // held, so the drain that starts the demand cannot run the settlement
        onPing = { settled.block(); ready() }
        onFile = { p -> if (p == P1) error(413, "too_large") else error(415, "not_a_picture") }
        val c = controlled()
        val large = c.row("r1", P1)
        val odd = c.row("r1", pic(2))
        awaitLog { pings() == 1 }
        settled.arrival()
        settled.release()
        c.next() // READY settles: two attempts are stamped, and nothing else is queued
        c.runAll() // both send; their refusals are not held
        c.settle { large.last() == TooLarge && odd.last() == NotPicture }
        c.leave(large)
        c.leave(odd)
        val d1 = sha(png("bound meanwhile"))
        val d2 = sha(png("bound meanwhile 2"))
        bind(c.db, 1, P1, d1) // other writers' bindings, over the kept verdicts
        bind(c.db, 1, pic(2), d2)
        val back1 = c.row("r1", P1)
        val back2 = c.row("r1", pic(2))
        assertEquals(Bound(d1), back1.last())
        assertEquals(Bound(d2), back2.last())
        val created = calls.get()
        c.db.agentFileDao().deleteIf(CHAT, 1, P1, d1) // the bindings go another way: no repair, no Retry
        c.db.agentFileDao().deleteIf(CHAT, 1, pic(2), d2)
        c.runAll()
        assertEquals(TooLarge, back1.last()) // the original reasons return...
        assertEquals(NotPicture, back2.last())
        assertEquals(created, calls.get()) // ...and nothing is requested for them
        assertEquals(2, c.a.generation("r1", P1)) // one stamp at the first demand, one raise at the departure
        assertEquals(2, c.a.generation("r1", pic(2)))
    }

    @Test
    fun statusVerdictsFollowStatusOnReturn() = runBlocking {
        onPing = { bare(500) }
        val failed = Row("r1", pic(1))
        assertEquals(Failed, failed.await { it != Loading }) // a status-level Failed
        failed.leave()
        onPing = { bare(404) }
        files.check()
        awaitStatus(AddonStatus.NEEDED)
        val off = Row("r1", pic(2))
        assertEquals(Off, off.await { it != Loading })
        off.leave()
        onPing = { ready() }
        files.check()
        awaitStatus(AddonStatus.READY)
        val again = files.forChat(CHAT)
        assertEquals(Bound(sha(png(pic(1)))), Row("r1", pic(1), again).await { it is Bound })
        assertEquals(Bound(sha(png(pic(2)))), Row("r1", pic(2), again).await { it is Bound })
        assertEquals(2, fileCount())
    }

    @Test
    fun interruptedLoadingRestarts() = runBlocking {
        val x = png("x")
        val y = png("y")
        val first = Hold()
        firstThen({ first.block(); picture(x) }, { picture(y) })
        val r = Row("r1", P1)
        first.arrival()
        r.leave()
        first.release()
        val back = Row("r1", P1, files.forChat(CHAT))
        assertEquals(Bound(sha(y)), back.await { it is Bound })
        assertEquals(2, fileCount())
    }

    @Test
    fun freshInstanceInheritsNoVerdict() = runBlocking {
        firstThen({ error(413, "too_large") }, { answer(P1) })
        assertEquals(TooLarge, Row("r1", P1).await { it != Loading })
        val next = AgentFiles(api, db, store, scope, isOpen = open::get, now = clock::get)
        assertEquals(Bound(sha(png(P1))), Row("r1", P1, next.forChat(CHAT)).await { it is Bound })
        assertEquals(2, fileCount())
    }

    // ---- ruling B: the binding is the first input of the displayed state ----

    @Test
    fun heldFailureAfterBindingKeepsBound() = runBlocking {
        val seen = ConcurrentHashMap<String, AtomicInteger>() // the first answer of a path fails, every later one is a picture
        onFile = { p ->
            if (seen.getOrPut(p) { AtomicInteger() }.getAndIncrement() > 0) answer(p)
            else if (p == P1) error(404, "file_unavailable")
            else bare(404)
        }
        val gate = HookGate(P1)
        files.afterAnswer = gate.hook
        val r = Row("r1", P1)
        gate.arrival()
        val d = sha(png("bound meanwhile"))
        bind(1, P1, d)
        assertEquals(Bound(d), r.await { it is Bound })
        gate.release()
        gate.joinAttempt()
        assertEquals(Bound(d), current())
        // I3: the binding goes another way, with the collectors present and no Retry. The answer it hid was no verdict.
        db.agentFileDao().deleteIf(CHAT, 1, P1, d)
        assertEquals(Bound(sha(png(P1))), r.await { it != Bound(d) && it != Loading }) // one new file
        assertEquals(2, fileCount(P1))
        assertFalse(Unavailable in r.history.value)

        // The same with a held route 404: while bound it neither marks the status stale nor pings.
        val route = HookGate(pic(2))
        files.afterAnswer = route.hook
        val pingsBefore = pings()
        val r2 = Row("r1", pic(2))
        route.arrival()
        val d2 = sha(png("bound meanwhile 2"))
        bind(1, pic(2), d2)
        assertEquals(Bound(d2), r2.await { it is Bound })
        route.release()
        route.joinAttempt()
        assertTrue(files.readyNow()) // not marked stale
        quiet("route 404 while bound", r2)
        assertEquals(pingsBefore, pings()) // and no re-ping
        db.agentFileDao().deleteIf(CHAT, 1, pic(2), d2)
        assertEquals(Bound(sha(png(pic(2)))), r2.await { it != Bound(d2) && it != Loading })
        assertEquals(2, fileCount(pic(2)))
        assertTrue(files.readyNow())
    }

    @Test
    fun bindingDuringStatusWaitStaysBound() = runBlocking {
        onPing = { bare(404) }
        val r = Row("r1", P1)
        assertEquals(Off, r.await { it != Loading })
        val d = sha(png("bound meanwhile"))
        bind(1, P1, d)
        assertEquals(Bound(d), r.await { it is Bound })
        onPing = { bare(500) }
        files.check()
        awaitStatus(AddonStatus.ERROR)
        quiet("status change while bound", r)
        assertEquals(Bound(d), current())
        assertEquals(0, fileCount())

        // A check abandoned while bound wakes no row ping: the binding, not a parked chain, holds the row.
        val before = scope.coroutineContext.job.children.toSet()
        val h = Hold()
        onPing = { h.block(); ready() }
        files.check()
        h.arrival()
        val ping = addedJob(before)
        ping.cancel()
        withTimeout(10_000) { ping.join() }
        h.release()
        assertEquals(AddonStatus.UNKNOWN, files.status.value)
        quiet("abandoned check while bound", r)
        assertEquals(AddonStatus.UNKNOWN, files.status.value) // no ping of this row
        assertEquals(Bound(d), current())
        assertEquals(0, fileCount())
    }

    @Test
    fun secondCollectorSeesBound() = runBlocking {
        val d = sha(png("kept"))
        bind(1, P1, d)
        val r = Row("r1", P1)
        assertEquals(Bound(d), r.await { it is Bound })
        val h = Hold()
        onPing = { h.block(); ready() }
        files.check()
        h.arrival()
        val second = Row("r1", P1, files.forChat(CHAT))
        assertEquals(Bound(d), second.await { true })
        h.release()
        awaitStatus(AddonStatus.READY)
        quiet("a second collector while bound", r, second)
        assertEquals(listOf<AttachmentState>(Bound(d)), second.history.value)
        assertEquals(0, fileCount())
    }

    @Test
    fun stillBoundNeverLoadingOnReturn() = runBlocking {
        val d = sha(png("kept"))
        bind(1, P1, d)
        val r = Row("r1", P1)
        assertEquals(Bound(d), r.await { it is Bound })
        r.leave()
        val back = Row("r1", P1, files.forChat(CHAT))
        assertEquals(Bound(d), back.await { true })
        quiet("return while bound", back)
        assertEquals(listOf<AttachmentState>(Bound(d)), back.history.value)
    }

    // ---- ruling C: generations are owned ----

    @Test
    fun supersededChainCannotStamp() = runBlocking {
        val y = png("y")
        val sent = Hold()
        onFile = { sent.block(); picture(y) }
        val settled = Hold() // held, so the drain that starts the demand cannot run the settlement
        onPing = { settled.block(); ready() }
        val c = controlled()
        val a = c.row("r1", P1)
        settled.arrival()
        settled.release()
        c.next() // READY settles: one attempt is stamped and installed here; only its dispatch is left queued
        assertEquals(1, c.a.generation("r1", P1)) // stamped at the reservation, before any body ran
        assertEquals(1, calls.get()) // the ping only
        c.a.retry("r1", P1) // the successor has its own number before either body runs
        assertEquals(3, c.a.generation("r1", P1))
        c.runAll() // both bodies: the superseded one may neither stamp again nor send
        assertEquals(2, calls.get())
        sent.arrival() // the successor's request, and the only one
        sent.release()
        c.until { a.last() is Bound }
        assertEquals(Bound(sha(y)), a.last())
        assertEquals(sha(y), c.db.agentFileDao().get(CHAT, 1, P1)?.digest)
        assertEquals(1, fileCount())
        assertEquals(3, c.a.generation("r1", P1))
    }

    @Test
    fun supersededReservationDetachedByLeave() = runBlocking {
        val y = png("y")
        val sent = Hold()
        onFile = { sent.block(); picture(y) }
        val settled = Hold() // held, so the drain that starts the demand cannot run the settlement
        onPing = { settled.block(); ready() }
        val c = controlled()
        val a = c.row("r1", P1)
        settled.arrival()
        settled.release()
        c.next() // READY settles: one attempt is stamped and installed
        val dispatch = c.park() // its body's dispatch, held before entry
        assertEquals(1, c.a.generation("r1", P1))
        c.leave(a) // the last collector leaves before that body ran: the reservation is detached
        assertEquals(2, c.a.generation("r1", P1))
        c.giveBack(dispatch) // drained: the body the departure cancelled still starts, finds itself superseded, and retires without fetching
        c.runAll()
        assertEquals(1, calls.get())
        val b = c.row("r1", P1, c.files.forChat(CHAT)) // a new demand stamps its own attempt
        assertEquals(3, c.a.generation("r1", P1))
        assertEquals(2, calls.get()) // the detached reservation sent nothing: one ping, one file call
        sent.arrival()
        sent.release()
        c.until { b.last() is Bound }
        assertEquals(Bound(sha(y)), b.last())
        assertEquals(sha(y), c.db.agentFileDao().get(CHAT, 1, P1)?.digest)
        assertEquals(1, fileCount())
    }

    /**
     * T14 (c): reserved workers held before their entry are let go only after their successors sent, and their answers
     * are held. One was superseded by a Retry, one by a departure whose demand is back: neither runs a hook, sends a
     * request or stamps.
     */
    @Test
    fun supersededWorkerLetGoLastStaysSilent() = runBlocking {
        val settled = Hold() // held, so both rows are at their wait before the status settles
        onPing = { settled.block(); ready() }
        val held = heldPaths(pic(1), pic(2)) // the successors' answers
        val c = controlled()
        val hooks = AtomicInteger() // beforeSlot calls
        c.files.beforeSlot = { hooks.incrementAndGet() }
        val r1 = c.row("r1", pic(1))
        val r2 = c.row("r2", pic(2))
        awaitLog { pings() == 1 }
        settled.arrival()
        settled.release()
        c.next() // READY settles: two attempts are stamped, and only their dispatches are queued
        val old = c.park() // both, held before entry
        assertEquals(1, c.a.generation("r1", pic(1)))
        assertEquals(1, c.a.generation("r2", pic(2)))
        c.a.retry("r1", pic(1)) // superseded by a Retry
        c.runAll() // the successor's body runs to its request
        held.getValue(pic(1)).arrival()
        c.leave(r2) // superseded by the departure of its demand...
        val back = c.row("r2", pic(2)) // ...which is back before the old dispatch is drained
        held.getValue(pic(2)).arrival()
        assertEquals(2, hooks.get())
        assertEquals(3, calls.get()) // the ping, and the two successors' requests
        assertEquals(3, c.a.generation("r1", pic(1)))
        assertEquals(3, c.a.generation("r2", pic(2)))
        c.giveBack(old)
        c.runAll() // the two old workers are let go
        assertEquals(2, hooks.get()) // no hook call...
        assertEquals(3, calls.get()) // ...no request...
        assertEquals(3, c.a.generation("r1", pic(1))) // ...and no stamp, by either
        assertEquals(3, c.a.generation("r2", pic(2)))
        held.values.forEach { it.release() }
        c.until { r1.last() is Bound && back.last() is Bound }
        assertEquals(Bound(sha(png(pic(1)))), r1.last()) // only the successors bind
        assertEquals(Bound(sha(png(pic(2)))), back.last())
        assertEquals(2, fileCount())
    }

    @Test
    fun retryDuringAdmissionLookupBindsNew() = runBlocking {
        val x = png("x")
        val y = png("y")
        val second = Hold()
        firstThen({ picture(x) }, { second.block(); picture(y) })
        val answered = HookGate(P1)
        files.afterAnswer = answered.hook
        val r = Row("r1", P1)
        answered.arrival()
        val lookup = roomGate.holdNext()
        answered.release()
        lookup.arrival() // the admission's first database read is held
        files.forChat(CHAT).retry("r1", P1)
        second.arrival() // the retry's attempt sent its request
        lookup.release()
        answered.joinAttempt()
        assertNull(binding())
        assertNull(store.file(sha(x)))
        assertEquals(0, puts.get())
        second.release()
        assertEquals(Bound(sha(y)), r.await { it is Bound })
    }

    @Test
    fun retryAfterAdmissionClaimLetsCommitFinish() = runBlocking {
        val x = png(P1)
        val y = png("y")
        val second = Hold()
        firstThen({ picture(x) }, { second.block(); picture(y) }) // the retry brings other bytes, held
        val inside = HookGate(P1)
        files.beforeInsert = inside.hook
        val answers = AtomicInteger()
        val firstAttempt = CompletableDeferred<Job>()
        val secondAnswered = CompletableDeferred<Job>() // the retry's answer, with the job of the attempt that brought it
        // Each attempt's own job, read where it is the outer attempt: inside the shield the job is the shield block's own.
        files.afterAnswer = {
            val job = currentCoroutineContext().job
            if (answers.incrementAndGet() == 1) firstAttempt.complete(job) else if (answers.get() == 2) secondAnswered.complete(job)
        }
        val r = Row("r1", P1)
        inside.arrival() // admitted: past the claim, inside the shield
        files.forChat(CHAT).retry("r1", P1)
        second.arrival() // the retry's own request is held at the server: nothing it brings can count yet
        inside.release()
        withTimeout(10_000) { firstAttempt.await().join() } // the first attempt has ended: its commit is complete
        assertEquals(sha(x), binding()?.digest) // the admitted commit finished, before the retry could bind
        second.release()
        val retryAttempt = withTimeout(10_000) { secondAnswered.await() }
        withTimeout(10_000) { retryAttempt.join() } // the retry's own attempt has ended
        assertEquals(Bound(sha(x)), r.await { it is Bound }) // Room has delivered the admitted binding: the window starts settled
        quiet("the retry's own attempt ends AlreadyBound", r)
        assertEquals(sha(x), binding()?.digest)
        assertEquals(Bound(sha(x)), r.await { true })
        assertNull(store.file(sha(y)))
    }

    @Test
    fun retryDuringRepairDeleteBindsNew() = runBlocking {
        val d = sha(png("broken"))
        bind(1, P1, d)
        val r = Row("r1", P1)
        assertEquals(Bound(d), r.await { it is Bound })
        val sent = Hold()
        onFile = { p -> sent.block(); answer(p) }
        val deleted = HookGate(P1)
        files.afterDelete = deleted.hook
        val answered = HookGate(P1, hold = false)
        files.afterAnswer = answered.hook
        val a = files.forChat(CHAT)
        a.repair("r1", P1, d, a.generation("r1", P1))
        deleted.arrival() // the row is gone; the repair has not decided yet
        a.retry("r1", P1)
        sent.arrival() // the retry's attempt is stamped and sent
        deleted.release()
        deleted.joinAttempt()
        sent.release()
        answered.joinAttempt()
        assertEquals(sha(png(P1)), binding()?.digest)
        assertEquals(Bound(sha(png(P1))), r.await { it is Bound && it != Bound(d) })
    }

    /** The Retry-during-delete barrier on a drained dispatcher: the old token suppresses the returned demand no more. */
    @Test
    fun retryDuringRepairDeleteDetachesTheToken() = runBlocking {
        val d = sha(png("broken"))
        val c = controlled()
        bind(c.db, 1, P1, d)
        val r = c.row("r1", P1)
        assertEquals(Bound(d), r.last())
        val deleted = HookGate(P1)
        c.files.afterDelete = deleted.hook
        c.a.repair("r1", P1, d, c.a.generation("r1", P1))
        c.runAll() // the row is gone from Room; the repair has not decided
        deleted.arrival()
        assertEquals(Loading, r.last()) // an eligible absence that the provisional token holds back
        val created = calls.get()
        c.a.retry("r1", P1) // while the repair is held
        c.runAll()
        assertTrue("the old token still suppressed the retry: ${calls.get()} calls", calls.get() > created)
        deleted.release()
        c.runAll()
        c.until { r.last() is Bound && r.last() != Bound(d) }
        assertEquals(Bound(sha(png(P1))), r.last())
        assertEquals(2, calls.get()) // one ping and one request, the repair's late success changed nothing
    }

    @Test
    fun repairTwiceKeepsMark() = runBlocking {
        val d = sha(png("broken"))
        bind(1, P1, d)
        val r = Row("r1", P1)
        assertEquals(Bound(d), r.await { it is Bound })
        val a = files.forChat(CHAT)
        val first = HookGate(P1, hold = false)
        files.afterDelete = first.hook
        a.repair("r1", P1, d, a.generation("r1", P1))
        first.joinAttempt() // repair one has ended: its mark is set and its counter raised
        assertEquals(Failed, r.await { it == Failed })
        assertNull(binding())
        val second = HookGate(P1, hold = false)
        files.afterDelete = second.hook
        a.repair("r1", P1, d, a.generation("r1", P1)) // deletes nothing
        second.joinAttempt()
        r.leave()
        val back = Row("r1", P1, files.forChat(CHAT))
        assertEquals(Failed, back.await { true })
        quiet("return after a second repair", back)
        assertEquals(listOf<AttachmentState>(Failed), back.history.value)
        assertEquals(0, fileCount())
        a.retry("r1", P1)
        assertEquals(Bound(sha(png(P1))), back.await { it is Bound })
        assertEquals(1, fileCount())
    }

    @Test
    fun failingRepairDeleteLeavesBoundAndMark() = runBlocking {
        val d = sha(png("kept"))
        bind(1, P1, d)
        val r = Row("r1", P1)
        assertEquals(Bound(d), r.await { it is Bound })
        sqlite.execSQL("CREATE TRIGGER no_delete BEFORE DELETE ON AgentFileEntity BEGIN SELECT RAISE(ABORT, 'test'); END")
        val decided = HookGate(P1, hold = false)
        files.afterDelete = decided.hook
        val a = files.forChat(CHAT)
        a.repair("r1", P1, d, a.generation("r1", P1))
        decided.arrival()
        decided.joinAttempt()
        assertEquals("an exception reached the scope's handler", emptyList<Throwable>(), uncaught.value)
        assertEquals(d, binding()?.digest)
        assertEquals(Bound(d), current())
        sqlite.execSQL("DROP TRIGGER no_delete")
        db.agentFileDao().deleteIf(CHAT, 1, P1, d) // the binding goes another way: the mark was not left set
        assertEquals(Bound(sha(png(P1))), r.await { it != Bound(d) && it != Loading }) // a leaked mark would show Failed
        assertEquals(1, fileCount())
    }

    @Test
    fun repairWithoutCollectorRefused() = runBlocking {
        val d = sha(png("kept"))
        bind(1, P1, d)
        val r = Row("r1", P1)
        assertEquals(Bound(d), r.await { it is Bound })
        r.leave()
        val a = files.forChat(CHAT)
        a.repair("r1", P1, d, a.generation("r1", P1)) // current generation, open: only "no collector" refuses
        quiet("repair without a collector")
        assertEquals(d, binding()?.digest)
        assertEquals(Bound(d), Row("r1", P1, a).await { it is Bound })
    }

    // ---- ruling D: the route 404 decides from its own ping ----

    @Test
    fun routeNotFoundDecidesFromItsOwnPing() = runBlocking {
        val third = Hold() // the check made right after the re-ping: held, so that no later readyNow() can say READY
        val arrivals = AtomicInteger()
        onPing = { if (arrivals.incrementAndGet() == 3) third.block(); ready() }
        files.check()
        awaitStatus(AddonStatus.READY)
        val armed = AtomicBoolean(false)
        val once = AtomicBoolean(false)
        // Runs inside the settlement of the re-ping: a check right after it, before the attempt decides.
        val reader = rows.launch(Dispatchers.Unconfined) {
            files.status.collect { if (it == AddonStatus.READY && armed.compareAndSet(true, false)) files.check() }
        }
        onFile = { if (once.compareAndSet(false, true)) armed.set(true); bare(404) }
        val attempt = HookGate(P1, hold = false)
        files.afterAnswer = attempt.hook
        val r = Row("r1", P1)
        attempt.joinAttempt() // it decided and ended while the third check is held
        assertEquals(Failed, current()) // from its own ping's READY, not from a readiness asked later
        third.arrival()
        third.release()
        awaitStatus(AddonStatus.READY)
        assertEquals(Failed, r.await { it != Loading })
        quiet("after the re-ping and a check right after it", r)
        assertEquals(1, fileCount(P1))
        assertEquals(3, pings())
        withTimeout(10_000) { reader.cancelAndJoin() } // the reader lives as long as the test: it ends here, bounded
    }

    @Test
    fun staleRouteNotFoundNeitherMarksNorPings() = runBlocking {
        firstThen({ bare(404) }, { answer(P1) })
        val gate = HookGate(P1)
        files.afterAnswer = gate.hook
        val r = Row("r1", P1)
        gate.arrival()
        files.forChat(CHAT).retry("r1", P1)
        assertEquals(Bound(sha(png(P1))), r.await { it is Bound })
        gate.release()
        gate.joinAttempt()
        assertTrue(files.readyNow())
        assertEquals(AddonStatus.READY, files.status.value)
        assertEquals(1, pings())
    }

    @Test
    fun checksAtTheMarkJoinTheRePing() = runBlocking {
        files.check()
        awaitStatus(AddonStatus.READY)
        val reping = Hold()
        onFile = { onPing = { reping.block(); ready() }; bare(404) }
        val r = Row("r1", P1)
        reping.arrival() // marked stale and started the attempt's re-ping
        files.check()
        files.checkIfStale()
        reping.release()
        assertEquals(Failed, r.await { it != Loading })
        quiet("after the joined re-ping", r)
        assertEquals(2, pings())
        assertEquals(1, fileCount())
    }

    /**
     * No permit is held for a route 404's re-ping: a queued waiter takes the freed slot, and decides, while that re-ping
     * and the other holder's answer are still held.
     */
    @Test
    fun rePingHoldsNoSlot() = runBlocking {
        val settled = Hold()
        val route = Hold()
        val other = Hold()
        val own = Hold()
        val reping = Hold()
        onPing = { settled.block(); ready() }
        onFile = { p ->
            when (p) {
                pic(1) -> { route.block(); bare(404) } // a route 404, once released
                pic(2) -> { other.block(); error(500, "internal") } // holds its slot throughout
                else -> { own.block(); answer(p) }
            }
        }
        val c = controlled()
        val failed = HookGate(pic(1)) // the holder's failed answer, held before its route step
        c.files.afterAnswer = failed.hook
        val waiter = AtomicReference<Job?>()
        c.files.beforeSlot = { p -> if (p == P1) waiter.set(currentCoroutineContext().job) }
        val h1 = c.row("r1", pic(1))
        val h2 = c.row("r2", pic(2))
        awaitLog { pings() == 1 }
        settled.arrival()
        settled.release()
        c.next() // READY settles: the two holders' attempts are stamped, and nothing else is queued
        c.runAll() // both take a slot; their answers are held at the server
        route.arrival()
        other.arrival()
        val r = c.row("r1", P1) // the waiter: stamped, and waiting for a slot
        assertNotNull(waiter.get())
        assertEquals(false, waiter.get()!!.isCompleted)
        val created = calls.get()
        onPing = { reping.block(); ready() }
        route.release()
        c.settle { failed.taken() } // its 404 is back, held at the hook: the step below is the whole route step
        failed.release()
        c.next() // the holder's route step: it returns its slot, marks the status stale and starts its re-ping
        c.runAll() // the re-ping is held at the server; the waiter takes the freed slot
        reping.arrival()
        assertEquals(true, waiter.get()!!.isCompleted) // it decided while the re-ping and the other answer are held
        assertEquals(created + 1, calls.get()) // the re-ping alone: under CHECKING the waiter sends nothing
        assertEquals(AddonStatus.CHECKING, c.files.status.value)
        reping.release()
        awaitLog { pings() == 2 }
        c.next() // READY settles: the waiter's entry stamps a fresh attempt, and the holder decides from that flight
        c.runAll()
        assertEquals(created + 2, calls.get()) // the waiter's request; the holder sends no second one
        assertEquals(Failed, h1.last()) // READY at the route step is a file-level Failed
        awaitLog { fileCount(P1) == 1 } // the waiter's answer is held at the server
        other.release()
        c.settle { h2.last() == Failed }
        own.release()
        c.until { r.last() is Bound }
        assertEquals(Bound(sha(png(P1))), r.last())
        assertEquals(1, fileCount(pic(1)))
        assertEquals(3, fileCount())
    }

    // ---- ruling E: the ping's life ----

    @Test
    fun closeWhilePingHeldPublishesNothing() = runBlocking {
        val h = Hold()
        onPing = { h.block(); ready() }
        files.check()
        h.arrival()
        val ping = scope.coroutineContext.job.children.single()
        open.set(false)
        h.release()
        withTimeout(10_000) { ping.join() }
        assertEquals(AddonStatus.UNKNOWN, files.status.value)
        assertNull(files.limits.value)
        assertFalse(files.readyNow())
    }

    @Test
    fun readyNowFalseOnceClosed() = runBlocking {
        files.check()
        awaitStatus(AddonStatus.READY)
        assertTrue(files.readyNow())
        open.set(false)
        assertFalse("readyNow() must be false at once: only the close flag moved", files.readyNow())
        clock.addAndGet(600_000) // stale as well: checkIfStale() would ping an open connection
        assertFalse(files.readyNow())
        files.check() // no ping on a closed connection
        files.checkIfStale()
        quiet("closed")
        assertEquals(AddonStatus.READY, files.status.value)
        assertEquals(1, calls.get())
    }

    @Test
    fun cancelledFirstPingThenDemandPingsOnce() = runBlocking {
        val h = Hold()
        onPing = { h.block(); ready() }
        files.check()
        h.arrival()
        val ping = scope.coroutineContext.job.children.single()
        ping.cancel()
        withTimeout(10_000) { ping.join() }
        h.release()
        assertEquals(AddonStatus.UNKNOWN, files.status.value)
        assertNull(files.limits.value)
        onPing = { ready() }
        assertEquals(Bound(sha(png(P1))), Row("r1", P1).await { it is Bound })
        assertEquals(2, pings())
    }

    @Test
    fun cancelledPingAfterReadyLeavesNoDeadFlight() = runBlocking {
        files.check()
        awaitStatus(AddonStatus.READY)
        scopeIdle() // the first flight has ended: the job found below can only be the second
        clock.addAndGet(600_000)
        val h = Hold()
        onPing = { h.block(); ready() }
        files.check()
        h.arrival()
        assertEquals(AddonStatus.CHECKING, files.status.value)
        val ping = scope.coroutineContext.job.children.single()
        ping.cancel()
        withTimeout(10_000) { ping.join() }
        h.release()
        assertEquals(AddonStatus.UNKNOWN, files.status.value)
        assertNull(files.limits.value)
        onPing = { ready() }
        assertEquals(Bound(sha(png(P1))), Row("r1", P1).await { it is Bound }) // a new demand pings once more
        assertEquals(3, pings())
    }

    @Test
    fun cancelledPingWakesItsWaiter() = runBlocking {
        val needed = Hold() // held, so the drain that starts the demand cannot run the settlement
        onPing = { needed.block(); bare(404) }
        val c = controlled()
        val r = c.row("r1", P1)
        needed.arrival()
        needed.release()
        c.next() // NEEDED settles
        c.runAll()
        assertEquals(Off, r.last()) // the row is at its status wait
        val before = c.scope.coroutineContext.job.children.toSet()
        val h = Hold()
        onPing = { h.block(); ready() }
        c.files.check()
        c.runAll()
        h.arrival() // the check's ping is held
        assertEquals(Loading, r.last()) // from Off: the row waits on the running ping
        val ping = (c.scope.coroutineContext.job.children.toSet() - before).single()
        val created = calls.get()
        val replacement = Hold() // the woken row's own ping: held, so it cannot end inside the drain
        onPing = { replacement.block(); ready() }
        ping.cancel()
        c.until { ping.isCompleted } // its call aborted, the flight abandoned: UNKNOWN; the woken row reserves its own ping
        c.runAll()
        assertEquals(created + 1, calls.get()) // one more ping created. None would mean the waiter still sleeps.
        h.release()
        replacement.arrival()
        replacement.release()
        awaitLog { pings() == 3 }
        c.until { r.last() is Bound }
        assertEquals(Bound(sha(png(P1))), r.last()) // woken, it pinged once more
        assertEquals(3, pings())
    }

    /**
     * A flight cancelled before its first dispatch still ends: UNKNOWN after the drain, and the next check is a real ping,
     * not a wait on the dead flight.
     */
    @Test
    fun flightCancelledBeforeItsFirstDispatchEnds() = runBlocking {
        val c = controlled()
        val h = Hold()
        onPing = { h.block(); ready() }
        c.files.check()
        val flight = c.scope.coroutineContext.job.children.single()
        val parked = c.park() // the reserved flight's dispatch, held before entry: the cancellation comes first
        flight.cancel()
        val real = Hold() // the answer of the next check's ping, held
        onPing = { real.block(); ready() }
        h.release()
        c.giveBack(parked)
        c.settle { flight.isCompleted } // its body starts, and ends the flight
        assertEquals(AddonStatus.UNKNOWN, c.files.status.value)
        assertNull(c.files.limits.value)
        assertEquals(false, c.files.readyNow())
        assertEquals(true, flight.isCompleted)
        val created = calls.get() // a cancelled flight that still created its call is T17, closed by ruling: not this test's
        c.files.check()
        c.runAll()
        assertEquals(created + 1, calls.get()) // one more call: the dead flight is not joined again
        real.arrival()
        real.release()
        c.next() // READY settles
        c.runAll()
        assertEquals(AddonStatus.READY, c.files.status.value)
        assertEquals(true, c.files.readyNow())
    }

    // ---- ruling F: read-side database failures ----

    @Test
    fun lookupFailureGivesFailedThenRetryBinds() = runBlocking {
        val settled = Hold() // held, so the drain that starts the demand cannot run the settlement
        onPing = { settled.block(); ready() }
        val c = controlled()
        val r = c.row("r1", P1)
        settled.arrival()
        settled.release()
        c.next() // READY settles: one attempt is stamped, its dispatch still queued
        val atSlot = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        val attempt = AtomicReference<Job?>()
        c.files.beforeSlot = { p ->
            attempt.set(currentCoroutineContext().job)
            if (p == P1) {
                atSlot.complete(Unit)
                withTimeout(10_000) { go.await() }
            }
        }
        c.runAll() // the attempt's body runs to the slot and waits there
        withTimeout(10_000) { atSlot.await() }
        sqliteOf(c.db).execSQL("ALTER TABLE AgentFileEntity RENAME TO AgentFileEntityAway") // its lookup now throws
        go.complete(Unit)
        c.runAll()
        withTimeout(10_000) { attempt.get()!!.join() } // the failed lookup has ended
        assertEquals(Failed, r.last()) // a failed read is a file-level Failed
        assertEquals(0, fileCount())
        sqliteOf(c.db).execSQL("ALTER TABLE AgentFileEntityAway RENAME TO AgentFileEntity")
        val second = Hold()
        onFile = { p -> second.block(); answer(p) }
        val created = calls.get()
        c.files.beforeSlot = {}
        c.a.retry("r1", P1)
        c.runAll() // the retry's reconciliation: the replacement is stamped and its call created, nothing else awaited
        assertEquals(created + 1, calls.get()) // one more file call. Zero would mean nothing replaced the dead attempt.
        second.arrival()
        second.release()
        c.until { r.last() is Bound }
        assertEquals(Bound(sha(png(P1))), r.last())
        assertEquals(1, fileCount())
        assertEquals(3, c.a.generation("r1", P1)) // two stamps and the retry: the commit's readback stamped nothing
    }

    /**
     * T14 (b) and L5: the old watcher's delivery is held across a commit and across an independent removal, so Room's
     * re-query yields the null it yielded before and delivers nothing. The readback's fresh observation is what lets
     * the row go on: exactly one replacement request, then Bound. The same after a positive slot lookup is
     * [aPositiveLookupReadsBackWhatTheOldWatcherMissed].
     */
    @Test
    fun readbackObservesWhatTheOldWatcherMissed() = runBlocking {
        val settled = Hold()
        val second = Hold()
        val x = png("x")
        val y = png("y")
        onPing = { settled.block(); ready() }
        firstThen({ picture(x) }, { second.block(); picture(y) })
        val c = controlled()
        val inside = HookGate(P1)
        c.files.beforeInsert = inside.hook
        val r = c.row("r1", P1)
        awaitLog { pings() == 1 }
        settled.arrival()
        settled.release()
        c.next() // READY settles: the attempt is stamped, and nothing else is queued
        c.settle { inside.taken() } // it sent, was admitted, and is in the shield before its insert
        inside.release()
        c.next() // the insert: Room queues the old watcher's re-query behind this task, before what the commit does next
        val held = c.park() // that delivery, taken out of the queue before it ran
        c.db.agentFileDao().deleteIf(CHAT, 1, P1, sha(x)) // an independent removal, before any non-null delivery
        val created = calls.get()
        c.giveBack(held)
        c.runAll()
        assertEquals(created + 1, calls.get()) // exactly one replacement request, before anything is awaited of it
        assertFalse(Bound(sha(x)) in r.history.value) // the binding that was, and went, was never shown
        second.arrival()
        second.release()
        c.until { r.last() is Bound }
        assertEquals(Bound(sha(y)), r.last())
        assertEquals(sha(y), c.db.agentFileDao().get(CHAT, 1, P1)?.digest)
        assertEquals(2, fileCount())
    }

    /**
     * T14 (b) and L5, after a positive slot lookup: the old watcher's delivery is held across the lookup and across an
     * independent removal. Room's re-query yields the null it yielded before and delivers nothing. The readback's fresh
     * observation is what lets the row go on: exactly one replacement request, then Bound, and the lookup's readback
     * stamped nothing.
     */
    @Test
    fun aPositiveLookupReadsBackWhatTheOldWatcherMissed() = runBlocking {
        val settled = Hold() // held, so the drain that starts the demand cannot run the settlement
        val third = Hold()
        onPing = { settled.block(); ready() }
        onFile = { third.block(); answer(it) }
        val c = controlled()
        val r = c.row("r2", pic(2)) // its first snapshot is an absence that waits for the status
        awaitLog { pings() == 1 }
        settled.arrival()
        settled.release()
        c.next() // READY settles: the attempt is stamped, and nothing else is queued
        val d = sha(png("bound meanwhile"))
        bind(c.db, 2, pic(2), d) // Room queues the old watcher's re-query behind that dispatch
        c.next() // the attempt's body: its lookup finds the binding and its readback installs a new watcher, all in this task
        val missed = c.park() // the old watcher's delivery and cancellation and the new one's start, none of them run yet
        c.db.agentFileDao().deleteIf(CHAT, 2, pic(2), d) // the binding goes before any non-null delivery
        val created = calls.get()
        c.giveBack(missed)
        c.runAll()
        assertEquals(created + 1, calls.get()) // exactly one replacement request
        assertFalse(Bound(d) in r.history.value)
        third.arrival()
        third.release()
        c.until { r.last() is Bound }
        assertEquals(Bound(sha(png(pic(2)))), r.last())
        assertEquals(2, c.a.generation("r2", pic(2))) // the lookup's readback stamped nothing: one stamp, one replacement
        assertEquals(1, fileCount())
    }

    // ---- the lens review's test items ----

    @Test
    fun sameLimitsPingKeepsGeneration() = runBlocking {
        val gate = HookGate(P1)
        files.afterAnswer = gate.hook
        Row("r1", P1)
        gate.arrival()
        files.check() // settles READY with the same limits before the commit
        awaitStatus(AddonStatus.READY)
        gate.release()
        gate.joinAttempt()
        assertEquals(sha(png(P1)), binding()?.digest)
        assertEquals(1, fileCount())
        assertEquals(1, puts.get())
    }

    @Test
    fun retryDuringSlotWaitSendsOnlyTheNewAttempt() = runBlocking {
        val held = heldPaths(pic(1), pic(2))
        val waiter = HookGate(pic(3), hold = false)
        files.beforeSlot = waiter.hook
        Row("r1", pic(1))
        Row("r1", pic(2))
        held.getValue(pic(1)).arrival()
        held.getValue(pic(2)).arrival()
        val r3 = Row("r1", pic(3))
        waiter.arrival()
        files.forChat(CHAT).retry("r1", pic(3)) // the waiting attempt is no longer current
        held.values.forEach { it.release() }
        assertEquals(Bound(sha(png(pic(3)))), r3.await { it is Bound })
        waiter.joinAttempt()
        assertEquals(1, fileCount(pic(3)))
    }

    @Test
    fun expiryDuringSlotWaitPingsBeforeFetching() = runBlocking {
        val held = heldPaths(pic(1), pic(2))
        // The two holders fail, so their admission cannot start a ping: only the waiter's step 7 decides.
        onFile = { p -> held[p]?.block(); if (p == pic(3)) answer(p) else error(500, "internal") }
        val waiter = HookGate(pic(3), hold = false)
        files.beforeSlot = waiter.hook
        Row("r1", pic(1))
        Row("r1", pic(2))
        held.getValue(pic(1)).arrival()
        held.getValue(pic(2)).arrival()
        val r3 = Row("r1", pic(3))
        waiter.arrival()
        clock.addAndGet(600_000) // READY expires while the attempt waits for a slot
        held.values.forEach { it.release() }
        assertEquals(Bound(sha(png(pic(3)))), r3.await { it is Bound })
        val l = log.value
        assertEquals(2, l.subList(0, l.indexOf("file:${pic(3)}")).count { it == "ping" })
    }

    @Test
    fun missingSessionRowGivesFailed() = runBlocking {
        val gate = HookGate(P1)
        files.afterAnswer = gate.hook
        Row("r1", P1)
        gate.arrival()
        sqlite.execSQL("DELETE FROM SessionEntity")
        gate.release()
        gate.joinAttempt()
        assertEquals(Failed, current())
        assertNull(binding())
        assertEquals(0, puts.get())
    }

    // ---- fix round 2: the reconciler ----

    @Test
    fun returnWhileBoundWaitsForTheFirstSnapshot() = runBlocking {
        val c = controlled()
        val d = sha(png("kept"))
        bind(c.db, 1, P1, d)
        val r = c.row("r1", P1)
        assertEquals(Bound(d), r.last())
        c.leave(r)
        val back = Rec(c, "r1", P1, c.a) // its collector is queued, not yet run
        c.next() // it starts: the remembered Bound is replayed while the new watcher has no snapshot
        assertEquals(listOf<AttachmentState>(Bound(d)), back.history.value)
        c.runAll() // the watcher's first snapshot: the binding is still there
        assertEquals(listOf<AttachmentState>(Bound(d)), back.history.value)
        assertEquals(0, calls.get()) // no ping, no attempt, on the strength of a remembered state
    }

    @Test
    fun cancelledPingAfterClosePublishesNothing() = runBlocking {
        files.check()
        awaitStatus(AddonStatus.READY)
        scopeIdle()
        clock.addAndGet(600_000)
        val h = Hold()
        onPing = { h.block(); ready() }
        files.check()
        h.arrival()
        assertEquals(AddonStatus.CHECKING, files.status.value)
        val ping = scope.coroutineContext.job.children.single()
        open.set(false)
        ping.cancel()
        withTimeout(10_000) { ping.join() }
        h.release()
        assertEquals(AddonStatus.CHECKING, files.status.value) // an abandonment after close publishes nothing
        assertNull(files.limits.value)
        assertFalse(files.readyNow())
    }

    @Test
    fun repairRollbackReconciles() = runBlocking {
        val needed = Hold() // held, so the drain that starts the demand cannot run the settlement
        onPing = { needed.block(); bare(404) } // NEEDED first
        val c = controlled()
        val r = c.row("r1", P1)
        needed.arrival()
        needed.release()
        c.next() // NEEDED settles
        c.runAll()
        assertEquals(Off, r.last())
        var created = calls.get()

        // A repair for a digest that is not bound: zero rows. The status is driven while its outcome is held.
        val held = HookGate(P1)
        c.files.afterDelete = held.hook
        c.a.repair("r1", P1, sha(png("never bound")), c.a.generation("r1", P1))
        c.runAll() // claimed with a provisional token; the delete removed nothing; held before the outcome
        held.arrival()
        assertEquals(Off, r.last()) // the token shows nothing
        val check = Hold()
        onPing = { check.block(); ready() }
        c.files.check()
        c.runAll()
        check.arrival()
        assertEquals(Loading, r.last()) // owned by the flight
        check.release()
        awaitLog { pings() == 2 }
        c.next() // READY settles
        c.runAll()
        created++
        assertEquals(Loading, r.last()) // owned by the provisional repair: no attempt while it blocks
        assertEquals(created, calls.get())
        val againNeeded = Hold() // each status drive is held: no drain of the check can run the settlement it steps
        onPing = { againNeeded.block(); bare(404) }
        c.files.check()
        c.runAll()
        againNeeded.arrival()
        againNeeded.release()
        c.next() // NEEDED settles
        c.runAll()
        created++
        assertEquals(Off, r.last())
        assertFalse(Failed in r.history.value) // no provisional Failed at any point
        // With the status eligible, the rollback itself releases exactly one request.
        val eligible = Hold()
        onPing = { eligible.block(); ready() }
        c.files.check()
        c.runAll()
        eligible.arrival()
        eligible.release()
        c.next() // READY settles
        c.runAll()
        created++
        assertEquals(Loading, r.last())
        assertEquals(created, calls.get()) // the token still blocks: no file call
        held.release()
        c.runAll() // the rollback is a reconciliation: one attempt is stamped, and its call created
        assertEquals(created + 1, calls.get()) // exactly one new request, before anything is awaited of it
        c.until { r.last() is Bound }
        assertEquals(Bound(sha(png(P1))), r.last())
        assertEquals(1, fileCount())
        assertFalse(Failed in r.history.value)

        // A delete that throws counts as zero rows: the same rollback, with the binding gone meanwhile.
        sqliteOf(c.db).execSQL("CREATE TRIGGER no_delete BEFORE DELETE ON AgentFileEntity BEGIN SELECT RAISE(ABORT, 'test'); END")
        val throwing = HookGate(pic(2))
        c.files.afterDelete = throwing.hook
        val d2 = sha(png(pic(2)))
        val r2 = c.row("r1", pic(2))
        c.until { r2.last() is Bound }
        onFile = { p -> if (p == pic(2)) picture(png("again")) else answer(p) } // the next binding is a new digest
        created = calls.get()
        c.a.repair("r1", pic(2), d2, c.a.generation("r1", pic(2)))
        c.runAll() // the delete throws, which is zero rows; held before the outcome
        throwing.arrival()
        assertEquals(Bound(d2), r2.last()) // the binding is still observed
        sqliteOf(c.db).execSQL("DROP TRIGGER no_delete")
        c.db.agentFileDao().deleteIf(CHAT, 1, pic(2), d2) // the binding goes while the repair is held
        c.runAll()
        assertEquals(Loading, r2.last()) // an eligible absence, blocked only by the provisional token
        assertEquals(created, calls.get())
        throwing.release()
        c.runAll()
        assertEquals(created + 1, calls.get()) // the rollback released exactly one request
        c.until { r2.last() is Bound && r2.last() != Bound(d2) }
        assertFalse(Failed in r2.history.value)

        // Leave and return while a repair is held: the returned demand is not suppressed by the old token.
        val held2 = HookGate(pic(3))
        c.files.afterDelete = held2.hook
        val r3 = c.row("r1", pic(3))
        c.until { r3.last() is Bound }
        c.a.repair("r1", pic(3), sha(png("other")), c.a.generation("r1", pic(3))) // not bound: zero rows
        c.runAll()
        held2.arrival()
        c.db.agentFileDao().deleteIf(CHAT, 1, pic(3), sha(png(pic(3)))) // the binding goes while the repair is held
        c.runAll()
        assertEquals(Loading, r3.last()) // an eligible absence, blocked only by the old token
        created = calls.get()
        c.leave(r3)
        val back = c.row("r1", pic(3))
        assertEquals(created + 1, calls.get()) // the new demand stamped and sent its own attempt at once
        held2.release()
        c.runAll()
        c.until { back.last() is Bound }
        assertEquals(Bound(sha(png(pic(3)))), back.last())
        assertEquals(2, fileCount(pic(3)))
    }

    /**
     * T14 (d): a repair rolled back while the status is still NEEDED, its end drained before anything else moves: Off,
     * for a delete that removed nothing and for one that threw. No mark, no Failed, no request.
     */
    @Test
    fun repairRollbackUnderNeededIsOff() = runBlocking {
        val needed = Hold() // held, so the drain that starts the demand cannot run the settlement
        onPing = { needed.block(); bare(404) }
        val c = controlled()
        val r = c.row("r1", P1)
        needed.arrival()
        needed.release()
        c.next() // NEEDED settles
        c.runAll()
        assertEquals(Off, r.last())
        val created = calls.get()

        val zero = HookGate(P1)
        c.files.afterDelete = zero.hook
        c.a.repair("r1", P1, sha(png("never bound")), c.a.generation("r1", P1)) // zero rows
        c.runAll() // claimed with a provisional token; the delete removed nothing; held before the outcome
        zero.arrival()
        assertEquals(Off, r.last()) // the token shows nothing
        zero.release()
        c.runAll() // the rollback ends here, the status still NEEDED
        assertEquals(Off, r.last())
        assertEquals(listOf<AttachmentState>(Loading, Off), r.history.value)
        assertEquals(created, calls.get())

        sqliteOf(c.db).execSQL("CREATE TRIGGER no_delete BEFORE DELETE ON AgentFileEntity BEGIN SELECT RAISE(ABORT, 'test'); END")
        val throwing = HookGate(pic(2))
        c.files.afterDelete = throwing.hook
        val d = sha(png("kept"))
        bind(c.db, 1, pic(2), d) // another writer's binding: the demanded row shows it
        val r2 = c.row("r1", pic(2))
        assertEquals(Bound(d), r2.last())
        c.a.repair("r1", pic(2), d, c.a.generation("r1", pic(2))) // the delete throws, which is zero rows
        c.runAll() // held before the outcome
        throwing.arrival()
        sqliteOf(c.db).execSQL("DROP TRIGGER no_delete")
        c.db.agentFileDao().deleteIf(CHAT, 1, pic(2), d) // the binding goes another way while the repair is held
        c.runAll()
        assertEquals(Off, r2.last()) // an absence under NEEDED, blocked only by the provisional token
        throwing.release()
        c.runAll() // the rollback ends, the status still NEEDED
        assertEquals(Off, r2.last())
        assertEquals(listOf<AttachmentState>(Loading, Bound(d), Off), r2.history.value)
        assertEquals(created, calls.get())
        assertEquals(AddonStatus.NEEDED, c.files.status.value)
        assertEquals("an exception reached the scope's handler", emptyList<Throwable>(), uncaught.value)
    }

    @Test
    fun retryInsideWatcherFailure() = runBlocking {
        val c = controlled()
        val d = sha(png("kept"))
        bind(c.db, 1, P1, d)
        val r = c.row("r1", P1)
        assertEquals(Bound(d), r.last())
        val kept = pic(4) // another demanded picture keeps its verdict: the fault does not replace it
        onFile = { p -> if (p == kept) error(413, "too_large") else answer(p) }
        val r4 = c.row("r1", kept)
        c.until { r4.last() != Loading }
        assertEquals(listOf(Loading, TooLarge), r4.history.value)
        assertEquals(2, calls.get()) // its ping, and the one fetch that was refused
        // Retry from inside the Failed notification, the read serviceable again by then: no demand cycle, no repair.
        val armed = AtomicBoolean(true)
        val inline = rows.launch(Dispatchers.Unconfined) {
            c.a.state("r1", P1).collect { s ->
                if (s == Failed && armed.compareAndSet(true, false)) {
                    sqliteOf(c.db).execSQL("ALTER TABLE AgentFileEntityAway RENAME TO AgentFileEntity")
                    c.a.retry("r1", P1)
                }
            }
        }
        assertEquals(Bound(d), r.last())
        // The observation fails: Room re-queries after a write, and that query meets a renamed table.
        bind(c.db, 1, pic(9), sha(png("other")))
        sqliteOf(c.db).execSQL("ALTER TABLE AgentFileEntity RENAME TO AgentFileEntityAway")
        c.runAll()
        // The fault distrusts the digest. The Retry, called inside the Failed notification, answers with a Loading before this
        // collector's dispatch runs: the Failed is not in its history, and the retry's watcher validates the digest again.
        assertEquals(listOf(Loading, Bound(d), Loading, Bound(d)), r.history.value)
        assertEquals(false, armed.get())
        assertEquals(listOf(Loading, TooLarge), r4.history.value) // its verdict comes before the fault
        assertEquals(2, calls.get()) // the other picture's ping and fetch; none for the bound one
        withTimeout(10_000) { inline.cancelAndJoin() }
        // The binding goes another way: the new watcher follows it.
        val file = Hold() // the fresh attempt's answer, held: the drain that sends its request cannot bind it
        onFile = { p -> file.block(); answer(p) }
        c.db.agentFileDao().deleteIf(CHAT, 1, P1, d)
        c.runAll()
        assertEquals(Loading, r.last())
        assertEquals(3, calls.get()) // absent under a fresh READY: its own attempt was reserved and started
        file.arrival()
        file.release()
        c.until { r.last() is Bound }
        assertEquals(Bound(sha(png(P1))), r.last())
        assertEquals(listOf(Loading, TooLarge), r4.history.value) // and still no request of its own
        assertEquals(2, fileCount())
    }

    @Test
    fun oldLookupFailsAfterRetry() = runBlocking {
        val y = png("y")
        val second = Hold()
        onFile = { second.block(); picture(y) }
        val settled = Hold() // held, so the drain that starts the demand cannot run the settlement
        onPing = { settled.block(); ready() }
        val c = controlled()
        val r = c.row("r1", P1)
        settled.arrival()
        settled.release()
        c.next() // READY settles: the old attempt is stamped
        val gate = HookGate(P1) // it is held at the slot, before its lookup
        c.files.beforeSlot = gate.hook
        c.runAll()
        gate.arrival()
        c.a.retry("r1", P1) // the successor: its lookup runs while the table is intact
        c.runAll()
        second.arrival() // its request is held at the server
        val generation = c.a.generation("r1", P1)
        sqliteOf(c.db).execSQL("ALTER TABLE AgentFileEntity RENAME TO AgentFileEntityAway") // only the old read meets this
        gate.release()
        c.runAll() // the old attempt's lookup fails: its Failed belongs to nobody
        gate.joinAttempt()
        sqliteOf(c.db).execSQL("ALTER TABLE AgentFileEntityAway RENAME TO AgentFileEntity")
        assertEquals(Loading, r.last()) // neither a Failed nor a dead successor
        assertEquals(generation, c.a.generation("r1", P1))
        assertEquals("an exception reached the scope's handler", emptyList<Throwable>(), uncaught.value)
        second.release()
        c.until { r.last() is Bound }
        assertEquals(Bound(sha(y)), r.last())
        assertEquals(1, fileCount())
    }

    @Test
    fun checkInsideLimitsPublication() = runBlocking {
        val first = Hold()
        val second = Hold()
        onPing = { first.block(); ready() }
        val c = controlled()
        c.files.check()
        c.runAll()
        first.arrival()
        val inside = AtomicReference<Triple<AddonStatus, AddonLimits?, Boolean>>()
        val seen = CompletableDeferred<Unit>()
        val limitsReader = rows.launch(Dispatchers.Unconfined) {
            var first = true
            c.files.limits.collect { l ->
                if (l != null && first) {
                    first = false
                    onPing = { second.block(); ready() }
                    c.files.check() // inline in the first settlement, on its first non-null limits
                    inside.set(Triple(c.files.status.value, c.files.limits.value, c.files.readyNow()))
                    seen.complete(Unit)
                }
            }
        }
        first.release()
        c.next() // the first answer settles, and the check nested in that publication has returned with it
        withTimeout(10_000) { seen.await() }
        val (s, l, ready) = inside.get()
        assertEquals(AddonStatus.CHECKING, s) // inside the callback, after its own check
        assertNull(l)
        assertEquals(false, ready)
        assertEquals(AddonStatus.CHECKING, c.files.status.value) // and once the outer settlement has returned
        assertNull(c.files.limits.value)
        assertFalse(c.files.readyNow())
        c.runAll()
        second.arrival() // the successor is the flight that runs
        second.release()
        awaitLog { pings() == 2 }
        c.next()
        assertEquals(AddonStatus.READY, c.files.status.value)
        assertEquals(FULL, c.files.limits.value)
        assertTrue(c.files.readyNow())
        withTimeout(10_000) { limitsReader.cancelAndJoin() }
    }

    @Test
    fun cancelAfterPingAnswerBeforeClaim() = runBlocking {
        val h = Hold()
        onPing = { h.block(); ready() }
        val c = controlled()
        val gate = PingGate()
        c.files.afterPingAnswer = gate.hook
        c.files.check()
        c.runAll()
        h.arrival()
        val ping = c.scope.coroutineContext.job.children.single()
        val r = c.row("r1", P1) // a waiter on that flight
        assertEquals(Loading, r.last())
        h.release() // the transport has its answer...
        c.next() // ...and returns it: held before the claim
        gate.arrival()
        val replacement = Hold() // the woken row's own ping: held, so it cannot end inside the drain
        onPing = { replacement.block(); ready() }
        ping.cancel() // just the flight
        gate.release()
        c.runAll() // the claim refuses a cancelled flight; the abandonment wakes the waiter
        assertEquals(AddonStatus.UNKNOWN, c.files.status.value) // its answer was not accepted
        assertNull(c.files.limits.value)
        assertFalse(c.files.readyNow())
        assertEquals(2, calls.get()) // the woken waiter reserved its own ping at once: no waiter hangs
        replacement.arrival()
        replacement.release()
        c.until { r.last() is Bound }
        assertEquals(Bound(sha(png(P1))), r.last())
        assertEquals(2, pings())
    }

    @Test
    fun closedConnectionStartsNothing() = runBlocking {
        open.set(false)
        val c = controlled()
        val r = c.row("r1", P1)
        c.files.check()
        c.files.checkIfStale()
        c.runAll()
        assertEquals(0, calls.get()) // a closed connection starts no watcher, ping or attempt
        assertEquals(Loading, r.last())
        assertFalse(c.files.readyNow())
        // A flight reserved while the connection was open starts no transport once the flag is down.
        open.set(true)
        c.files.check()
        open.set(false)
        c.runAll()
        assertEquals(0, calls.get())
        assertEquals(AddonStatus.UNKNOWN, c.files.status.value)
        assertEquals(0, c.a.generation("r1", P1))
        // Open again: a new check is a real ping, not a wait on that flight.
        open.set(true)
        c.files.check()
        c.runAll()
        assertTrue("a dead flight was joined again: ${calls.get()} calls", calls.get() >= 1)
        awaitLog { pings() == 1 }
        c.until { r.last() is Bound }
        assertEquals(2, calls.get()) // that ping, and one file call
    }

    @Test
    fun cancelledScopeStartsNothing() = runBlocking {
        val c = controlled()
        val h = Hold()
        onPing = { h.block(); ready() }
        val r = c.row("r1", P1)
        h.arrival() // the demand's ping is in flight
        c.scope.cancel()
        h.release()
        c.settle { !c.scope.coroutineContext.job.children.any() } // every job of the dead scope has ended: no dead flight is left for a check to join
        c.files.check()
        c.files.checkIfStale()
        c.runAll()
        assertEquals(1, calls.get()) // nothing after the cancellation
        assertEquals(AddonStatus.UNKNOWN, c.files.status.value)
        assertEquals(1, c.a.generation("r1", P1)) // only the cancelled collector's departure: no stamp
        assertEquals(Loading, r.last())
        assertFalse(c.files.readyNow())
        // The second case with a live collector: a row whose connection died still registers its demand. The status
        // is a fresh READY, so a reservation would stamp and send: only the scope's activity keeps it from both.
        val d = controlled()
        val settled = Hold()
        onPing = { settled.block(); ready() }
        d.files.check()
        d.runAll()
        settled.arrival()
        settled.release()
        awaitLog { pings() == 2 }
        d.next() // READY settles
        d.runAll()
        d.scope.cancel()
        val seen = CompletableDeferred<Unit>()
        val live = rows.launch { d.a.state("r1", P1).collect { seen.complete(Unit) } }
        try {
            withTimeout(10_000) { seen.await() } // the demand is registered: the collector has its first state
            assertEquals(0, d.park().size) // ...and reserved nothing: no start waits for a dispatch
            d.runAll()
            assertEquals(2, calls.get()) // a live demand on a cancelled scope starts no watcher, ping or attempt
            assertEquals(0, d.a.generation("r1", P1)) // and stamps nothing
            assertEquals(AddonStatus.READY, d.files.status.value)
            assertEquals(false, d.files.readyNow())
        } finally {
            withTimeout(10_000) { live.cancelAndJoin() }
        }
        assertEquals(1, d.a.generation("r1", P1)) // only the collector's departure raised it
    }

    @Test
    fun retryInsideFailedVerdictStartsTheNextAttempt() = runBlocking {
        val settled = Hold() // held, so the drain that starts the demand cannot run the settlement
        onPing = { settled.block(); ready() }
        val second = Hold()
        firstThen({ error(500, "internal") }, { second.block(); answer(P1) }) // the retry's own answer, held
        val c = controlled()
        val gate = HookGate(P1) // the failed answer, held before the failure is applied
        c.files.afterAnswer = gate.hook
        val armed = AtomicBoolean(true)
        val inline = rows.launch(Dispatchers.Unconfined) {
            c.a.state("r1", P1).collect { s -> if (s == Failed && armed.compareAndSet(true, false)) c.a.retry("r1", P1) }
        }
        val r = c.row("r1", P1)
        awaitLog { pings() == 1 }
        settled.arrival()
        settled.release()
        c.next() // READY settles: the attempt is stamped, and nothing else is queued
        c.settle { gate.taken() } // it sent, and its 500 is back: held at the hook
        gate.arrival()
        val created = calls.get()
        gate.release()
        c.runAll() // the failure is published, the retry runs inside that publication, and its own attempt sends
        gate.joinAttempt()
        assertEquals(false, armed.get()) // the retry ran inside the Failed notification
        assertEquals(created + 1, calls.get()) // its attempt's request, created right after the drain: never waited for
        assertEquals(3, c.a.generation("r1", P1)) // one stamp each: the attempt that showed Failed is retired first
        second.arrival()
        second.release()
        c.until { r.last() is Bound }
        assertEquals(Bound(sha(png(P1))), r.last())
        assertEquals(3, calls.get())
        assertEquals(2, fileCount())
        withTimeout(10_000) { inline.cancelAndJoin() }
    }

    @Test
    fun removedBindingEvaluatesWithoutATap() = runBlocking {
        val gate = HookGate(P1) // the refused answer, held before the failure is applied
        val settled = Hold() // held, so the drain that starts the demand cannot run the settlement
        onPing = { settled.block(); ready() }
        val c = controlled()
        c.files.afterAnswer = gate.hook
        onFile = { error(404, "file_unavailable") }
        val r = c.row("r1", P1)
        settled.arrival()
        settled.release()
        c.next() // READY settles: the attempt is stamped, and nothing else is queued
        c.settle { gate.taken() } // it sends, and its answer is back: held at the hook
        gate.arrival()
        val d = sha(png("bound meanwhile"))
        bind(c.db, 1, P1, d)
        c.runAll()
        assertEquals(Bound(d), r.last()) // the binding arrived over the answer
        val created = calls.get()
        gate.release()
        c.runAll() // the answer is dropped: it is no verdict
        gate.joinAttempt()
        onFile = { answer(it) }
        c.db.agentFileDao().deleteIf(CHAT, 1, P1, d) // the binding goes another way: collectors present, no Retry
        c.runAll()
        assertEquals(created + 1, calls.get()) // the row fetches again at once
        c.until { r.last() is Bound && r.last() != Bound(d) }
        assertFalse(Failed in r.history.value)
        assertFalse(Unavailable in r.history.value)
    }

    @Test
    fun collectorAddedInsideASettlementIsReconciled() = runBlocking {
        onPing = { bare(404) } // NEEDED: the rows show Off until a check runs
        val a = Row("r1", pic(1))
        val b = Row("r1", pic(3))
        assertEquals(Off, a.await { it != Loading })
        assertEquals(Off, b.await { it != Loading })
        val late = AtomicBoolean(true)
        // Two rows, so whichever is reconciled first leaves another one to iterate after the callback.
        val readers = listOf(pic(1), pic(3)).map { p ->
            rows.launch(Dispatchers.Unconfined) {
                files.forChat(CHAT).state("r1", p).collect { s ->
                    // A collector that arrives inside a tile's publication adds an identity while every entry is reconciled.
                    if (s == Loading && late.compareAndSet(true, false)) {
                        withTimeout(10_000) { files.forChat(CHAT).state("r2", pic(2)).first() }
                    }
                }
            }
        }
        assertEquals(Off, a.history.value.last()) // the readers saw the replay only
        onPing = { ready() }
        try {
            files.check() // every row goes Loading: inside that publication the reader adds an identity
        } catch (e: ConcurrentModificationException) {
            fail("the entries were iterated across a callback: $e")
        }
        assertEquals(false, late.get())
        readers.forEach { withTimeout(10_000) { it.cancelAndJoin() } }
        assertEquals(Bound(sha(png(pic(1)))), a.await { it is Bound })
        assertEquals(Bound(sha(png(pic(3)))), b.await { it is Bound })
        assertEquals(Bound(sha(png(pic(2)))), Row("r2", pic(2)).await { it is Bound })
        assertEquals(3, fileCount())
    }

    @Test
    fun hookCallsRunOutsideTheMonitor() = runBlocking {
        // An unconfined scope runs a reserved job inline where it is reserved, were that done under the monitor.
        val direct = Executor { it.run() }
        val inlineDb = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries()
            .setQueryExecutor(direct).setTransactionExecutor(direct).build()
        addSession(inlineDb)
        val unconfined = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined + CoroutineExceptionHandler { _, t -> uncaught.update { it + t } })
        try {
            val files = AgentFiles(api, inlineDb, store, unconfined, isOpen = open::get, now = clock::get)
            val a = files.forChat(CHAT)
            val answers = AtomicInteger()
            onFile = { if (answers.getAndIncrement() == 0) error(500, "internal") else answer(it) }
            val r = Row("r1", P1, a)
            assertEquals(Failed, r.await { it == Failed })
            val monitor = monitorOf(files)
            val free = CompletableDeferred<Boolean>()
            files.beforeSlot = { free.complete(!Thread.holdsLock(monitor)) }
            // Called on this thread, where no unconfined event loop defers a launch: a job reserved under the monitor
            // would start right there.
            a.retry("r1", P1)
            assertTrue("the hook ran under the instance monitor", withTimeout(10_000) { free.await() })
            assertEquals(Bound(sha(png(P1))), r.await { it is Bound })
        } finally {
            unconfined.cancel()
            inlineDb.close()
        }
    }

    // ---- fix round 3, piece P1 ----

    /** Waits (bounded) until [t] is blocked on the instance monitor that [owner] holds: the point where its next step is that claim. */
    private fun awaitBlocked(t: Thread, owner: Thread) {
        val threads = java.lang.management.ManagementFactory.getThreadMXBean()
        val end = System.nanoTime() + 10_000_000_000L
        while (true) {
            val info = threads.getThreadInfo(t.id)
            if (info != null && info.threadState == Thread.State.BLOCKED && info.lockOwnerId == owner.id) return
            assertTrue("the thread did not wait for the other thread's monitor within 10 s", System.nanoTime() < end)
            Thread.yield()
        }
    }

    /** T1: a binding seen over a held 200 revokes the attempt; the removal lets a fresh one fetch, and the old one stores nothing. */
    @Test
    fun bindingOverAHeldAnswerRevokesTheAttempt() = runBlocking {
        val x = png("x")
        val y = png("y")
        val second = Hold()
        firstThen({ picture(x) }, { second.block(); picture(y) })
        val c = controlled()
        val gate = HookGate(P1)
        c.files.afterAnswer = gate.hook
        val r = c.row("r1", P1)
        awaitLog { pings() == 1 }
        c.settle { gate.taken() } // READY settled, the attempt sent, and its 200 is back: held at the hook
        gate.arrival()
        val d = sha(png("bound meanwhile"))
        bind(c.db, 1, P1, d)
        c.runAll() // Room shows the binding: it revokes the attempt installed before it
        assertEquals(Bound(d), r.last())
        val created = calls.get()
        c.db.agentFileDao().deleteIf(CHAT, 1, P1, d) // the binding goes another way, the answer still held
        c.runAll() // the absence is evaluated afresh: one new attempt is stamped and sent
        assertEquals(created + 1, calls.get()) // exactly one new request, before anything is awaited of it
        assertEquals(2, c.a.generation("r1", P1)) // one stamp each: neither the revocation nor the old answer raised the counter
        second.arrival() // the successor's own answer, held
        gate.release()
        c.runAll() // the old answer reaches the admission: no claim admits an attempt that is no longer installed
        gate.joinAttempt()
        assertEquals(0, puts.get()) // no put of X...
        assertNull(store.file(sha(x)))
        assertNull(c.db.agentFileDao().get(CHAT, 1, P1)) // ...and no insert
        assertEquals(created + 1, calls.get()) // nothing more was requested
        assertEquals(Loading, r.last()) // the successor's
        second.release()
        c.until { r.last() is Bound }
        assertEquals(Bound(sha(y)), r.last()) // the successor's picture
        assertEquals(sha(y), c.db.agentFileDao().get(CHAT, 1, P1)?.digest)
        assertEquals(2, fileCount(P1))
    }

    /**
     * T1: the revocation holds by identity at the admission. With the absence known and no successor stamped (a closed
     * connection reserves nothing), the old attempt's number is still the current one, and only its identity refuses it.
     */
    @Test
    fun revokedAttemptIsRefusedWhileItsNumberStillMatches() = runBlocking {
        val x = png("x")
        val y = png("y")
        val second = Hold()
        firstThen({ picture(x) }, { second.block(); picture(y) })
        val c = controlled()
        val gate = HookGate(P1)
        c.files.afterAnswer = gate.hook
        val r = c.row("r1", P1)
        awaitLog { pings() == 1 }
        c.settle { gate.taken() } // READY settled, the attempt sent, and its 200 is back: held at the hook
        gate.arrival()
        val d = sha(png("bound meanwhile"))
        bind(c.db, 1, P1, d)
        c.runAll() // Room shows the binding: the attempt is revoked
        assertEquals(Bound(d), r.last())
        val created = calls.get()
        open.set(false)
        c.db.agentFileDao().deleteIf(CHAT, 1, P1, d) // the binding goes while the connection is closed: the absence reserves nothing
        c.runAll()
        assertEquals(1, c.a.generation("r1", P1)) // revoked, with no successor: its number is still the current one
        open.set(true)
        gate.release()
        c.until { gate.job!!.isCompleted } // the old answer reaches both claims
        assertEquals(0, puts.get()) // only its identity refuses it: no put...
        assertNull(store.file(sha(x)))
        assertNull(c.db.agentFileDao().get(CHAT, 1, P1)) // ...and no insert
        assertEquals(created, calls.get())
        c.leave(r)
        val back = c.row("r1", P1) // a new demand, under the open connection
        assertEquals(created + 1, calls.get()) // one new attempt, stamped and sent
        second.arrival()
        second.release()
        c.until { back.last() is Bound }
        assertEquals(Bound(sha(y)), back.last())
        assertEquals(2, fileCount(P1))
    }

    /**
     * U6: the identity check of the final claim alone. The attempt passes the first claim and is parked at the
     * admission's first database read. A binding arrives, which revokes it, and goes again while the connection is
     * closed, so no successor is stamped and the attempt's number is still the current one. Nothing but the final
     * claim's identity check can refuse its answer there: the bytes are never put.
     *
     * A second coordinator on the drained scope, over Room's gated executor. On an instance whose Room runs inline the
     * whole admission, from the first claim to the put, is one dispatch: nothing can be parked between the two claims.
     * Here every database read is a held task, and a watcher delivery is three continuations of the drained dispatcher:
     * the observation of the table, the re-query it asks for, and the query's result.
     */
    @Test
    fun revokedAttemptIsRefusedByTheFinalClaimAlone() = runBlocking {
        val x = png("x")
        val y = png("y")
        val second = Hold()
        firstThen({ picture(x) }, { second.block(); picture(y) })
        val settled = Hold() // held, so the drain that starts the demand cannot run the settlement
        onPing = { settled.block(); ready() }
        val c = controlled()
        val f = AgentFiles(api, db, store, c.scope, isOpen = open::get, now = clock::get)
        val a = f.forChat(CHAT)
        val answered = HookGate(P1)
        f.afterAnswer = answered.hook
        val r = c.row("r1", P1, a)
        c.settle { calls.get() == 1 } // the first snapshot is an absence: the row's ping is sent, and held
        settled.arrival()
        settled.release()
        c.settle { answered.taken() } // READY settles, the attempt is stamped and sends, and its 200 is back: held at the hook
        answered.arrival()
        assertEquals(1, a.generation("r1", P1))

        val lookup = roomGate.holdNext()
        answered.release()
        c.runAll() // the hook returns, the first claim admits, and the admission's first database read is held
        lookup.arrival()
        val d = sha(png("bound meanwhile"))
        bind(db, 1, P1, d) // another writer's binding: the watcher delivers it, and it revokes the attempt
        c.settle { r.last() == Bound(d) }
        assertEquals(1, a.generation("r1", P1)) // revoked, and no successor stamped

        open.set(false) // a closed connection evaluates nothing: the removal below stamps nothing either
        sqlite.execSQL(
            "DELETE FROM AgentFileEntity WHERE sessionKey = '$CHAT' AND messageId = 1 AND path = '$P1' AND digest = '$d'",
        )
        db.invalidationTracker.refreshAsync()
        c.next() // the watcher's observation of the table sees the invalidation...
        val requery = roomGate.holdNext()
        c.next() // ...and asks for its re-query: that read is held here
        requery.arrival()
        requery.release()
        c.next() // the query's result is the absence: the entry knows it now (a closed connection publishes nothing)
        assertEquals(1, a.generation("r1", P1))
        open.set(true)

        val created = calls.get()
        lookup.release() // the attempt resumes between the two claims
        c.until { answered.job!!.isCompleted }
        assertEquals(0, puts.get()) // the answer's bytes were never put...
        assertNull(store.file(sha(x)))
        assertNull(binding()) // ...and never bound
        assertEquals(created, calls.get())
        assertEquals(1, a.generation("r1", P1))

        c.leave(r)
        val back = c.row("r1", P1, a) // a new demand stamps its own attempt
        c.settle { calls.get() == created + 1 } // one new request, its answer held
        second.arrival()
        second.release()
        c.until { back.last() is Bound }
        assertEquals(Bound(sha(y)), back.last())
        assertEquals(2, fileCount())
    }

    /** T1 and L1: the same order with a held `file_unavailable` and with a held route 404: no verdict and no re-ping by the revoked attempt. */
    @Test
    fun bindingOverAHeldFailureRevokesTheAttempt() = runBlocking {
        val later1 = Hold()
        val later2 = Hold()
        val seen = ConcurrentHashMap<String, AtomicInteger>()
        onFile = { p ->
            val later = if (seen.getOrPut(p) { AtomicInteger() }.getAndIncrement() > 0) (if (p == P1) later1 else later2) else null
            later?.block()
            if (later == null) {
                if (p == P1) error(404, "file_unavailable") else bare(404)
            } else {
                answer(p)
            }
        }
        val c = controlled()
        val gate = HookGate(P1)
        c.files.afterAnswer = gate.hook
        val r = c.row("r1", P1)
        awaitLog { pings() == 1 }
        c.settle { gate.taken() } // READY settled, and its `file_unavailable` is back: held at the hook
        gate.arrival()
        val d = sha(png("bound meanwhile"))
        bind(c.db, 1, P1, d)
        c.runAll() // the binding revokes the attempt
        assertEquals(Bound(d), r.last())
        var created = calls.get()
        c.db.agentFileDao().deleteIf(CHAT, 1, P1, d) // the binding goes before the held failure is applied
        c.runAll()
        assertEquals(created + 1, calls.get()) // a fresh attempt, stamped and sent
        later1.arrival()
        gate.release()
        c.runAll()
        gate.joinAttempt()
        assertFalse(Unavailable in r.history.value) // the revoked attempt kept no verdict
        assertEquals(2, c.a.generation("r1", P1))
        assertEquals(Loading, r.last())
        later1.release()
        c.until { r.last() is Bound }
        assertEquals(Bound(sha(png(P1))), r.last())

        // The same order with a held route 404: the revoked attempt neither marks the status stale nor re-pings.
        val route = HookGate(pic(2))
        c.files.afterAnswer = route.hook
        val pingsBefore = pings()
        val r2 = c.row("r1", pic(2))
        c.settle { route.taken() }
        route.arrival()
        val d2 = sha(png("bound meanwhile 2"))
        bind(c.db, 1, pic(2), d2)
        c.runAll()
        assertEquals(Bound(d2), r2.last())
        created = calls.get()
        c.db.agentFileDao().deleteIf(CHAT, 1, pic(2), d2)
        c.runAll()
        assertEquals(created + 1, calls.get()) // a fresh attempt
        later2.arrival()
        route.release()
        c.runAll()
        route.joinAttempt()
        assertEquals(pingsBefore, pings()) // no re-ping by the revoked attempt
        assertTrue(c.files.readyNow()) // and no stale mark
        assertEquals(Loading, r2.last())
        later2.release()
        c.until { r2.last() is Bound }
        assertEquals(Bound(sha(png(pic(2)))), r2.last())
    }

    /**
     * T7: an attempt's own job is cancelled while its exit waits for the instance monitor, which another thread holds. The
     * activity is read under that monitor, so the refusal it brings is not kept; the demand goes on with a fresh attempt.
     */
    @Test
    fun cancelledAttemptKeepsNoVerdict() = runBlocking {
        firstThen({ error(404, "file_unavailable") }, { answer(P1) })
        val c = controlled()
        val gate = HookGate(P1)
        c.files.afterAnswer = gate.hook
        val r = c.row("r1", P1)
        awaitLog { pings() == 1 }
        c.settle { gate.taken() } // READY settled, and its refusal is back: held at the hook
        gate.arrival()
        // A second row, bound. Another thread holds the monitor inside the publication of its removal.
        val d = sha(png("kept"))
        bind(c.db, 1, pic(2), d)
        val r2 = c.row("r1", pic(2))
        assertEquals(Bound(d), r2.last())
        val armed = AtomicBoolean(true)
        val holding = CompletableDeferred<Unit>()
        val go = CountDownLatch(1)
        val inline = rows.launch(Dispatchers.Unconfined) {
            c.a.state("r1", pic(2)).collect { s ->
                if (s == Loading && armed.compareAndSet(true, false)) {
                    holding.complete(Unit)
                    if (!go.await(10, TimeUnit.SECONDS)) expired.set(true) // blocks the publishing thread: the monitor stays held
                }
            }
        }
        try {
            c.db.agentFileDao().deleteIf(CHAT, 1, pic(2), d) // Room's snapshot of the removal is queued, not run
            val holder = thread { c.runAll() }
            withTimeout(10_000) { holding.await() }
            gate.release()
            val draining = thread { c.runAll() } // runs the attempt's exit, up to the monitor
            awaitBlocked(draining, holder)
            gate.job!!.cancel() // just the attempt's own job: the connection and the demand stay
            go.countDown() // the monitor is free: the outcome claim runs and sees the cancellation
            draining.join(10_000)
            holder.join(10_000)
            assertFalse("a helper thread is still running", draining.isAlive || holder.isAlive)
        } finally {
            go.countDown()
        }
        assertFalse(Unavailable in r.history.value) // the cancelled attempt published nothing
        c.until { r.last() is Bound }
        assertEquals(Bound(sha(png(P1))), r.last())
        assertEquals(2, fileCount(P1)) // its own refused request, and the fresh attempt's
        withTimeout(10_000) { inline.cancelAndJoin() }
    }

    /**
     * The pre-send check sees a provisional repair: an attempt that waited for a slot sends nothing while the delete is
     * held, and the rollback stamps a fresh one.
     */
    @Test
    fun repairDeleteHoldsTheAttemptWaitingForASlot() = runBlocking {
        val holders = Hold()
        // The two holders fail, so their permits come back without the repository lock, which the repair holds meanwhile.
        onFile = { p -> if (p == P1) answer(p) else { holders.block(); error(500, "internal") } }
        val c = controlled()
        val atSlot = CompletableDeferred<Unit>()
        val attempt = AtomicReference<Job?>()
        val first = AtomicBoolean(true)
        c.files.beforeSlot = { p ->
            if (p == P1 && first.compareAndSet(true, false)) {
                attempt.set(currentCoroutineContext().job)
                atSlot.complete(Unit)
            }
        }
        c.row("r1", pic(1))
        c.row("r1", pic(2))
        c.until { calls.get() == 3 } // the ping and the two holders' requests are created
        awaitLog { fileCount(pic(1)) == 1 && fileCount(pic(2)) == 1 } // both answers are held at the server: both permits are taken
        val r = c.row("r1", P1)
        c.runAll()
        withTimeout(10_000) { atSlot.await() } // its attempt waits for a slot, under a fresh READY
        val created = calls.get()
        val deleted = HookGate(P1)
        c.files.afterDelete = deleted.hook
        c.a.repair("r1", P1, sha(png("never bound")), c.a.generation("r1", P1)) // zero rows: a provisional token, its outcome held
        c.runAll()
        deleted.arrival()
        holders.release()
        c.until { attempt.get()!!.isCompleted || calls.get() > created } // the attempt got its slot, and decided
        assertEquals(created, calls.get()) // no request during the repair's delete
        assertTrue("the attempt still waits", attempt.get()!!.isCompleted) // the check before sending refused it, and it is retired
        assertEquals(1, c.a.generation("r1", P1))
        deleted.release()
        c.runAll() // the rollback is a reconciliation: a fresh attempt is stamped and sent
        assertEquals(2, c.a.generation("r1", P1))
        assertEquals(created + 1, calls.get())
        c.until { r.last() is Bound }
        assertEquals(Bound(sha(png(P1))), r.last())
        assertEquals(1, fileCount(P1))
    }

    /**
     * Item 2: a refusal that came back under limits the ping has left is neither a verdict nor a re-ping: the entry is
     * evaluated under the new offer.
     */
    @Test
    fun refusalUnderOldLimitsIsNeitherKeptNorRepinged() = runBlocking {
        onPing = { ready(maxBytes = 64) }
        val fits = Hold() // the fresh attempt's answer, held through the Loading assertion: nothing else may bind it first
        firstThen({ error(413, "too_large") }, { fits.block(); picture(png("fits")) })
        val gate = HookGate(P1)
        files.afterAnswer = gate.hook
        val row = Row("r1", P1)
        gate.arrival()
        onPing = { ready() }
        files.check()
        awaitLimits(FULL) // the offer grew while the refusal was held
        gate.release()
        gate.joinAttempt()
        assertEquals(Loading, current()) // the TooLarge under the old limits was not kept: a fresh attempt runs
        assertFalse(TooLarge in row.history.value)
        fits.arrival() // only here: an old refusal that was kept sends no successor, and has failed above by value
        fits.release()
        assertEquals(Bound(sha(png("fits"))), row.await { it is Bound })
        assertEquals(2, fileCount())

        // The same at the route step: a route 404 under the old limits neither marks the status stale nor re-pings.
        onFile = { bare(404) }
        val route = HookGate(pic(2))
        files.afterAnswer = route.hook
        val r2 = Row("r1", pic(2))
        route.arrival()
        val small = AddonLimits(16_000, FULL.types)
        onPing = { ready(maxBytes = 16_000) }
        files.check()
        awaitLimits(small)
        val pingsBefore = pings()
        route.release()
        route.joinAttempt()
        assertEquals(Failed, r2.await { it != Loading }) // the fresh attempt's own re-ping decides: READY is a file-level Failed
        assertEquals(AddonStatus.READY, files.status.value)
        assertEquals(pingsBefore + 1, pings()) // one re-ping, by the fresh attempt
        assertEquals(2, fileCount(pic(2)))
    }

    // ---- fix round 3, piece P2 ----

    /**
     * The coordinator's clock for one evaluation that straddles the freshness boundary. The test's own clock until
     * [arm]; then the read that takes the settle time, one millisecond short of the limit at the evaluation's first
     * read, and the limit itself at every later read.
     */
    private inner class Straddle {
        private val on = AtomicBoolean(false)
        private val reads = AtomicInteger()

        fun arm() {
            reads.set(0)
            on.set(true)
        }

        fun read(): Long {
            if (!on.get()) return clock.get()
            return clock.get() + when (reads.getAndIncrement()) {
                0 -> 0L
                1 -> 599_999L
                else -> 600_000L
            }
        }
    }

    /**
     * A second coordinator on a fresh [Controlled] instance's scope and database, one that reads its clock through
     * [read], so that one evaluation can straddle the freshness boundary. The instance's own coordinator is not used.
     */
    private fun clocked(read: () -> Long): Pair<Controlled, AgentFiles> =
        controlled().let { it to AgentFiles(api, it.db, store, it.scope, isOpen = open::get, now = read) }

    /** A collector of [f]'s chat on this instance; its demand is registered, and everything it reserved started, before this returns. */
    private fun Controlled.rowOf(f: AgentFiles, path: String = P1): Rec = Rec(this, "r1", path, f.forChat(CHAT)).also { runAll() }

    /**
     * T2 and L3: one clock value per evaluation. The injected clock straddles the freshness boundary inside the
     * evaluation of a READY settlement: one millisecond short of the limit at its first read, at the limit at every
     * later one. By that one value the evaluation reserves its attempt: a stamp, by count.
     */
    @Test
    fun oneClockValuePerEvaluationStampsTheAttempt() = runBlocking {
        val straddle = Straddle()
        val (c, f) = clocked(straddle::read)
        val first = Hold() // held before the drain that starts it: the clock is armed before the settlement it must straddle
        onPing = { first.block(); ready() }
        val r = c.rowOf(f)
        first.arrival()
        straddle.arm() // from here on every read is scripted: the settle time first
        first.release()
        c.next() // READY settles: this evaluation straddles the boundary
        assertEquals(1, f.forChat(CHAT).generation("r1", P1)) // an attempt is stamped: the Loading it shows is its
        assertEquals(1, calls.get()) // and nothing else was started
        val second = Hold() // held, so the drain that starts it cannot run its settlement
        onPing = { second.block(); ready() }
        c.runAll() // the attempt's own check is a later evaluation, at the limit: it sends nothing, and the row is evaluated again
        assertEquals(2, calls.get()) // the ping that owns the row now was created, before anything is awaited of it
        second.arrival()
        second.release()
        c.next() // READY settles again
        assertEquals(2, f.forChat(CHAT).generation("r1", P1))
        c.runAll()
        c.until { r.last() is Bound }
        assertEquals(Bound(sha(png(P1))), r.last())
        assertEquals(3, calls.get()) // two pings and one file call
        assertEquals(1, fileCount())
    }

    /**
     * T2 and L3, NEEDED: the same straddle inside the evaluation of a NEEDED settlement. The one value says fresh, so
     * the row settles Off: never a Loading that nobody owns.
     */
    @Test
    fun oneClockValuePerEvaluationSettlesNeeded() = runBlocking {
        val first = Hold() // held before the drain that starts it: the clock is armed before the settlement it must straddle
        onPing = { first.block(); bare(404) }
        val straddle = Straddle()
        val (c, f) = clocked(straddle::read)
        val r = c.rowOf(f)
        first.arrival()
        straddle.arm()
        first.release()
        c.next() // NEEDED settles: this evaluation straddles the boundary
        assertEquals(1, calls.get()) // no ping was started
        c.runAll()
        assertEquals(Off, r.last()) // fresh by the one clock value: a settled Off, never a Loading that nobody owns
        assertEquals(listOf(Loading, Off), r.history.value) // and nothing else was published
        val second = Hold() // held, so the drain that starts it cannot run its settlement
        onPing = { second.block(); ready() }
        f.checkIfStale() // a later evaluation, wholly at the limit
        c.runAll()
        assertEquals(2, calls.get()) // reserves the shared ping, by count
        second.arrival()
        second.release()
        c.next() // READY settles
        c.runAll()
        c.until { r.last() is Bound }
        assertEquals(Bound(sha(png(P1))), r.last())
    }

    /** T2: a further collector is an event too. A row that settled Off is evaluated again when one arrives, against the status as it is then. */
    @Test
    fun aFurtherCollectorIsEvaluatedAgainstTheCurrentStatus() = runBlocking {
        val needed = Hold() // held, so the drain that starts the demand cannot run the settlement
        onPing = { needed.block(); bare(404) } // NEEDED: the row settles Off
        val c = controlled()
        val r = c.row("r1", P1)
        needed.arrival()
        needed.release()
        c.next() // NEEDED settles
        c.runAll()
        assertEquals(Off, r.last())
        clock.addAndGet(600_000) // the status expires while the row is on screen
        val created = calls.get()
        val stale = Hold() // held, so the arrival's drain cannot settle the ping it starts
        onPing = { stale.block(); ready() }
        val second = c.row("r1", P1) // a further collector arrives: the entry is evaluated against the expired status
        assertEquals(created + 1, calls.get()) // the shared ping is reserved: created before anything is awaited of it
        assertEquals(Loading, second.last()) // both collectors wait on it
        assertEquals(listOf(Loading, Off, Loading), r.history.value)
        stale.arrival()
        stale.release()
        c.next() // READY settles
        c.runAll()
        c.until { second.last() is Bound && r.last() is Bound }
        assertEquals(Bound(sha(png(P1))), second.last())
        assertEquals(1, fileCount())
    }

    /**
     * The last collector [r] leaves, and one of the same picture returns, started alone: Room's first snapshot of the
     * new watcher is not in yet.
     */
    private suspend fun Controlled.returning(r: Rec): Rec {
        leave(r)
        return Rec(this, r.key, r.path, a).also { next() }
    }

    /**
     * T3 and L2: a binding over a kept verdict. The last collector leaves and another returns: while the new watcher's
     * first snapshot is pending, the row shows the Bound it showed, never the verdict kept under it.
     */
    @Test
    fun aReturningCollectorSeesBoundOverAKeptVerdict() = runBlocking {
        onFile = { p -> if (p == pic(1)) error(413, "too_large") else error(404, "file_unavailable") }
        val c = controlled()
        val large = c.row("r1", pic(1))
        val gone = c.row("r1", pic(2))
        c.until { large.last() == TooLarge && gone.last() == Unavailable }
        val d1 = sha(png("kept 1"))
        val d2 = sha(png("kept 2"))
        bind(c.db, 1, pic(1), d1) // another writer binds both pictures, over their verdicts
        bind(c.db, 1, pic(2), d2)
        c.runAll()
        assertEquals(Bound(d1), large.last())
        assertEquals(Bound(d2), gone.last())
        val back1 = c.returning(large)
        assertEquals(listOf<AttachmentState>(Bound(d1)), back1.history.value) // Room's first snapshot is not in yet
        val back2 = c.returning(gone) // its drain also brought back1's first snapshot
        assertEquals(listOf<AttachmentState>(Bound(d1)), back1.history.value)
        assertEquals(listOf<AttachmentState>(Bound(d2)), back2.history.value) // Room's first snapshot is not in yet
        c.runAll() // the first snapshots: both bindings are still there
        assertEquals(listOf<AttachmentState>(Bound(d1)), back1.history.value)
        assertEquals(listOf<AttachmentState>(Bound(d2)), back2.history.value)
        assertEquals(2, fileCount()) // and nothing was requested on the strength of the verdicts
    }

    /** T3: the same over a committed repair mark: an external binding covers the mark, and a returning collector sees that Bound only. */
    @Test
    fun aReturningCollectorSeesBoundOverACommittedMark() = runBlocking {
        val c = controlled()
        val d = sha(png(P1))
        bind(c.db, 1, P1, d)
        val r = c.row("r1", P1)
        assertEquals(Bound(d), r.last())
        c.a.repair("r1", P1, d, c.a.generation("r1", P1))
        c.runAll() // the repair ends: its mark is committed, and Room has delivered the removal
        assertEquals(Failed, r.last()) // the mark
        val again = sha(png("bound again"))
        bind(c.db, 1, P1, again) // another writer binds the picture over the mark
        c.runAll()
        assertEquals(Bound(again), r.last())
        val back = c.returning(r)
        assertEquals(listOf<AttachmentState>(Bound(again)), back.history.value) // Room's first snapshot is not in yet
        c.runAll()
        assertEquals(listOf<AttachmentState>(Bound(again)), back.history.value)
        assertEquals(0, fileCount())
    }

    /**
     * T3: a ping event visits the entry while nobody collects it. Its remembered Bound is not overwritten, so a
     * collector that returns afterwards sees Bound only.
     */
    @Test
    fun aPingEventVisitingAnUncollectedEntryChangesNothing() = runBlocking {
        onFile = { error(413, "too_large") }
        val c = controlled()
        val r = c.row("r1", P1)
        c.until { r.last() == TooLarge }
        val d = sha(png("kept"))
        bind(c.db, 1, P1, d) // another writer binds the picture over the verdict
        c.runAll()
        assertEquals(Bound(d), r.last())
        c.leave(r)
        val h = Hold()
        onPing = { h.block(); ready() }
        c.files.check() // a ping of this connection while the entry has no collector
        c.runAll()
        h.arrival()
        h.release()
        awaitLog { pings() == 2 }
        c.next() // READY settles: the event visits every entry, this one too
        val back = Rec(c, "r1", P1, c.a)
        c.next() // it starts: the remembered Bound is the replay while the new watcher has no snapshot
        assertEquals(listOf<AttachmentState>(Bound(d)), back.history.value)
        c.runAll() // the first snapshot: the binding is still there
        assertEquals(listOf<AttachmentState>(Bound(d)), back.history.value)
        assertEquals(3, calls.get()) // the first ping, the refused file request, and the second ping
    }

    /**
     * The lens item of the old line 342: a Retry while the binding knowledge is pending. The row remembered a status
     * Failed, and its binding appeared while away. The Retry shows Loading, owned by the pending snapshot: not the Failed
     * it just cleared.
     */
    @Test
    fun aRetryWhileTheBindingIsPendingShowsLoading() = runBlocking {
        val error = Hold() // held, so the drain that starts the demand cannot run the settlement
        onPing = { error.block(); bare(500) }
        val c = controlled()
        val r = c.row("r1", P1)
        error.arrival()
        error.release()
        c.next() // ERROR settles
        c.runAll()
        assertEquals(Failed, r.last()) // a status-level Failed
        c.leave(r)
        val d = sha(png("kept"))
        bind(c.db, 1, P1, d) // while away
        val back = Rec(c, "r1", P1, c.a)
        c.next() // it starts: the remembered Failed is the replay while the new watcher has no snapshot
        assertEquals(listOf<AttachmentState>(Failed), back.history.value)
        val check = Hold() // the Retry's own ping, held, so the drain that starts it cannot run its settlement
        onPing = { check.block(); ready() }
        c.a.retry("r1", P1) // on that replay: the Retry of a status Failed checks the add-on
        c.runAll() // the row's answer to the Retry is delivered first, then the watcher's first snapshot, and the ping's request
        assertEquals(listOf(Failed, Loading, Bound(d)), back.history.value) // a Loading, not the Failed it just cleared; the binding was there throughout
        check.arrival()
        check.release()
        c.next() // READY settles
        c.runAll()
        assertEquals(Bound(d), back.last())
        assertEquals(2, calls.get()) // two pings, and no file call for a bound picture
        assertEquals(0, fileCount())
    }

    /**
     * The Loading a Retry answers while the knowledge is pending is for a valid picture only. An identity that is no
     * stored reply's picture is always Off: not even a collector resumed inside the Retry sees a Loading pass through.
     */
    @Test
    fun aRetryWhilePendingShowsNothingOnAnInvalidIdentity() = runBlocking {
        val c = controlled()
        val seen = Collections.synchronizedList(mutableListOf<AttachmentState>())
        // No watcher is installed for an invalid identity, so its knowledge stays pending.
        val inline = rows.launch(Dispatchers.Unconfined) { c.a.state("local-1", P1).collect { seen += it } }
        assertEquals(listOf(Off), seen.toList())
        c.a.retry("local-1", P1)
        assertEquals(listOf(Off), seen.toList()) // no Loading passes through it
        assertEquals(0, calls.get())
        withTimeout(10_000) { inline.cancelAndJoin() }
    }

    // ---- fix round 3, piece P3 ----

    /** The observation fails on a [Controlled] instance: Room re-queries after a write, and that query meets a renamed table. */
    private suspend fun Controlled.failObservation() {
        bind(db, 1, pic(9), sha(png("other")))
        sqliteOf(db).execSQL("ALTER TABLE AgentFileEntity RENAME TO AgentFileEntityAway")
        runAll()
        sqliteOf(db).execSQL("ALTER TABLE AgentFileEntityAway RENAME TO AgentFileEntity") // the read is serviceable again
    }

    /**
     * Runs at most [n] queued tasks of this dispatcher, one at a time, and returns how many ran. It stops when the queue is
     * empty and never waits: a coordinator that keeps relaunching a job is counted here, where a drain would only hit its cap.
     */
    private fun Manual.runUpTo(n: Int): Int {
        var run = 0
        while (run < n) {
            val queued = park()
            if (queued.isEmpty()) return run
            giveBack(queued.drop(1))
            queued.first().run()
            run++
        }
        return run
    }

    /**
     * T4: the watcher fault is a retry blocker. The observation fails and the binding goes another way meanwhile. The last
     * collector leaves and returns, twice, and a ping of the connection visits the idle entry: the row shows that Failed and
     * sends nothing until a Retry.
     */
    @Test
    fun aWatcherFaultStaysUntilRetry() = runBlocking {
        val c = controlled()
        val d = sha(png("kept"))
        bind(c.db, 1, P1, d)
        val r = c.row("r1", P1)
        assertEquals(listOf(Loading, Bound(d)), r.history.value)
        c.failObservation()
        assertEquals(listOf(Loading, Bound(d), Failed), r.history.value) // a recoverable file-side Failed
        c.db.agentFileDao().deleteIf(CHAT, 1, P1, d) // the binding is gone; no watcher is left to show it
        c.runAll()
        val created = calls.get()
        c.leave(r)
        val back = c.row("r1", P1) // the returned demand
        assertEquals(listOf(Failed), back.history.value) // it sees the fault, and nothing else
        c.runAll()
        assertEquals(created, calls.get()) // zero requests: no watcher, no ping, no attempt
        c.leave(back)
        val again = c.row("r1", P1)
        assertEquals(listOf(Failed), again.history.value)
        assertEquals(created, calls.get())
        c.leave(again)
        val settled = Hold() // held, so the drain that starts the ping cannot run its settlement
        onPing = { settled.block(); ready() }
        c.files.check() // a ping event visits the idle entry
        c.runAll()
        settled.arrival()
        settled.release()
        c.next() // READY settles
        c.runAll()
        val last = c.row("r1", P1)
        assertEquals(listOf(Failed), last.history.value) // the visit recomputed the fault's own Failed
        assertEquals(created + 1, calls.get()) // the check's ping alone: no file request
        val file = Hold() // the retried row's answer, held through the Loading assertion
        onFile = { p -> file.block(); answer(p) }
        c.a.retry("r1", P1)
        c.runAll()
        assertEquals(listOf(Failed, Loading), last.history.value) // the snapshot of a new watcher owns the row now
        file.arrival()
        file.release()
        c.until { last.last() is Bound }
        assertEquals(listOf(Failed, Loading, Bound(sha(png(P1)))), last.history.value)
        assertEquals(created + 2, calls.get()) // one ping, one file request
        assertEquals(1, fileCount())
    }

    /**
     * T4, the same demand: an old accepted 200 is held at the hook while the observation fails. It does not commit once it
     * is released, and its end does not clear the fault: no readback, no request, the Failed stays.
     */
    @Test
    fun aHeldAnswerCommitsNothingUnderAFault() = runBlocking {
        val c = controlled()
        val gate = HookGate(P1)
        c.files.afterAnswer = gate.hook
        val r = c.row("r1", P1)
        awaitLog { pings() == 1 }
        c.settle { gate.taken() } // READY settled, the attempt sent, and its 200 is back: held at the hook
        gate.arrival()
        c.failObservation()
        assertEquals(listOf(Loading, Failed), r.history.value)
        val created = calls.get()
        gate.release() // the read is serviceable again, but nobody retried
        c.until { gate.job!!.isCompleted } // the answer reaches both claims
        assertEquals(0, puts.get()) // no put of the picture...
        assertNull(store.file(sha(png(P1))))
        assertNull(c.db.agentFileDao().get(CHAT, 1, P1)) // ...and no insert
        assertEquals(created, calls.get()) // nothing was requested
        assertEquals(listOf(Loading, Failed), r.history.value) // and the fault is still what the row shows
        assertEquals(1, c.a.generation("r1", P1)) // the attempt the fault found installed was revoked, not superseded
    }

    /**
     * T4: a positive lookup that comes back after the fault. The attempt waits for its slot when the observation fails; a
     * binding appears before it takes the slot, so its lookup finds one. Its readback is no Retry: the fault stays.
     */
    @Test
    fun aLatePositiveLookupClearsNoFault() = runBlocking {
        val c = controlled()
        val atSlot = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        val attempt = AtomicReference<Job?>()
        c.files.beforeSlot = { p ->
            attempt.set(currentCoroutineContext().job)
            if (p == P1) {
                atSlot.complete(Unit)
                withTimeout(10_000) { go.await() }
            }
        }
        val r = c.row("r1", P1)
        awaitLog { pings() == 1 }
        c.settle { atSlot.isCompleted } // READY settled: the stamped attempt's body ran to the slot and waits there
        c.failObservation() // while it waits: the attempt installed before the fault loses its authority
        assertEquals(listOf(Loading, Failed), r.history.value)
        val d = sha(png("bound by another writer"))
        bind(c.db, 1, P1, d) // no watcher is left to show it
        val created = calls.get()
        go.complete(Unit) // the attempt takes its slot and looks the binding up
        c.until { attempt.get()!!.isCompleted }
        c.runAll() // and everything its end reserved has run
        assertEquals(created, calls.get()) // no request
        assertEquals(listOf(Loading, Failed), r.history.value) // the fault stays: no tile but the Failed
        assertEquals(1, c.a.generation("r1", P1))
        c.a.retry("r1", P1) // only a Retry looks again
        c.runAll()
        assertEquals(listOf(Loading, Failed, Loading, Bound(d)), r.history.value)
        assertEquals(created, calls.get()) // a bound picture sends nothing
    }

    /**
     * T4: the fault revokes the attempt installed before it, as a binding does. An attempt stamped before the observation
     * fails, whose body runs only after it, does not so much as enter its fetch.
     */
    @Test
    fun aBodyReservedBeforeAFaultActsNotAtAll() = runBlocking {
        val c = controlled()
        val hooked = AtomicBoolean(false)
        c.files.beforeSlot = { p -> if (p == P1) hooked.set(true) }
        val settled = Hold() // held, so the drain that starts the demand cannot run the settlement
        onPing = { settled.block(); ready() }
        val r = c.row("r1", P1)
        settled.arrival()
        settled.release()
        c.next() // READY settles: the attempt is stamped; only its dispatch is queued
        assertEquals(1, c.a.generation("r1", P1))
        val dispatch = c.park() // its body, held before entry
        assertEquals(1, dispatch.size)
        c.failObservation()
        assertEquals(listOf(Loading, Failed), r.history.value)
        val created = calls.get()
        c.giveBack(dispatch) // drained: the revoked attempt's body runs
        c.runAll()
        assertEquals(false, hooked.get()) // it did not enter its fetch: no hook, no slot, no lookup
        assertEquals(created, calls.get()) // no request
        assertEquals(1, c.a.generation("r1", P1)) // and a fault reserves nothing in its place
        assertEquals(listOf(Loading, Failed), r.history.value)
    }

    /**
     * The lens item of the old line 375: a failure of the observation that is not SQL. The database is closed, so Room's
     * observation throws a state exception before any query. The row shows the recoverable Failed, and the watcher is
     * not relaunched in a loop: the dispatcher goes idle, also after the one more launch that a Retry gives.
     */
    @Test
    fun aNonSqlObservationFailureIsAFault() = runBlocking {
        val c = controlled()
        c.db.close()
        val r = Rec(c, "r1", P1, c.a)
        assertTrue("the drain did not go idle: a relaunch loop", c.manual.runUpTo(20) < 20)
        assertEquals(0, c.park().size)
        assertEquals(listOf(Loading, Failed), r.history.value)
        assertEquals(0, calls.get())
        c.a.retry("r1", P1)
        assertTrue("the drain after the Retry did not go idle: a relaunch loop", c.manual.runUpTo(20) < 20)
        assertEquals(0, c.park().size)
        assertEquals(listOf(Loading, Failed, Loading, Failed), r.history.value)
        assertEquals(0, calls.get())
    }

    /**
     * T6: a Room snapshot queued before the close and delivered after it. The knowledge takes it; the display does not:
     * a collector outside the connection scope sees no tile published, and nothing is reserved. Open again, the next
     * live event publishes what the entry knows.
     */
    @Test
    fun aQueuedSampleAfterCloseChangesNoDisplay() = runBlocking {
        val needed = Hold() // held, so the drain that starts the ping cannot run its settlement
        onPing = { needed.block(); bare(404) } // NEEDED: the row settles Off and sends nothing
        val c = controlled()
        val seen = Collections.synchronizedList(mutableListOf<AttachmentState>())
        val inline = rows.launch(Dispatchers.Unconfined) { c.a.state("r1", P1).collect { seen += it } } // resumed wherever a value is written
        assertEquals(listOf(Loading), seen.toList())
        c.runAll() // the watcher's first snapshot: an absence, under an unknown status, reserves the shared ping
        needed.arrival()
        needed.release()
        c.next() // NEEDED settles
        c.runAll()
        assertEquals(listOf(Loading, Off), seen.toList())
        val d = sha(png("bound meanwhile"))
        bind(c.db, 1, P1, d) // Room's snapshot of it is queued for the watcher, not delivered
        open.set(false) // the scope stays alive: only the open flag is down
        c.runAll() // the snapshot is delivered after the close
        assertEquals(listOf(Loading, Off), seen.toList()) // the display did not change
        c.files.check()
        c.runAll()
        assertEquals(1, calls.get()) // and nothing was reserved
        open.set(true)
        val again = Hold() // this check's ping, held in the same way
        onPing = { again.block(); bare(404) }
        c.files.check() // the next live event
        assertEquals(listOf(Loading, Off, Bound(d)), seen.toList()) // publishes what the entry knows
        c.runAll()
        again.arrival()
        again.release()
        c.next()
        c.runAll()
        assertEquals(listOf(Loading, Off, Bound(d)), seen.toList())
        assertEquals(0, fileCount())
        withTimeout(10_000) { inline.cancelAndJoin() }
    }

    /**
     * T6: a Retry after the close. The row remembers the Failed of a repair mark and a collector has just returned. The
     * Retry changes no displayed state and nothing of it happens: no tile, no counter raise, no cleared mark.
     */
    @Test
    fun aRetryAfterCloseChangesNoDisplay() = runBlocking {
        val c = controlled()
        val d = sha(png("kept"))
        bind(c.db, 1, P1, d)
        val r = c.row("r1", P1)
        assertEquals(Bound(d), r.last())
        c.a.repair("r1", P1, d, c.a.generation("r1", P1))
        c.runAll() // the repair ends: its mark is committed, and Room has delivered the removal
        assertEquals(Failed, r.last())
        c.leave(r)
        val seen = Collections.synchronizedList(mutableListOf<AttachmentState>())
        // A collector outside the connection scope. It returns while the new watcher has no snapshot.
        val inline = rows.launch(Dispatchers.Unconfined) { c.a.state("r1", P1).collect { seen += it } }
        assertEquals(listOf(Failed), seen.toList()) // the remembered Failed of the mark
        val generation = c.a.generation("r1", P1)
        open.set(false) // the scope stays alive
        c.runAll() // the watcher's start, queued by the return: after the close it observes nothing
        c.a.retry("r1", P1)
        c.runAll()
        assertEquals(listOf(Failed), seen.toList()) // no tile was published
        assertEquals(generation, c.a.generation("r1", P1)) // and nothing of the Retry happened
        assertEquals(0, calls.get())
        withTimeout(10_000) { inline.cancelAndJoin() }
    }

    // ---- fix round 3, piece P4 ----

    /**
     * A collector of one identity's state, resumed inline wherever its tile is written; [onEach] runs inside that
     * publication, on the thread that wrote the tile.
     */
    private fun inlineReader(a: Attachments, key: String, path: String, onEach: (AttachmentState) -> Unit = {}): Job =
        rows.launch(Dispatchers.Unconfined) { a.state(key, path).collect { onEach(it) } }

    /**
     * A coordinator whose scope runs every task at once, on the thread that starts or resumes it, on an inline Room
     * database: a reserved job, or a waiter of a flight, runs right where it is reserved or resumed, were that done
     * under the monitor. [running] counts the dispatched blocks that have not returned: at zero every coroutine of the
     * scope is suspended. The scope is cancelled (and waited for, bounded) and the database closed when [body] ends.
     */
    private suspend fun immediate(
        running: MutableStateFlow<Int> = MutableStateFlow(0),
        body: suspend (AgentFiles, Attachments, AppDatabase) -> Unit,
    ) {
        val direct = Executor { it.run() }
        val inlineDb = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries()
            .setQueryExecutor(direct).setTransactionExecutor(direct).build()
        addSession(inlineDb)
        val atOnce = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                running.update { it + 1 }
                try {
                    block.run()
                } finally {
                    running.update { it - 1 }
                }
            }
        }
        val own = CoroutineScope(SupervisorJob() + atOnce + CoroutineExceptionHandler { _, t -> uncaught.update { it + t } })
        try {
            val files = AgentFiles(api, inlineDb, store, own, isOpen = open::get, now = clock::get)
            body(files, files.forChat(CHAT), inlineDb)
        } finally {
            own.cancel()
            withTimeoutOrNull(10_000) { own.coroutineContext.job.join() }
            inlineDb.close()
        }
    }

    /**
     * T5 and L7: `status` and `limits` are views of one snapshot. A limits collector resumed inline by a settlement
     * reads the status, the limits and the readiness of that one settlement, before and after its own check; the same
     * on a re-check from READY. A status collector resumed by the same transitions reads one snapshot as well.
     * Caught: the two mirrors written one after the other again.
     */
    @Test
    fun statusAndLimitsAreViewsOfOneSnapshot() = runBlocking {
        val holds = List(3) { Hold() } // every ping's answer is held until released, one by one
        val arrivals = AtomicInteger()
        onPing = { holds[arrivals.getAndIncrement()].block(); ready() }
        val c = controlled()
        c.files.check()
        c.runAll()
        holds[0].arrival()
        val unknown = Triple(AddonStatus.UNKNOWN, null, false)
        val ready = Triple(AddonStatus.READY, FULL, true)
        val checking = Triple(AddonStatus.CHECKING, null, false)
        val consistent = setOf(unknown, ready, checking) // the snapshots this test passes through, at a steady clock
        val inLimits = Collections.synchronizedList(mutableListOf<Triple<AddonStatus, AddonLimits?, Boolean>>())
        val inStatus = Collections.synchronizedList(mutableListOf<Triple<AddonStatus, AddonLimits?, Boolean>>())
        val checks = AtomicInteger()
        val limitsReader = rows.launch(Dispatchers.Unconfined) {
            c.files.limits.collect { l ->
                if (l != null) { // resumed by the publication of a settlement's limits
                    inLimits += Triple(c.files.status.value, c.files.limits.value, c.files.readyNow()) // before its own check
                    if (checks.incrementAndGet() <= 2) {
                        c.files.check() // inline in that publication, on this thread: the first settlement and the re-check
                        inLimits += Triple(c.files.status.value, c.files.limits.value, c.files.readyNow()) // and after it
                    }
                }
            }
        }
        val statusReader = rows.launch(Dispatchers.Unconfined) {
            c.files.status.collect { inStatus += Triple(c.files.status.value, c.files.limits.value, c.files.readyNow()) }
        }
        try {
            holds[0].release()
            c.next() // the first answer settles: the limits collector was resumed there, and its nested check returned with it
            c.runAll() // the check's flight starts
            holds[1].arrival()
            holds[1].release()
            c.next() // the second answer settles: the re-check, nested the same way
            c.runAll()
            holds[2].arrival()
            holds[2].release()
            c.next() // the third answer settles
            assertEquals(listOf(ready, checking, ready, checking, ready), inLimits.toList())
            assertEquals(3, checks.get())
            assertTrue("a status collector read two snapshots: $inStatus", inStatus.all { it in consistent })
            assertEquals(ready, Triple(c.files.status.value, c.files.limits.value, c.files.readyNow())) // outside any collector
            assertEquals(listOf(FULL), c.files.limits.replayCache)
            assertEquals(listOf(AddonStatus.READY), c.files.status.replayCache)
            assertEquals(0, fileCount()) // no row is demanded: three pings and nothing else
            assertEquals(3, calls.get())
            assertEquals(3, pings())
        } finally {
            limitsReader.cancel()
            statusReader.cancel()
            withTimeout(10_000) { joinAll(limitsReader, statusReader) }
        }
    }

    /**
     * T5, and nothing is published after close: a view emits only when its own value changes, as a StateFlow does. A
     * first ping writes a snapshot that still shows UNKNOWN, a NEEDED answer leaves the limits null, and a ping that ends
     * on a closed connection changes neither view. Caught: the views' `distinctUntilChanged` removed.
     */
    @Test
    fun eachViewEmitsOnlyWhenItsOwnValueChanges() = runBlocking {
        val c = controlled()
        val statuses = Collections.synchronizedList(mutableListOf<AddonStatus>())
        val offers = Collections.synchronizedList(mutableListOf<AddonLimits?>())
        // Unconfined: each emission is recorded where it is written, so no dispatch conflates two of them away.
        val readers = listOf(
            rows.launch(Dispatchers.Unconfined) { c.files.status.collect { statuses += it } },
            rows.launch(Dispatchers.Unconfined) { c.files.limits.collect { offers += it } },
        )
        try {
            listOf(ready(), bare(404)).forEach { answer -> // READY, then NEEDED
                val held = Hold()
                onPing = { held.block(); answer }
                c.files.check()
                c.runAll()
                held.arrival()
                held.release()
                c.next() // the answer settles
            }
            val held = Hold()
            onPing = { held.block(); ready() }
            c.files.check()
            c.runAll()
            held.arrival()
            val ping = c.scope.coroutineContext.job.children.single()
            open.set(false)
            ping.cancel()
            c.until { ping.isCompleted } // abandoned on a closed connection
            held.release()
            assertEquals(
                listOf(AddonStatus.UNKNOWN, AddonStatus.READY, AddonStatus.CHECKING, AddonStatus.NEEDED, AddonStatus.CHECKING),
                statuses.toList(),
            )
            assertEquals(listOf(null, FULL, null), offers.toList())
            assertEquals(3, pings())
        } finally {
            readers.forEach { it.cancel() }
            withTimeout(10_000) { readers.joinAll() }
        }
    }

    /**
     * T8: a repair called from inside a publication. Another writer binds the picture while the connection is closed:
     * the entry learns the binding and publishes nothing. Open again, a Retry called on this thread publishes the Bound
     * the entry knows, and that publication resumes the row's collector inside it, under the monitor, where it repairs.
     * (Bound while open, the snapshot would be published inside the writer's Room transaction, which holds the repair's
     * own delete back until that transaction has ended, with the monitor free by then.) The repair is a reserved start
     * like every other: it is launched after the outermost unlock, so the thread of its delete's hook does not hold
     * the monitor. And it is a whole repair: the row is deleted, the mark is committed, and a Retry binds a
     * fresh picture. Caught: the repair launched directly.
     */
    @Test
    fun aRepairCalledInsideAPublicationStartsAfterTheUnlock() = runBlocking {
        immediate { f, a, db ->
            val held = Hold() // the row's ping is held: an absent row stays Loading and asks for nothing else
            onPing = { held.block(); ready() }
            val d = sha(png("kept"))
            val repaired = AtomicBoolean(false)
            val seen = MutableStateFlow<List<AttachmentState>>(emptyList())
            val monitor = monitorOf(f)
            val free = CompletableDeferred<Boolean>()
            f.afterDelete = { free.complete(!Thread.holdsLock(monitor)) }
            val row = inlineReader(a, "r1", P1) { s ->
                seen.update { it + s }
                if (s == Bound(d) && repaired.compareAndSet(false, true)) a.repair("r1", P1, d, a.generation("r1", P1))
            }
            try {
                assertEquals(listOf(Loading), seen.value) // demanded, absent, waiting on its ping
                open.set(false)
                bind(db, 1, P1, d) // another writer binds the picture: Room's snapshot is taken as knowledge, published nowhere
                assertEquals(listOf(Loading), seen.value)
                open.set(true)
                a.retry("r1", P1) // publishes the Bound the entry knows, on this thread
                assertTrue(repaired.get()) // the publication resumed the collector inside it, and it repaired there
                assertTrue("the repair's delete ran under the instance monitor", withTimeout(10_000) { free.await() })
                assertEquals(listOf(Loading, Bound(d), Loading, Failed), seen.value)
                assertNull(db.agentFileDao().get(CHAT, 1, P1)) // the row is gone
                assertEquals(2, a.generation("r1", P1)) // the retry, then the mark its repair committed
                assertEquals(1, calls.get()) // no request besides the ping
                a.retry("r1", P1) // the row waits on the ping that is held
                assertEquals(listOf(Loading, Bound(d), Loading, Failed, Loading), seen.value)
                held.arrival()
                held.release()
                val fresh = withTimeout(10_000) { seen.first { it.last() is Bound && it.last() != Bound(d) } }.last()
                assertEquals(Bound(sha(png(P1))), fresh)
                assertEquals(sha(png(P1)), db.agentFileDao().get(CHAT, 1, P1)?.digest)
                assertEquals(2, calls.get()) // the ping and one request
                assertEquals(1, fileCount())
            } finally {
                row.cancel()
                withTimeout(10_000) { row.join() }
            }
        }
    }

    /**
     * Item 3: a flight's result is completed after the outermost unlock, with the starts its transition reserved and
     * after them. An attempt waiting for its re-ping is resumed at once where its result is completed, and its tile is
     * published after the attempt that the same settlement stamped for another row was started, its request created.
     * Completed under the monitor, the waiter would run before that start. Caught: the result completed under the monitor.
     */
    @Test
    fun aWaiterOfTheFlightRunsAfterTheReservedStart() = runBlocking {
        val running = MutableStateFlow(0)
        immediate(running) { _, a, _ ->
            val reping = Hold()
            val arrivals = AtomicInteger()
            onPing = { if (arrivals.getAndIncrement() == 0) ready() else { reping.block(); ready() } }
            // The first row's request is a route 404, whose own ping is the held one.
            onFile = { p -> if (p == P1) bare(404) else answer(p) }
            val callsAtFailed = AtomicInteger(-1)
            val failed = CompletableDeferred<Unit>()
            val r1 = inlineReader(a, "r1", P1) { s ->
                if (s == Failed) {
                    callsAtFailed.set(calls.get())
                    failed.complete(Unit)
                }
            }
            val bound = CompletableDeferred<AttachmentState>()
            var r2: Job? = null
            try {
                reping.arrival() // the re-ping of the route 404 is held
                // The block that sent it has returned, so the first row's attempt is suspended on that flight.
                withTimeout(10_000) { running.first { it == 0 } }
                assertEquals(3, calls.get()) // the ping, the request, the re-ping
                // A second row, collected while that re-ping runs: it waits on the flight and is stamped nothing yet.
                r2 = inlineReader(a, "r1", pic(2)) { if (it is Bound) bound.complete(it) }
                assertEquals(3, calls.get())
                reping.release()
                withTimeout(10_000) { failed.await() }
                assertEquals("the waiter ran before the attempt its settlement stamped", 4, callsAtFailed.get())
                assertEquals(Bound(sha(png(pic(2)))), withTimeout(10_000) { bound.await() })
                assertEquals(2, pings())
                assertEquals(listOf(1, 1), listOf(fileCount(P1), fileCount(pic(2)))) // no second request of the route 404
            } finally {
                val readers = listOfNotNull(r1, r2)
                readers.forEach { it.cancel() }
                withTimeout(10_000) { readers.joinAll() }
            }
        }
    }

    /**
     * Item 3, the other end of a flight: an abandoned one wakes its waiter after the outermost unlock too. The answer
     * to the attempt's re-ping arrives on a closed connection, so it is not accepted and the flight is abandoned. The
     * waiter ends at once where it is resumed, and as it ends its thread does not hold the monitor. Caught: the abandoned
     * flight's result completed under the monitor.
     */
    @Test
    fun anAbandonedFlightWakesItsWaiterOutsideTheMonitor() = runBlocking {
        val running = MutableStateFlow(0)
        immediate(running) { f, a, _ ->
            val reping = Hold()
            val arrivals = AtomicInteger()
            onPing = { if (arrivals.getAndIncrement() == 0) ready() else { reping.block(); ready() } }
            onFile = { bare(404) } // the route may be gone: the attempt waits for its own ping
            val monitor = monitorOf(f)
            val free = CompletableDeferred<Boolean>()
            f.afterAnswer = {
                // Runs where the attempt's job ends, which is where the waiter was resumed.
                currentCoroutineContext().job.invokeOnCompletion { free.complete(!Thread.holdsLock(monitor)) }
            }
            val row = inlineReader(a, "r1", P1)
            try {
                reping.arrival()
                withTimeout(10_000) { running.first { it == 0 } } // the attempt is suspended on the flight
                open.set(false)
                reping.release()
                // A timeout here is a waiter that never ran, which is a different failure from false.
                assertEquals("the abandoned flight's waiter ran under the instance monitor", true, withTimeout(10_000) { free.await() })
            } finally {
                row.cancel()
                withTimeout(10_000) { row.join() }
            }
        }
    }

    // ---- fix round 4, piece Q1 ----

    /**
     * U1: a Retry after a watcher fault reserves before it publishes. The Loading it answers with reaches an inline
     * collector, which queues a start of its own (a check) from inside that notification. The batch the Retry reserved
     * is then run first dispatch by first dispatch: its first start is the watcher's (no request exists after it), and
     * the new watcher's first snapshot is shown before the check's own start runs. The picture was bound throughout:
     * nothing is ever requested for it. Caught: the Loading assigned before the evaluation again (the check's ping is
     * then the first start of the batch, and its call exists right after it).
     */
    @Test
    fun aRetryReservesItsWatcherBeforeItPublishesLoading() = runBlocking {
        val c = controlled()
        val d = sha(png("kept"))
        bind(c.db, 1, P1, d)
        val seen = Collections.synchronizedList(mutableListOf<AttachmentState>())
        val armed = AtomicBoolean(false) // from the fault on: the Loading of the Retry makes the reader queue a check
        val check = Hold() // the answer of that check
        onPing = { check.block(); ready() }
        // The one collector of the row, resumed wherever a tile is written: nothing it is shown waits for a dispatch.
        val inline = inlineReader(c.a, "r1", P1) { s ->
            seen += s
            if (s == Loading && armed.get()) c.files.check() // a start of its own, queued inside the notification
        }
        c.runAll() // the watcher's first snapshot
        assertEquals(listOf(Loading, Bound(d)), seen.toList())
        c.failObservation()
        assertEquals(listOf(Loading, Bound(d), Failed), seen.toList()) // the fault: no watcher is installed now
        armed.set(true)
        val created = calls.get()
        val pingsBefore = pings()
        c.a.retry("r1", P1)
        assertEquals(listOf(Loading, Bound(d), Failed, Loading), seen.toList()) // the Loading reached the collector, which queued its check
        assertEquals(created, calls.get()) // nothing has started: both starts are still queued
        assertEquals(1, c.manual.runUpTo(1)) // the first dispatch of the batch, alone
        assertEquals("the check queued inside the Loading notification is the first start of the batch", created, calls.get())
        val rest = c.park() // what is queued now: the check's start, then what the watcher's start queued for its first snapshot
        c.giveBack(rest.drop(1)) // the snapshot's dispatches first: the check's start stays parked
        c.runAll()
        assertEquals(listOf(Loading, Bound(d), Failed, Loading, Bound(d)), seen.toList()) // shown while no request exists
        assertEquals(created, calls.get())
        c.giveBack(rest.take(1))
        c.runAll()
        assertEquals(created + 1, calls.get()) // and then the check's ping, held at the server
        check.arrival()
        check.release()
        awaitLog { pings() == pingsBefore + 1 }
        c.next() // READY settles
        c.runAll()
        assertEquals(listOf(Loading, Bound(d), Failed, Loading, Bound(d)), seen.toList())
        assertEquals(created + 1, calls.get()) // the check's ping alone: nothing was requested for a bound picture
        assertEquals(0, fileCount())
        withTimeout(10_000) { inline.cancelAndJoin() }
    }

    /**
     * M1: a Retry while the knowledge is pending never turns a remembered Bound into Loading. Binding first: at zero
     * demand, and with a collector whose first snapshot is not in yet, the history stays Bound and nothing is started.
     * Caught: the Bound guard removed from the reset of the replay (a Loading is replayed to the returning collector, and
     * shown to one that is present).
     */
    @Test
    fun aRetryWhilePendingKeepsARememberedBound() = runBlocking {
        val c = controlled()
        val d = sha(png("kept"))
        bind(c.db, 1, P1, d)
        val r = c.row("r1", P1)
        assertEquals(listOf(Loading, Bound(d)), r.history.value)
        c.leave(r) // the last collector leaves: the entry remembers a Bound, and its knowledge is pending
        val created = calls.get()
        c.a.retry("r1", P1) // at zero demand
        val back = Rec(c, "r1", P1, c.a)
        c.next() // it starts: the remembered Bound is the replay while the new watcher has no snapshot
        assertEquals(listOf<AttachmentState>(Bound(d)), back.history.value)
        val seen = Collections.synchronizedList(mutableListOf<AttachmentState>())
        val inline = inlineReader(c.a, "r1", P1) { seen += it } // resumed wherever a tile is written: nothing passes it by
        assertEquals(listOf<AttachmentState>(Bound(d)), seen.toList())
        c.a.retry("r1", P1) // a collector present, the knowledge still pending
        assertEquals(listOf<AttachmentState>(Bound(d)), seen.toList()) // the Retry shows no Loading
        c.runAll() // the first snapshot: the binding is still there
        assertEquals(listOf<AttachmentState>(Bound(d)), seen.toList())
        assertEquals(listOf<AttachmentState>(Bound(d)), back.history.value)
        assertEquals(created, calls.get()) // and nothing was started: no ping, no request
        withTimeout(10_000) { inline.cancelAndJoin() }
    }

    /**
     * U2: a readback needs the full authority. A committed write returns after the offer changed to another READY offer:
     * the write past its claim is complete, but its attempt is no longer entitled, so it replaces no observation. It
     * retires, and the evaluation stamps a successor, which finds the binding by its own lookup and reads back. The old
     * observation's delivery of the insert is held throughout: only the code under test can show the binding. Caught:
     * the readback on ownership alone (no successor is stamped, and the old observation is replaced).
     */
    @Test
    fun aCommittedWriteUnderAChangedOfferIsReadBackByTheSuccessor() = runBlocking {
        val settled = Hold()
        onPing = { settled.block(); ready() }
        val x = png("x")
        onFile = { picture(x) }
        val c = controlled()
        val slots = AtomicInteger() // beforeSlot calls: one per attempt that takes a slot for this picture
        c.files.beforeSlot = { p -> if (p == P1) slots.incrementAndGet() }
        val after = HookGate(P1)
        val parked = AtomicReference<List<Runnable>>(emptyList())
        c.files.afterInsert = { p ->
            if (p == P1) parked.set(c.park()) // the old watcher's delivery of the insert, taken out of the queue before it runs
            after.hook(p)
        }
        val r = c.row("r1", P1)
        awaitLog { pings() == 1 }
        settled.arrival()
        settled.release()
        c.next() // READY settles: the attempt is stamped, and nothing else is queued
        c.settle { after.taken() } // it sent, was admitted, and its insert is done: held in the shield right after it
        assertEquals(1, slots.get())
        assertEquals(sha(x), c.db.agentFileDao().get(CHAT, 1, P1)?.digest) // the binding is in Room
        assertFalse("the old watcher's delivery of the insert was not taken out of the queue", parked.get().isEmpty())
        // The offer changes while the commit is held: another READY offer, so the limits generation moves.
        val again = Hold()
        onPing = { again.block(); ready(maxBytes = 5_000_000) }
        c.files.check()
        c.runAll()
        again.arrival()
        again.release()
        awaitLog { pings() == 2 }
        c.next() // READY settles with another offer
        c.runAll()
        assertEquals(AddonLimits(5_000_000, FULL.types), c.files.limits.value)
        val created = calls.get()
        after.release()
        c.runAll() // the commit returns: its attempt is refused the readback, retires, and what its evaluation reserved has run
        assertEquals(2, slots.get()) // a stamped successor took a slot: its own lookup is what reads the binding back
        assertEquals(2, c.a.generation("r1", P1)) // one stamp each: the successor's own readback stamped nothing
        assertEquals(Bound(sha(x)), r.last())
        assertEquals(listOf(Loading, Bound(sha(x))), r.history.value) // the successor followed at once: no gap in between
        assertEquals(created, calls.get()) // the successor looked the binding up and sent nothing: one file request in all
        assertEquals(1, fileCount())
        assertNotNull(store.file(sha(x))) // the write past the final claim completed
        c.giveBack(parked.get()) // the old observation's delivery, of an observation no longer installed
        c.runAll()
        assertEquals(Bound(sha(x)), r.last())
        assertEquals(listOf(Loading, Bound(sha(x))), r.history.value)
        assertEquals(created, calls.get())
    }

    /**
     * U2, after a positive lookup: an attempt held before its slot finds a binding only after the offer changed to another
     * READY offer. Its readback is refused the same way, and the evaluation's successor reads back by its own lookup;
     * neither sends a request. The old observation's delivery of the binding is held throughout. Caught: the readback on
     * ownership alone.
     */
    @Test
    fun aPositiveLookupUnderAChangedOfferIsReadBackByTheSuccessor() = runBlocking {
        val settled = Hold()
        onPing = { settled.block(); ready() }
        val c = controlled()
        val atSlot = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        val slots = AtomicInteger() // beforeSlot calls: one per attempt that takes a slot for this picture
        c.files.beforeSlot = { p ->
            if (p == P1) {
                slots.incrementAndGet()
                atSlot.complete(Unit)
                withTimeout(10_000) { go.await() } // held before its slot
            }
        }
        val r = c.row("r1", P1)
        awaitLog { pings() == 1 }
        settled.arrival()
        settled.release()
        c.next() // READY settles: the attempt is stamped, and nothing else is queued
        c.runAll() // its body runs to the slot and waits there
        withTimeout(10_000) { atSlot.await() }
        assertEquals(1, slots.get())
        // The offer changes while it is held: another READY offer, so the limits generation moves.
        val again = Hold()
        onPing = { again.block(); ready(maxBytes = 5_000_000) }
        c.files.check()
        c.runAll()
        again.arrival()
        again.release()
        awaitLog { pings() == 2 }
        c.next() // READY settles with another offer
        c.runAll()
        assertEquals(AddonLimits(5_000_000, FULL.types), c.files.limits.value)
        assertEquals(1, c.a.generation("r1", P1)) // the attempt stamped before the change is still the installed one
        val d = sha(png("bound meanwhile"))
        bind(c.db, 1, P1, d) // another writer's binding; Room queues the old watcher's delivery of it
        val parked = c.park() // that delivery, taken out of the queue before it ran
        assertFalse("the old watcher's delivery of the binding was not taken out of the queue", parked.isEmpty())
        val created = calls.get()
        go.complete(Unit) // the attempt takes its slot and looks the binding up
        c.runAll() // its readback is refused: it retires, and what its evaluation reserved has run
        assertEquals(2, slots.get()) // a stamped successor took a slot: its own lookup is what reads the binding back
        assertEquals(2, c.a.generation("r1", P1)) // one stamp each: the refused readback stamped nothing
        assertEquals(Bound(d), r.last())
        c.giveBack(parked)
        c.runAll()
        assertEquals(Bound(d), r.last())
        assertEquals(listOf(Loading, Bound(d)), r.history.value)
        assertEquals(created, calls.get()) // no request for this picture: both attempts found the binding
        assertEquals(0, fileCount())
    }
}
