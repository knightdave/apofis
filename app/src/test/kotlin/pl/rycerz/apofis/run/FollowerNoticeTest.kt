package pl.rycerz.apofis.run

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import pl.rycerz.apofis.api.HermesApi
import pl.rycerz.apofis.db.ActiveRunEntity
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.NoticeOutboxEntity
import pl.rycerz.apofis.db.SessionEntity
import pl.rycerz.apofis.notify.Notice
import pl.rycerz.apofis.notify.NoticeNotDelivered
import pl.rycerz.apofis.notify.NoticeReceipts
import pl.rycerz.apofis.notify.NoticeSink
import pl.rycerz.apofis.sync.ChatRepository
import pl.rycerz.apofis.sync.SendQueue

private const val KEY = "apofis-a"
private const val RUN = "run_1"
private const val STATUS = "/v1/runs/$RUN"
private const val MESSAGES = "/api/sessions/$KEY/messages"
private const val GEN = 7L

private data class Sent(val key: String, val runId: String, val startedAt: Long, val notice: Notice, val eventId: String, val generation: Long, val replay: Boolean)

/** The follower's side of notifications: what it writes to the outbox and hands to the notifier. */
@RunWith(RobolectricTestRunner::class)
class FollowerNoticeTest {
    private lateinit var server: MockWebServer
    private lateinit var db: AppDatabase
    private lateinit var api: HermesApi
    private lateinit var repo: ChatRepository
    private val routes = ConcurrentHashMap<String, (RecordedRequest) -> MockResponse>()
    private val sent = CopyOnWriteArrayList<Sent>()
    private val cleared = CopyOnWriteArrayList<List<Any?>>() // key, run, ended

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                routes[request.target.substringBefore('?')]?.invoke(request) ?: MockResponse.Builder().code(500).build()
        }
        server.start()
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).allowMainThreadQueries().build()
        api = HermesApi(server.url("/").toString(), "secret-key")
        repo = ChatRepository(api, db)
    }

    @After
    fun tearDown() {
        db.close()
        server.close()
    }

    private fun TestScope.follower() = RunFollower(
        api, db, repo, backgroundScope, delayMs = {},
        onNotice = NoticeSink { k, r, s, n, e, g, replay -> sent += Sent(k, r, s, n, e, g, replay) },
        onControlsCleared = { k, r, ended -> cleared += listOf(k, r, ended) }, generation = { GEN },
    )

    private fun on(path: String, vararg responses: () -> MockResponse) {
        val n = AtomicInteger()
        routes[path] = { responses[minOf(n.getAndIncrement(), responses.size - 1)]() }
    }

    private fun json(body: String, code: Int = 200) = { MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json").build() }

    private fun status(status: String, pending: String = "") = json(
        """{"object":"hermes.run","run_id":"$RUN","status":"$status","session_id":"$KEY","admission_id":"adm_1",""" +
            """"execution_generation":3,"output":"","pending_controls":[$pending]}""",
    )

    private fun control(kind: String, id: String) = """{"kind":"$kind","prompt_id":"$id","execution_generation":2,"command":"rm x","question":null}"""

    private fun messages() = on(MESSAGES, json("""{"session_id":"$KEY","data":[{"id":10,"role":"user","content":"secret text","timestamp":1.0}]}"""))

    private suspend fun stored() {
        db.sessionDao().upsert(
            SessionEntity(KEY, KEY, "", "Chat", pinned = false, archived = false, startedAt = 1.0, lastActiveAt = null, messageCount = 0, preview = null, stale = false, existsOnServer = true),
        )
        db.activeRunDao().upsert(ActiveRunEntity(RUN, KEY, null, "running", startedAt = 42L))
    }

    private suspend fun outbox() = db.noticeOutboxDao().all(GEN)

    @Test
    fun aFinishedRunIsToldOnceWithAnOutboxRowFromTheSameTransaction() = runTest {
        val f = follower()
        messages()
        on(STATUS, status("completed"))
        stored()
        val sql = db.openHelper.writableDatabase
        sql.execSQL("CREATE TRIGGER full BEFORE DELETE ON ActiveRunEntity BEGIN SELECT RAISE(ABORT, 'full'); END")

        f.settle(RUN) // the run cannot be deleted after the row is written: both roll back
        assertNotNull(db.activeRunDao().get(RUN))
        assertTrue(outbox().isEmpty())
        assertTrue(sent.isEmpty())

        sql.execSQL("DROP TRIGGER full")
        f.settle(RUN)
        f.settle(RUN) // the run is gone: nothing more is told
        assertNull(db.activeRunDao().get(RUN))
        assertEquals(listOf(NoticeOutboxEntity("run:$RUN", KEY, RUN, 42L, "FINISHED", GEN, outbox().single().createdAt)), outbox())
        assertEquals(listOf(Sent(KEY, RUN, 42L, Notice.FINISHED, "run:$RUN", GEN, replay = false)), sent)
    }

    @Test
    fun losingSettlementWritesNothing() = runTest {
        val f = follower()
        messages()
        on(STATUS, status("completed"))
        stored()
        f.beforeFinishWrite = { db.activeRunDao().delete(RUN) } // another settlement won meanwhile

        f.settle(RUN)

        assertTrue(outbox().isEmpty())
        assertTrue(sent.isEmpty())
    }

    @Test
    fun aFailedRunIsToldAsFailed() = runTest {
        val f = follower()
        messages()
        stored()
        on(STATUS, status("failed"))

        f.settle(RUN)

        assertEquals(listOf("FAILED"), outbox().map { it.notice })
        assertEquals(listOf(Notice.FAILED), sent.map { it.notice })
    }

    @Test
    fun approvalsAndQuestionsNeedAnAnswerUntilAnsweredElsewhere() = runTest {
        val f = follower()
        stored()
        on(
            STATUS,
            status("waiting_for_approval", control("approval", "p1")),
            status("waiting_for_approval", control("clarify", "p2")),
            status("running"),
        )
        repeat(3) { f.settle(RUN) }

        assertEquals(Sent(KEY, RUN, 42L, Notice.NEEDS_ANSWER, "req:$RUN:p1:$GEN", GEN, replay = false), sent.first())
        assertEquals(listOf("req:$RUN:p1:$GEN", "req:$RUN:p2:$GEN"), sent.map { it.eventId })
        assertEquals(listOf(listOf(KEY, RUN, false)), cleared)
        assertTrue(outbox().isEmpty()) // never stored: the next status read derives it again
    }

    @Test
    fun undeliveredNoticeMakesTheWorkerRetry() = runTest {
        val f = RunFollower(
            api, db, repo, backgroundScope, delayMs = {},
            onNotice = { _, _, _, _, _, _, _ ->
                currentCoroutineContext()[NoticeReceipts]!!.add(CompletableDeferred<Unit>().apply { completeExceptionally(NoticeNotDelivered()) })
            },
        )
        messages()
        on(STATUS, status("completed"))
        on("/v1/runs", json("""{"run_id":"run_2","status":"started","replayed":false}""", 202))
        stored()
        val queue = SendQueue(api, db, f, System::currentTimeMillis, settle = { f.settle(it) })
        queue.enqueue(KEY, "second")

        assertFalse(queue.drainSettlingRuns()) // the run settled and the next message went out, yet a notice did not

        assertNull(db.activeRunDao().get(RUN))
        assertEquals("run_2", db.activeRunDao().forSession(KEY)!!.runId)
    }

    @Test
    fun aStoppedOrForgottenRunRetiresItsRequestWithoutANotice() = runTest {
        val f = follower()
        messages()
        stored()
        on(STATUS, status("cancelled"))
        f.settle(RUN)
        assertNull(db.activeRunDao().get(RUN))
        stored()
        on(STATUS, json("""{"error":{"code":"run_not_found"}}""", 404))
        f.settle(RUN)

        assertEquals(listOf(listOf(KEY, RUN, true), listOf(KEY, RUN, true)), cleared)
        assertTrue(sent.isEmpty())
        assertTrue(outbox().isEmpty())
    }
}
