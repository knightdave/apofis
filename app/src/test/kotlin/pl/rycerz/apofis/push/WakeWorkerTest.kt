package pl.rycerz.apofis.push

import android.Manifest
import android.annotation.SuppressLint
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.impl.WorkManagerImpl
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import pl.rycerz.apofis.AppContainer
import pl.rycerz.apofis.R
import pl.rycerz.apofis.connectionEpoch
import pl.rycerz.apofis.db.ActiveRunEntity
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.SessionEntity
import pl.rycerz.apofis.notify.ensureChannels
import pl.rycerz.apofis.settings.CredentialStore
import pl.rycerz.apofis.settings.Credentials

private const val A = "apofis-a"
private const val B = "apofis-b"

/** The workers' application context: hands out the wake target of the container under test. */
private class WakeCtx(base: Context, private val target: () -> WakeTarget?) : ContextWrapper(base), WakeProvider {
    override val wakeTarget get() = target()
    override fun getApplicationContext(): Context = this
}

/** A queued wake job's input. */
private data class Input(val epoch: Long, val cause: String?, val followUp: Int)

/** The wake against a real container, a fake server that records every request, and the test WorkManager running the real work. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = Application::class)
@SuppressLint("RestrictedApi") // the queued WorkSpec's expedited flag and input, which WorkInfo does not expose
class WakeWorkerTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val nm = app.getSystemService(NotificationManager::class.java)
    private val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val store = CredentialStore(app) { key }
    private val server = MockWebServer()
    private val routes = ConcurrentHashMap<String, (RecordedRequest) -> MockResponse>()
    private val requests = CopyOnWriteArrayList<String>()
    private val auth = CopyOnWriteArrayList<String>()
    private val containers = CopyOnWriteArrayList<AppContainer>()
    @Volatile private var barrier: suspend (String) -> Unit = {}
    @Volatile private lateinit var container: AppContainer
    @Volatile private var disconnected = false
    private val ctx = WakeCtx(app) {
        if (disconnected) null else container.let { c -> c.connected()?.let { WakeTarget(it, it.generation, c.notifier) } }
    }
    private val wm get() = WorkManager.getInstance(app)
    private val driver get() = WorkManagerTestInitHelper.getTestDriver(app)!!

    @Before
    fun setUp() = runTest {
        val factory = object : WorkerFactory() {
            override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters): ListenableWorker? {
                if (workerClassName != WakeWorker::class.java.name) return null
                return WakeWorker(ctx, workerParameters)
            }
        }
        WorkManagerTestInitHelper.initializeTestWorkManager(
            app,
            Configuration.Builder().setExecutor(SynchronousExecutor()).setTaskExecutor(SynchronousExecutor()).setWorkerFactory(factory).build(),
        )
        Wake.newProcess()
        wakeStep = { barrier(it) }
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ensureChannels(app)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.target.substringBefore('?')
                requests += path
                request.headers["Authorization"]?.let { auth += it }
                return routes[path]?.invoke(request) ?: MockResponse.Builder().code(500).build()
            }
        }
        server.start()
        container = newContainer()
        container.connect(Credentials(url(), "key"))
        Wake.idle()
    }

    @After
    fun tearDown() {
        wakeStep = {}
        // Joined before the shared database closes, and before the drain: nothing posts into the next test's lane.
        runBlocking { withTimeout(10_000) { containers.forEach { it.scope.coroutineContext[Job]!!.cancelAndJoin() } } }
        Wake.idle()
        wm.cancelAllWork().result.get()
        db.close()
        server.close()
    }

    private fun url() = server.url("/").toString()
    private fun newContainer() = AppContainer(app, store) { db }.also { containers += it }

    /** A new process on the same disk: the old container's scope ends, joined, first; the new one loads the stored connection. */
    private suspend fun restart() {
        real { container.scope.coroutineContext[Job]!!.cancelAndJoin() }
        Wake.newProcess()
        container = newContainer().also { it.connected() }
        Wake.idle()
    }

    private fun epoch() = connectionEpoch(app)
    private fun target() = container.connected()!!.let { WakeTarget(it, it.generation, container.notifier) }

    /** A delivered push as the receiver hands it off: the mark under the push lock, then the lane's request. */
    private fun push() {
        assertTrue(PushStore.locked { Wake.onPush(app, epoch()) })
        Wake.recover(app)
        Wake.idle()
    }

    /** Waits in real time (a watchdog only) for a state change made on other threads. */
    private suspend fun <T> real(block: suspend () -> T): T = withContext(Dispatchers.Default) { withTimeout(10_000) { block() } }

    private fun jobs(name: String = WAKE_WORK) = wm.getWorkInfosForUniqueWork(name).get()
    private fun live(name: String = WAKE_WORK) = jobs(name).filter { !it.state.isFinished }
    private suspend fun awaitWork(name: String = WAKE_WORK, until: (List<WorkInfo>) -> Boolean) = real { wm.getWorkInfosForUniqueWorkFlow(name).first(until) }
    private fun spec(id: UUID) = WorkManagerImpl.getInstance(app).workDatabase.workSpecDao().getWorkSpec(id.toString())!!
    private fun input(id: UUID) = spec(id).input.let { Input(it.getLong(EPOCH, -1), it.getString(CAUSE), it.getInt(FOLLOW_UP, 0)) }
    private fun expedited(id: UUID) = spec(id).let { it.expedited && it.outOfQuotaPolicy == OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST }

    /** Releases a queued job (its delay and its network constraint) without waiting. */
    private fun release(job: WorkInfo) {
        if (job.initialDelayMillis > 0 || job.runAttemptCount > 0) driver.setInitialDelayMet(job.id)
        driver.setAllConstraintsMet(job.id)
    }

    /** Waits until WorkManager recorded the end of [id]: finished, removed, or back in the queue for a retry. */
    private suspend fun awaitEnd(id: UUID, attempts: Int = 0): WorkInfo? =
        real { wm.getWorkInfoByIdFlow(id).first { it == null || it.state.isFinished || (it.state == WorkInfo.State.ENQUEUED && it.runAttemptCount > attempts) } }

    /** Runs the one queued wake job to its end, then lets the lane handle what it asked for. */
    private suspend fun runJob(): WorkInfo {
        val job = live().single()
        release(job)
        val end = awaitEnd(job.id, job.runAttemptCount) ?: job
        Wake.idle()
        return end
    }

    private suspend fun runWake(cause: String = CAUSE_PUSH, attempt: Int = 0, epoch: Long = epoch(), followUp: Int = 0): ListenableWorker.Result =
        TestListenableWorkerBuilder.from(ctx, WakeWorker::class.java)
            .setInputData(workDataOf(EPOCH to epoch, CAUSE to cause, FOLLOW_UP to followUp)).setRunAttemptCount(attempt).build().doWork()
            .also { Wake.idle() }

    private fun json(body: String, code: Int = 200) = MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json").build()

    private fun status(run: String, key: String, status: String, pending: String = "") = json(
        """{"object":"hermes.run","run_id":"$run","status":"$status","session_id":"$key","admission_id":"adm_1",""" +
            """"execution_generation":3,"output":"","pending_controls":[$pending]}""",
    )

    private fun on(run: String, key: String = A, vararg statuses: String) {
        var n = 0
        routes["/v1/runs/$run"] = { status(run, key, statuses[minOf(n++, statuses.size - 1)]) }
        routes["/api/sessions/$key/messages"] = { json("""{"session_id":"$key","data":[{"id":10,"role":"user","content":"hi","timestamp":1.0}]}""") }
    }

    /** The server's chats, each with the time of its last activity. */
    private fun listed(vararg chats: Pair<String, Double>) {
        routes["/api/sessions"] = {
            json("""{"data":[${chats.joinToString(",") { (key, at) -> """{"id":"$key","source":"api_server","title":"Chat $key","pinned":false,"archived":false,"hidden":false,"started_at":1.0,"last_active":$at,"message_count":2,"preview":"p"}""" }}],"has_more":false}""")
        }
    }

    private fun says(key: String, vararg rows: String) {
        routes["/api/sessions/$key/messages"] = { json("""{"session_id":"$key","data":[${rows.joinToString(",")}]}""") }
    }

    private suspend fun session(key: String) = db.sessionDao().upsert(
        SessionEntity(key, key, "", "Chat $key", pinned = false, archived = false, startedAt = 1.0, lastActiveAt = null, messageCount = 0, preview = null, stale = false, existsOnServer = true),
    )

    private suspend fun stored(run: String, key: String = A, startedAt: Long = 1L, status: String = "running") {
        session(key)
        db.activeRunDao().upsert(ActiveRunEntity(run, key, null, status, startedAt))
    }

    private suspend fun shown(key: String) = container.notifier.idle().let { nm.activeNotifications.filter { it.tag == key } }
    private suspend fun text(key: String) = shown(key).single().notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
    private fun statusReads() = requests.filter { it.startsWith("/v1/runs/") }.map { it.removePrefix("/v1/runs/") }

    @Test
    fun aWakeSettlesOwnRunsAndTellsWhatOtherProgramsDid() = runTest {
        listed(A to 10.0, B to 11.0)
        runWake() // the first list is the baseline: nothing in it is told
        assertTrue(nm.activeNotifications.isEmpty())
        db.activeRunDao().upsert(ActiveRunEntity("run_a", A, null, "running", 1L))
        on("run_a", A, "completed")
        listed(A to 20.0, B to 21.0)
        val asked = """{"id":20,"role":"user","content":"q","timestamp":20.0}"""
        says(B, asked, """{"id":21,"role":"assistant","content":"done","finish_reason":"stop","timestamp":21.0}""")
        runWake()
        for (key in listOf(A, B)) assertEquals(app.getString(R.string.notif_reply_finished), text(key))
        nm.cancelAll()
        // Another program's reply still goes on: the check comes back, as for an own run.
        val now = System.currentTimeMillis() / 1000.0
        listed(A to 20.0, B to now)
        says(B, asked, """{"id":22,"role":"user","content":"more","timestamp":$now}""")
        push()
        runJob()
        assertEquals(Input(epoch(), CAUSE_RECHECK, 1) to 10_000L, live().single().let { input(it.id) to it.initialDelayMillis })
        assertTrue(shown(B).isEmpty())
    }

    @Test
    fun aWaitingApprovalIsTold() = runTest {
        stored("run_a")
        val approval = """{"kind":"approval","prompt_id":"p1","execution_generation":2,"command":"rm x","question":null}"""
        routes["/v1/runs/run_a"] = { status("run_a", A, "waiting_for_approval", approval) }
        push()
        runJob()
        assertEquals(app.getString(R.string.notif_needs_answer), text(A))
    }

    @Test
    fun aRefusedKeyEndsTheCheck() = runTest {
        stored("run_a", startedAt = 1)
        stored("run_b", B, startedAt = 2)
        routes["/v1/runs/run_a"] = { json("""{"error":"unauthorized"}""", 401) }
        push()
        assertEquals(WorkInfo.State.SUCCEEDED, runJob().state)
        assertEquals(listOf("run_a"), statusReads())
        assertTrue(live().isEmpty())
    }

    @Test
    fun aPushWithoutAConnectionWaitsForOne() = runTest {
        stored("run_a")
        push()
        disconnected = true
        assertEquals(ListenableWorker.Result.success(), runWake())
        assertTrue(requests.isEmpty())
        assertEquals(epoch(), pendingWake(app))
    }

    @Test
    fun anUnreachableServerIsTriedThreeTimesThenCheckedAgainLater() = runTest {
        stored("run_a")
        routes["/v1/runs/run_a"] = { MockResponse.Builder().code(503).build() }
        push()
        assertEquals(WorkInfo.State.ENQUEUED, runJob().state)
        assertEquals(WorkInfo.State.ENQUEUED, runJob().state)
        runJob()
        assertEquals(Input(epoch(), CAUSE_RECHECK, 1), input(live().single().id))
    }

    @Test
    fun moreRunsThanOneCheckTakesAreAllRead() = runTest {
        val ids = (1..MAX_RUNS_PER_CHECK + 1).map { "run_$it" }
        ids.forEachIndexed { i, id ->
            stored(id, startedAt = i + 1L)
            on(id, A, "running")
        }
        check(ctx, target())
        check(ctx, target())
        assertEquals(ids.toSet(), statusReads().toSet())
    }

    @Test
    fun aPushIsServedAfterProcessDeath() = runTest {
        stored("run_a")
        on("run_a", A, "completed")
        PushStore.locked { Wake.onPush(app, epoch()) } // the process dies right after the hand-off
        restart()
        recoverPush(app, Wake)
        Wake.idle()
        assertTrue(expedited(live().single().id))
        runJob()
        assertEquals(app.getString(R.string.notif_reply_finished), text(A))
        assertTrue("nothing left to do", live().isEmpty())
    }

    @Test
    fun aPushDuringTheCheckLosesNothing() = runTest {
        stored("run_a", startedAt = 1)
        stored("run_b", B, startedAt = 2)
        on("run_a", A, "running", "completed")
        on("run_b", B, "completed")
        push()
        val first = live().single().id
        var pushed = false
        barrier = { if (it == "settled run_a" && !pushed) { pushed = true; push() } }
        driver.setAllConstraintsMet(first)
        awaitEnd(first)
        runJob()
        assertEquals(1, shown(A).size)
        assertEquals(1, shown(B).size)
    }

    @Test
    fun anUnfinishedRunIsCheckedAfter10And30And90Seconds() = runTest {
        stored("run_a")
        on("run_a", A, "running")
        push()
        val delays = (1..4).map { runJob(); live().singleOrNull()?.initialDelayMillis }
        assertEquals(listOf(10_000L, 30_000L, 90_000L, null), delays)
        push() // the next push starts the sequence again
        runJob()
        assertEquals(10_000L, live().single().initialDelayMillis)
    }

    @Test
    fun aReplyIsToldWithoutAPushByTheCheckEvery15Minutes() = runTest {
        wm.cancelUniqueWork(CHECK_WORK).result.get()
        stored("run_a")
        on("run_a", A, "completed")
        restart() // loading the connection brings the periodic check back
        val periodic = live(CHECK_WORK).single()
        assertEquals(TimeUnit.MINUTES.toMillis(15), periodic.periodicityInfo!!.repeatIntervalMillis)
        driver.setInitialDelayMet(periodic.id)
        driver.setAllConstraintsMet(periodic.id)
        driver.setPeriodDelayMet(periodic.id)
        awaitWork { it.any { w -> !w.state.isFinished } }
        Wake.idle()
        runJob()
        assertEquals(app.getString(R.string.notif_reply_finished), text(A))
    }

    @Test
    fun workOfAnEarlierConnectionDoesNothing() = runTest {
        stored("run_a")
        on("run_a", A, "running")
        val old = epoch()
        container.connect(Credentials(url(), "key-2")) // same server: run_a is kept
        push()
        for (cause in listOf(CAUSE_TICK, CAUSE_RECHECK, CAUSE_PUSH)) assertEquals(ListenableWorker.Result.success(), runWake(cause, epoch = old))
        assertTrue(requests.isEmpty())
        runJob()
        assertEquals(listOf("run_a"), statusReads())
        assertEquals(listOf("Bearer key-2"), auth.distinct())
    }
}
