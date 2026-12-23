package pl.rycerz.apofis.ui.drawer

import android.app.Application
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import pl.rycerz.apofis.AppContainer
import pl.rycerz.apofis.Connected
import pl.rycerz.apofis.api.HermesApi
import pl.rycerz.apofis.chat.ComposerNote
import pl.rycerz.apofis.chat.NoteKind
import pl.rycerz.apofis.db.ActiveRunEntity
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.MessageEntity
import pl.rycerz.apofis.db.PendingSendEntity
import pl.rycerz.apofis.db.SessionEntity
import pl.rycerz.apofis.push.WakeTarget
import pl.rycerz.apofis.push.check
import pl.rycerz.apofis.run.RunFollower
import pl.rycerz.apofis.settings.CredentialStore
import pl.rycerz.apofis.settings.Credentials
import pl.rycerz.apofis.sync.ChatRepository
import pl.rycerz.apofis.sync.SendQueue
import pl.rycerz.apofis.sync.isBeingDeleted
import pl.rycerz.apofis.sync.isTemporaryKey

internal const val T = "apofis-tmp-t"
internal const val T2 = "apofis-tmp-u"
internal const val A = "apofis-a"
internal const val B = "apofis-b"

/**
 * The drawer's graph for the temporary chat tests: a real repository, queue and follower against a recording server.
 * Main runs eagerly (unconfined) on [leaveClock]: the leave's ten second bound moves only when a test advances it, so
 * a request or a Room query on another thread never makes it fire. (Under runTest the runner skips to any pending
 * virtual timeout, even Long.MAX_VALUE, while the test waits on another thread; the bodies use runBlocking.)
 * Room runs its queries one at a time on [roomThread], in order: see [settled].
 */
abstract class TemporaryFixture {
    protected lateinit var server: MockWebServer
    protected lateinit var db: AppDatabase
    protected lateinit var connected: Connected
    protected lateinit var follower: RunFollower
    protected val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * For a test's helpers (held locks, parked calls): not children of the test's runBlocking, so a failing assertion
     * fails the test instead of leaving runBlocking waiting for them; cancelled at teardown. Unconfined: a continuation
     * runs inline where it is resumed (on the Room thread after a query), which keeps [settled]'s ordering.
     */
    protected val side = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    protected val routes = ConcurrentHashMap<String, (RecordedRequest) -> MockResponse>()
    protected val requests = CopyOnWriteArrayList<RecordedRequest>()
    protected val store = ViewModelStore()
    protected val clock = AtomicLong(1_800_000_000_000L)
    protected val leaveClock = TestCoroutineScheduler()
    protected val gaveUp = AtomicBoolean(false)
    private val gates = CopyOnWriteArrayList<CountDownLatch>()

    /** A gate the test opens; every gate is also opened at teardown, so a failed assertion never leaves one shut. */
    protected fun gate() = CountDownLatch(1).also { gates += it }

    private val created = CopyOnWriteArrayList<DrawerViewModel>()
    private val stores = CopyOnWriteArrayList<ViewModelStore>()
    protected val roomThread = Executors.newSingleThreadExecutor()

    @Before
    fun setUpGraph() {
        Dispatchers.setMain(UnconfinedTestDispatcher(leaveClock))
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                return routes["${request.method} ${request.target.substringBefore('?')}"]?.invoke(request)
                    ?: MockResponse.Builder().code(500).build()
            }
        }
        server.start()
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Application>(), AppDatabase::class.java)
            .allowMainThreadQueries().setQueryCoroutineContext(roomThread.asCoroutineDispatcher()).build()
        val api = HermesApi(server.url("/").toString(), "secret-key")
        lateinit var f: RunFollower
        val queue = SendQueue(api, db, { s, r -> f.onRunStarted(s, r) }, clock::get, {})
        val open = AtomicBoolean(true)
        val repo = ChatRepository(api, db, clock::get, queue, active = open::get) // closed with the connection, as in the app
        f = RunFollower(api, db, repo, scope, delayMs = { delay(minOf(it, 20L)) })
        follower = f
        connected = Connected(Credentials(server.url("/").toString(), "secret-key"), api, db, repo, queue, f, open, scope)
    }

    @After
    fun tearDownGraph() {
        val failures = mutableListOf<Throwable>()
        fun cleanup(action: () -> Unit) {
            try {
                action()
            } catch (failure: Throwable) {
                failures.add(failure)
            }
        }

        gates.forEach { it.countDown() }
        val scopes = created.map { it.viewModelScope.coroutineContext.job }
        cleanup { store.clear() }
        stores.forEach { cleanup { it.clear() } }
        cleanup { runBlocking { withTimeout(60_000) { scopes.joinAll() } } }
        cleanup { side.coroutineContext.job.cancel() }
        cleanup { follower.pauseAll() }
        cleanup { runBlocking { withTimeout(60_000) { scope.coroutineContext.job.cancelAndJoin() } } }
        cleanup { db.close() }
        cleanup { roomThread.shutdown() }
        cleanup { server.close() }
        cleanup { Dispatchers.resetMain() }
        cleanup { assertFalse("a held response timed out", gaveUp.get()) }
        MultipleFailureException.assertEmpty(failures)
    }

    /**
     * Every Room query queued before this one has run, with the work it resumed (Main is eager) up to its next query:
     * a leave started earlier has by now set its deleting mark ([isBeingDeleted]).
     */
    protected suspend fun settled() {
        db.sessionDao().get("")
    }

    protected fun vm(lastChat: String? = null, on: Connected = connected, into: ViewModelStore = store): DrawerViewModel = ViewModelProvider.create(
        into,
        viewModelFactory { initializer { DrawerViewModel(on, lastChat = lastChat, now = clock::get, zone = { ZoneOffset.UTC }) } },
    ).get(DrawerViewModel::class).also {
        created += it
        stores += into
    }

    /** Holds a response until the test opens the gate; a timeout never answers normally and fails the test. */
    protected fun CountDownLatch.hold() {
        if (!await(10, TimeUnit.SECONDS)) {
            gaveUp.set(true)
            throw IllegalStateException("a held response timed out")
        }
    }

    protected fun json(code: Int, body: String) = MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json").build()

    protected fun deleted(id: String) {
        routes["DELETE /api/sessions/$id"] = { json(200, """{"object":"hermes.session.deleted","id":"$id","deleted":true}""") }
    }

    protected fun stopOk(run: String) {
        routes["POST /v1/runs/$run/stop"] = { json(200, """{"run_id":"$run","status":"stopping"}""") }
    }

    protected suspend fun session(
        key: String,
        title: String = "Title $key",
        onServer: Boolean = true,
        createStarted: Boolean = onServer && isTemporaryKey(key), // a temporary chat of these tests was made on this phone
        currentId: String = key,
        lineage: String = "",
        hidden: Boolean = false,
        active: Double = clock.get() / 1000.0,
    ) = db.sessionDao().upsert(
        SessionEntity(
            key = key, currentId = currentId, lineageIds = lineage, title = title, pinned = false, archived = false, startedAt = active,
            lastActiveAt = active, messageCount = 2, preview = null, stale = false, existsOnServer = onServer, hidden = hidden,
            createStarted = createStarted,
        ),
    )

    protected suspend fun message(key: String, text: String = "hello") = db.messageDao().insertAll(
        listOf(MessageEntity(key, 0, 1, "user", null, text, null, null, null, null, clock.get() / 1000.0, null)),
    )

    protected suspend fun pending(key: String, id: String = "p-$key") =
        db.pendingSendDao().upsert(PendingSendEntity(id, key, "queued text", "{}", clock.get(), "queued", null, null))

    protected suspend fun run(key: String, run: String) = db.activeRunDao().upsert(ActiveRunEntity(run, key, null, "running", 1L))

    protected fun lines() = requests.map { "${it.method} ${it.target}" }
    protected fun deletes() = lines().filter { it.startsWith("DELETE ") }
    protected fun stops() = lines().filter { it.endsWith("/stop") }

    protected suspend fun <V> StateFlow<V>.await(condition: (V) -> Boolean): V =
        withContext(Dispatchers.Default) { withTimeout(60_000) { first(condition) } }

    /** A watchdog only: waits in real time for work on other threads (the server, Room). */
    protected suspend fun until(condition: suspend () -> Boolean) =
        withContext(Dispatchers.Default) { withTimeout(60_000) { while (!condition()) delay(5) } }

    protected fun List<DrawerRow>.chats() = filterIsInstance<DrawerRow.Chat>().map { it.key }

    protected fun note(key: String) = connected.composer.current(key).note

    /** The bar's button for the open chat, once it shows [state]. */
    protected suspend fun DrawerViewModel.shown(state: NewChatState): NewChat =
        newChatButton.await { it.key != null && it.key == selected.value && it.state == state }

    /** A tap on the bar's toggle as it shows now for the open chat. */
    protected suspend fun DrawerViewModel.toggle(): String? =
        toggleTemporary(newChatButton.await { it.key != null && it.key == selected.value && it.state != NewChatState.NEW })

    protected val notDeleted = ComposerNote(NoteKind.TEMPORARY_NOT_DELETED)
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class TemporaryLeaveTest : TemporaryFixture() {

    /** Another phone's temporary chat, or one a client named so: leaving it is no Delete. */
    @Test
    fun leavingOneThisPhoneDidNotMakeDeletesNothing() = runBlocking<Unit> {
        session(T, createStarted = false)
        session(A)
        val vm = vm(lastChat = T)
        vm.selected.await { it == T }
        vm.leaveDeletes.await { !it } // so a share over it does not announce a Delete

        vm.onSelect(A)
        vm.selected.await { it == A }
        withTimeout(60_000) { vm.leavesEnded() } // the note decision is made
        assertEquals(emptyList<String>(), deletes())
        assertNull(note(A))
        vm.rows.await { T in it.chats() }
    }

    @Test
    fun failedLeaveKeepsAndListsIt() = runBlocking<Unit> {
        session(T)
        session(A)
        message(T)
        pending(T)
        routes["DELETE /api/sessions/$T"] = { MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build() } // offline
        val vm = vm(lastChat = T)
        vm.selected.await { it == T }

        vm.onSelect(A)
        until { note(A) == notDeleted }
        assertNotNull(db.sessionDao().get(T))
        assertTrue(db.messageDao().hasRows(T))
        assertEquals(1, db.pendingSendDao().rows(T).size)
        vm.rows.await { T in it.chats() }

        deleted(T) // online again: the drawer's Delete removes it
        vm.onDeleteRequest(T)
        vm.confirmDelete(vm.prompt.value!!.token)
        vm.prompt.await { it == null }
        assertNull(db.sessionDao().get(T))
        assertEquals(A, vm.selected.value)
    }

    @Test
    fun leaveWaitsForStoppedRunThenDeletes() = runBlocking<Unit> {
        session(T)
        session(A)
        run(T, "run_t")
        stopOk("run_t")
        // A DELETE that arrives while the run is still stored meets the server's 409, as a running turn would.
        val removed = AtomicBoolean(false)
        routes["DELETE /api/sessions/$T"] = {
            if (removed.get()) json(200, """{"object":"hermes.session.deleted","id":"$T","deleted":true}""")
            else json(409, """{"error":{"code":"session_active_turn","message":"busy"}}""")
        }
        val vm = vm(lastChat = T)
        vm.selected.await { it == T }

        vm.onSelect(A)
        until { stops().isNotEmpty() }
        leaveClock.advanceTimeBy(9_000) // the manual clock: nine seconds pass while the run is still stored
        assertTrue(deletes().isEmpty())
        assertNull(note(A)) // not yet: the leave still waits for the run

        removed.set(true)
        db.activeRunDao().delete("run_t") // the follower removes it when the run ends
        until { db.sessionDao().get(T) == null }
        assertEquals(listOf("POST /v1/runs/run_t/stop"), stops())
        assertEquals(listOf("DELETE /api/sessions/$T"), deletes())
        withTimeout(60_000) { vm.leavesEnded() } // the note decision is made
        assertNull(note(A))
    }

    @Test
    fun leaveGivesUpAfterTenSeconds() = runBlocking<Unit> {
        // The run never ends.
        session(T)
        session(A)
        run(T, "run_t")
        stopOk("run_t")
        deleted(T)
        val vm = vm(lastChat = T)
        vm.selected.await { it == T }
        vm.onSelect(A)
        until { stops().isNotEmpty() }
        leaveClock.advanceTimeBy(9_999)
        assertNull(note(A)) // not yet: one millisecond is left
        leaveClock.advanceTimeBy(1)
        leaveClock.runCurrent()
        until { note(A) == notDeleted }
        assertTrue(deletes().isEmpty())
        assertNotNull(db.sessionDao().get(T))
        vm.rows.await { T in it.chats() }
    }

    @Test
    fun leaveDoesNotBlockNextSelection() = runBlocking<Unit> {
        session(T)
        session(A)
        session(B)
        val gate = gate()
        routes["DELETE /api/sessions/$T"] = { gate.hold(); json(200, """{"object":"hermes.session.deleted","id":"$T","deleted":true}""") }
        val vm = vm(lastChat = T)
        vm.selected.await { it == T }
        vm.onSelect(A)
        until { deletes().isNotEmpty() }

        vm.onSelect(B) // takes only the selection lock: done while the DELETE is held
        vm.selected.await { it == B }
        assertFalse("selected only after the held DELETE gave up", gaveUp.get())
        assertEquals(1L, gate.count)

        val key = vm.onNewChat() // nor does a new chat wait for it
        assertEquals(key, vm.selected.value)
        assertFalse("opened only after the held DELETE gave up", gaveUp.get())
        gate.countDown()
        until { db.sessionDao().get(T) == null }
    }

    @Test
    fun aRestartDeletesNothing() = runBlocking<Unit> {
        session(T)
        session(A)
        val vm = vm(lastChat = T)
        vm.selected.await { it == T }
        vm.rows.await { A in it.chats() && T !in it.chats() } // open, so not listed
        // The process died after another chat's selection was stored and before the Delete.
        val next = vm(lastChat = A, into = ViewModelStore())
        next.selected.await { it == A }
        next.rows.await { T in it.chats() }
        assertTrue(requests.isEmpty())
    }

    @Test
    fun newChatLeaves() = runBlocking<Unit> {
        val vm = vm()
        vm.selected.await { it != null }
        val local = vm.toggle()!! // an empty, never-created temporary chat
        vm.newChat() // the drawer's New chat row
        val ordinary = vm.selected.await { it != local }!!
        assertFalse(isTemporaryKey(ordinary))
        until { db.sessionDao().get(local) == null }
        assertTrue(requests.isEmpty())

        session(T)
        message(T)
        deleted(T)
        vm.onSelect(T)
        vm.selected.await { it == T }
        vm.newChat()
        val next = vm.selected.await { it != T }!!
        assertFalse(isTemporaryKey(next))
        until { db.sessionDao().get(T) == null }
        assertEquals(listOf("DELETE /api/sessions/$T"), deletes())
    }

    @Test
    fun notificationTapForAnotherChatLeaves() = runBlocking<Unit> {
        session(T)
        session(A)
        deleted(T)
        val vm = vm(lastChat = T)
        vm.selected.await { it == T }
        assertTrue(vm.selectTapped(A) { true })
        assertEquals(A, vm.selected.value)
        until { db.sessionDao().get(T) == null }
        assertEquals(listOf("DELETE /api/sessions/$T"), deletes())
    }

    // ---- a chat being left is set aside ----

    /** Not listed, not selectable from the drawer or a notification, no prompt and no Delete for it. */
    private suspend fun assertSetAside(vm: DrawerViewModel, key: String, open: String) {
        vm.rows.await { open in it.chats() }
        assertFalse(key in vm.rows.value.chats())
        assertFalse(key in vm.archived.value.map { it.key })
        vm.onSelect(key)
        assertFalse(vm.selectTapped(key) { true })
        vm.onLongPress(key)
        assertNull(vm.prompt.value)
        settled()
        assertEquals(open, vm.selected.value)
        assertFalse(key in connected.composer.keys) // nothing was typed or sent into it
    }

    @Test
    fun chatBeingLeftIsSetAsideWhileItsDeleteIsHeld() = runBlocking<Unit> {
        session(T, title = "Secret plan")
        session(A)
        val gate = gate()
        routes["DELETE /api/sessions/$T"] = { gate.hold(); MockResponse.Builder().code(500).build() }
        val vm = vm(lastChat = T)
        vm.selected.await { it == T }
        vm.onSelect(A)
        vm.selected.await { it == A }
        until { deletes().isNotEmpty() }
        assertSetAside(vm, T, open = A)
        vm.onQuery("Secret")
        vm.rows.await { it.chats().isEmpty() }
        vm.onQuery("")

        gate.countDown() // the leave fails: listed again, with the note, and selectable
        until { note(A) == notDeleted }
        vm.rows.await { T in it.chats() }
        vm.onSelect(T)
        vm.selected.await { it == T }
    }

    // ---- controls: nothing but leaving deletes ----

    @Test
    fun reopeningItOrAStaleTapKeepsIt() = runBlocking<Unit> {
        session(T)
        session(A)
        deleted(T)
        val vm = vm(lastChat = T)
        vm.selected.await { it == T }
        vm.onSelect(T)
        vm.reopened.await { it?.key == T }
        assertTrue(vm.selectTapped(T) { true })
        vm.onSelect("apofis-gone")
        assertFalse(vm.selectTapped(A) { false }) // a tap of another graph
        settled()
        assertFalse(isBeingDeleted(T))
        assertEquals(T, vm.selected.value)
        assertNotNull(db.sessionDao().get(T))
        assertTrue(requests.isEmpty())
    }

    @Test
    fun viewModelTeardownLeavesNothing() = runBlocking<Unit> {
        session(T)
        run(T, "run_t")
        stopOk("run_t")
        deleted(T)
        val vm = vm(lastChat = T)
        vm.selected.await { it == T }
        store.clear()
        assertNotNull(db.sessionDao().get(T))
        assertTrue(stops().isEmpty())
        assertTrue(deletes().isEmpty())
    }

    // ---- controls through the app's container: a switch, a key change and the background lanes ----

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val aes = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private suspend fun container(): AppContainer {
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        return AppContainer(app, CredentialStore(app) { aes }) { db }
    }

    @Test
    fun serverSwitchDeletesNothing() = runBlocking<Unit> {
        val other = MockWebServer()
        val otherRequests = CopyOnWriteArrayList<RecordedRequest>()
        other.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                otherRequests += request
                return MockResponse.Builder().code(500).build()
            }
        }
        other.start()
        try {
            val c = container()
            c.connect(Credentials(server.url("/").toString(), "key-1"))
            session(T)
            run(T, "run_t")
            stopOk("run_t")
            deleted(T)
            c.preferences.lastChat = T
            c.connected()!!.fresh = false // that chat was opened
            val graph = ViewModelStore()
            val first = vm(lastChat = T, on = c.connected()!!, into = graph)
            first.selected.await { it == T }

            c.connect(Credentials(other.url("/").toString(), "key-1")) // another server: the cached tables go
            graph.clear()
            val second = vm(lastChat = c.preferences.lastChat, on = c.connected()!!, into = ViewModelStore())
            second.selected.await { it != null }
            assertTrue(deletes().isEmpty() && stops().isEmpty())
            assertTrue(otherRequests.none { it.method == "DELETE" || it.target.endsWith("/stop") })
        } finally {
            other.close()
        }
    }

    @Test
    fun workerAndPushStartsLeaveNothing() = runBlocking<Unit> {
        val c = container()
        c.connect(Credentials(server.url("/").toString(), "key-1"))
        session(T)
        run(T, "run_t")
        pending(T)
        stopOk("run_t")
        deleted(T)
        c.preferences.lastChat = T

        // A process started by the send worker or a push wake: the container only, no drawer.
        val cold = container()
        val conn = cold.load()!!
        runCatching { conn.sendQueue.drainSettlingRuns() }
        runCatching { check(app, WakeTarget(conn, cold.epoch(), cold.notifier)) }
        assertNotNull(db.sessionDao().get(T))
        assertTrue(stops().isEmpty())
        assertTrue(deletes().isEmpty())
        assertEquals(T, cold.preferences.lastChat)
        assertNotEquals(0, requests.size) // the lanes did run against the server
    }
}
