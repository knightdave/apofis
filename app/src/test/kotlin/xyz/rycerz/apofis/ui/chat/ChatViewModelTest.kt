package xyz.rycerz.apofis.ui.chat

import android.content.Context
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import xyz.rycerz.apofis.Connected
import xyz.rycerz.apofis.api.ApprovalChoice
import xyz.rycerz.apofis.api.HermesApi
import xyz.rycerz.apofis.api.fixture
import xyz.rycerz.apofis.chat.AssistantReply
import xyz.rycerz.apofis.chat.ComposeError
import xyz.rycerz.apofis.chat.ComposerNote
import xyz.rycerz.apofis.chat.NoteKind
import xyz.rycerz.apofis.chat.Composer
import xyz.rycerz.apofis.chat.ChatItem
import xyz.rycerz.apofis.chat.Command
import xyz.rycerz.apofis.chat.Notice
import xyz.rycerz.apofis.chat.ReasoningStep
import xyz.rycerz.apofis.chat.SendState
import xyz.rycerz.apofis.chat.ToolStep
import xyz.rycerz.apofis.chat.UserMessage
import xyz.rycerz.apofis.db.ActiveRunEntity
import xyz.rycerz.apofis.db.AppDatabase
import xyz.rycerz.apofis.db.PendingSendEntity
import xyz.rycerz.apofis.db.SessionEntity
import xyz.rycerz.apofis.run.AnswerResult
import xyz.rycerz.apofis.run.Connection
import xyz.rycerz.apofis.run.LiveReply
import xyz.rycerz.apofis.run.RunFollower
import xyz.rycerz.apofis.settings.Credentials
import xyz.rycerz.apofis.sync.ChatRepository
import xyz.rycerz.apofis.sync.RetryResult
import xyz.rycerz.apofis.sync.SendQueue

private const val KEY = "apofis-a"
private const val RUN = "run_1"
private const val EVENTS = "/v1/runs/$RUN/events"
private const val STATUS = "/v1/runs/$RUN"
private const val MESSAGES = "/api/sessions/$KEY/messages"

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class ChatViewModelTest {
    private lateinit var server: MockWebServer
    private lateinit var db: AppDatabase
    private lateinit var connected: Connected
    private lateinit var follower: RunFollower
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val online = MutableStateFlow(true)
    private val routes = ConcurrentHashMap<String, (RecordedRequest) -> MockResponse>()
    private val requests = CopyOnWriteArrayList<RecordedRequest>()
    private val store = ViewModelStore()
    private val latches = mutableListOf<CountDownLatch>()
    private val latchTimeouts = AtomicInteger() // held streams served only because their wait timed out
    private val executors = CopyOnWriteArrayList<ExecutorService>() // Main threads a test made; shut down after the view models end

    /** A gate for a held stream; every gate is opened in tearDown, so a failed test never blocks the next. */
    private fun latch() = CountDownLatch(1).also { latches += it }

    /** When set, a send waits at the start of its store (before anything is stored) until it completes. */
    @Volatile private var storeGate: CompletableDeferred<Unit>? = null

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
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
        lateinit var f: RunFollower
        val queue = SendQueue(api, db, { s, r -> f.onRunStarted(s, r) }, System::currentTimeMillis, { storeGate?.await() })
        val repo = ChatRepository(api, db, System::currentTimeMillis, queue)
        f = RunFollower(api, db, repo, scope, delayMs = { delay(minOf(it, 20L)) })
        follower = f
        connected = Connected(Credentials(server.url("/").toString(), "secret-key"), api, db, repo, queue, f, AtomicBoolean(true), scope)
    }

    @After
    fun tearDown() {
        latches.forEach { it.countDown() }
        storeGate?.complete(Unit)
        // Every coroutine must end before the next test: the repository and send locks are process-wide, and a
        // view model coroutine left suspended on the reset main dispatcher would hold them for good.
        // A send or drain still running in a view model would otherwise meet a closed database while holding those locks.
        val jobs = vms.map { it.viewModelScope.coroutineContext.job }
        store.clear()
        runBlocking { withTimeout(60_000) { jobs.joinAll() } }
        follower.pauseAll()
        runBlocking { withTimeout(60_000) { scope.coroutineContext.job.cancelAndJoin() } }
        db.close()
        server.close()
        Dispatchers.resetMain()
        executors.forEach { it.shutdown() }
        assertEquals("held streams that timed out", 0, latchTimeouts.get())
    }

    private var created = 0

    private val vms = mutableListOf<ChatViewModel>()

    /** A user edit made on the current state, as the screen does after a redraw. */
    private fun ChatViewModel.onDraftChange(text: String) = onDraftChange(text, connected.composer.current(KEY).revision)

    private fun Composer.edit(key: String, text: String) = edit(key, text, current(key).revision)

    private fun vm(): ChatViewModel = ViewModelProvider.create(store, viewModelFactory { initializer { ChatViewModel(KEY, connected, online) } })
        .get("vm${created++}", ChatViewModel::class).also { vms += it }

    private fun json(body: String, code: Int = 200) =
        { _: RecordedRequest -> MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json").build() }

    private fun sse(vararg frames: String) = MockResponse.Builder().body(": open\n\n" + frames.joinToString(""))
        .addHeader("Content-Type", "text/event-stream").build()

    private fun delta(seq: Long, text: String) = "id: $seq\ndata: {\"event\":\"message.delta\",\"delta\":\"$text\",\"seq\":$seq}\n\n"
    private fun terminal(seq: Long) = "id: $seq\ndata: {\"event\":\"run.completed\",\"seq\":$seq}\n\n"
    private fun status(status: String, pending: String = "") = json(
        """{"object":"hermes.run","run_id":"$RUN","status":"$status","session_id":"$KEY","admission_id":"adm_1",""" +
            """"execution_generation":3,"output":"","pending_controls":[$pending]}""",
    )

    private val now = System.currentTimeMillis() / 1000.0 // the follower confirms a send only by a row from the last minute
    private val serverRows =
        """{"session_id":"$KEY","data":[{"id":10,"role":"user","content":"hello","timestamp":$now},""" +
            """{"id":11,"role":"assistant","content":"Hello","timestamp":$now}]}"""
    private val noRows = """{"session_id":"$KEY","data":[]}"""

    private suspend fun addSession(onServer: Boolean = false, stale: Boolean = false) = db.sessionDao().upsert(
        SessionEntity(
            key = KEY, currentId = KEY, lineageIds = "", title = "Plans", pinned = false, archived = false, startedAt = 1.0,
            lastActiveAt = null, messageCount = 0, preview = null, stale = stale, existsOnServer = onServer,
        ),
    )

    /** A followed run whose stream stays open (no text) until [release]; then it completes. */
    private suspend fun heldRun(
        release: CountDownLatch,
        first: List<String> = emptyList(),
        runStatus: (RecordedRequest) -> MockResponse = status("running"),
    ) {
        routes[STATUS] = runStatus
        val attaches = AtomicInteger()
        routes[EVENTS] = {
            if (attaches.incrementAndGet() == 1 && first.isNotEmpty()) {
                sse(*first.toTypedArray()) // ends without a terminal event: a drop, then a resume
            } else {
                if (!release.await(10, TimeUnit.SECONDS)) latchTimeouts.incrementAndGet()
                sse(terminal(99))
            }
        }
        follower.resumeAll()
        db.activeRunDao().upsert(ActiveRunEntity(RUN, KEY, null, "running", 1L))
        db.pendingSendDao().upsert(PendingSendEntity("p1", KEY, "hello", "{}", System.currentTimeMillis(), "sending", RUN, null, attempted = true))
        follower.onRunStarted(KEY, RUN)
    }

    private suspend fun awaitTrue(condition: () -> Boolean) = withContext(Dispatchers.IO) {
        repeat(2000) {
            if (condition()) return@withContext
            Thread.sleep(5)
        }
        throw AssertionError("condition not met within 10 s")
    }

    /** Main as one thread of its own whose queue the test can read (the fixture's Main is unconfined and runs anything anywhere). */
    private fun ownMain(): ThreadPoolExecutor =
        ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue<Runnable>()) { Thread(it, "main-like") }
            .also { executors += it; Dispatchers.setMain(it.asCoroutineDispatcher()) }

    /** Returns once Main ran every task queued on it, those queued meanwhile included; bounded in real time. */
    private suspend fun drainMain(main: ThreadPoolExecutor) = withContext(Dispatchers.Default) {
        withTimeout(10_000) { while (!withContext(Dispatchers.Main) { main.queue.isEmpty() }) {} }
    }

    private suspend fun ChatViewModel.await(condition: (ChatUiState) -> Boolean): ChatUiState =
        withContext(Dispatchers.Default) { withTimeout(60_000) { state.first(condition) } }

    @Test
    fun composerModes() = runTest {
        addSession()
        val vm = vm()
        assertEquals(ComposerMode.SEND_DISABLED, vm.await { it.title == "Plans" }.composer)
        vm.onDraftChange("hi")
        vm.await { it.composer == ComposerMode.SEND }

        heldRun(latch())
        assertEquals(ComposerMode.STEER, vm.await { it.live != null }.composer)
        vm.onDraftChange("")
        vm.await { it.composer == ComposerMode.STOP }
    }

    @Test
    fun liveReplyAppearsThenIsReplaced() = runTest {
        addSession(onServer = true)
        val fetches = AtomicInteger()
        routes[MESSAGES] = { json(if (fetches.incrementAndGet() == 1) noRows else serverRows)(it) }
        val vm = vm()
        awaitTrue { fetches.get() >= 1 }
        val release = latch()
        heldRun(release, first = listOf(delta(0, "Hel"), delta(1, "lo")))

        val streaming = vm.await { (it.items.lastOrNull() as? AssistantReply)?.text == "Hello" }
        assertTrue((streaming.items.last() as AssistantReply).live)
        assertEquals("live", streaming.items.last().key)
        release.countDown()

        val done = vm.await { it.live == null && it.items.any { i -> i.key == "r11" } }
        val last = done.items.last() as AssistantReply
        assertEquals("r11", last.key)
        assertFalse(last.live)
        assertTrue(done.items.none { it.key == "live" })
    }

    @Test
    fun sendClearsDraft() = runTest {
        addSession()
        val vm = vm()
        vm.onDraftChange("What is on my calendar?")
        vm.await { it.draft.isNotEmpty() }
        vm.onSendClick()
        vm.await { it.draft.isEmpty() }
        val sent = vm.await { s -> s.items.any { it is UserMessage } }
        assertEquals("What is on my calendar?", (sent.items.single() as UserMessage).text)
    }

    @Test
    fun onlyAnAcceptedSendIsReported() = runTest {
        addSession()
        val vm = vm()
        var accepted = 0
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.sendAccepted.collect { accepted++ } }
        assertFalse(vm.onSendClick()) // a stale enabled button with nothing to send: the composer takes nothing
        assertEquals(0, accepted)

        vm.onDraftChange("hello")
        vm.await { it.draft.isNotEmpty() }
        assertTrue("the screen is told the holder took it", vm.onSendClick())
        vm.await { it.draft.isEmpty() }
        assertEquals(1, accepted)
    }

    @Test
    fun steerClearsDraftAndKeepsRunning() = runTest {
        addSession()
        routes["/v1/runs/$RUN/steer"] = json(fixture("steer_response.json"))
        val vm = vm()
        val release = latch()
        heldRun(release)
        vm.await { it.live != null }
        vm.onDraftChange("Also check tomorrow")
        vm.await { it.composer == ComposerMode.STEER }
        vm.onSendClick()
        vm.await { it.draft.isEmpty() }

        val steered = vm.await { s -> s.items.any { it is UserMessage && it.steered && it.state == SendState.SENT && it.text == "Also check tomorrow" } }
        assertNotNull(steered.live)
        assertEquals(ComposerMode.STOP, steered.composer)
        assertTrue(requests.any { it.target == "/v1/runs/$RUN/steer" })
        release.countDown()
    }

    @Test
    fun statusLineFollowsErrors() = runTest {
        addSession(onServer = true, stale = true)
        routes[MESSAGES] = { MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build() }
        val vm = vm()
        assertEquals(StatusLine.UNREACHABLE, vm.await { it.status != StatusLine.IDLE }.status)
        online.value = false
        assertEquals(StatusLine.OFFLINE, vm.await { it.status == StatusLine.OFFLINE }.status)
        online.value = true

        routes[MESSAGES] = json("""{"error":{"code":"invalid_api_key"}}""", 401)
        val rejected = vm()
        assertEquals(StatusLine.KEY_REJECTED, rejected.await { it.status != StatusLine.IDLE }.status)

        routes[MESSAGES] = json(serverRows)
        val idle = vm()
        val synced = idle.await { it.items.isNotEmpty() }
        assertEquals(StatusLine.IDLE, synced.status)
        assertEquals(server.url("/").host, synced.host)
    }

    @Test
    fun statusShowsServerErrorsAndMissingChats() = runTest {
        addSession(onServer = true, stale = true)
        routes[MESSAGES] = json("{}", 500)
        assertEquals(StatusLine.SERVER_ERROR, vm().await { it.status != StatusLine.IDLE }.status)
        routes[MESSAGES] = json("""{"error":{"code":"session_not_found"}}""", 404)
        assertEquals(StatusLine.CHAT_GONE, vm().await { it.status != StatusLine.IDLE }.status)
    }

    @Test
    fun historyIsFetchedEvenWithAPendingBubble() = runTest {
        addSession(onServer = true) // not stale, nothing cached, but an unsent message is shown
        db.pendingSendDao().upsert(PendingSendEntity("q1", KEY, "later", "{}", System.currentTimeMillis(), "queued", null, null))
        routes[MESSAGES] = json(serverRows)
        val vm = vm()
        assertEquals(listOf("u10", "r11", "pq1"), vm.await { it.items.size == 3 }.items.map { it.key })
    }

    private val control = """{"kind":"approval","prompt_id":"ctl_1","execution_generation":2,"command":"rm x","question":null}"""
    private val approvalEvent = "id: 0\ndata: {\"event\":\"approval.request\",\"seq\":0}\n\n"

    @Test
    fun approvalPassesDisplayedRequest() = runTest {
        addSession()
        val release = latch()
        val approvals = CopyOnWriteArrayList<String>()
        routes["/v1/runs/$RUN/approval"] = {
            approvals += it.body!!.utf8()
            routes[STATUS] = status("running")
            json("""{"run_id":"$RUN","status":"resolved","prompt_id":"ctl_1"}""")(it)
        }
        val vm = vm()
        heldRun(release, first = listOf(approvalEvent), runStatus = status("waiting_for_approval", control))
        vm.await { it.live?.pending?.requestId == "ctl_1" }

        vm.onApproval(RUN, "ctl_1", 2, ApprovalChoice.ONCE)
        vm.await { !it.answering && approvals.isNotEmpty() }
        assertTrue(approvals.single().contains("\"request_id\":\"ctl_1\""))
        assertTrue(vm.state.value.notes.isEmpty())
    }

    @Test
    fun approvalAnswersOnlyTheRequestItWasGiven() = runTest {
        addSession()
        val replacement = control.replace("ctl_1", "ctl_2").replace("rm x", "rm -rf y")
        routes["/v1/runs/$RUN/approval"] = json("""{"run_id":"$RUN","status":"resolved","prompt_id":"ctl_2"}""")
        val vm = vm()
        heldRun(latch(), first = listOf(approvalEvent), runStatus = status("waiting_for_approval", replacement))
        vm.await { it.live?.pending?.requestId == "ctl_2" } // the screen has moved on; the tap was for ctl_1

        vm.onApproval(RUN, "ctl_1", 2, ApprovalChoice.ONCE)
        val after = vm.await { !it.answering && it.notes.isNotEmpty() }
        assertTrue(requests.none { it.target.endsWith("/approval") })
        assertEquals(mapOf(RequestRef("ctl_1", 2) to AnswerNote(AnswerResult.CHANGED, RequestRef("ctl_2", 2), RUN)), after.notes) // shown with the block now waiting

        routes[STATUS] = status("running")
        vm.onApproval(RUN, "ctl_2", 2, ApprovalChoice.DENY) // settled meanwhile elsewhere
        val gone = vm.await { it.notes[RequestRef("ctl_2", 2)]?.result == AnswerResult.GONE }
        assertTrue(requests.none { it.target.endsWith("/approval") })
        assertEquals(AnswerNote(AnswerResult.GONE), gone.notes[RequestRef("ctl_2", 2)])
    }

    /** An approval drawn for a run that was replaced posts nothing, though this run waits for the same ids; the drawn run gets it. */
    @Test
    fun approvalForAReplacedRunPostsNothing() = runTest {
        addSession()
        val approvals = CopyOnWriteArrayList<String>()
        val resolved = { r: RecordedRequest ->
            approvals += r.target
            json("""{"run_id":"$RUN","status":"resolved","prompt_id":"ctl_1"}""")(r)
        }
        routes["/v1/runs/$RUN/approval"] = resolved
        routes["/v1/runs/run_0/approval"] = resolved // a misrouted answer would be taken
        val vm = vm()
        heldRun(latch(), first = listOf(approvalEvent), runStatus = status("waiting_for_approval", control))
        vm.await { it.live?.pending?.requestId == "ctl_1" }
        val before = requests.size

        vm.onApproval("run_0", "ctl_1", 2, ApprovalChoice.ONCE) // the same ids, drawn for the run before this one
        // The GONE note is written only after the follower returned: the operation's finish receipt.
        val after = vm.await { !it.answering && (it.notes.isNotEmpty() || approvals.isNotEmpty()) }
        assertEquals("an answer for a replaced run was posted", emptyList<String>(), approvals.toList())
        assertEquals("a POST was made for a replaced run", emptyList<String>(), requests.drop(before).filter { it.method == "POST" }.map { it.target })
        assertEquals(AnswerNote(AnswerResult.GONE), after.notes[RequestRef("ctl_1", 2)])

        vm.onApproval(RUN, "ctl_1", 2, ApprovalChoice.ONCE) // the own twin: the run the block was drawn for
        vm.await { !it.answering && approvals.isNotEmpty() }
        assertEquals(listOf("/v1/runs/$RUN/approval"), approvals.toList())
        assertEquals(listOf("/v1/runs/$RUN/approval"), requests.drop(before).filter { it.method == "POST" }.map { it.target })
    }

    private val clarifyControl = """{"kind":"clarify","prompt_id":"cl_1","execution_generation":2,"command":null,"question":"Which folder?","choices":["Desktop","Downloads"]}"""
    private val clarifyEvent = "id: 0\ndata: {\"event\":\"clarify.request\",\"seq\":0}\n\n"

    /** A clarify choice drawn for another run claims nothing and posts nothing; one drawn for the run on screen answers it once. */
    @Test
    fun clarifyChoiceForAnotherRunClaimsNothing() = runTest {
        addSession()
        val posts = CopyOnWriteArrayList<String>()
        val entered = CompletableDeferred<String>() // a clarify POST reached the server
        val release = latch() // holds the resolving answer: bounded at 10 s of real time, opened in tearDown
        val resolving = { r: RecordedRequest ->
            posts += r.target
            entered.complete(r.target)
            if (!release.await(10, TimeUnit.SECONDS)) latchTimeouts.incrementAndGet()
            routes[STATUS] = status("running")
            json("""{"run_id":"$RUN","status":"resolved","prompt_id":"cl_1"}""")(r)
        }
        routes["/v1/runs/$RUN/clarify"] = resolving
        routes["/v1/runs/run_0/clarify"] = resolving
        val vm = vm()
        heldRun(latch(), first = listOf(clarifyEvent), runStatus = status("waiting_for_approval", clarifyControl))
        vm.await { it.answer?.requestId == "cl_1" && it.live?.runId == RUN }
        awaitTrue { connected.composer.current(KEY).answer?.requestId == "cl_1" }
        assertFalse("the buffer is free before the tap", connected.composer.current(KEY).answer!!.sending)
        val before = requests.size

        vm.onClarify("run_0", "cl_1", 2, "Desktop") // the same ids, drawn for another run
        // A claim is taken synchronously inside onClarify and its POST would wait at the held route: it could not have
        // resolved and cleared the buffer before this read.
        assertFalse("a choice for another run claimed the answer", connected.composer.current(KEY).answer!!.sending)
        // Finished: onClarify returned without a claim, and an answer starts its request only after its claim.
        assertEquals("a POST was made for another run", emptyList<String>(), requests.drop(before).filter { it.method == "POST" }.map { it.target })

        vm.onClarify(RUN, "cl_1", 2, "Desktop") // the own twin: the run the block was drawn for
        assertTrue("the own choice claimed the answer", connected.composer.current(KEY).answer!!.sending)
        assertEquals("/v1/runs/$RUN/clarify", withContext(Dispatchers.Default) { withTimeout(10_000) { entered.await() } })
        assertTrue("the answer settled before its POST was released", connected.composer.current(KEY).answer!!.sending)
        release.countDown()
        // The settle runs in the job's finally, after the follower returned; false until then, since the claim was seen above.
        awaitTrue { connected.composer.current(KEY).answer?.sending != true }
        assertEquals(listOf("/v1/runs/$RUN/clarify"), requests.drop(before).filter { it.method == "POST" }.map { it.target })
        assertEquals(listOf("/v1/runs/$RUN/clarify"), posts.toList())
    }

    /**
     * A palette Stop drawn with no run is refused with the "nothing running" note, though a run is live; one drawn for a
     * run that is no longer this chat's active run claims and clears its line and posts nothing; one drawn for the live
     * run posts to that run alone and clears its line only after its stop returned.
     */
    @Test
    fun paletteStopStopsOnlyTheDrawnRun() = runTest {
        addSession()
        val stopped = json("""{"run_id":"$RUN","status":"stopping"}""")
        routes["/v1/runs/$RUN/stop"] = stopped
        routes["/v1/runs/run_0/stop"] = stopped // a misrouted stop would be taken
        val vm = vm()
        heldRun(latch())
        vm.await { it.live?.runId == RUN }
        val before = requests.size
        fun posts() = requests.drop(before).filter { it.method == "POST" }.map { it.target } // every POST, not only stops
        // The claimed line is read from the holder, not vm.state: the state can still show a draft from before the edit.

        vm.onDraftChange("/stop")
        assertFalse("a palette Stop drawn with no run ran", vm.onCommand(Command.STOP, connected.composer.current(KEY).revision, null)) // a run is live now
        assertEquals(ComposerNote(NoteKind.CMD_NOTHING_RUNNING), connected.composer.current(KEY).note)

        vm.onDraftChange("/stop")
        val ended = connected.composer.current(KEY)
        assertEquals("the claimed line before the tap", "/stop", ended.draft)
        assertTrue(vm.onCommand(Command.STOP, ended.revision, "run_0")) // drawn for the run before this one
        // The clear is the job's last step, after its follower.stop returned: every POST of the job was made before it.
        awaitTrue { connected.composer.current(KEY).let { it.draft.isEmpty() && it.revision > ended.revision } }
        assertEquals("a stop drawn for another run was posted", emptyList<String>(), posts())

        val entered = CompletableDeferred<Unit>() // the stop POST reached the server
        val held = latch() // holds that response: bounded at 10 s of real time, opened below and in tearDown
        routes["/v1/runs/$RUN/stop"] = { r: RecordedRequest ->
            entered.complete(Unit)
            if (!held.await(10, TimeUnit.SECONDS)) latchTimeouts.incrementAndGet() // a timeout fails this test in tearDown
            stopped(r)
        }
        try {
            vm.onDraftChange("/stop")
            val own = connected.composer.current(KEY)
            assertEquals("the claimed line before the tap", "/stop", own.draft)
            assertTrue(vm.onCommand(Command.STOP, own.revision, RUN)) // the own twin: drawn for the live run
            withContext(Dispatchers.Default) { withTimeout(10_000) { entered.await() } }
            assertEquals("the line cleared before its stop returned", "/stop", connected.composer.current(KEY).draft)
            held.countDown()
            awaitTrue { connected.composer.current(KEY).let { it.draft.isEmpty() && it.revision > own.revision } }
            assertEquals(listOf("/v1/runs/$RUN/stop"), posts())
        } finally {
            held.countDown() // the held response never outlives the test, whatever failed above
        }
    }

    @Test
    fun failedSendGivesTheTextBackWithoutLosingTheNewDraft() = runTest {
        // No session row: send refuses before storing anything.
        val vm = vm()
        val held = CompletableDeferred<Unit>().also { storeGate = it }
        vm.onDraftChange("first")
        vm.await { it.draft == "first" }
        vm.onSendClick()
        val sending = vm.await { it.sending }
        assertEquals("first", sending.draft) // kept, shown as being sent, until it is stored
        vm.onDraftChange("first!") // read-only while it is sent: no keystroke changes it
        assertEquals("first", connected.composer.current(KEY).draft)
        held.complete(Unit)

        val back = vm.await { it.unsent != null && !it.sending }
        assertEquals("", back.draft) // the text moved to the notice, nothing lost
        assertEquals("first", back.unsent?.text)
        assertEquals(ComposeError.NOT_STORED, back.unsent?.error)
        assertEquals(null, back.composerNote)
        assertTrue(db.pendingSendDao().rows(KEY).isEmpty())

        vm.onDraftChange("second", back.draftRevision)
        vm.await { it.draft == "second" }
        vm.onPutBack()
        val merged = vm.await { it.unsent == null }
        assertEquals("first\nsecond", merged.draft)
    }

    @Test
    fun sendKeepsTheTextUntilWorkManagerAndRoomHaveAcceptedIt() = runTest {
        addSession()
        val vm = vm()
        val scheduling = CompletableDeferred<Unit>().also { storeGate = it }
        vm.onDraftChange("kept")
        vm.onSendClick()
        assertEquals("kept", vm.await { it.sending }.draft) // the worker is not armed yet
        val roomHeld = CompletableDeferred<Unit>()
        val roomRelease = CompletableDeferred<Unit>()
        val room = launch(Dispatchers.IO) { db.withTransaction { roomHeld.complete(Unit); roomRelease.await() } }
        roomHeld.await()
        scheduling.complete(Unit) // armed; the insert now waits for the open transaction
        assertEquals("kept", vm.state.value.draft)
        assertTrue(vm.state.value.sending)
        roomRelease.complete(Unit)
        room.join()

        val done = vm.await { !it.sending && it.draft.isEmpty() }
        assertNull(done.unsent)
        assertEquals(listOf("kept"), db.pendingSendDao().rows(KEY).map { it.text })
    }

    @Test
    fun discardAsksOnceAndRemovesOnlyTheTextShown() = runTest {
        connected.composer.edit(KEY, "first")
        connected.composer.sendWithImages(KEY) { _, _ -> throw IllegalStateException("not stored") }!!.join()
        val vm = vm()
        assertEquals("first", vm.state.value.unsent?.text) // the first frame already shows it
        vm.onDiscardUnsent()
        assertEquals("first", vm.await { it.confirmDiscard != null }.confirmDiscard?.text)
        vm.onDismissDiscard()
        assertEquals("first", vm.await { it.confirmDiscard == null }.unsent?.text)

        vm.onDiscardUnsent()
        vm.onConfirmDiscard(vm.await { it.confirmDiscard != null }.confirmDiscard!!.id)
        val done = vm.await { it.unsent == null }
        assertEquals(null, done.confirmDiscard)
        assertEquals("", done.draft)
    }

    @Test
    fun aStaleDiscardConfirmationNeverOpensForANewEntryWithTheSameText() = runTest {
        connected.composer.edit(KEY, "same")
        connected.composer.sendWithImages(KEY) { _, _ -> throw IllegalStateException("not stored") }!!.join()
        val vm = vm()
        vm.onDiscardUnsent()
        vm.await { it.confirmDiscard != null }
        vm.onPutBack() // the entry goes another way while the dialog was open
        assertEquals(null, vm.await { it.unsent == null }.confirmDiscard)

        vm.onSendClick() // "same" fails again: a new entry with identical text
        val again = vm.await { it.unsent != null && !it.sending }
        assertEquals("same", again.unsent?.text)
        assertEquals(null, again.confirmDiscard)
    }

    @Test
    fun unsentNoticeAndCancelWarningAreSeparate() = runTest {
        addSession()
        db.pendingSendDao().upsert(PendingSendEntity("q1", KEY, "later", "{}", System.currentTimeMillis(), "queued", null, null, attempted = true))
        connected.composer.edit(KEY, "first")
        connected.composer.sendWithImages(KEY) { _, _ -> throw IllegalStateException("not stored") }!!.join()
        val vm = vm()
        vm.await { it.items.isNotEmpty() }
        vm.onCancel("q1")
        val asking = vm.await { it.confirmCancel != null }
        assertEquals("q1", asking.confirmCancel)
        assertTrue((asking.items.single() as UserMessage).attempted) // the dialog shows its stronger warning
        assertEquals("first", asking.unsent?.text)

        vm.onConfirmCancel("q1", mayHaveSentShown = true)
        val done = vm.await { it.composerNote != null }
        assertEquals(ComposerNote(NoteKind.REMOVED_MAY_HAVE_SENT), done.composerNote)
        assertEquals("first", done.unsent?.text)
    }

    @Test
    fun retryNeedingConfirmationAsksFirst() = runTest {
        addSession()
        db.pendingSendDao().upsert(PendingSendEntity("f1", KEY, "hello", "{}", System.currentTimeMillis(), "failed", null, "unconfirmed", attempted = true))
        val vm = vm()
        vm.await { it.items.isNotEmpty() }
        vm.onRetry("f1")
        assertEquals("f1", vm.await { it.confirmRetry != null }.confirmRetry!!.idempotencyKey)
        vm.onDismissRetry("f1")
        vm.await { it.confirmRetry == null }
        assertEquals(RetryResult.NEEDS_CONFIRMATION, connected.repo.retrySend("f1")) // nothing changed
    }

    @Test
    fun retryConfirmationActsOnlyOnItsOwnMessage() = runTest {
        addSession()
        val now = System.currentTimeMillis()
        db.pendingSendDao().upsert(PendingSendEntity("f1", KEY, "first", "{}", now, "failed", null, "unconfirmed", attempted = true))
        db.pendingSendDao().upsert(PendingSendEntity("f2", KEY, "second", "{}", now + 1, "failed", null, "unconfirmed", attempted = true))
        val vm = vm()
        vm.await { it.items.size == 2 }
        vm.onRetry("f1")
        vm.await { it.confirmRetry?.idempotencyKey == "f1" }
        vm.onRetry("f2") // a second dialog replaces the first, visibly: it names its own message
        assertEquals("second", vm.await { it.confirmRetry?.idempotencyKey == "f2" }.confirmRetry!!.text)

        vm.onConfirmRetry("f1") // a confirmation still showing "first" acts on "first" only
        awaitTrue { runBlocking { db.pendingSendDao().get("f1") } == null }
        assertEquals("failed", db.pendingSendDao().get("f2")!!.state)
        assertEquals("f2", vm.state.value.confirmRetry?.idempotencyKey)
    }

    @Test
    fun cancelSaysWhenTheMessageMayAlreadyHaveBeenSent() = runTest {
        addSession()
        db.pendingSendDao().upsert(PendingSendEntity("q1", KEY, "later", "{}", System.currentTimeMillis(), "queued", null, null, attempted = true))
        val vm = vm()
        vm.await { it.items.isNotEmpty() }
        vm.onCancel("q1")
        assertEquals("q1", vm.await { it.confirmCancel != null }.confirmCancel)
        vm.onConfirmCancel("q1", mayHaveSentShown = true)
        assertEquals(ComposerNote(NoteKind.REMOVED_MAY_HAVE_SENT), vm.await { it.composerNote != null }.composerNote)
        assertTrue(vm.await { it.items.isEmpty() }.items.isEmpty())
    }

    @Test
    fun sendSurvivesLeavingTheChat() = runTest {
        addSession()
        val vm = vm()
        val held = CompletableDeferred<Unit>().also { storeGate = it } // the send waits before storing anything
        vm.onDraftChange("Remember the milk")
        vm.onSendClick()
        vm.await { it.sending }
        store.clear() // the user switched chats before the message was stored
        held.complete(Unit)

        // Two events: the row commits, then the field empties (onStored). Real time: the send runs on real threads.
        withContext(Dispatchers.Default) { withTimeout(10_000) { db.pendingSendDao().observe(KEY).first { it.isNotEmpty() } } }
        assertEquals(listOf("Remember the milk"), db.pendingSendDao().rows(KEY).map { it.text })
        withContext(Dispatchers.Default) { withTimeout(10_000) { connected.composer.state(KEY).first { it.draft.isEmpty() } } }
        assertEquals("", connected.composer.current(KEY).draft)
    }

    @Test
    fun failedSendAfterLeavingGoesBackToTheDraft() = runTest {
        // No session row: send refuses before storing anything.
        val vm = vm()
        val held = CompletableDeferred<Unit>().also { storeGate = it } // the send waits before storing anything
        vm.onDraftChange("first")
        vm.onSendClick()
        vm.await { it.sending }
        store.clear()
        held.complete(Unit)

        awaitTrue { connected.composer.current(KEY).unsent != null }
        assertEquals("first", connected.composer.current(KEY).unsent?.text)
        assertEquals("first", vm().state.value.unsent?.text) // there when the chat is opened again
    }

    @Test
    fun sendFailingAfterTheChatReopenedReachesTheVisibleComposer() = runTest {
        // No session row: send refuses before storing anything.
        val vm = vm()
        val held = CompletableDeferred<Unit>().also { storeGate = it } // the send waits before storing anything
        vm.onDraftChange("first")
        vm.onSendClick()
        vm.await { it.sending }
        store.clear() // left while the send waits
        val again = vm() // and opened again before it failed
        assertEquals("first", again.state.value.draft) // the text being sent is what the reopened field shows
        val beforeFailure = again.state.value.draftRevision
        again.onDraftChange("first, edited") // read-only while it is sent
        held.complete(Unit)

        val failed = again.await { !it.sending && it.unsent != null }
        assertEquals("", failed.draft)
        assertEquals("first", failed.unsent?.text)
        again.onDraftChange("second", beforeFailure) // a keystroke from the frame drawn before the failure arrived
        assertEquals("", connected.composer.current(KEY).draft)
        again.onDraftChange("second", failed.draftRevision)
        val shown = again.await { it.draft == "second" }.draftRevision
        again.onPutBack()
        assertEquals("first\nsecond", again.await { it.unsent == null }.draft)
        again.onDraftChange("second!?", shown) // a keystroke from the frame before Put back is dropped
        assertEquals("first\nsecond", connected.composer.current(KEY).draft)
    }

    @Test
    fun reopenedChatKeepsTheSendInFlight() = runTest {
        addSession()
        val vm = vm()
        val held = CompletableDeferred<Unit>().also { storeGate = it }
        vm.onDraftChange("first")
        vm.onSendClick()
        vm.await { it.sending }
        store.clear()
        val again = vm()
        assertTrue(again.state.value.sending) // the first frame already shows it
        assertEquals("first", again.state.value.draft)
        again.onDraftChange("second") // read-only while it is sent
        again.onSendClick() // still in flight: ignored
        assertEquals("first", connected.composer.current(KEY).draft)
        held.complete(Unit)

        val done = again.await { !it.sending && it.items.isNotEmpty() }
        assertEquals("", done.draft)
        assertEquals(listOf("first"), db.pendingSendDao().rows(KEY).map { it.text })
    }

    @Test
    fun draftIsReadOnceAndWrittenOnlyByEdits() = runTest {
        addSession()
        connected.composer.edit(KEY, "half a thought")
        val vm = vm()
        assertEquals("half a thought", vm.await { it.title == "Plans" }.draft)
        store.clear() // opened and left at once: the saved draft stays
        assertEquals("half a thought", connected.composer.current(KEY).draft)

        val again = vm()
        again.onDraftChange("half a thought, finished")
        assertEquals("half a thought, finished", connected.composer.current(KEY).draft)
    }

    @Test
    fun openingAgainFetchesAStaleChatAndReportsFailure() = runTest {
        addSession(onServer = true)
        routes[MESSAGES] = json(serverRows)
        val vm = vm()
        vm.await { it.items.isNotEmpty() } // the first transcript is committed (rows and stale = false in one transaction)
        assertEquals(1, requests.count { it.target.startsWith(MESSAGES) })
        routes[MESSAGES] = json("""{"error":{"code":"boom"}}""", 500)
        db.sessionDao().upsert(db.sessionDao().get(KEY)!!.copy(stale = true)) // a refresh saw it change: fetched at once
        assertEquals(StatusLine.SERVER_ERROR, vm.await { it.status == StatusLine.SERVER_ERROR }.status)
        assertEquals(2, requests.count { it.target.startsWith(MESSAGES) })
        vm.onOpened() // still stale after the failure: opening it again fetches again
        awaitTrue { requests.count { it.target.startsWith(MESSAGES) } == 3 }
        assertEquals(StatusLine.SERVER_ERROR, vm.state.value.status)
    }

    @Test
    fun staleChatWhoseFetchFailedIsFetchedAfterTheNextSuccessfulRefresh() = runTest {
        addSession(onServer = true, stale = true)
        routes[MESSAGES] = json("""{"error":{"code":"boom"}}""", 500)
        val vm = vm()
        vm.await { it.status == StatusLine.SERVER_ERROR } // the phone went to sleep with the chat still stale
        assertEquals(1, requests.count { it.target.startsWith(MESSAGES) })
        routes[MESSAGES] = json(serverRows)
        routes["/api/sessions"] = json(
            """{"object":"list","data":[{"id":"$KEY","source":"api_server","title":"Plans","pinned":false,"archived":false,""" +
                """"hidden":false,"started_at":1.0,"last_active":2.0,"message_count":2,"preview":"p","_lineage_ids":[]}],"has_more":false}""",
        )

        connected.repo.refreshSessions() // the refresh on waking up succeeds; the stale bit was true all along

        vm.await { it.items.any { i -> i.key == "r11" } } // fetched with no tap on the drawer
        assertEquals(2, requests.count { it.target.startsWith(MESSAGES) })
    }

    @Test
    fun shownChatMarkedStaleIsFetchedWithoutReopening() = runTest {
        addSession(onServer = true)
        routes[MESSAGES] = json("""{"session_id":"$KEY","data":[{"id":10,"role":"user","content":"hello","timestamp":$now}]}""")
        val vm = vm()
        vm.await { it.items.size == 1 } // the first transcript is committed
        routes[MESSAGES] = json(serverRows) // another client added a turn

        db.sessionDao().upsert(db.sessionDao().get(KEY)!!.copy(stale = true)) // as a session refresh marks it

        vm.await { it.items.any { i -> i.key == "r11" } }
        assertEquals(2, requests.count { it.target.startsWith(MESSAGES) })
    }

    /**
     * Main is a thread of its own here (the fixture's Main is unconfined, which runs anything anywhere): the open's jobs
     * and their completion callbacks run on it in order, so a task posted to it after a join runs after the callback.
     */
    @Test
    fun refreshDuringOpenIsNotLost() = runTest {
        val main = Executors.newSingleThreadExecutor { Thread(it, "main-like") }.also { executors += it }
        Dispatchers.setMain(main.asCoroutineDispatcher())
        addSession(onServer = true, stale = true)
        val fetches = AtomicInteger()
        val arrived = List(2) { CompletableDeferred<Unit>() }
        val release = List(2) { latch() }
        routes[MESSAGES] = {
            val n = fetches.getAndIncrement()
            if (n < 2) {
                arrived[n].complete(Unit)
                if (!release[n].await(10, TimeUnit.SECONDS)) latchTimeouts.incrementAndGet()
            }
            MockResponse.Builder().code(500).build() // the row stays stale, so every check fetches
        }
        suspend fun arrival(n: Int) = withContext(Dispatchers.Default) { withTimeout(10_000) { arrived[n].await() } }
        suspend fun <T> onMain(block: () -> T): T = withContext(Dispatchers.Main) { block() }
        val vm = vm()
        arrival(0) // the first open's fetch is held
        val first = onMain { vm.opening!! }
        onMain { repeat(3) { vm.onOpened() } } // triggers while it is held (a refresh would wait for the lock the sync holds)
        assertSame(first, onMain { vm.opening })
        release[0].countDown()

        arrival(1) // one follow-up with no further trigger, itself held; its callback was registered before it started
        val second = onMain { vm.opening!! }
        assertNotSame(first, second)
        release[1].countDown()
        withContext(Dispatchers.Default) { withTimeout(10_000) { second.join() } }
        // A task on Main after the join runs after the completion callback: a re-open of its own would show here.
        onMain {
            assertSame(second, vm.opening)
            assertEquals(2, fetches.get()) // one conflated check, not one per trigger and not a loop
        }
    }

    /** The init open (A) succeeds after a stop (B) failed: B's failure stays. */
    @Test
    fun anOlderSuccessKeepsANewerFailure() = runTest {
        val main = ownMain() // first, before any view model
        addSession(onServer = true) // not stale, nothing cached
        val arrivedA = CompletableDeferred<Unit>()
        val heldA = latch() // bounded at 10 s of real time, opened below and in tearDown
        routes[MESSAGES] = { arrivedA.complete(Unit); if (!heldA.await(10, TimeUnit.SECONDS)) latchTimeouts.incrementAndGet(); json(serverRows)(it) }
        routes[STATUS] = status("running")
        val refreshes = connected.repo.refreshed.value
        val vm = vm() // its init open is A, a first load, held in its fetch
        withContext(Dispatchers.Default) { withTimeout(10_000) { arrivedA.await() } }
        val a = vm.opening!! // assigned before its fetch could start
        routes["/v1/runs/$RUN/stop"] = json("{}", 500)
        db.activeRunDao().upsert(ActiveRunEntity(RUN, KEY, null, "running", 1L)) // so the stop reaches api.stop
        vm.onStopClick(RUN) // B
        vm.await { it.status == StatusLine.SERVER_ERROR } // B's write is in state
        heldA.countDown()
        withContext(Dispatchers.Default) { withTimeout(10_000) { a.join() } }
        drainMain(main)
        assertEquals("an older success cleared a newer failure", StatusLine.SERVER_ERROR, vm.state.value.status)
        assertSame("no other open started", a, vm.opening)
        assertEquals(refreshes, connected.repo.refreshed.value)
        assertFalse(db.sessionDao().get(KEY)!!.stale)
        assertFalse(vm.state.value.firstLoad)
    }

    /** The init open (A) fails after a stop (B) succeeded with the value already shown: B's success stays. */
    @Test
    fun anOlderFailureKeepsANewerSuccessOfTheSameValue() = runTest {
        val main = ownMain()
        addSession(onServer = true)
        val arrivedA = CompletableDeferred<Unit>()
        val heldA = latch()
        routes[MESSAGES] = { arrivedA.complete(Unit); if (!heldA.await(10, TimeUnit.SECONDS)) latchTimeouts.incrementAndGet(); json("{}", 500)(it) }
        routes[STATUS] = status("running")
        val refreshes = connected.repo.refreshed.value
        val vm = vm()
        withContext(Dispatchers.Default) { withTimeout(10_000) { arrivedA.await() } }
        val a = vm.opening!!
        val loaded = withContext(Dispatchers.Default) {
            withTimeout(10_000) { vm.state.first { it.loaded && it.firstLoad } }
        }
        assertEquals("the first load already shows idle while A is parked", StatusLine.IDLE, loaded.status)
        // B writes failure = null, the value already shown: its end is observed by joining its own request while A is
        // still parked, never by an HTTP receipt (the follower's stop schedules a follow-up read and returns).
        val arrivedB = CompletableDeferred<Unit>()
        val heldB = latch()
        routes["/v1/runs/$RUN/stop"] = { arrivedB.complete(Unit); if (!heldB.await(10, TimeUnit.SECONDS)) latchTimeouts.incrementAndGet(); json("""{"run_id":"$RUN","status":"stopping"}""")(it) }
        db.activeRunDao().upsert(ActiveRunEntity(RUN, KEY, null, "running", 1L))
        val scopeJob = vm.viewModelScope.coroutineContext.job
        val before = scopeJob.children.toSet() // A, the two init collectors and the stateIn collector
        vm.onStopClick(RUN) // B
        withContext(Dispatchers.Default) { withTimeout(10_000) { arrivedB.await() } }
        val started = scopeJob.children.filter { it !in before }.toList()
        assertEquals("exactly one request started for the stop", 1, started.size)
        val b = started.single()
        assertSame("the init open is the only open", a, vm.opening)
        assertTrue("A is still parked in its fetch", a.isActive)
        heldB.countDown()
        withContext(Dispatchers.Default) { withTimeout(10_000) { b.join() } }
        heldA.countDown() // only now: B has ended before A can fail
        withContext(Dispatchers.Default) { withTimeout(10_000) { a.join() } }
        drainMain(main)
        assertEquals("an older failure replaced a newer success", StatusLine.IDLE, vm.state.value.status)
        assertSame("no other open started", a, vm.opening)
        assertEquals(refreshes, connected.repo.refreshed.value)
        assertFalse(db.sessionDao().get(KEY)!!.stale)
    }

    /** A first-load write (A) that runs after a stop's warning (B) keeps that warning; the skeleton still turns on and off. */
    @Test
    fun anEarlierFirstLoadClearKeepsANewerWarning() = runTest {
        val main = ownMain()
        addSession(onServer = true)
        routes[MESSAGES] = { MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build() }
        routes[STATUS] = status("running")
        val vm = vm()
        awaitTrue { vm.opening != null }
        withContext(Dispatchers.Default) { withTimeout(10_000) { vm.opening!!.join() } }
        vm.await { it.status == StatusLine.UNREACHABLE } // no rows cached
        val atClear = CompletableDeferred<Unit>()
        val arrivedFetch = CompletableDeferred<Unit>()
        val clearHeld = latch()
        val heldFetch = latch()
        // Real time and off Main, so Main stays free for B.
        vm.beforeFirstLoad = { atClear.complete(Unit); withContext(Dispatchers.IO) { if (!clearHeld.await(10, TimeUnit.SECONDS)) latchTimeouts.incrementAndGet() } }
        routes[MESSAGES] = { arrivedFetch.complete(Unit); if (!heldFetch.await(10, TimeUnit.SECONDS)) latchTimeouts.incrementAndGet(); json(serverRows)(it) }
        val refreshes = connected.repo.refreshed.value
        try {
            val a = withContext(Dispatchers.Main) { vm.onOpened(); vm.opening!! } // A, a first load, started on Main as the init collector starts opens
            withContext(Dispatchers.Default) { withTimeout(10_000) { atClear.await() } }
            routes["/v1/runs/$RUN/stop"] = json("{}", 500)
            db.activeRunDao().upsert(ActiveRunEntity(RUN, KEY, null, "running", 1L))
            vm.onStopClick(RUN) // B
            vm.await { it.status == StatusLine.SERVER_ERROR }
            clearHeld.countDown()
            withContext(Dispatchers.Default) { withTimeout(10_000) { arrivedFetch.await() } }
            val loading = vm.await { it.firstLoad } // the state holding A's first-load write
            assertEquals("an earlier first-load clear erased a newer warning", StatusLine.SERVER_ERROR, loading.status)
            heldFetch.countDown()
            withContext(Dispatchers.Default) { withTimeout(10_000) { a.join() } }
            drainMain(main)
            assertEquals(StatusLine.SERVER_ERROR, vm.state.value.status)
            assertFalse(vm.state.value.firstLoad)
            assertSame("no other open started", a, vm.opening)
            assertEquals(refreshes, connected.repo.refreshed.value)
            assertFalse(db.sessionDao().get(KEY)!!.stale)
        } finally {
            clearHeld.countDown() // the held writes never outlive the test, whatever failed above
            heldFetch.countDown()
        }
    }

    /** Control: a newer success still clears an older failure. */
    @Test
    fun aNewerSuccessClearsAnOlderFailure() = runTest {
        addSession(onServer = true)
        routes[MESSAGES] = json(serverRows)
        routes[STATUS] = status("running")
        db.activeRunDao().upsert(ActiveRunEntity(RUN, KEY, null, "running", 1L))
        val vm = vm()
        awaitTrue { vm.opening != null }
        withContext(Dispatchers.Default) { withTimeout(10_000) { vm.opening!!.join() } } // the init open
        routes["/v1/runs/$RUN/stop"] = json("{}", 500)
        vm.onStopClick(RUN) // C
        vm.await { it.status == StatusLine.SERVER_ERROR }
        routes["/v1/runs/$RUN/stop"] = json("""{"run_id":"$RUN","status":"stopping"}""")
        vm.onStopClick(RUN) // B
        vm.await { it.status == StatusLine.IDLE }
    }

    /** Control: an open that fetches nothing is the newest request and clears the failure. */
    @Test
    fun anOpenThatFetchesNothingStillOwnsTheStatus() = runTest {
        addSession(onServer = true)
        routes[MESSAGES] = json(serverRows)
        routes[STATUS] = status("running")
        db.activeRunDao().upsert(ActiveRunEntity(RUN, KEY, null, "running", 1L))
        val vm = vm()
        awaitTrue { vm.opening != null }
        withContext(Dispatchers.Default) { withTimeout(10_000) { vm.opening!!.join() } }
        assertEquals(1, requests.count { it.target.startsWith(MESSAGES) })
        routes["/v1/runs/$RUN/stop"] = json("{}", 500)
        vm.onStopClick(RUN)
        vm.await { it.status == StatusLine.SERVER_ERROR }
        vm.onOpened()
        withContext(Dispatchers.Default) { withTimeout(10_000) { vm.opening!!.join() } }
        assertEquals(1, requests.count { it.target.startsWith(MESSAGES) })
        vm.await { it.status == StatusLine.IDLE }
    }

    /** Control: the follower's rejected-key flag stays outside local ownership. */
    @Test
    fun followerRejectionStaysOutsideLocalOwnership() = runTest {
        val main = ownMain()
        addSession(onServer = true)
        routes[MESSAGES] = json(serverRows)
        routes[STATUS] = status("running")
        db.activeRunDao().upsert(ActiveRunEntity(RUN, KEY, null, "running", 1L))
        val vm = vm()
        awaitTrue { vm.opening != null }
        withContext(Dispatchers.Default) { withTimeout(10_000) { vm.opening!!.join() } } // the init open
        routes["/v1/runs/$RUN/stop"] = json("""{"error":{"code":"invalid_api_key"}}""", 401)
        vm.onStopClick(RUN)
        vm.await { it.status == StatusLine.KEY_REJECTED }
        vm.onOpened()
        withContext(Dispatchers.Default) { withTimeout(10_000) { vm.opening!!.join() } }
        drainMain(main)
        assertTrue(follower.credentialsRejected.value)
        assertEquals(StatusLine.KEY_REJECTED, vm.state.value.status)
    }

    @Test
    fun sendIsSingleFlightAndTakesTheCurrentDraft() = runTest {
        addSession()
        val vm = vm()
        val held = CompletableDeferred<Unit>().also { storeGate = it }
        vm.onDraftChange("fir")
        vm.onDraftChange("first") // edited after the button was drawn: the send takes what is typed now
        assertTrue(vm.onSendClick())
        assertFalse(vm.onSendClick()) // a second tap before the screen redraws
        assertEquals("first", vm.await { it.sending }.draft)
        vm.onDraftChange("second")
        vm.onSendClick() // still in flight: ignored
        held.complete(Unit)

        val done = vm.await { !it.sending && it.items.isNotEmpty() }
        assertEquals("", done.draft)
        assertEquals(listOf("first"), db.pendingSendDao().rows(KEY).map { it.text })
    }

    @Test
    fun goneNoteOutlivesTheRunUntilTheNextSend() = runTest {
        addSession()
        val release = latch()
        routes["/v1/runs/$RUN/approval"] = json("""{"run_id":"$RUN","status":"resolved","prompt_id":"ctl_1"}""")
        val vm = vm()
        heldRun(release, first = listOf(approvalEvent), runStatus = status("waiting_for_approval", control))
        vm.await { it.live?.pending?.requestId == "ctl_1" }
        routes[STATUS] = status("running") // settled elsewhere before the answer
        vm.onApproval(RUN, "ctl_1", 2, ApprovalChoice.DENY)
        vm.await { it.notes[RequestRef("ctl_1", 2)]?.result == AnswerResult.GONE }
        release.countDown()

        val ended = vm.await { it.live == null }
        assertEquals(AnswerNote(AnswerResult.GONE), ended.notes[RequestRef("ctl_1", 2)])
        vm.onDraftChange("next")
        vm.onSendClick()
        vm.await { it.notes.isEmpty() && !it.sending }
    }

    @Test
    fun cancelAsksAgainWhenTheMessageWasTriedSinceTheDialogOpened() = runTest {
        addSession()
        db.pendingSendDao().upsert(PendingSendEntity("q1", KEY, "later", "{}", System.currentTimeMillis(), "queued", null, null))
        val vm = vm()
        vm.await { it.items.isNotEmpty() }
        vm.onCancel("q1")
        vm.await { it.confirmCancel == "q1" }
        db.pendingSendDao().update(db.pendingSendDao().get("q1")!!.copy(attempted = true)) // a drain tried it meanwhile

        vm.onConfirmCancel("q1", mayHaveSentShown = false) // the dialog still showed the weaker wording
        val asked = vm.await { s -> (s.items.single() as UserMessage).attempted }
        assertEquals("q1", asked.confirmCancel) // still open, now with the stronger wording
        assertNotNull(db.pendingSendDao().get("q1"))

        vm.onConfirmCancel("q1", mayHaveSentShown = true)
        val done = vm.await { it.items.isEmpty() && it.confirmCancel == null }
        assertEquals(ComposerNote(NoteKind.REMOVED_MAY_HAVE_SENT), done.composerNote)
    }

    private fun tool(callId: String?, name: String, result: String) = ToolStep(callId ?: "", name, "", result, false, error = false, running = false)

    @Test
    fun toolSheetShowsItsStepAsItCompletes() {
        val preview = ToolStep("c1", "terminal", "command=ls", null, false, error = false, running = true)
        val full = preview.copy(args = "{\n    \"command\": \"ls\"\n}", result = "a", running = false)
        val subject = StepSubject("r2", 0, "c1", "terminal")
        val index = StepIndex()
        assertEquals(StepIndex.Found(preview, true), index.find(listOf(user("u1"), AssistantReply("r2", listOf(preview), "", 1.0, live = true)), subject))
        assertEquals(StepIndex.Found(full, false), index.find(listOf(user("u1"), AssistantReply("r2", listOf(full), "", 1.0)), subject))
        // The live key was a placeholder with no stored key to map to: the sheet closes at run end.
        assertEquals(null, index.find(listOf(user("u1"), AssistantReply("r2", listOf(full), "", 1.0)), subject.copy(replyKey = "live")))
    }

    @Test
    fun removingTheStepClosesTheSheetEvenIfAnotherReplyReusesItsCallId() {
        val subject = StepSubject("r2", 0, "c1", "terminal")
        val items = listOf(AssistantReply("r2", emptyList(), "", 1.0), AssistantReply("r5", listOf(tool("c1", "terminal", "other")), "", 1.0))
        assertEquals(null, StepIndex().find(items, subject))
    }

    @Test
    fun aStepWithoutCallIdIsOnlyItsPosition() {
        val subject = StepSubject("r2", 0, null, "terminal")
        val index = StepIndex()
        assertEquals("mine", index.find(listOf(AssistantReply("r2", listOf(tool(null, "terminal", "mine")), "", 1.0)), subject)!!.step.result)
        assertEquals(null, index.find(listOf(AssistantReply("r2", listOf(tool("c9", "terminal", "later")), "", 1.0)), subject)) // took an id
        assertEquals(null, index.find(listOf(AssistantReply("r2", listOf(tool(null, "browser", "later")), "", 1.0)), subject)) // another tool
    }

    @Test
    fun toolSheetStaysOnItsStepWhenAStepIsInsertedBeforeIt() {
        val a = tool("c1", "terminal", "A")
        val b = tool("c2", "terminal", "B")
        val subject = StepSubject("r2", 1, "c2", "terminal")
        val index = StepIndex()
        assertEquals("B", index.find(listOf(AssistantReply("r2", listOf(a, b), "", 1.0)), subject)!!.step.result)
        assertEquals("B", index.find(listOf(AssistantReply("r2", listOf(a, ReasoningStep("thinking"), b), "", 1.0)), subject)!!.step.result)
        assertEquals(null, index.find(listOf(AssistantReply("r2", listOf(a), "", 1.0)), subject)) // gone: the sheet closes
    }

    @Test
    fun toolStepsWithoutCallIdsOpenTheirOwnResults() {
        val items = listOf(user("u1"), AssistantReply("r2", listOf(tool(null, "terminal", "first"), tool(null, "terminal", "second")), "", 1.0))
        assertEquals("second", StepIndex().find(items, StepSubject("r2", 1, null, "terminal"))!!.step.result)
        assertEquals("first", StepIndex().find(items, StepSubject("r2", 0, null, "terminal"))!!.step.result)
    }

    /** A list that counts reads of its items. */
    private class Counting(val items: List<ChatItem>) : AbstractList<ChatItem>() {
        var reads = 0
        override val size get() = items.size
        override fun get(index: Int): ChatItem = items[index].also { reads++ }
    }

    @Test
    fun liveUpdatesDoNotReadStoredItems() {
        val stored = Counting(listOf(turn("u0")) + (1..1000).map { user("s$it").copy(steered = true) } +
            AssistantReply("r9", listOf(ToolStep("c1", "terminal", "", "old", false, false, false)), "", 1.0))
        val merger = LiveMerger()
        val rows = ChatRows(java.time.ZoneId.of("UTC"))
        val index = StepIndex()
        val ref = StepSubject("r9", 0, "c2", "terminal") // a call that is not there: a full miss
        rows.rows(merger.merge(stored, liveReply("a")))
        index.find(merger.merge(stored, liveReply("a")), ref)
        stored.reads = 0
        repeat(10) {
            val items = merger.merge(stored, liveReply("a" + "b".repeat(it + 1)))
            rows.rows(items)
            index.find(items, ref)
        }
        assertEquals(0, stored.reads)
    }

    @Test
    fun changedShowsOnlyWithTheRequestThatReplacedTheAnsweredOne() {
        val notes = mapOf(RequestRef("ctl_1", 2) to AnswerNote(AnswerResult.CHANGED, RequestRef("ctl_1", 3), "run_1"))
        fun control(id: String, generation: Long) = xyz.rycerz.apofis.api.PendingControl("approval", id, generation, "rm x", null)
        assertTrue(showsChanged(notes, control("ctl_1", 3), "run_1")) // only the generation changed: still another request
        assertFalse(showsChanged(notes, control("ctl_1", 2), "run_1"))
        assertFalse(showsChanged(notes, control("ctl_9", 3), "run_1")) // a later request is not labelled
        assertFalse("another run drawing the successor's ids is not labelled", showsChanged(notes, control("ctl_1", 3), "run_2"))
    }

    /**
     * A refusal read after the live run moved on records no successor: the request displayed then is another run's. The
     * answer is tapped while its run is live; its status read is held at the server until the chat's next run is drawn
     * with a request of its own, so the CHANGED read lands after the move. The next run's own refusal records its own.
     */
    @Test
    fun aRefusalReadAfterTheLiveRunMovedRecordsNoSuccessor() = runTest {
        addSession()
        val next = "run_2"
        val nextControl = """{"kind":"approval","prompt_id":"ctl_7","execution_generation":5,"command":"rm z","question":null}"""
        val streams = latch() // each run's second stream, held so neither run ends before tearDown
        val quiet = CompletableDeferred<Unit>() // run_1's follower waits on its held stream: it reads no status any more
        val armed = AtomicBoolean(false)
        val entered = CompletableDeferred<Unit>() // the answer's status read reached the server
        val hold = latch() // holds that read: bounded at 10 s of real time, opened below and in tearDown
        fun stream(onHeld: () -> Unit): (RecordedRequest) -> MockResponse {
            val attaches = AtomicInteger()
            return {
                if (attaches.incrementAndGet() == 1) {
                    sse(approvalEvent) // ends without a terminal event: a drop, a status read, then a resume
                } else {
                    onHeld()
                    if (!streams.await(10, TimeUnit.SECONDS)) latchTimeouts.incrementAndGet()
                    sse(terminal(99))
                }
            }
        }
        routes[STATUS] = { r ->
            if (!armed.get()) {
                status("waiting_for_approval", control)(r)
            } else {
                entered.complete(Unit)
                if (!hold.await(10, TimeUnit.SECONDS)) latchTimeouts.incrementAndGet()
                status("waiting_for_approval", control.replace("ctl_1", "ctl_3"))(r) // run_1 now waits for another request
            }
        }
        routes[EVENTS] = stream { quiet.complete(Unit) }
        routes["/v1/runs/$next"] = json(
            """{"object":"hermes.run","run_id":"$next","status":"waiting_for_approval","session_id":"$KEY","admission_id":"adm_2",""" +
                """"execution_generation":5,"output":"","pending_controls":[$nextControl]}""",
        )
        routes["/v1/runs/$next/events"] = stream {}
        val vm = vm()
        follower.resumeAll()
        db.activeRunDao().upsert(ActiveRunEntity(RUN, KEY, null, "running", 1L))
        db.pendingSendDao().upsert(PendingSendEntity("p1", KEY, "hello", "{}", System.currentTimeMillis(), "sending", RUN, null, attempted = true))
        follower.onRunStarted(KEY, RUN)
        vm.await { it.live?.runId == RUN && it.live.pending?.requestId == "ctl_1" }
        withContext(Dispatchers.Default) { withTimeout(10_000) { quiet.await() } }
        armed.set(true) // from now on every status read of run_1 is the answer's
        val before = requests.size

        vm.onApproval(RUN, "ctl_1", 2, ApprovalChoice.ONCE) // drawn for run_1 while it is the live run
        withContext(Dispatchers.Default) { withTimeout(10_000) { entered.await() } }
        db.activeRunDao().upsert(ActiveRunEntity(next, KEY, null, "running", 2L)) // meanwhile the chat's next run starts
        follower.onRunStarted(KEY, next)
        vm.await { it.answering && it.live?.runId == next && it.live.pending?.requestId == "ctl_7" } // moved; the answer still waits
        hold.countDown() // run_1's status answers now: it waits for ctl_3, so the answer is refused as CHANGED
        // Answering ends in the answer's finally, after any note was recorded: the operation's finish receipt.
        val after = vm.await { !it.answering }
        assertEquals("a refusal recorded another run's request as its successor", emptyMap<RequestRef, AnswerNote>(), after.notes)
        assertEquals("a refused answer was posted", emptyList<String>(), requests.drop(before).filter { it.method == "POST" }.map { it.target })

        vm.onApproval(next, "ctl_1", 2, ApprovalChoice.ONCE) // the own twin: refused by the run on screen, which waits for ctl_7
        val own = vm.await { !it.answering && it.notes.isNotEmpty() }
        assertEquals(mapOf(RequestRef("ctl_1", 2) to AnswerNote(AnswerResult.CHANGED, RequestRef("ctl_7", 5), next)), own.notes)
        assertEquals(emptyList<String>(), requests.drop(before).filter { it.method == "POST" }.map { it.target })
    }

    @Test
    fun stopStaysAvailableWhileASendIsInFlight() {
        assertTrue(primaryEnabled(ComposerMode.STOP, busy = true))
        assertFalse(primaryEnabled(ComposerMode.STEER, busy = true))
        assertFalse(primaryEnabled(ComposerMode.SEND, busy = true))
        assertTrue(primaryEnabled(ComposerMode.SEND, busy = false))
        assertFalse(primaryEnabled(ComposerMode.SEND_DISABLED, busy = false))
    }

    private fun user(key: String, text: String = key) = UserMessage(key, text, false, 1.0)
    private fun reply(key: String, text: String = key) = AssistantReply(key, emptyList(), text, 1.0)
    private fun liveReply(text: String, connection: Connection = Connection.LIVE) = LiveReply("run", "running", text, emptyList(), null, connection)

    private fun turn(key: String, run: String = "run") = UserMessage(key, key, false, 1.0, runId = run)
    private fun notice(key: String) = Notice(key, "info", key)

    @Test
    fun liveReplyStartsAtItsOwnTurn() {
        val transcript = listOf(user("u1"), reply("r2", "old answer"), turn("u3"), reply("r4", "stored part"), notice("n5"),
            user("s6").copy(steered = true), reply("r7", "more"))
        val items = LiveMerger().merge(transcript, liveReply("streamed"))
        assertEquals(listOf("u1", "r2", "u3", "s6", "r4"), items.map { it.key }) // the live item takes the first hidden key
        assertEquals("old answer", (items[1] as AssistantReply).text)
        assertFalse((items[1] as AssistantReply).live)
        assertEquals("streamed", (items.last() as AssistantReply).text)
        assertTrue((items.last() as AssistantReply).live)
    }

    @Test
    fun liveReplyNeverTakesOverAnotherTurn() {
        // The previous question and answer, and a queued message: none of them started this run.
        val transcript = listOf(user("u1"), reply("r2", "old answer"), user("pq", "later"))
        val items = LiveMerger().merge(transcript, liveReply("new"))
        assertEquals(listOf("u1", "r2", "pq", "live"), items.map { it.key })
        assertEquals("old answer", (items[1] as AssistantReply).text)
        assertEquals(listOf("u1", "r2", "live"), LiveMerger().merge(transcript.take(2), liveReply("new")).map { it.key })
        // A turn of another run is not this run's turn either.
        val other = listOf(turn("u1", run = "older"), reply("r2", "old answer"))
        assertEquals(listOf("u1", "r2", "live"), LiveMerger().merge(other, liveReply("new")).map { it.key })
    }

    @Test
    fun pollingShowsStoredItemsAsTheyAre() {
        val transcript = listOf(user("u1"), turn("u3"), reply("r2", "one"), notice("n3"), reply("r4", "two"))
        val items = LiveMerger().merge(transcript, liveReply("streamed", Connection.POLLING))
        assertEquals(transcript, items.dropLast(1))
        val indicator = items.last() as AssistantReply
        assertTrue(indicator.live)
        assertEquals("", indicator.text)
        assertTrue(indicator.steps.isEmpty())
    }
}
