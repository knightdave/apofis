package pl.rycerz.apofis.ui.chat

import kotlinx.coroutines.launch
import android.content.Context
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import pl.rycerz.apofis.Connected
import pl.rycerz.apofis.api.ApprovalChoice
import pl.rycerz.apofis.api.HermesApi
import pl.rycerz.apofis.api.fixture
import pl.rycerz.apofis.chat.AssistantReply
import pl.rycerz.apofis.chat.ComposeError
import pl.rycerz.apofis.chat.ComposerNote
import pl.rycerz.apofis.chat.NoteKind
import pl.rycerz.apofis.chat.Notice
import pl.rycerz.apofis.chat.SendState
import pl.rycerz.apofis.chat.UserMessage
import pl.rycerz.apofis.db.ActiveRunEntity
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.PendingSendEntity
import pl.rycerz.apofis.db.SessionEntity
import pl.rycerz.apofis.run.AnswerResult
import pl.rycerz.apofis.run.Connection
import pl.rycerz.apofis.run.LiveReply
import pl.rycerz.apofis.run.RunFollower
import pl.rycerz.apofis.settings.Credentials
import pl.rycerz.apofis.sync.ChatRepository
import pl.rycerz.apofis.sync.SendQueue

private const val KEY = "apofis-a"
private const val RUN = "run_1"
private const val MESSAGES = "/api/sessions/$KEY/messages"
private const val APPROVAL = "/v1/runs/$RUN/approval"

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
    private val vms = mutableListOf<ChatViewModel>()
    private val latches = mutableListOf<CountDownLatch>()

    /** Holds a response or a send; tearDown opens all of them. */
    private fun latch() = CountDownLatch(1).also { latches += it }

    /** When set, a send waits before anything is stored until it completes. */
    @Volatile private var storeGate: CompletableDeferred<Unit>? = null
    private fun holdStore() = CompletableDeferred<Unit>().also { storeGate = it }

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
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).allowMainThreadQueries().build()
        val api = HermesApi(server.url("/").toString(), "secret-key")
        lateinit var f: RunFollower
        val queue = SendQueue(api, db, { s, r -> f.onRunStarted(s, r) }, System::currentTimeMillis, instructions = { storeGate?.await(); null })
        val repo = ChatRepository(api, db, System::currentTimeMillis, queue)
        f = RunFollower(api, db, repo, scope, delayMs = { delay(minOf(it, 20L)) })
        follower = f
        connected = Connected(Credentials(server.url("/").toString(), "secret-key"), api, db, repo, queue, f, AtomicBoolean(true), scope)
    }

    @After
    fun tearDown() {
        latches.forEach { it.countDown() }
        storeGate?.complete(Unit)
        // Every coroutine must end before the next test: the send locks are process-wide.
        val jobs = vms.map { it.viewModelScope.coroutineContext.job }
        store.clear()
        runBlocking { withTimeout(60_000) { jobs.joinAll() } }
        follower.pauseAll()
        runBlocking { withTimeout(60_000) { scope.coroutineContext.job.cancelAndJoin() } }
        db.close()
        server.close()
        Dispatchers.resetMain()
    }

    private fun vm(): ChatViewModel = ViewModelProvider.create(store, viewModelFactory { initializer { ChatViewModel(KEY, connected, online) } })
        .get("vm${vms.size}", ChatViewModel::class).also { vms += it }

    /** A user edit made on the current state, as the screen does after a redraw. */
    private fun ChatViewModel.type(text: String) = onDraftChange(composer().draft, text)

    /** The screen's Send, for the run it shows. */
    private fun ChatViewModel.send() = onSendClick(state.value.live?.runId, state.value.answer?.question)

    private fun composer() = connected.composer.current(KEY)

    /** Unsent text in its notice, as a send that could not be stored leaves it. */
    private suspend fun unsent(text: String) {
        connected.composer.edit(KEY, composer().draft, text)
        connected.composer.send(KEY) { _, _ -> throw IllegalStateException("not stored") }!!.join()
    }

    private fun json(body: String, code: Int = 200) =
        { _: RecordedRequest -> MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json").build() }

    private fun sse(vararg frames: String) = MockResponse.Builder().body(": open\n\n" + frames.joinToString("")).addHeader("Content-Type", "text/event-stream").build()

    private fun delta(seq: Long, text: String) = "id: $seq\ndata: {\"event\":\"message.delta\",\"delta\":\"$text\",\"seq\":$seq}\n\n"
    private val approvalEvent = "id: 0\ndata: {\"event\":\"approval.request\",\"seq\":0}\n\n"
    private val control = """{"kind":"approval","prompt_id":"ctl_1","execution_generation":2,"command":"rm x","question":null}"""

    private fun status(status: String, pending: String = "") = json(
        """{"object":"hermes.run","run_id":"$RUN","status":"$status","session_id":"$KEY","admission_id":"adm_1",""" +
            """"execution_generation":3,"output":"","pending_controls":[$pending]}""",
    )

    private val now = System.currentTimeMillis() / 1000.0 // the follower confirms a send only by a row from the last minute
    private val serverRows =
        """{"session_id":"$KEY","data":[{"id":10,"role":"user","content":"hello","timestamp":$now},""" +
            """{"id":11,"role":"assistant","content":"Hello","timestamp":$now}]}"""
    private val sessions = """{"object":"list","data":[{"id":"$KEY","source":"api_server","title":"Plans","pinned":false,"archived":false,""" +
        """"hidden":false,"started_at":1.0,"last_active":2.0,"message_count":2,"preview":"p"}],"has_more":false}"""

    private suspend fun addSession(onServer: Boolean = false, stale: Boolean = false) = db.sessionDao().upsert(
        SessionEntity(
            key = KEY, currentId = KEY, lineageIds = "", title = "Plans", pinned = false, archived = false, startedAt = 1.0,
            lastActiveAt = null, messageCount = 0, preview = null, stale = stale, existsOnServer = onServer,
        ),
    )

    private suspend fun pending(key: String, state: String, attempted: Boolean = false) = db.pendingSendDao().upsert(
        PendingSendEntity(key, KEY, "later", "{}", System.currentTimeMillis(), state, null, null, attempted = attempted),
    )

    /** A followed run whose stream stays open until [release]; then it completes. [first] is served once before that. */
    private suspend fun heldRun(release: CountDownLatch = latch(), first: List<String> = emptyList(), runStatus: (RecordedRequest) -> MockResponse = status("running")) {
        routes["/v1/runs/$RUN"] = runStatus
        val attaches = AtomicInteger()
        routes["/v1/runs/$RUN/events"] = {
            if (attaches.incrementAndGet() == 1 && first.isNotEmpty()) {
                sse(*first.toTypedArray())
            } else {
                release.await(10, TimeUnit.SECONDS)
                sse("id: 99\ndata: {\"event\":\"run.completed\",\"seq\":99}\n\n")
            }
        }
        follower.resumeAll()
        db.activeRunDao().upsert(ActiveRunEntity(RUN, KEY, null, "running", 1L))
        db.pendingSendDao().upsert(PendingSendEntity("p1", KEY, "hello", "{}", System.currentTimeMillis(), "sending", RUN, null, attempted = true))
        follower.onRunStarted(KEY, RUN)
    }

    private suspend fun until(condition: suspend () -> Boolean) = withContext(Dispatchers.Default) { withTimeout(10_000) { while (!condition()) delay(5) } }

    private suspend fun ChatViewModel.await(condition: (ChatUiState) -> Boolean): ChatUiState =
        withContext(Dispatchers.Default) { withTimeout(60_000) { state.first(condition) } }

    private fun fetches() = requests.count { it.target.startsWith(MESSAGES) }

    @Test
    fun composerModes() = runTest {
        addSession()
        val vm = vm()
        assertEquals(ComposerMode.SEND_DISABLED, vm.await { it.title == "Plans" }.composer)
        vm.type("hi")
        vm.await { it.composer == ComposerMode.SEND }
        heldRun()
        assertEquals(ComposerMode.STEER, vm.await { it.live != null }.composer)
        vm.type("")
        vm.await { it.composer == ComposerMode.STOP }
    }

    @Test
    fun liveReplyAppearsThenIsReplaced() = runTest {
        addSession(onServer = true)
        routes[MESSAGES] = { json(if (fetches() == 1) """{"session_id":"$KEY","data":[]}""" else serverRows)(it) }
        val vm = vm()
        until { fetches() >= 1 }
        val release = latch()
        heldRun(release, first = listOf(delta(0, "Hel"), delta(1, "lo")))

        val streaming = vm.await { it.liveItem?.text == "Hello" }
        assertTrue(streaming.liveItem!!.live)
        release.countDown()

        val done = vm.await { it.live == null && it.items.any { i -> i.key == "r11" } }
        assertEquals("r11", done.items.last().key)
        assertTrue(done.items.none { it.key == "live" })
    }

    @Test
    fun sendClearsDraftAndIsReported() = runTest {
        addSession()
        val vm = vm()
        var accepted = 0 // the screen asks for notifications on this
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.sendAccepted.collect { accepted++ } }
        assertFalse("nothing to send", vm.send())
        vm.type("What is on my calendar?")
        assertTrue(vm.send())
        val sent = vm.await { s -> s.draft.isEmpty() && s.items.any { it is UserMessage } }
        assertEquals("What is on my calendar?", (sent.items.single() as UserMessage).text)
        assertEquals(1, accepted)
    }

    @Test
    fun sendIsSingleFlightAndTakesTheCurrentDraft() = runTest {
        addSession()
        val vm = vm()
        val held = holdStore()
        vm.type("fir")
        vm.type("first")
        assertTrue(vm.send())
        assertFalse("a second tap before the screen redraws", vm.send())
        vm.type("second") // read-only while it is sent
        held.complete(Unit)

        assertEquals("", vm.await { !it.sending && it.items.isNotEmpty() }.draft)
        assertEquals(listOf("first"), db.pendingSendDao().rows(KEY).map { it.text })
    }

    @Test
    fun steerClearsDraftAndKeepsRunning() = runTest {
        addSession()
        routes["/v1/runs/$RUN/steer"] = json(fixture("steer_response.json"))
        val vm = vm()
        heldRun()
        vm.await { it.live != null }
        vm.type("Also check tomorrow")
        vm.await { it.composer == ComposerMode.STEER }
        vm.send()

        val steered = vm.await { s -> s.items.any { it is UserMessage && it.steered && it.state == SendState.SENT && it.text == "Also check tomorrow" } }
        assertNotNull(steered.live)
        assertEquals("", steered.draft)
    }

    @Test
    fun failedSendGivesTheTextBackWithoutLosingTheNewDraft() = runTest {
        val vm = vm() // no session row: the send is refused before anything is stored
        val held = holdStore()
        vm.type("first")
        vm.send()
        assertEquals("first", vm.await { it.sending }.draft) // kept until it is stored
        held.complete(Unit)

        val back = vm.await { it.unsent != null && !it.sending }
        assertEquals("", back.draft)
        assertEquals("first", back.unsent?.text)
        assertEquals(ComposeError.NOT_STORED, back.unsent?.error)
        vm.type("second")
        vm.onPutBack()
        assertEquals("first\nsecond", vm.await { it.unsent == null }.draft)
    }

    @Test
    fun discardAsksOnceAndRemovesOnlyTheTextShown() = runTest {
        unsent("first")
        val vm = vm()
        vm.onDiscardUnsent()
        assertEquals("first", vm.await { it.confirmDiscard != null }.confirmDiscard?.text)
        vm.onDismissDiscard()
        assertEquals("first", vm.await { it.confirmDiscard == null }.unsent?.text)

        vm.onDiscardUnsent()
        vm.onConfirmDiscard(vm.await { it.confirmDiscard != null }.confirmDiscard!!.id)
        assertEquals("", vm.await { it.unsent == null }.draft)
    }

    @Test
    fun cancelAsksAgainWhenTheMessageWasTriedSinceTheDialogOpened() = runTest {
        addSession()
        pending("q1", "queued")
        val vm = vm()
        vm.await { it.items.isNotEmpty() }
        vm.onCancel("q1")
        vm.await { it.confirmCancel == "q1" }
        db.pendingSendDao().update(db.pendingSendDao().get("q1")!!.copy(attempted = true))

        vm.onConfirmCancel("q1", mayHaveSentShown = false) // the dialog still showed the weaker wording
        assertEquals("q1", vm.await { s -> (s.items.single() as UserMessage).attempted }.confirmCancel)
        assertNotNull(db.pendingSendDao().get("q1"))

        vm.onConfirmCancel("q1", mayHaveSentShown = true)
        val done = vm.await { it.items.isEmpty() && it.confirmCancel == null }
        assertEquals(ComposerNote(NoteKind.REMOVED_MAY_HAVE_SENT), done.composerNote)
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
        assertEquals("failed", db.pendingSendDao().get("f1")!!.state)

        vm.onRetry("f1")
        vm.await { it.confirmRetry != null }
        vm.onConfirmRetry("f1")
        until { db.pendingSendDao().get("f1")?.state != "failed" }
    }

    @Test
    fun sendSurvivesLeavingTheChat() = runTest {
        addSession()
        val vm = vm()
        val held = holdStore()
        vm.type("Remember the milk")
        vm.send()
        vm.await { it.sending }
        store.clear() // another chat is opened before the message is stored
        held.complete(Unit)

        until { composer().draft.isEmpty() }
        assertEquals(listOf("Remember the milk"), db.pendingSendDao().rows(KEY).map { it.text })
    }

    @Test
    fun failedSendAfterLeavingIsThereOnReturn() = runTest {
        val vm = vm() // no session row: the send is refused
        val held = holdStore()
        vm.type("first")
        vm.send()
        vm.await { it.sending }
        store.clear()
        held.complete(Unit)

        until { composer().unsent != null }
        assertEquals("first", vm().state.value.unsent?.text)
    }

    @Test
    fun aDraftIsThereWhenTheChatIsOpenedAgain() = runTest {
        addSession()
        vm().type("half a thought")
        store.clear()
        assertEquals("half a thought", vm().await { it.title == "Plans" }.draft)
    }

    @Test
    fun historyIsFetchedEvenWithAPendingBubble() = runTest {
        addSession(onServer = true) // not stale, nothing cached, but an unsent message is shown
        pending("q1", "queued")
        routes[MESSAGES] = json(serverRows)
        assertEquals(listOf("u10", "r11", "pq1"), vm().await { it.items.size == 3 }.items.map { it.key })
    }

    @Test
    fun statusLineFollowsErrors() = runTest {
        addSession(onServer = true, stale = true)
        routes[MESSAGES] = { MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build() }
        val vm = vm()
        vm.await { it.status == StatusLine.UNREACHABLE }
        online.value = false
        vm.await { it.status == StatusLine.OFFLINE }
        online.value = true

        for ((answer, status) in listOf(
            json("{}", 500) to StatusLine.SERVER_ERROR,
            json("""{"error":{"code":"session_not_found"}}""", 404) to StatusLine.CHAT_GONE,
            json("""{"error":{"code":"invalid_api_key"}}""", 401) to StatusLine.KEY_REJECTED,
        )) {
            routes[MESSAGES] = answer
            assertEquals(status, vm().await { it.status != StatusLine.IDLE }.status)
        }
        routes[MESSAGES] = json(serverRows)
        val synced = vm().await { it.items.isNotEmpty() }
        assertEquals(StatusLine.IDLE, synced.status)
        assertEquals(server.url("/").host, synced.host)
    }

    @Test
    fun shownChatMarkedStaleIsFetchedWithoutReopening() = runTest {
        addSession(onServer = true)
        routes[MESSAGES] = json("""{"session_id":"$KEY","data":[{"id":10,"role":"user","content":"hello","timestamp":$now}]}""")
        val vm = vm()
        vm.await { it.items.size == 1 }
        routes[MESSAGES] = json(serverRows) // another client added a turn
        db.sessionDao().upsert(db.sessionDao().get(KEY)!!.copy(stale = true)) // as a session refresh marks it
        vm.await { it.items.any { i -> i.key == "r11" } }
    }

    /** No refresh asks the server about it, so only an opening can show what was written since. */
    @Test
    fun anArchivedReadOnlyChatIsFetchedAtEachOpening() = runTest {
        addSession(onServer = true, stale = true)
        db.sessionDao().upsert(db.sessionDao().get(KEY)!!.copy(readOnly = true, archived = true))
        routes[MESSAGES] = json("""{"session_id":"$KEY","data":[{"id":10,"role":"user","content":"hello","timestamp":$now}]}""")
        val vm = vm()
        vm.await { it.items.size == 1 }
        until { db.sessionDao().get(KEY)?.stale == false }
        assertEquals("one fetch is enough", 1, fetches())
        routes[MESSAGES] = json(serverRows)
        vm().await { it.items.any { i -> i.key == "r11" } }
    }

    @Test
    fun staleChatWhoseFetchFailedIsFetchedAfterTheNextSuccessfulRefresh() = runTest {
        addSession(onServer = true, stale = true)
        routes[MESSAGES] = json("{}", 500)
        val vm = vm()
        vm.await { it.status == StatusLine.SERVER_ERROR } // the phone went to sleep with the chat still stale
        routes[MESSAGES] = json(serverRows)
        routes["/api/sessions"] = json(sessions)
        connected.repo.refreshSessions() // waking up; the stale bit was true all along
        vm.await { it.items.any { i -> i.key == "r11" } }
        assertEquals(2, fetches())
    }

    @Test
    fun aLookFetchesAgainWhatFailed() = runTest {
        addSession(onServer = true, stale = true)
        db.sessionDao().upsert(db.sessionDao().get(KEY)!!.copy(toldAt = 2.0)) // a list was stored before
        routes[MESSAGES] = json("{}", 500)
        val vm = vm()
        vm.await { it.status == StatusLine.SERVER_ERROR }
        routes[MESSAGES] = json(serverRows)
        routes["/api/sessions"] = json(sessions)
        assertTrue(connected.repo.refreshNewest()) // the look every few seconds
        vm.await { it.status == StatusLine.IDLE && it.items.any { i -> i.key == "r11" } }
    }

    @Test
    fun approvalPassesDisplayedRequest() = runTest {
        addSession()
        val approvals = CopyOnWriteArrayList<String>()
        routes[APPROVAL] = {
            approvals += it.body!!.utf8()
            routes["/v1/runs/$RUN"] = status("running")
            json("""{"run_id":"$RUN","status":"resolved","prompt_id":"ctl_1"}""")(it)
        }
        val vm = vm()
        heldRun(first = listOf(approvalEvent), runStatus = status("waiting_for_approval", control))
        vm.await { it.live?.pending?.requestId == "ctl_1" }
        vm.onApproval(RUN, "ctl_1", 2, ApprovalChoice.ONCE)
        vm.await { !it.answering && approvals.isNotEmpty() }
        assertTrue(approvals.single().contains("\"request_id\":\"ctl_1\""))
    }

    @Test
    fun approvalAnswersOnlyTheRequestItWasGiven() = runTest {
        addSession()
        routes[APPROVAL] = json("""{"error":{"code":"approval_not_pending"}}""", 409)
        val vm = vm()
        heldRun(first = listOf(approvalEvent), runStatus = status("waiting_for_approval", control.replace("ctl_1", "ctl_2").replace("rm x", "rm -rf y")))
        vm.await { it.live?.pending?.requestId == "ctl_2" } // the screen has moved on; the tap was for ctl_1
        vm.onApproval(RUN, "ctl_1", 2, ApprovalChoice.ONCE)
        val after = vm.await { !it.answering && it.notes.isNotEmpty() }
        assertEquals(mapOf(RequestRef("ctl_1", 2) to AnswerNote(AnswerResult.CHANGED, RequestRef("ctl_2", 2), RUN)), after.notes)

        routes["/v1/runs/$RUN"] = status("running") // ctl_2 settled elsewhere
        vm.onApproval(RUN, "ctl_2", 2, ApprovalChoice.DENY)
        vm.await { it.notes[RequestRef("ctl_2", 2)] == AnswerNote(AnswerResult.GONE) }
        val answered = requests.filter { it.target == APPROVAL }.map { it.body!!.utf8().substringAfter("\"request_id\":\"").substringBefore('"') }
        assertEquals("only the tapped ids", listOf("ctl_1", "ctl_2"), answered)
    }

    private fun user(key: String) = UserMessage(key, key, false, 1.0)
    private fun reply(key: String, text: String) = AssistantReply(key, emptyList(), text, 1.0)
    private fun turn(key: String, run: String = "run") = UserMessage(key, key, false, 1.0, runId = run)
    private fun liveReply(text: String, connection: Connection = Connection.LIVE) = LiveReply("run", "running", text, emptyList(), null, connection)

    @Test
    fun liveReplyStartsAtItsOwnTurn() {
        val transcript = listOf(user("u1"), reply("r2", "old answer"), turn("u3"), reply("r4", "stored part"), Notice("n5", "info", "n5"),
            user("s6").copy(steered = true), reply("r7", "more"))
        val (items, live) = LiveMerger().merge(transcript, liveReply("streamed"))
        assertEquals(listOf("u1", "r2", "u3", "s6"), items.map { it.key })
        assertEquals("r4", live!!.key) // the live item takes the first hidden key
        assertEquals("streamed", live.text)
        // Without a turn of this run, an older answer is never taken over.
        val other = listOf(turn("u1", run = "older"), reply("r2", "old answer"), user("pq"))
        val (kept, added) = LiveMerger().merge(other, liveReply("new"))
        assertEquals(listOf("u1", "r2", "pq", "live"), kept.map { it.key } + added!!.key)
    }

    @Test
    fun pollingShowsStoredItemsAsTheyAre() {
        val transcript = listOf(user("u1"), turn("u3"), reply("r2", "one"), reply("r4", "two"))
        val (items, live) = LiveMerger().merge(transcript, liveReply("streamed", Connection.POLLING))
        assertEquals(transcript, items)
        assertEquals("", live!!.text) // only the "catching up" item
    }
}
