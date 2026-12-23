package pl.rycerz.apofis.run

import androidx.room.withTransaction
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import pl.rycerz.apofis.api.ApiError
import pl.rycerz.apofis.api.ApprovalChoice
import pl.rycerz.apofis.api.HermesApi
import pl.rycerz.apofis.api.fixture
import pl.rycerz.apofis.chat.ChatItem
import pl.rycerz.apofis.chat.ToolStep
import pl.rycerz.apofis.chat.UserMessage
import pl.rycerz.apofis.db.ActiveRunEntity
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.PendingSendEntity
import pl.rycerz.apofis.db.SessionEntity
import pl.rycerz.apofis.sync.ChatRepository
import pl.rycerz.apofis.sync.SendQueue

private const val KEY = "apofis-a"
private const val RUN = "run_1"
private const val EVENTS = "/v1/runs/$RUN/events"
private const val STATUS = "/v1/runs/$RUN"
private const val MESSAGES = "/api/sessions/$KEY/messages"
private const val APPROVAL = "/v1/runs/$RUN/approval"
private const val CLARIFY = "/v1/runs/$RUN/clarify"
private const val STOP = "/v1/runs/$RUN/stop"
private const val STEER = "/v1/runs/$RUN/steer"

@RunWith(RobolectricTestRunner::class)
class RunFollowerTest {
    private lateinit var server: MockWebServer
    private lateinit var db: AppDatabase
    private lateinit var api: HermesApi
    private lateinit var repo: ChatRepository

    /** Path (without query) to a handler; requests to unknown paths get 500 so a test never passes by accident. */
    private val routes = ConcurrentHashMap<String, (RecordedRequest) -> MockResponse>()
    private val requests = CopyOnWriteArrayList<RecordedRequest>()
    private val delays = CopyOnWriteArrayList<Long>()
    private val seenAtDelay = CopyOnWriteArrayList<LiveReply?>()
    private val finished = CopyOnWriteArrayList<String>()
    private val gates = CopyOnWriteArrayList<CountDownLatch>()
    private val followerScopes = CopyOnWriteArrayList<CoroutineScope>()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                val handler = routes[request.target.substringBefore('?')] ?: return MockResponse.Builder().code(500).build()
                return handler(request)
            }
        }
        server.start()
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).allowMainThreadQueries().build()
        api = HermesApi(server.url("/").toString(), "secret-key")
        repo = ChatRepository(api, db)
    }

    @After
    fun tearDown() {
        gates.forEach { it.countDown() } // no server thread stays blocked
        db.close()
        server.close()
    }

    /** A server answer held until the test opens it (10 s at most). */
    private fun gate() = CountDownLatch(1).also { gates += it }

    private fun CountDownLatch.pass() {
        await(10, TimeUnit.SECONDS)
    }

    /** [runTest] that waits for every follower coroutine to end, so none runs into the next test holding the repository lock. */
    private fun runFollowerTest(body: suspend TestScope.() -> Unit) = runTest {
        try {
            body()
        } finally {
            followerScopes.forEach { it.coroutineContext.job.cancelChildren() }
            withContext(NonCancellable + Dispatchers.Default) {
                withTimeout(10_000) { followerScopes.flatMap { it.coroutineContext.job.children }.joinAll() }
            }
        }
    }

    private fun TestScope.follower(
        done: CompletableDeferred<Unit>? = null,
        active: () -> Boolean = { true },
        onDelay: suspend RunFollower.() -> Unit = {},
        scope: CoroutineScope = backgroundScope,
    ): RunFollower {
        lateinit var f: RunFollower
        f = RunFollower(
            api, db, repo, scope.also { followerScopes += it },
            delayMs = {
                delays += it
                seenAtDelay += f.live(KEY).value
                f.onDelay()
            },
            onRunFinished = {
                finished += it
                done?.complete(Unit)
            },
            active = active,
        )
        return f
    }

    /** Waits in real time (requests run on real threads); fails after 10 s. */
    private suspend fun awaitUntil(condition: () -> Boolean) = withContext(Dispatchers.IO) {
        repeat(2000) {
            if (condition()) return@withContext
            Thread.sleep(5)
        }
        fail("condition not met within 10 s")
    }

    // ---- server ----

    /** Answers in order; the last response repeats. */
    private fun on(path: String, vararg responses: () -> MockResponse) {
        val n = AtomicInteger()
        routes[path] = { responses[minOf(n.getAndIncrement(), responses.size - 1)]() }
    }

    private fun json(body: String, code: Int = 200) = { MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json").build() }

    private fun sse(vararg frames: String) = { sseResponse(*frames) }

    private fun sseResponse(vararg frames: String) =
        MockResponse.Builder().body(": open\n\n" + frames.joinToString("")).addHeader("Content-Type", "text/event-stream").build()

    /** An event stream that delivers [frames] and then stays open. */
    private fun heldStream(vararg frames: String): () -> MockResponse = {
        val head = ": open\n\n" + frames.joinToString("")
        MockResponse.Builder().body(head + ": " + "x".repeat(4000) + "\n\n").addHeader("Content-Type", "text/event-stream")
            .throttleBody(head.length.toLong(), 30, TimeUnit.SECONDS).build()
    }

    private fun status(status: String, pending: String = "", admission: String = "adm_1", generation: Long = 3, run: String = RUN) = json(
        """{"object":"hermes.run","run_id":"$run","status":"$status","session_id":"$KEY","admission_id":"$admission",""" +
            """"execution_generation":$generation,"output":"","pending_controls":[$pending]}""",
    )

    private val unauthorized = json("""{"error":{"code":"invalid_api_key"}}""", 401)
    private val pendingControl = """{"kind":"approval","prompt_id":"ctl_prompt","execution_generation":2,"command":"rm x","question":null}"""
    private val otherControl = """{"kind":"approval","prompt_id":"ctl_other","execution_generation":2,"command":"rm y","question":null}"""
    private val approvalEvent = """{"event":"approval.request","kind":"approval","prompt_id":"evt_prompt","execution_generation":9,"seq":1}"""
    private fun resolved(run: String = RUN, id: String = "ctl_prompt") = json("""{"run_id":"$run","status":"resolved","prompt_id":"$id"}""")

    private fun frame(seq: Long?, json: String) = (if (seq != null) "id: $seq\n" else "") + "data: $json\n\n"
    private fun delta(seq: Long, text: String) = frame(seq, """{"event":"message.delta","delta":"$text","seq":$seq}""")
    private fun terminal(seq: Long, status: String = "completed") = frame(seq, """{"event":"run.$status","seq":$seq}""")

    private fun messagesWith(vararg rows: String) = json("""{"session_id":"$KEY","data":[${rows.joinToString(",")}]}""")

    private val transcript = messagesWith(
        """{"id":10,"role":"user","content":"text p1","timestamp":1.0}""",
        """{"id":11,"role":"assistant","content":"Hello","timestamp":2.0}""",
    )

    private fun messages() = on(MESSAGES, transcript)

    /** Messages that answer only after [gate] opens, so the live reply can be read before the run is finished. */
    private fun gatedMessages(gate: CountDownLatch) {
        routes[MESSAGES] = {
            gate.pass()
            transcript()
        }
    }

    private fun requestsTo(path: String) = requests.filter { it.target.substringBefore('?') == path }

    private fun posts() = requests.filter { it.method == "POST" }.map { it.target }

    // ---- database ----

    private suspend fun addSession(key: String = KEY) = db.sessionDao().upsert(
        SessionEntity(
            key = key, currentId = key, lineageIds = "", title = null, pinned = false, archived = false,
            startedAt = 1.0, lastActiveAt = null, messageCount = 0, preview = null, stale = false, existsOnServer = true,
        ),
    )

    private suspend fun addRun(runId: String = RUN, key: String = KEY, lastSeq: Long? = null, status: String = "running") =
        db.activeRunDao().upsert(ActiveRunEntity(runId, key, lastSeq, status, 1L))

    private suspend fun addSend(id: String, state: String, runId: String?) =
        db.pendingSendDao().upsert(PendingSendEntity(id, KEY, "text $id", "{}", 1L, state, runId, null))

    /** The usual start: a session, its active run and the send that started it, then onRunStarted. */
    private suspend fun started(f: RunFollower) {
        f.resumeAll() // opens the foreground gate; nothing is stored yet
        addSession()
        addRun()
        addSend("p1", "sending", RUN)
        f.onRunStarted(KEY, RUN)
    }

    /** A followed run whose stream answers only once [release] opens, so user actions can be tested meanwhile. */
    private suspend fun heldOpen(f: RunFollower, release: CountDownLatch) {
        messages()
        routes[EVENTS] = {
            release.pass()
            sseResponse(terminal(5))
        }
        started(f)
    }

    private suspend fun outcomes() = db.replyOutcomeDao().rows(KEY)

    // ---- the reply ----

    @Test
    fun streamsThenReplacesWithServerRows() = runFollowerTest {
        val done = CompletableDeferred<Unit>()
        val f = follower(done)
        val gate = gate()
        // Two steered messages come back as one merged bubble.
        val steer = "[OUT-OF-BAND USER MESSAGE - sent while you were working]\\ntext p2\\n\\ntext p6\\n[/OUT-OF-BAND USER MESSAGE]"
        routes[MESSAGES] = {
            gate.pass()
            messagesWith(
                """{"id":10,"role":"user","content":" text p1 ","timestamp":1.0}""",
                """{"id":11,"role":"user","display_kind":"steer","content":"$steer","timestamp":1.5}""",
                """{"id":12,"role":"assistant","content":"Hello","timestamp":2.0}""",
            )()
        }
        on(EVENTS, sse(delta(0, "Hel"), delta(1, "lo"), terminal(2)))
        f.resumeAll()
        addSession()
        addRun()
        addSend("p1", "sending", RUN)
        addSend("p2", "steered", RUN)
        addSend("p6", "steered", RUN)
        addSend("p3", "failed", null)
        addSend("p4", "sending", RUN) // the server never stored these two
        addSend("p5", "steered", RUN)
        f.onRunStarted(KEY, RUN)

        assertEquals("Hello", f.live(KEY).first { it?.text == "Hello" }!!.text)
        gate.countDown()
        done.await()

        assertNull(f.live(KEY).value)
        assertEquals(12L, db.messageDao().maxId(KEY))
        val left = db.pendingSendDao().observe(KEY).first().associateBy { it.idempotencyKey }
        assertEquals(setOf("p3", "p4", "p5"), left.keys)
        for (k in listOf("p4", "p5")) {
            assertEquals("failed", left[k]!!.state)
            assertEquals("unconfirmed", left[k]!!.error)
        }
        assertTrue(db.activeRunDao().all().isEmpty())
        assertTrue(outcomes().isEmpty())
        assertEquals(listOf(KEY), finished)
    }

    @Test
    fun silentCloseReconnects() = runFollowerTest {
        val done = CompletableDeferred<Unit>()
        val f = follower(done)
        val gate = gate()
        gatedMessages(gate)
        on(STATUS, status("running"))
        // The second connection replays seq 2 once more: it must not be appended twice.
        on(EVENTS, sse(delta(0, "a"), delta(1, "b"), delta(2, "c")), sse(delta(2, "c"), delta(3, "d"), terminal(4)))
        started(f)

        assertEquals("abcd", f.live(KEY).first { it?.text?.endsWith("d") == true }!!.text)
        gate.countDown()
        done.await()

        assertEquals("2", requestsTo(EVENTS)[1].headers["Last-Event-ID"])
        assertEquals(Connection.RECONNECTING, seenAtDelay.single()!!.connection)
    }

    @Test
    fun resumesFromStoredSeq() = runFollowerTest {
        val done = CompletableDeferred<Unit>()
        val f = follower(done) // a fresh process: the row survived, the live text did not
        messages()
        on(STATUS, status("running"))
        on(EVENTS, sse(delta(6, "b"), terminal(7)))
        addSession()
        addRun(lastSeq = 5)

        f.resumeAll()
        done.await()

        assertEquals("5", requestsTo(EVENTS).single().headers["Last-Event-ID"])
        // The stored rows are synced before attaching, so earlier text of the reply is visible.
        assertTrue(requests.first().target.startsWith(MESSAGES))
        assertTrue(db.activeRunDao().all().isEmpty())
    }

    @Test
    fun resumeAllFollowsEveryStoredRun() = runFollowerTest {
        val f = follower()
        addSession("apofis-a")
        addSession("apofis-b")
        addRun("run_a", "apofis-a")
        addRun("run_b", "apofis-b")
        on("/api/sessions/apofis-a/messages", transcript)
        on("/api/sessions/apofis-b/messages", json("""{"session_id":"apofis-b","data":[]}"""))
        on("/v1/runs/run_a", status("running", run = "run_a"))
        on("/v1/runs/run_a/events", sse(delta(0, "a"), terminal(1)))
        on("/v1/runs/run_b", status("completed", run = "run_b"))

        f.resumeAll()
        db.activeRunDao().observeAll().first { it.isEmpty() }
        awaitUntil { finished.size == 2 }

        assertEquals(setOf("apofis-a", "apofis-b"), finished.toSet())
        assertTrue(requestsTo("/v1/runs/run_b/events").isEmpty())
    }

    /** The app leaves the screen while the place in the stream is being saved: it is saved after all, so nothing shows twice. */
    @Test
    fun aPauseWhileThePlaceIsBeingSavedKeepsIt() = runFollowerTest {
        val f = follower()
        messages()
        val stream = gate()
        routes[EVENTS] = {
            stream.pass()
            heldStream(*Array(20) { delta(it.toLong(), "x") })() // the 20th is the one that saves
        }
        started(f)
        awaitUntil { requestsTo(EVENTS).size == 1 }
        val holding = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        backgroundScope.launch(Dispatchers.IO) { db.withTransaction { holding.complete(Unit); release.await() } } // the save waits for it
        holding.await()
        stream.countDown()
        f.live(KEY).first { it?.text?.length == 20 }

        f.pauseAll()
        release.complete(Unit)

        awaitUntil { f.following.isEmpty() }
        assertEquals(19L, db.activeRunDao().get(RUN)!!.lastSeq)
    }

    @Test
    fun pauseAllKeepsRows() = runFollowerTest {
        val done = CompletableDeferred<Unit>()
        val f = follower(done)
        messages()
        val first = delta(0, "Hi")
        on(EVENTS, heldStream(first))
        on(STATUS, status("completed"))
        started(f)

        f.live(KEY).first { it?.text == "Hi" }
        f.pauseAll()

        db.activeRunDao().observeAll().first { it.singleOrNull()?.lastSeq == 0L }
        assertEquals("Hi", f.live(KEY).value!!.text)
        assertTrue(finished.isEmpty())

        f.resumeAll()
        done.await()
        assertTrue(db.activeRunDao().all().isEmpty())
    }

    @Test
    fun truncatedFallsBackToPolling() = runFollowerTest {
        val done = CompletableDeferred<Unit>()
        val f = follower(done)
        messages()
        on(STATUS, status("running"), status("completed"))
        on(EVENTS, sse(delta(0, "a"), frame(null, """{"event":"replay.truncated","oldest_retained_seq":40}""")))
        started(f)
        done.await()

        assertEquals(1, requestsTo(EVENTS).size)
        assertTrue(seenAtDelay.all { it!!.connection == Connection.POLLING })
        assertTrue(db.activeRunDao().all().isEmpty())
        assertNull(f.live(KEY).value)
    }

    @Test
    fun pollingSurvivesPauseResumeAndRestart() = runFollowerTest {
        val f = follower()
        messages()
        on(STATUS, status("running"))
        on(EVENTS, json("""{"error":{"code":"run_not_found"}}""", 404)) // the server has no stream for the run any more
        started(f)

        db.activeRunDao().observeAll().first { it.singleOrNull()?.polling == true }
        f.pauseAll()
        val before = requestsTo(STATUS).size
        f.resumeAll()
        awaitUntil { requestsTo(STATUS).size > before }
        f.pauseAll()

        val done = CompletableDeferred<Unit>()
        val g = follower(done) // a new process over the same database
        on(STATUS, status("completed"))
        g.resumeAll()
        done.await()

        assertEquals(1, requestsTo(EVENTS).size)
        assertTrue(db.activeRunDao().all().isEmpty())
    }

    @Test
    fun queuedThenRunning() = runFollowerTest {
        val done = CompletableDeferred<Unit>()
        val stored = CopyOnWriteArrayList<String?>()
        val f = follower(done, onDelay = { stored += db.activeRunDao().forSession(KEY)?.status })
        messages()
        on(STATUS, status("queued"), status("running"))
        on(EVENTS, sse(), sse(delta(0, "a"), terminal(1)))
        started(f)
        done.await()

        assertEquals("queued", stored[1]) // the send queue reads this to decide whether to steer
        assertEquals(2, requestsTo(EVENTS).size)
        assertTrue(db.activeRunDao().all().isEmpty())
    }

    @Test
    fun unrecognizedStatusIsStoredAsRunning() = runFollowerTest {
        val f = follower()
        messages()
        on(STATUS, status("brand_new_state"))
        on(EVENTS, heldStream(delta(0, "a")))
        f.resumeAll()
        addSession()
        addRun()
        f.resumeAll()

        f.live(KEY).first { it?.text == "a" }
        assertEquals("running", f.live(KEY).value!!.status)
        assertEquals("running", db.activeRunDao().forSession(KEY)!!.status)
    }

    @Test
    fun unknownEventTypesIgnored() = runFollowerTest {
        val done = CompletableDeferred<Unit>()
        val f = follower(done)
        val gate = gate()
        gatedMessages(gate)
        on(
            EVENTS,
            sse(
                ": a comment\n\n",
                frame(0, """{"event":"something.new","seq":0,"weird":[1,2]}"""),
                frame(null, """{"event":"other.unsequenced"}"""),
                "data: not json\n\n",
                "data: {\"no_event\":true}\n\n",
                delta(1, "ok"),
                terminal(2),
            ),
        )
        started(f)

        assertEquals("ok", f.live(KEY).first { it?.text == "ok" }!!.text)
        gate.countDown()
        done.await()
    }

    @Test
    fun toolStepsCarryDuration() = runFollowerTest {
        val done = CompletableDeferred<Unit>()
        val f = follower(done)
        val gate = gate()
        gatedMessages(gate)
        on(
            EVENTS,
            sse(
                frame(0, """{"event":"tool.started","tool":"terminal","preview":"ls","tool_call_id":"c1","timestamp":100.0,"seq":0}"""),
                frame(1, """{"event":"tool.started","tool":"web","preview":"q","tool_call_id":"c2","timestamp":101.0,"seq":1}"""),
                frame(2, """{"event":"tool.completed","tool":"terminal","duration":0,"error":false,"tool_call_id":"c1","preview":"out","timestamp":102.5,"seq":2}"""),
                frame(3, """{"event":"tool.completed","tool":"orphan","duration":0,"error":true,"tool_call_id":"c3","preview":"bad","timestamp":103.0,"seq":3}"""),
                terminal(4),
            ),
        )
        started(f)

        val steps = f.live(KEY).first { it?.steps?.size == 3 }!!.steps
        assertEquals(ToolStep("c1", "terminal", "ls", "out", false, false, false, 2.5), steps[0])
        assertEquals(ToolStep("c2", "web", "q", null, false, false, true, null), steps[1])
        assertEquals(ToolStep("c3", "orphan", "", "bad", false, true, false, null), steps[2])
        gate.countDown()
        done.await()
    }

    @Test
    fun unknownWaitsForResolve() = runFollowerTest {
        val done = CompletableDeferred<Unit>()
        val f = follower(done)
        messages()
        on(STATUS, status("unknown", admission = "adm_7", generation = 4))
        on(EVENTS, sse())
        on("/v1/runs/$RUN/resolve-unknown", json("""{"run_id":"$RUN","status":"resolved"}"""))
        started(f)

        f.live(KEY).first { it?.status == "unknown" }
        assertNotNull(db.activeRunDao().forSession(KEY))
        assertTrue(finished.isEmpty())

        f.resolveUnknown(KEY)
        done.await()

        val body = requestsTo("/v1/runs/$RUN/resolve-unknown").single().body!!.utf8()
        assertTrue(body, body.contains("\"admission_id\":\"adm_7\"") && body.contains("\"execution_generation\":4"))
        assertEquals(listOf("INTERRUPTED"), outcomes().map { it.outcome })
        assertTrue(db.activeRunDao().all().isEmpty())
    }

    // ---- the end of a run ----

    @Test
    fun finishKeepsRetryingInTheForegroundUntilTheSyncSucceeds() = runFollowerTest {
        val done = CompletableDeferred<Unit>()
        val kept = CopyOnWriteArrayList<Boolean>()
        val f = follower(done, onDelay = { kept += db.pendingSendDao().get("p1") != null && db.activeRunDao().forSession(KEY) != null })
        val down = { MockResponse.Builder().code(503).build() }
        on(MESSAGES, down, down, down, transcript)
        on(EVENTS, sse(terminal(0)))
        started(f)
        done.await() // no resumeAll needed once the server answers again

        assertEquals(listOf(true, true, true), kept) // nothing is deleted while the sync fails
        assertEquals(listOf(1000L, 2000L, 4000L), delays)
        assertTrue(db.activeRunDao().all().isEmpty())
        assertNull(db.pendingSendDao().get("p1"))
    }

    @Test
    fun permanentSyncFailureUnblocksSession() = runFollowerTest {
        val done = CompletableDeferred<Unit>()
        val f = follower(done)
        on(MESSAGES, json("not json"))
        on(EVENTS, sse(terminal(0, "failed")))
        started(f)
        done.await()

        assertEquals(listOf(KEY), finished)
        assertTrue(db.activeRunDao().all().isEmpty())
        assertEquals(listOf("FAILED"), outcomes().map { it.outcome })
        val p1 = db.pendingSendDao().get("p1")!!
        assertEquals("failed", p1.state)
        assertEquals("unconfirmed", p1.error)
    }

    @Test
    fun transcriptNeverLosesUserTextDuringFinish() = runFollowerTest {
        val done = CompletableDeferred<Unit>()
        val f = follower(done)
        val gate = gate()
        gatedMessages(gate)
        on(EVENTS, sse(delta(0, "a"), terminal(1)))
        started(f)
        val emissions = CopyOnWriteArrayList<List<ChatItem>>()
        val first = CompletableDeferred<Unit>()
        backgroundScope.launch {
            repo.transcript(KEY).collect {
                emissions += it
                first.complete(Unit)
            }
        }
        first.await()
        gate.countDown()
        done.await()
        awaitUntil { emissions.last().any { it is UserMessage && it.key.startsWith("u") } }

        for (e in emissions) assertTrue(e.toString(), e.any { it is UserMessage && it.text == "text p1" })
    }

    @Test
    fun cancellationDuringFinishWriteStillCompletes() = runFollowerTest {
        val done = CompletableDeferred<Unit>()
        // Unconfined: the follower goes on inside Room's transaction thread, before Room's own coroutine has ended, so
        // the cancel surfaces after the commit every time, not only when the threads happen to race.
        val f = follower(done, scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        f.beforeFinishWrite = {
            pauseAll() // the app leaves the screen just as the reply ends
            yield()
        }
        messages()
        on(EVENTS, sse(terminal(0, "failed")))
        started(f)
        done.await()

        assertTrue(db.activeRunDao().all().isEmpty())
        assertNull(db.pendingSendDao().get("p1"))
        assertEquals(listOf("FAILED"), outcomes().map { it.outcome })
        assertNull(f.live(KEY).value)
        assertEquals(listOf(KEY), finished)
    }

    /** What a process that died before the finish left behind; the server forgot the run meanwhile (a restart). */
    @Test
    fun aRecordedResultSurvivesAForgottenRunInEveryMapping() = runFollowerTest {
        // Stored status and stop intent to the outcome.
        val expected = mapOf(
            ("cancelled" to true) to listOf("STOPPED"),
            ("cancelled" to false) to listOf("INTERRUPTED"),
            ("failed" to true) to listOf("FAILED"),
            ("interrupted" to false) to listOf("INTERRUPTED"),
            ("completed" to false) to emptyList(),
            ("running" to true) to emptyList(),
        )
        on(STATUS, json("""{"error":{"code":"run_not_found"}}""", 404))
        messages()

        val actual = expected.keys.associateWith { (status, stopRequested) ->
            db.sessionDao().delete(KEY) // clears the previous case
            val done = CompletableDeferred<Unit>()
            val f = follower(done)
            addSession()
            addRun(status = status)
            if (stopRequested) db.activeRunDao().setStopRequested(RUN)
            f.resumeAll()
            done.await()
            f.pauseAll()
            assertTrue("$status: the run's row is gone", db.activeRunDao().all().isEmpty())
            outcomes().map { it.outcome }
        }

        assertEquals(expected, actual)
    }

    @Test
    fun inTheBackgroundAQueuedMessageGoesOutOnlyAfterTheRunEnded() = runFollowerTest {
        val f = follower() // never resumed: the app is in the background, so no follower runs
        messages()
        on(STATUS, status("running"), status("completed"))
        on("/v1/runs", json("""{"run_id":"run_2","status":"started","replayed":false}""", 202))
        addSession()
        addRun()
        addSend("p1", "sending", RUN)
        val queue = SendQueue(api, db, f, System::currentTimeMillis, settle = { f.settle(it) })
        val second = queue.enqueue(KEY, "second")

        assertFalse(queue.drainSettlingRuns())
        assertEquals("queued", db.pendingSendDao().get(second)!!.state)
        assertNotNull(db.activeRunDao().get(RUN))

        assertTrue(queue.drainSettlingRuns())
        assertNull(db.activeRunDao().get(RUN))
        assertNull(db.pendingSendDao().get("p1")) // confirmed by the synced transcript
        assertEquals("run_2", db.activeRunDao().forSession(KEY)!!.runId)
        assertEquals(1, requestsTo("/v1/runs").size)
        assertTrue(requestsTo(EVENTS).isEmpty()) // no stream in the background
    }

    @Test
    fun finishAfterConfirmedDeleteRecreatesNothing() = runFollowerTest {
        val f = follower()
        val gate = gate()
        messages()
        routes[EVENTS] = {
            gate.pass() // the cancellation frame is delivered only after the chat was deleted here
            sseResponse(terminal(1, "cancelled"))
        }
        started(f)
        awaitUntil { requestsTo(EVENTS).isNotEmpty() }
        db.sessionDao().delete(KEY)
        gate.countDown()
        awaitUntil { f.following.isEmpty() }

        assertTrue(outcomes().isEmpty())
        assertTrue(finished.isEmpty())
        assertNull(db.sessionDao().get(KEY))
        assertTrue(db.pendingSendDao().observe(KEY).first().isEmpty())
        assertNull(f.live(KEY).value)
    }

    @Test
    fun finishOfAClosedConnectionLeavesTheRunToTheNewOne() = runFollowerTest {
        val open = AtomicBoolean(true)
        val f = follower(active = open::get)
        val wrote = CompletableDeferred<Unit>()
        f.beforeFinishWrite = {
            open.set(false) // a switch to a new key at the same server closes this connection; its rows stay
            wrote.complete(Unit)
        }
        on(MESSAGES, json("""{"error":{"code":"run_not_found"}}""", 404)) // no transcript: the finish without one
        on(EVENTS, sse(terminal(0, "cancelled")))
        started(f)
        wrote.await()
        awaitUntil { f.following.isEmpty() }

        assertNotNull(db.activeRunDao().get(RUN)) // the new connection's follower still needs it
        assertEquals("sending", db.pendingSendDao().get("p1")!!.state)
        assertTrue(outcomes().isEmpty())
        assertTrue(finished.isEmpty())
    }

    @Test
    fun aRefusedKeyKeepsTheRunUntilAKeyWorks() = runFollowerTest {
        val done = CompletableDeferred<Unit>()
        val f = follower(done)
        messages()
        on(STATUS, status("running"))
        on(EVENTS, unauthorized, sse(terminal(0)))
        started(f)

        f.credentialsRejected.first { it }
        awaitUntil { f.following.isEmpty() }
        assertNotNull(db.activeRunDao().forSession(KEY))
        assertTrue(requestsTo(STATUS).isEmpty())
        assertTrue(finished.isEmpty())

        f.resumeAll()
        done.await()
        assertFalse(f.credentialsRejected.value)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun sendRightAfterTerminalStatusIsShownIsNotSteered() = runFollowerTest {
        val done = CompletableDeferred<Unit>()
        val f = follower(done)
        messages()
        on(STATUS, status("completed"))
        on(EVENTS, sse())
        on(STEER, json(fixture("steer_response.json")))
        f.resumeAll()
        addSession()
        addRun()
        // Sends from inside the live update that first shows the status, as a tap on what the screen shows would.
        val sent = CompletableDeferred<Unit>()
        val queue = SendQueue(api, db, { _, _ -> }, System::currentTimeMillis)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            f.live(KEY).collect {
                if (it?.status == "completed" && !sent.isCompleted) {
                    runBlocking { queue.submit(KEY, "now") }
                    sent.complete(Unit)
                }
            }
        }
        f.onRunStarted(KEY, RUN)

        sent.await()
        done.await()
        assertTrue(requestsTo(STEER).isEmpty())
    }

    @Test
    fun aStatusReadReturningAfterTheTerminalEventNeverUndoesIt() = runFollowerTest {
        val f = follower()
        val late = gate()
        val asked = gate()
        val finishing = gate()
        gatedMessages(finishing) // keeps the finished run's row
        routes[STATUS] = {
            asked.countDown()
            late.pass()
            status("running")()
        }
        on(APPROVAL, json("""{"error":{"code":"approval_not_pending"}}""", 409))
        routes[EVENTS] = {
            asked.pass()
            sseResponse(terminal(5))
        }
        started(f)

        val answer = backgroundScope.async { f.answerApproval(KEY, RUN, "ctl_prompt", 2, ApprovalChoice.ONCE) }
        f.live(KEY).first { it?.status == "completed" }
        late.countDown()
        answer.await()

        assertEquals("completed", db.activeRunDao().forSession(KEY)!!.status)
        assertEquals("completed", f.live(KEY).value!!.status)
        finishing.countDown()
    }

    // ---- stop ----

    @Test
    fun stopRecordsStoppedOutcome() = runFollowerTest {
        val done = CompletableDeferred<Unit>()
        val f = follower(done)
        messages()
        val stopped = gate()
        routes[STOP] = {
            stopped.countDown()
            json("""{"run_id":"$RUN","status":"stopping"}""")()
        }
        routes[EVENTS] = {
            stopped.pass()
            sseResponse(delta(0, "a"), terminal(1, "cancelled"))
        }
        started(f)

        f.stop(KEY, RUN)
        done.await()

        assertEquals(1, requestsTo(STOP).size)
        assertEquals(listOf("STOPPED"), outcomes().map { it.outcome })
    }

    @Test
    fun stopDrawnForAFinishedRunNeverStopsItsSuccessor() = runFollowerTest {
        val f = follower()
        f.resumeAll()
        addSession()
        addRun("run_2") // the run the user saw ended and the next message's run started
        on("/v1/runs/run_2/stop", json(fixture("run_stop.json")))

        f.stop(KEY, RUN)

        assertTrue(requests.isEmpty())
        assertFalse(db.activeRunDao().get("run_2")!!.stopRequested)
    }

    @Test
    fun stopAllStopsEveryRunOfTheChat() = runFollowerTest {
        val f = follower()
        addSession()
        addRun(RUN)
        addRun("run_2")
        addRun("run_other", key = "apofis-other")
        on(STOP, json("""{"run_id":"$RUN","status":"stopping"}"""))
        on("/v1/runs/run_2/stop", json("""{"run_id":"run_2","status":"stopping"}"""))

        f.stopAll(KEY)

        assertEquals(setOf(STOP, "/v1/runs/run_2/stop"), posts().toSet())
        assertTrue(db.activeRunDao().get(RUN)!!.stopRequested && db.activeRunDao().get("run_2")!!.stopRequested)
    }

    @Test
    fun aFailedStopSurfaces() = runFollowerTest {
        val f = follower()
        val release = gate()
        on(STATUS, status("running"))
        on(STOP, json("{}", 500))
        heldOpen(f, release)

        assertTrue(runCatching { f.stop(KEY, RUN) }.exceptionOrNull() is ApiError.Http)

        assertEquals("running", db.activeRunDao().forSession(KEY)!!.status)
        release.countDown()
    }

    @Test
    fun aStopIsNotCancelledWithItsCaller() = runFollowerTest {
        val f = follower()
        val answer = gate()
        routes[STOP] = {
            answer.pass()
            json(fixture("run_stop.json"))()
        }
        addSession()
        addRun()

        val stop = backgroundScope.launch { f.stop(KEY, RUN) } // the screen that asked goes away
        awaitUntil { requestsTo(STOP).size == 1 }
        stop.cancel()
        withContext(Dispatchers.Default) { delay(200) }
        assertFalse("the request is still waited for", stop.isCompleted)
        answer.countDown()
        stop.join()
        assertTrue(db.activeRunDao().get(RUN)!!.stopRequested)
    }

    // ---- approvals and questions ----

    @Test
    fun approvalUsesPendingControlIds() = runFollowerTest {
        val done = CompletableDeferred<Unit>()
        val f = follower(done)
        messages()
        val release = gate()
        on(STATUS, status("waiting_for_approval", pendingControl))
        val attaches = AtomicInteger()
        routes[EVENTS] = {
            if (attaches.incrementAndGet() == 1) {
                sseResponse(delta(0, "a"), frame(1, approvalEvent))
            } else {
                release.pass()
                sseResponse(terminal(2))
            }
        }
        routes[APPROVAL] = {
            on(STATUS, status("running"))
            resolved()()
        }
        started(f)

        val pending = f.live(KEY).first { it?.pending != null }!!.pending!!
        assertEquals("ctl_prompt", pending.requestId) // the status read's id, not the event's
        assertEquals("waiting_for_approval", db.activeRunDao().forSession(KEY)!!.status)
        assertEquals(AnswerResult.SENT, f.answerApproval(KEY, RUN, pending.requestId, pending.executionGeneration, ApprovalChoice.ONCE))

        val body = requestsTo(APPROVAL).single().body!!.utf8()
        assertTrue(body, body.contains("\"request_id\":\"ctl_prompt\"") && body.contains("\"execution_generation\":2"))
        assertTrue(body, body.contains("\"choice\":\"once\""))
        awaitUntil { f.live(KEY).value!!.pending == null }
        release.countDown()
        done.await()
    }

    @Test
    fun clarifyUsesSameRule() = runFollowerTest {
        val f = follower()
        val release = gate()
        val clarify = """{"kind":"clarify","prompt_id":"cl_1","execution_generation":2,"command":null,"question":"Which?"}"""
        on(STATUS, status("waiting_for_approval", clarify))
        routes[CLARIFY] = { request ->
            if (request.body!!.utf8().contains("\"cl_1\"")) resolved(id = "cl_1")() else json("""{"error":{"code":"approval_not_pending"}}""", 409)()
        }
        heldOpen(f, release)

        assertEquals(AnswerResult.CHANGED, f.answerClarify(KEY, RUN, "cl_old", 2, "this one"))
        assertEquals(AnswerResult.SENT, f.answerClarify(KEY, RUN, "cl_1", 2, "this one"))
        val body = requestsTo(CLARIFY).last().body!!.utf8()
        assertTrue(body, body.contains("\"request_id\":\"cl_1\"") && body.contains("\"answer\":\"this one\""))
        release.countDown()
    }

    @Test
    fun anAnswerTheServerNoLongerWaitsForSaysItCameTooLate() = runFollowerTest {
        val f = follower()
        val release = gate()
        on(STATUS, status("waiting_for_approval", otherControl))
        on(APPROVAL, json("""{"error":{"code":"stale_generation"}}""", 409))
        heldOpen(f, release)

        assertEquals(AnswerResult.CHANGED, f.answerApproval(KEY, RUN, "ctl_prompt", 2, ApprovalChoice.ONCE))
        assertEquals("ctl_other", f.live(KEY).value!!.pending!!.requestId)
        // The same id with another generation is a different request too.
        on(STATUS, status("waiting_for_approval", pendingControl.replace("\"execution_generation\":2", "\"execution_generation\":5")))
        assertEquals(AnswerResult.CHANGED, f.answerApproval(KEY, RUN, "ctl_prompt", 2, ApprovalChoice.ONCE))
        on(STATUS, status("running"))
        assertEquals(AnswerResult.GONE, f.answerApproval(KEY, RUN, "ctl_prompt", 2, ApprovalChoice.ONCE))
        assertNull(f.live(KEY).value!!.pending)
        release.countDown()
    }

    @Test
    fun anAnswerDrawnForAnotherRunOrChatSendsNothing() = runFollowerTest {
        val f = follower()
        val release = gate()
        on(STATUS, status("waiting_for_approval", pendingControl))
        on(APPROVAL, resolved())
        heldOpen(f, release)
        addSession("apofis-other")
        addRun("run_x", "apofis-other") // another chat's run, waiting for a request with the same id and generation
        on("/v1/runs/run_x", status("waiting_for_approval", pendingControl, run = "run_x"))

        assertEquals(AnswerResult.GONE, f.answerApproval(KEY, "run_0", "ctl_prompt", 2, ApprovalChoice.ONCE))
        assertEquals(AnswerResult.GONE, f.answerApproval(KEY, "run_x", "ctl_prompt", 2, ApprovalChoice.ONCE))
        assertEquals(AnswerResult.GONE, f.answerClarify(KEY, "run_0", "ctl_prompt", 2, "this one"))
        assertTrue(posts().isEmpty())

        assertEquals(AnswerResult.SENT, f.answerApproval(KEY, RUN, "ctl_prompt", 2, ApprovalChoice.ONCE))
        assertEquals(listOf(APPROVAL), posts())
        release.countDown()
    }

    @Test
    fun anApprovalAnsweredElsewhereIsGone() = runFollowerTest {
        val f = follower()
        val release = gate()
        heldOpen(f, release)

        for (answer in listOf(
            json("""{"error":{"code":"approval_not_pending"}}""", 409),
            json("""{"run_id":"$RUN","status":"already_resolved","prompt_id":"ctl_prompt"}"""),
        )) {
            on(STATUS, status("waiting_for_approval", pendingControl))
            routes[APPROVAL] = {
                on(STATUS, status("running"))
                answer()
            }
            assertEquals(AnswerResult.GONE, f.answerApproval(KEY, RUN, "ctl_prompt", 2, ApprovalChoice.DENY))
            assertNull(f.live(KEY).value!!.pending)
            assertEquals("running", f.live(KEY).value!!.status)
        }
        release.countDown()
    }

    @Test
    fun anUnclearAnswerIsSettledByTheStatusAndNeverSentTwice() = runFollowerTest {
        val f = follower()
        val release = gate()
        on(STATUS, status("waiting_for_approval", pendingControl))
        on(APPROVAL, json("not json"))
        heldOpen(f, release)

        // Still pending: the error surfaces and the request stays on screen.
        assertTrue(runCatching { f.answerApproval(KEY, RUN, "ctl_prompt", 2, ApprovalChoice.ONCE) }.exceptionOrNull() is ApiError.Protocol)
        assertEquals("ctl_prompt", f.live(KEY).value!!.pending!!.requestId)

        // The connection is cut in the response, but the server took the answer.
        routes[APPROVAL] = {
            on(STATUS, status("running"))
            MockResponse.Builder().body("""{"run_id":"$RUN","status":"resolved","prompt_id":"ctl_prompt"}""")
                .addHeader("Content-Type", "application/json").onResponseBody(SocketEffect.CloseSocket()).build()
        }
        assertEquals(AnswerResult.GONE, f.answerApproval(KEY, RUN, "ctl_prompt", 2, ApprovalChoice.ONCE))
        assertNull(f.live(KEY).value!!.pending)
        assertEquals(2, requestsTo(APPROVAL).size)
        release.countDown()
    }

    @Test
    fun approvalRefreshFailureIsRetried() = runFollowerTest {
        val f = follower()
        messages()
        val release = gate()
        on(STATUS, json("{}", 500), status("waiting_for_approval", pendingControl))
        val attaches = AtomicInteger()
        routes[EVENTS] = {
            if (attaches.incrementAndGet() == 1) {
                sseResponse(delta(0, "a"), frame(1, approvalEvent), delta(2, "never applied"))
            } else {
                release.pass()
                sseResponse(terminal(9))
            }
        }
        started(f)

        assertEquals("ctl_prompt", f.live(KEY).first { it?.pending != null }!!.pending!!.requestId)
        awaitUntil { requestsTo(EVENTS).size >= 2 }
        assertEquals("0", requestsTo(EVENTS)[1].headers["Last-Event-ID"]) // the approval event was not checkpointed
        assertEquals("a", f.live(KEY).value!!.text)
        release.countDown()
    }

    @Test
    fun approvalRespondedClearsOnlyWhenStatusAgrees() = runFollowerTest {
        val f = follower()
        messages()
        on(STATUS, status("waiting_for_approval", pendingControl), status("waiting_for_approval", pendingControl), status("running"))
        val responded = """{"event":"approval.responded","choice":"once","resolved":true,"seq":%d}"""
        on(
            EVENTS,
            heldStream(
                frame(1, approvalEvent),
                frame(2, responded.format(2)), // the status still lists the request: it stays
                delta(3, "x"),
                frame(4, responded.format(4)), // now the status shows none
                delta(5, "y"),
            ),
        )
        started(f)

        f.live(KEY).first { it?.text == "xy" }
        assertNull(f.live(KEY).value!!.pending)
        assertEquals("running", f.live(KEY).value!!.status)
        assertEquals(3, requestsTo(STATUS).size)
    }

    @Test
    fun anAcceptedAnswerIsSentWhateverTheReadAfterItDoes() = runFollowerTest {
        val f = follower()
        val release = gate()
        on(STATUS, unauthorized)
        on(APPROVAL, resolved())
        heldOpen(f, release)

        assertEquals(AnswerResult.SENT, f.answerApproval(KEY, RUN, "ctl_prompt", 2, ApprovalChoice.ONCE))
        release.countDown()
    }

    @Test
    fun aSlowStatusReadNeverShowsOverANewerOne() = runFollowerTest {
        val f = follower()
        messages()
        val slow = gate()
        val emit = gate()
        val reads = AtomicInteger()
        routes[STATUS] = {
            if (reads.incrementAndGet() == 1) {
                slow.pass() // shows nothing pending
                status("running")()
            } else {
                status("waiting_for_approval", otherControl)()
            }
        }
        on(APPROVAL, json("""{"run_id":"$RUN","status":"already_resolved","prompt_id":"ctl_prompt"}"""))
        routes[EVENTS] = {
            emit.pass()
            heldStream(frame(1, approvalEvent))()
        }
        started(f)

        val answer = backgroundScope.async { f.answerApproval(KEY, RUN, "ctl_prompt", 2, ApprovalChoice.ONCE) }
        awaitUntil { requestsTo(STATUS).size == 1 }
        emit.countDown() // the stream wants a read too
        withContext(Dispatchers.Default) { delay(200) }
        assertEquals("one read at a time", 1, requestsTo(STATUS).size)
        slow.countDown()

        assertEquals(AnswerResult.GONE, answer.await()) // that read saw nothing pending
        f.live(KEY).first { it?.pending?.requestId == "ctl_other" }
        assertEquals("waiting_for_approval", db.activeRunDao().forSession(KEY)!!.status)
    }
}
