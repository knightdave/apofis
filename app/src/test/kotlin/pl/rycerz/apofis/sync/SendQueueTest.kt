package pl.rycerz.apofis.sync

import android.content.Context
import android.content.ContextWrapper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import pl.rycerz.apofis.api.HermesApi
import pl.rycerz.apofis.api.HoldingQueue
import pl.rycerz.apofis.api.buildRunBody
import pl.rycerz.apofis.api.expandedSize
import pl.rycerz.apofis.api.fixture
import pl.rycerz.apofis.chat.SendState
import pl.rycerz.apofis.chat.UserMessage
import pl.rycerz.apofis.db.ActiveRunEntity
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.PendingSendEntity
import pl.rycerz.apofis.db.SessionEntity

private const val RUN_ID = "run_ef57074dc1694db39e37045230b1425c"

/** The worker's application context: hands out the queue under test. */
private class QueueCtx(base: Context, private val queue: () -> SendQueue?) : ContextWrapper(base), SendQueueProvider {
    override val sendQueue get() = queue()
    override fun getApplicationContext(): Context = this
}

@RunWith(RobolectricTestRunner::class)
class SendQueueTest {
    private lateinit var server: MockWebServer
    private lateinit var db: AppDatabase
    private lateinit var api: HermesApi
    private lateinit var queue: SendQueue
    private val holding = HoldingQueue()
    private val started = mutableListOf<Pair<String, String>>()
    private val files = HashMap<String, ByteArray>() // the image store: bytes by digest
    private val sizes = HashMap<String, Long>()
    @Volatile private var clock = 10_000_000L

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = holding
        server.start()
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        api = HermesApi(server.url("/").toString(), "secret-key")
        queue = newQueue()
    }

    @After
    fun tearDown() {
        db.close()
        holding.closeAndVerify(server)
    }

    private fun newQueue(active: () -> Boolean = { true }) = SendQueue(
        api, db, { key, run -> started += key to run }, { clock }, active = active,
        readImage = { files[it] }, imageSize = { sizes[it] ?: files[it]?.size?.toLong() },
    )

    private fun repo() = ChatRepository(api, db, { clock }, queue)

    /** Closed right after the first write: a process that dies between storing a send and delivering it. */
    private fun dyingQueue(): SendQueue {
        var checks = 0
        return newQueue(active = { checks++ < 1 })
    }

    private fun json(body: String, code: Int = 200) =
        MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json").build()

    private fun respond(body: String, code: Int = 200) = server.enqueue(json(body, code))

    private fun runStart(runId: String = RUN_ID) = """{"run_id":"$runId","status":"started","replayed":false}"""

    // OkHttp retries a dropped connection, so one failed call may reach the server up to three times.
    private fun dropConnection() =
        repeat(3) { server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()) }

    private suspend fun take(): RecordedRequest = withContext(Dispatchers.IO) { server.takeRequest(5, TimeUnit.SECONDS)!! }

    private suspend fun recorded(): List<RecordedRequest> = List(server.requestCount) { take() }

    private suspend fun addSession(key: String = "apofis-a", existsOnServer: Boolean = true, hidden: Boolean = false) =
        db.sessionDao().upsert(
            SessionEntity(
                key = key, currentId = key, lineageIds = "", title = null, pinned = false, archived = false,
                startedAt = 1.0, lastActiveAt = null, messageCount = 0, preview = null, stale = false,
                existsOnServer = existsOnServer, hidden = hidden,
            ),
        )

    private suspend fun session() = db.sessionDao().get("apofis-a")!!

    private suspend fun running(runId: String = "run_1") =
        db.activeRunDao().upsert(ActiveRunEntity(runId, "apofis-a", null, "running", 1L))

    private suspend fun pending(key: String) = db.pendingSendDao().get(key)!!

    private suspend fun rows(sessionKey: String = "apofis-a") = db.pendingSendDao().rows(sessionKey)

    private suspend fun store(key: String, state: String, error: String? = null, runId: String? = null) =
        db.pendingSendDao().upsert(
            PendingSendEntity(key, "apofis-a", "t", buildRunBody("apofis-a", "t"), clock, state, runId, error, attempted = true),
        )

    private fun created(title: String) =
        """{"object":"hermes.session","session":{"id":"apofis-a","source":"api_server","title":"$title","pinned":false,""" +
            """"archived":false,"hidden":false,"started_at":1.0,"message_count":0}}"""

    private suspend fun assertThrows(type: Class<out Throwable>, block: suspend () -> Unit) {
        val thrown = runCatching { block() }.exceptionOrNull()
        assertTrue("expected ${type.simpleName}, got $thrown", type.isInstance(thrown))
    }

    @Test
    fun happyPathCreatesSessionThenRun() = runTest {
        addSession(existsOnServer = false)
        respond(fixture("session_create.json"))
        respond(fixture("run_start.json"))
        val key = queue.enqueue("apofis-a", "Hello there")

        assertTrue(queue.drain())

        assertEquals("/api/sessions", take().target)
        val run = take()
        assertEquals("/v1/runs", run.target)
        assertEquals(buildRunBody("apofis-a", "Hello there"), run.body!!.utf8())
        assertEquals(key, run.headers["Idempotency-Key"])
        assertTrue(session().existsOnServer)
        assertEquals(RUN_ID, db.activeRunDao().forSession("apofis-a")!!.runId)
        assertEquals("sending", pending(key).state)
        assertEquals(listOf("apofis-a" to RUN_ID), started)
    }

    @Test
    fun nameAndFlagsGivenOfflineSurviveTheFirstSend() = runTest {
        addSession(existsOnServer = false)
        db.sessionDao().upsert(session().copy(title = "My own name", pinned = true, archived = true))
        respond(created("My own name"), 201)
        respond(fixture("session_patch.json"))
        respond(fixture("run_start.json"), 202)
        queue.enqueue("apofis-a", "Hello")

        assertTrue(queue.drain())

        assertTrue(take().body!!.utf8().contains("\"title\":\"My own name\""))
        assertEquals("""{"pinned":true,"archived":true}""", take().body!!.utf8())
        assertTrue(session().let { it.pinned && it.archived && it.title == "My own name" })
    }

    @Test
    fun firstLineAnotherChatHoldsGetsADisambiguatedTitle() = runTest {
        addSession(existsOnServer = false)
        respond("""{"error":{"code":"invalid_title","message":"Title 'Hello' is already in use"}}""", 400)
        respond(created("Hello (2)"), 201)
        respond(fixture("run_start.json"), 202)
        queue.enqueue("apofis-a", "Hello\nsecond line")

        assertTrue(queue.drain())

        assertTrue(take().body!!.utf8().contains("\"title\":\"Hello\""))
        assertTrue(take().body!!.utf8().contains("\"title\":\"Hello (2)\""))
        assertEquals("/v1/runs", take().target)
        assertEquals("Hello (2)", session().title)
    }

    @Test
    fun createWhoseAnswerWasLostReadsTheChatAndSends() = runTest {
        addSession(existsOnServer = false)
        respond(fixture("session_exists_409.json"), 409)
        respond(created("Hello"))
        respond(fixture("run_start.json"), 202)
        val key = queue.enqueue("apofis-a", "Hello")

        assertTrue(queue.drain())

        assertEquals("Hello", session().title)
        assertEquals("sending", pending(key).state)
    }

    /** A Delete must then delete on the server too. */
    @Test
    fun createStartedStaysAfterALostCreateAnswer() = runTest {
        addSession(existsOnServer = false)
        dropConnection()
        queue.enqueue("apofis-a", "hi")
        assertFalse(queue.drain())
        assertTrue(session().createStarted)
        assertFalse(session().existsOnServer)
    }

    @Test
    fun offlineStaysQueuedAndIsSentOnceWhenBack() = runTest {
        addSession("apofis-a")
        addSession("apofis-b")
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
        }
        val a = queue.enqueue("apofis-a", "one")
        clock += 1
        val b = queue.enqueue("apofis-b", "two")

        assertFalse(queue.drain())
        assertEquals("queued", pending(a).state)
        assertEquals("queued", pending(b).state)
        assertTrue("stopped at the first failure", recorded().all { it.body!!.utf8() == pending(a).requestBody })

        val before = server.requestCount
        server.dispatcher = holding
        respond(runStart("run_1"), 202)
        respond(runStart("run_2"), 202)
        assertTrue(queue.drain())
        queue.drain()
        assertEquals(before + 2, server.requestCount)
    }

    @Test
    fun lostResponseDoesNotDuplicate() = runTest {
        addSession()
        val lost = holding.hold(json(fixture("run_start.json"), 202))
        respond(fixture("run_start_replayed.json"), 202)
        val key = queue.enqueue("apofis-a", "once only")

        val first = launch(Dispatchers.Default) { queue.drain() }
        val sent = take() // the server has the request; the client dies before the response is stored
        first.cancel()
        first.join()
        lost.countDown()
        assertEquals("queued", pending(key).state)

        assertTrue(queue.drain())
        val again = take()
        assertEquals(sent.body!!.utf8(), again.body!!.utf8())
        assertEquals(key, sent.headers["Idempotency-Key"])
        assertEquals(key, again.headers["Idempotency-Key"])
        assertEquals(1, db.activeRunDao().all().size)
    }

    @Test
    fun refusedRetryKeepsTheUncertaintyOfAnEarlierAttempt() = runTest {
        addSession()
        dropConnection() // may have reached the server
        val key = queue.enqueue("apofis-a", "maybe sent")
        assertFalse(queue.drain())
        respond("{}", 503) // this refusal settles only its own request
        assertFalse(queue.drain())
        assertTrue(pending(key).attempted)
        clock += SEND_EXPIRY_MS + 1
        queue.drain()
        assertEquals(RetryResult.NEEDS_CONFIRMATION, queue.retry(key))
    }

    @Test
    fun unavailableStaysQueued() = runTest {
        addSession()
        server.enqueue(MockResponse.Builder().code(503).addHeader("Retry-After", "7").build())
        val key = queue.enqueue("apofis-a", "hi")
        assertFalse(queue.drain())
        assertEquals("queued", pending(key).state)
        assertNull(pending(key).error)
        assertFalse(pending(key).attempted)
    }

    @Test
    fun drainStopsAtFirstUnauthorized() = runTest {
        addSession("apofis-a")
        addSession("apofis-b")
        respond(fixture("error_401.json"), 401)
        val a = queue.enqueue("apofis-a", "one")
        clock += 1
        val b = queue.enqueue("apofis-b", "two")
        assertFalse(queue.drain())
        assertEquals("unauthorized", pending(a).error)
        assertEquals("queued", pending(b).state)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun serverSizeRefusalIsStoredAsTooLarge() = runTest {
        addSession()
        respond("<html>413 Request Entity Too Large</html>", 413) // a proxy page, no code
        val key = queue.enqueue("apofis-a", "look")
        queue.drain()
        assertEquals("failed", pending(key).state)
        assertEquals(SendError.TOO_LARGE, pending(key).error)
        assertFalse(pending(key).attempted)
        assertEquals("look", pending(key).text)
    }

    @Test
    fun deletedSessionIdFailsPermanently() = runTest {
        addSession(existsOnServer = false)
        respond(fixture("session_recreate_deleted_409.json"), 409)
        val key = queue.enqueue("apofis-a", "hi")
        assertTrue(queue.drain())
        assertEquals("failed", pending(key).state)
        assertEquals("session_deleted", pending(key).error)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun chatHiddenAfterTheSendWasQueuedFailsWithoutARequest() = runTest {
        addSession()
        val key = queue.enqueue("apofis-a", "hi")
        addSession(hidden = true)
        assertTrue(queue.drain())
        assertEquals("session_unavailable", pending(key).error)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun noRunStartsWhileTheChatIsBeingDeleted() = runTest {
        addSession()
        val repo = repo()
        val key = queue.enqueue("apofis-a", "Hello there")
        repo.beginDelete("apofis-a")
        try {
            queue.drain()
            assertEquals(0, server.requestCount)
            assertEquals("queued", pending(key).state)
        } finally {
            repo.endDelete("apofis-a")
        }
        respond(fixture("run_start.json"))
        assertTrue(queue.drain()) // the delete failed: it goes now
        assertEquals("sending", pending(key).state)
    }

    @Test
    fun sendToADeletedChatStoresNothing() = runTest {
        assertThrows(IllegalArgumentException::class.java) { repo().send("apofis-gone", "hi") }
        assertTrue(rows("apofis-gone").isEmpty())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun messagesOfOneChatGoOneRunAtATime() = runTest {
        addSession()
        respond(runStart("run_1"), 202)
        respond(runStart("run_2"), 202)
        val first = queue.enqueue("apofis-a", "first")
        clock += 1
        val second = queue.enqueue("apofis-a", "second")

        assertFalse(queue.drain())
        assertFalse(queue.drain()) // the first is still sending
        assertEquals("queued", pending(second).state)
        assertEquals(buildRunBody("apofis-a", "first"), take().body!!.utf8())
        assertEquals(1, server.requestCount)

        db.pendingSendDao().delete(first) // its run ended
        db.activeRunDao().delete("run_1")
        assertTrue(queue.drain())
        assertEquals(buildRunBody("apofis-a", "second"), take().body!!.utf8())
    }

    @Test
    fun unsentMessageOlderThanADayWaitsForRetryAndGetsANewKey() = runTest {
        addSession()
        val key = queue.enqueue("apofis-a", "old")
        clock += SEND_EXPIRY_MS + 1
        assertTrue(queue.drain())
        assertEquals("expired", pending(key).error)
        assertEquals(0, server.requestCount)

        assertEquals(RetryResult.STARTED, queue.retry(key))

        val row = rows().single()
        assertEquals("queued", row.state)
        assertEquals(clock, row.createdAt)
        assertFalse(row.idempotencyKey == key)
    }

    @Test
    fun attemptedExpiryNeedsConfirmation() = runTest {
        addSession()
        dropConnection()
        val key = queue.enqueue("apofis-a", "maybe sent")
        assertFalse(queue.drain())
        clock += SEND_EXPIRY_MS + 1
        queue.drain()
        assertEquals("expired_uncertain", pending(key).error)

        assertEquals(RetryResult.NEEDS_CONFIRMATION, queue.retry(key))
        assertEquals(RetryResult.STARTED, queue.retry(key, confirmedDuplicateRisk = true))
        assertFalse(rows().single().attempted)
        assertEquals(RetryResult.NOT_FOUND, queue.retry(key)) // a second tap sends nothing more
    }

    @Test
    fun unconfirmedRetryNeedsConfirmation() = runTest {
        addSession()
        store("k", "failed", SendError.UNCONFIRMED)
        assertEquals(RetryResult.NEEDS_CONFIRMATION, queue.retry("k"))
        assertEquals("failed", pending("k").state)
        assertEquals(RetryResult.STARTED, queue.retry("k", confirmedDuplicateRisk = true))
        assertEquals("queued", rows().single().state)
    }

    @Test
    fun sendIsStoredWhileASlowRefreshHoldsTheRepositoryLock() = runTest {
        addSession()
        val list = holding.hold(json("""{"object":"list","data":[],"has_more":false}"""))
        respond("""{"object":"hermes.session","session":{"id":"apofis-a","source":"api_server","pinned":false,"archived":false,"hidden":false,"started_at":1.0,"message_count":0}}""")
        respond(fixture("run_start.json"), 202)
        val repo = repo()
        store("waiting", "failed", "boom") // unsent work: the refresh reads the unlisted chat by id
        val refresh = launch(Dispatchers.Default) { repo.refreshSessions() }
        take()
        val send = launch(Dispatchers.Default) { repo.send("apofis-a", "kept") }

        // Bounded only so a regression fails instead of hanging: the row must commit while the request is still held.
        val stored = withContext(Dispatchers.Default) { withTimeout(60_000) { db.pendingSendDao().observe("apofis-a").first { it.size == 2 } } }
        assertTrue(stored.any { it.text == "kept" })
        list.countDown()
        refresh.join()
        send.join()
        assertEquals("sending", rows().single { it.text == "kept" }.state)
    }

    @Test
    fun theWorkerIsArmedAfterTheMessageIsStoredAndAFailureToArmItIsNotAnError() = runTest {
        addSession()
        respond(fixture("run_start.json"), 202)
        var rowsWhenArmed = -1
        val q = SendQueue(api, db, { _, _ -> }, { clock }, schedule = {
            rowsWhenArmed = rows().size
            throw IllegalStateException("no work manager")
        })
        var stored: String? = null

        q.submit("apofis-a", "durable", onStored = { stored = it }) // a throw would make the screen offer the text again

        assertEquals(1, rowsWhenArmed)
        assertEquals("sending", pending(stored!!).state)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun submitNeverThrowsOnceTheRowIsStored() = runTest {
        addSession()
        running()
        dyingQueue().submit("apofis-a", "kept") // a throw would make the screen offer the text again
        assertEquals("kept", rows().single().text)
    }

    @Test
    fun sendSteersWhenRunActive() = runTest {
        addSession()
        running()
        respond(fixture("steer_response.json"))
        val repo = repo()
        repo.send("apofis-a", "also this")

        assertEquals("/v1/runs/run_1/steer", take().target)
        assertEquals("steered", rows().single().state)
        val item = repo.transcript("apofis-a").first().filterIsInstance<UserMessage>().single()
        assertTrue(item.steered)
        assertEquals(SendState.SENT, item.state)
    }

    @Test
    fun refusedSteerIsAFailedMessageThatRetrySends() = runTest {
        addSession()
        running()
        respond("{}", 400)
        val repo = repo()
        repo.send("apofis-a", "also this")
        val row = rows().single()
        assertEquals("failed", row.state)
        assertEquals("http_error", row.error)
        assertNull(row.runId)

        db.activeRunDao().delete("run_1")
        respond(fixture("run_start.json"), 202)
        assertEquals(RetryResult.STARTED, repo.retrySend(row.idempotencyKey))
        val run = recorded().last()
        assertEquals("/v1/runs", run.target)
        assertEquals(buildRunBody("apofis-a", "also this"), run.body!!.utf8())
    }

    @Test
    fun steerOfARunThatIsGoneBecomesAQueuedMessage() = runTest {
        addSession()
        running()
        respond("{}", 404)
        repo().send("apofis-a", "late steer")
        val row = rows().single()
        assertEquals("queued", row.state)
        assertNull(row.runId)
        assertFalse(row.attempted)
    }

    @Test
    fun steerNetworkFailureIsUncertain() = runTest {
        addSession()
        running()
        dropConnection()
        val repo = repo()
        repo.send("apofis-a", "lost ack")
        val row = rows().single()
        assertEquals("steer_uncertain", row.error)
        assertNull(row.runId) // cleanup at run end must not delete it
        assertEquals(RetryResult.NEEDS_CONFIRMATION, repo.retrySend(row.idempotencyKey))
        assertEquals("failed", rows().single().state)
    }

    @Test
    fun interruptedSteerIsUncertainOnDrain() = runTest {
        addSession()
        store("k", "steering", runId = "run_1") // the app died while the request was in flight
        assertTrue(queue.drain())
        assertEquals("failed", pending("k").state)
        assertEquals("steer_uncertain", pending("k").error)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun steerStoredRightBeforeADeathStillSteersTheRunningReply() = runTest {
        addSession()
        running()
        dyingQueue().submit("apofis-a", "also do this")
        assertEquals("steering", rows().single().state)
        assertEquals(0, server.requestCount)
        respond(fixture("steer_response.json"))

        assertTrue(queue.drain())

        assertEquals("/v1/runs/run_1/steer", take().target)
        assertEquals("steered", rows().single().state)
    }

    @Test
    fun storedSteerOfARunThatEndedBecomesTheNextTurn() = runTest {
        addSession()
        running()
        dyingQueue().submit("apofis-a", "also do this")
        db.activeRunDao().setStatus("run_1", "completed") // ended before the restart, its transcript not read yet
        assertFalse(queue.drain())
        assertEquals("queued", rows().single().state)
        assertEquals(0, server.requestCount)
        db.activeRunDao().delete("run_1")
        respond(runStart("run_2"), 202)

        assertTrue(queue.drain())

        assertEquals("/v1/runs", take().target)
        assertEquals("sending", rows().single().state)
    }

    @Test
    fun steerStoredADayAgoIsNeverDelivered() = runTest {
        addSession()
        running()
        dyingQueue().submit("apofis-a", "a day late")
        clock += SEND_EXPIRY_MS + 1

        assertTrue(queue.drain())

        assertEquals(0, server.requestCount)
        assertEquals(SendError.EXPIRED, rows().single().error)
    }

    @Test
    fun steerButtonOfAnEndedReplyNeverSteersAnotherRun() = runTest {
        addSession()
        running("run_2") // the button was drawn for run_1, which ended
        queue.submit("apofis-a", "about the first reply", steerRun = "run_1")
        assertEquals("queued", rows().single().state)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun aSteerCommandWhoseRunEndedIsNeverSentAsANewMessage() = runTest {
        addSession()
        running()
        dyingQueue().submit("apofis-a", "go left", steerRun = "run_1", steerOnly = true)
        db.activeRunDao().delete("run_1")

        assertTrue(queue.drain())

        val failed = rows().single()
        assertEquals("failed", failed.state)
        assertEquals(SendError.STEER_NOT_DELIVERED, failed.error)
        assertEquals(0, server.requestCount)

        respond(fixture("run_start.json"), 202) // Retry sends it as an ordinary message
        assertEquals(RetryResult.STARTED, queue.retry(failed.idempotencyKey))
        assertTrue(queue.drain())
        assertEquals(buildRunBody("apofis-a", "go left"), take().body!!.utf8())
    }

    @Test
    fun cancelReportsWhatHappened() = runTest {
        addSession()
        val fresh = queue.enqueue("apofis-a", "fresh")
        val tried = queue.enqueue("apofis-a", "tried")
        db.pendingSendDao().update(pending(tried).copy(attempted = true))
        val sending = queue.enqueue("apofis-a", "sending")
        db.pendingSendDao().update(pending(sending).copy(state = "sending", runId = "run_1"))

        assertEquals(CancelResult.REMOVED, queue.cancel(fresh))
        assertEquals(CancelResult.NOW_ATTEMPTED, queue.cancel(tried, mayHaveSentShown = false)) // tried since the dialog opened
        assertEquals(CancelResult.REMOVED_MAY_HAVE_SENT, queue.cancel(tried))
        assertEquals(CancelResult.STARTED, queue.cancel(sending))
        assertEquals(CancelResult.NOT_FOUND, queue.cancel("missing"))
        assertEquals(listOf("sending"), rows().map { it.text })
    }

    @Test
    fun closedQueueRefusesEveryWrite() = runTest {
        var open = true
        val old = newQueue(active = { open })
        addSession()
        val failed = old.enqueue("apofis-a", "failed before the switch")
        db.pendingSendDao().update(pending(failed).copy(state = "failed", error = "protocol"))
        val before = rows()
        open = false

        assertThrows(IllegalStateException::class.java) { old.enqueue("apofis-a", "typed on the new server") }
        assertThrows(IllegalStateException::class.java) { old.cancel(failed) }
        assertThrows(IllegalStateException::class.java) { old.retry(failed) }
        assertFalse(old.drain())

        assertEquals(before, rows())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun drainStartedBeforeTheSwitchCannotSendRowsWrittenAfterIt() = runTest {
        var open = true
        val old = newQueue(active = { open })
        addSession("apofis-a")
        addSession("apofis-b")
        val response = holding.hold(json(fixture("run_start.json")))
        old.enqueue("apofis-a", "before the switch")
        val drain = launch(Dispatchers.Default) { old.drain() }
        take() // on the wire when the server is switched
        open = false
        response.countDown()
        val after = queue.enqueue("apofis-b", "after the switch")
        val written = pending(after)
        drain.join()

        assertEquals(1, server.requestCount)
        assertEquals(written, pending(after))
        assertTrue(started.isEmpty())
    }

    @Test
    fun aRunStartedWhileTheKeyIsChangedIsStoredNotMarkedUnconfirmed() = runTest {
        var open = true
        val old = newQueue(active = { open })
        addSession()
        val response = holding.hold(json(fixture("run_start.json"), 202))
        val key = old.enqueue("apofis-a", "typed just before the new key")
        val drain = launch(Dispatchers.Default) { old.drain() }
        take()
        open = false
        val change = launch(Dispatchers.Default) { quarantineAttemptedSends(db) } // waits for the drain
        response.countDown()
        drain.join()
        change.join()

        assertEquals("sending", pending(key).state)
        assertNull(pending(key).error)
        assertEquals(RUN_ID, db.activeRunDao().forSession("apofis-a")!!.runId) // the new connection follows it
        assertTrue("a closed connection attaches nothing", started.isEmpty())
    }

    /** The old key's request is still on the wire: what it ends with is written first, then the row is put on hold. */
    @Test
    fun aSendWithoutAnAnswerWhenTheKeyIsChangedIsNeverResentByItself() = runTest {
        var open = true
        val old = newQueue(active = { open })
        addSession()
        val response = holding.hold(json("{}", 502))
        val key = old.enqueue("apofis-a", "maybe sent")
        val drain = launch(Dispatchers.Default) { old.drain() }
        take()
        open = false
        val change = launch(Dispatchers.Default) { quarantineAttemptedSends(db) }
        withContext(Dispatchers.Default) { delay(200) } // a change that did not wait would be done by now, and undone below
        response.countDown()
        drain.join()
        change.join()

        assertEquals("failed", pending(key).state)
        assertEquals(SendError.UNCONFIRMED, pending(key).error)
        assertEquals(RetryResult.NEEDS_CONFIRMATION, queue.retry(key))
    }

    /** A Retry between its read and its write must not slip a tried message past the change of key. */
    @Test
    fun aRetryUnderWayWhenTheKeyIsChangedStillWaitsForConfirmation() = runTest {
        addSession()
        store("k", "failed", SendError.HTTP_ERROR) // tried: only under the old key is a plain Retry safe
        val arming = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val old = SendQueue(api, db, { _, _ -> }, { clock }, schedule = {
            arming.complete(Unit)
            release.await()
        })
        val retry = launch(Dispatchers.Default) { old.retry("k") }
        arming.await()
        val change = launch(Dispatchers.Default) { quarantineAttemptedSends(db) }
        withContext(Dispatchers.Default) { delay(200) }
        release.complete(Unit)
        retry.join()
        change.join()

        assertEquals("failed", pending("k").state)
        assertEquals(SendError.UNCONFIRMED, pending("k").error)
    }

    private fun sha(b: ByteArray) =MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun photo(vararg bytes: Byte): String = sha(bytes).also { files[it] = bytes }

    private val oneTwoThree = "data:image/jpeg;base64,AQID" // bytes 1, 2, 3

    @Test
    fun imagesNeverSteer() = runTest {
        addSession()
        running()
        val d = photo(1, 2, 3)
        repo().send("apofis-a", "look", listOf(d))
        val row = rows().single()
        assertEquals("queued", row.state) // behind the running reply
        assertEquals(d, row.images)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun imagesAreSentWithTheMessageAndResentTheSame() = runTest {
        addSession()
        val d = photo(1, 2, 3)
        respond("""{"error":{"code":"boom"}}""", 500) // may have been accepted
        respond(runStart(), 202)
        queue.submit("apofis-a", "look", images = listOf(d))
        val row = rows().single()
        assertTrue(row.attempted)
        assertEquals(RetryResult.STARTED, queue.retry(row.idempotencyKey))
        assertTrue(queue.drain())

        val stored = buildRunBody("apofis-a", "look", listOf(d))
        val (first, second) = recorded()
        assertEquals(stored.replace("apofis-image:$d", oneTwoThree), first.body!!.utf8())
        assertEquals(first.body!!.utf8(), second.body!!.utf8())
        assertEquals(row.idempotencyKey, second.headers["Idempotency-Key"])
        assertEquals(stored, rows().single().requestBody) // the picture bytes are never stored in the row
    }

    @Test
    fun missingImageFileSendsNothing() = runTest {
        addSession()
        val d = sha(byteArrayOf(1, 2, 3))
        sizes[d] = 3L // gone between storing and sending
        queue.submit("apofis-a", "look", images = listOf(d))
        assertEquals(0, server.requestCount)
        assertEquals(SendError.IMAGE_MISSING, rows().single().error)
    }

    @Test
    fun picturesOverTheServerLimitAreRefusedAndNothingIsStored() = runTest {
        addSession()
        running() // a stored row waits behind the reply
        val d = sha(byteArrayOf(9))
        val cap = 9_000_000L
        val base = expandedSize(buildRunBody("", "", listOf(d)), listOf(0L))
        val size = 3L * ((cap - base) / 4)
        val fits = "x".repeat((cap - expandedSize(buildRunBody("", "", listOf(d)), listOf(size))).toInt())
        sizes[d] = size

        assertThrows(SendTooLarge::class.java) { queue.submit("apofis-a", fits + "x", images = listOf(d)) }
        assertTrue(rows().isEmpty())
        queue.submit("apofis-a", fits, images = listOf(d))
        assertEquals(fits, rows().single().text)
    }

    /** A row must fit Android's 2 MiB cursor window, or the whole queue cannot be read. */
    @Test
    fun hugeTextIsRefusedAndNothingIsStored() = runTest {
        addSession()
        running()
        assertThrows(SendTooLarge::class.java) { queue.enqueue("apofis-a", "x".repeat(MAX_ROW_BYTES / 2 + 1)) }
        assertTrue(rows().isEmpty())
        queue.enqueue("apofis-a", "x".repeat(MAX_ROW_BYTES / 2 - 200))
        assertEquals(1, rows().size)
    }

    // ---- SendWorker, run directly (no WorkManager) ----

    private fun worker() =
        TestListenableWorkerBuilder.from(QueueCtx(ApplicationProvider.getApplicationContext()) { queue }, SendWorker::class.java).build()

    // Served only to a request a regression sends, so it fails on the request count at once instead of stalling.
    private fun canary() = respond("""{"error":{"code":"weird_thing"}}""", 500)

    /** A steer of the running run, stored and never sent, as a process death right after the commit leaves it. */
    private suspend fun storedSteer() {
        dyingQueue().submit("apofis-a", "also do this")
        val row = rows().single()
        assertEquals("steering", row.state)
        assertFalse(row.attempted)
    }

    // A new send replaces the worker (REPLACE cancels it); a steer in flight still completes.
    @Test
    fun storeDoesNotCancelSteer() = runTest {
        addSession("apofis-a")
        addSession("apofis-b")
        running()
        storedSteer()
        val gate = holding.hold(
            MockResponse.Builder().code(200).body(fixture("steer_response.json")).addHeader("Content-Type", "application/json").build(),
        )
        canary()
        lateinit var workerJob: Job
        queue = SendQueue(api, db, { _, _ -> }, { clock }, schedule = { workerJob.cancel() })
        val w = worker()
        workerJob = launch(Dispatchers.Default) { w.doWork() }
        assertEquals("/v1/runs/run_1/steer", take().target) // the steer is in flight

        queue.enqueue("apofis-b", "a new message") // arms the worker again: REPLACE cancels the running one
        assertTrue(workerJob.isCancelled)
        gate.countDown()
        workerJob.join()

        assertEquals("steered", rows("apofis-a").single().state)
        val b = rows("apofis-b").single()
        assertEquals("queued", b.state) // the cancelled drain went no further
        assertFalse(b.attempted)
        assertEquals(1, server.requestCount)
    }

    // A steer deferred by a delete in progress is work left.
    @Test
    fun deferredSteerRetries() = runTest {
        addSession("apofis-a")
        running()
        storedSteer()
        canary()
        val repo = ChatRepository(api, db, { clock }, queue)
        repo.beginDelete("apofis-a")
        try {
            assertEquals(ListenableWorker.Result.retry(), worker().doWork())
        } finally {
            repo.endDelete("apofis-a")
        }
        assertEquals(0, server.requestCount)
        val row = rows("apofis-a").single()
        assertEquals("steering", row.state)
        assertEquals("run_1", row.runId)
        assertFalse(row.attempted)
    }

    // A refused key ends the worker's run at once: nothing is settled, and no second message is tried.
    @Test
    fun aRefusedKeyStopsTheWorkerBeforeItSettlesAnyRun() = runTest {
        addSession("apofis-a")
        addSession("apofis-c")
        running("run_a")
        var settled = 0
        queue = SendQueue(api, db, { _, _ -> }, { clock }, settle = { settled++ })
        queue.enqueue("apofis-a", "behind the run")
        clock += 1
        queue.enqueue("apofis-c", "refused")
        respond("""{"error":{"code":"invalid_api_key"}}""", 401)
        canary()

        assertEquals(ListenableWorker.Result.retry(), worker().doWork())

        assertEquals(1, server.requestCount)
        assertEquals(0, settled)
        assertEquals(SendError.UNAUTHORIZED, rows("apofis-c").single().error)
    }
}
