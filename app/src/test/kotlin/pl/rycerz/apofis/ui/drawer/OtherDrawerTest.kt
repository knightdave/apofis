package pl.rycerz.apofis.ui.drawer

import android.content.Context
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import pl.rycerz.apofis.Connected
import pl.rycerz.apofis.api.ApiError
import pl.rycerz.apofis.api.HermesApi
import pl.rycerz.apofis.db.ActiveRunEntity
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.SessionEntity
import pl.rycerz.apofis.run.RunFollower
import pl.rycerz.apofis.settings.Credentials
import pl.rycerz.apofis.sync.ChatRepository
import pl.rycerz.apofis.sync.L0
import pl.rycerz.apofis.sync.OtherIndex
import pl.rycerz.apofis.sync.SendQueue
import pl.rycerz.apofis.sync.envelope
import pl.rycerz.apofis.sync.jsonResponse
import pl.rycerz.apofis.sync.listRow
import pl.rycerz.apofis.sync.otherKey
import pl.rycerz.apofis.sync.page
import pl.rycerz.apofis.sync.quiet300ms
import pl.rycerz.apofis.sync.serverError
import pl.rycerz.apofis.sync.withCleanup

/** The drawer over another client's listed chats: where each shows, when it goes, and that no own state or action follows it. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class OtherDrawerTest {
    private lateinit var server: MockWebServer
    private lateinit var db: AppDatabase
    private lateinit var idx: OtherIndex
    private lateinit var connected: Connected
    private lateinit var follower: RunFollower
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val now = 1_800_000_000_000L

    /** Answers by method and full target, query included; any other request is answered 500. */
    private val routes = ConcurrentHashMap<String, (RecordedRequest) -> MockResponse>()

    /** Every request as its method and full target, in dispatch order. */
    private val requests = CopyOnWriteArrayList<String>()
    private val stores = CopyOnWriteArrayList<ViewModelStore>()
    private val created = CopyOnWriteArrayList<DrawerViewModel>()

    /** Every selection a drawer handed on to be stored. */
    private val saved = CopyOnWriteArrayList<String>()

    /** The graph under test: its own server, in-memory database, index and connection; [queryContext] runs Room's queries and invalidation checks. */
    private fun build(queryContext: CoroutineContext) {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val target = "${request.method} ${request.target}"
                requests += target
                return routes[target]?.invoke(request) ?: serverError()
            }
        }
        server.start()
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryCoroutineContext(queryContext)
            .build()
        idx = OtherIndex(db)
        val api = HermesApi(server.url("/").toString(), "secret-key")
        lateinit var f: RunFollower
        val queue = SendQueue(api, db, { s, r -> f.onRunStarted(s, r) }, { now })
        val open = AtomicBoolean(true)
        val repo = ChatRepository(api, db, { now }, queue, active = open::get, others = idx)
        f = RunFollower(api, db, repo, scope, delayMs = { delay(minOf(it, 20L)) })
        follower = f
        connected = Connected(Credentials(server.url("/").toString(), "secret-key"), api, db, repo, queue, f, open, scope, others = idx)
    }

    /**
     * Room's queries and invalidation checks and the view models' Main work all run on this test's scheduler, so
     * [TestScope.advanceUntilIdle] returns only once a write has been delivered to every observer. Called first.
     */
    private fun TestScope.onTestScheduler() {
        val onScheduler = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(onScheduler)
        build(onScheduler)
    }

    /** One test over a graph of its own; the graph ends inside runTest, while its scheduler still runs, whatever failed, the setup included. */
    private fun graphTest(body: suspend TestScope.() -> Unit) = runTest {
        withCleanup({
            onTestScheduler()
            body()
        }) { finish(this) }
    }

    /**
     * Ends the graph from any point of its setup: every drawer cleared and, with the connection's scope, cancelled and seen
     * complete, then the database and the server closed and Main given back. Every step runs, also after one failed; the first
     * failure is thrown with the later ones suppressed behind it. A database some user of which did not finish stays open.
     */
    private suspend fun finish(test: TestScope) {
        val failures = ArrayList<Throwable>()
        suspend fun step(action: suspend () -> Unit) {
            try {
                action()
            } catch (t: Throwable) {
                failures += t
            }
        }
        val jobs = created.map { it.viewModelScope.coroutineContext.job } + scope.coroutineContext.job
        stores.forEach { step { it.clear() } }
        step { test.advanceUntilIdle() }
        step { if (::follower.isInitialized) follower.pauseAll() }
        step { scope.cancel() }
        step { withContext(NonCancellable + Dispatchers.Default) { withTimeout(60_000) { jobs.joinAll() } } }
        step { test.advanceUntilIdle() }
        step {
            if (::db.isInitialized) {
                check(jobs.all { it.isCompleted }) { "setup: the database stays open, its users did not finish" }
                db.close()
            }
        }
        step { if (::server.isInitialized) server.close() }
        step { Dispatchers.resetMain() }
        failures.firstOrNull()?.let { first ->
            failures.drop(1).forEach { first.addSuppressed(it) }
            throw first
        }
    }

    // ---- what the server lists and the phone has

    /** Own apofis-a, a current Other and an archived, pinned one. */
    private fun listBoth() {
        val list = page(
            listOf(
                listRow("apofis-a", source = "api_server", title = "Garden plans", messages = 2, lastActive = 1_799_999_000.0, startedAt = 1_799_998_000.0),
                listRow("tip-f", title = "Backup notes", messages = 3, lastActive = 1_799_997_000.0, startedAt = 1_799_996_000.0),
                listRow("pa_1", title = "Old router notes", messages = 4, pinned = true, archived = true, lastActive = 1_799_995_000.0, startedAt = 1_799_994_000.0),
            ),
        )
        routes[L0] = { jsonResponse(list) }
    }

    /** Own apofis-a as the server lists it. */
    private suspend fun seedOwn() = db.sessionDao().upsert(
        SessionEntity(
            key = "apofis-a", currentId = "apofis-a", lineageIds = "", title = "Garden plans", pinned = false, archived = false,
            startedAt = 1_799_998_000.0, lastActiveAt = 1_799_999_000.0, messageCount = 2, preview = "p", stale = false, existsOnServer = true,
        ),
    )

    // ---- the drawers

    /** A drawer in a store of its own; both end with the graph. */
    private fun drawer(make: () -> DrawerViewModel): DrawerViewModel =
        ViewModelProvider.create(ViewModelStore().also { stores += it }, viewModelFactory { initializer { make() } })
            .get(DrawerViewModel::class).also { created += it }

    /** A drawer on apofis-a that is given the index's Others over [online]. */
    private fun withOthers(online: Flow<Boolean> = flowOf(true)) = drawer {
        DrawerViewModel(
            connected, lastChat = "apofis-a", onSelected = { saved += it }, now = { now }, zone = { ZoneOffset.UTC },
            others = idx.shown(online), fallbackTitle = { "Conversation" },
        )
    }

    /** The drawer's own refresh: the very job its opening starts, joined off the scheduler, which runs meanwhile; then all it caused settled. */
    private suspend fun TestScope.refresh(vm: DrawerViewModel) {
        val sent = requests.size
        val previous = vm.refreshJob
        vm.onOpen()
        val job = vm.refreshJob
        assertTrue("setup: the drawer's refresh did not start", job != null && job !== previous)
        val started = checkNotNull(job)
        withContext(Dispatchers.Default) { withTimeout(60_000) { started.join() } }
        assertTrue(
            "setup: the drawer's refresh did not succeed",
            vm.refreshJob === started && started.isCompleted && !started.isCancelled && !vm.refreshFailed.value,
        )
        advanceUntilIdle()
        assertEquals("setup: the drawer's refresh made other requests", listOf(L0), requests.drop(sent))
    }

    /** The repository's own refresh, no drawer asking for it; then all it caused settled. */
    private suspend fun TestScope.refreshDirectly() {
        val sent = requests.size
        connected.repo.refreshSessions()
        advanceUntilIdle()
        assertEquals("setup: the direct refresh made other requests", listOf(L0), requests.drop(sent))
    }

    /** Own apofis-a seeded, then a drawer given the index's Others over [online], its first refresh settled. */
    private suspend fun TestScope.openDrawer(online: Flow<Boolean> = flowOf(true)): DrawerViewModel {
        seedOwn()
        listBoth()
        val vm = withOthers(online)
        advanceUntilIdle()
        refresh(vm)
        return vm
    }

    // ---- what they show

    private val current = otherKey("tip-f") to "Backup notes"
    private val archived = otherKey("pa_1") to "Old router notes"

    private fun List<DrawerRow>.others() = filterIsInstance<DrawerRow.Other>().map { it.ref.key to it.title }

    private fun List<DrawerRow>.chats() = filterIsInstance<DrawerRow.Chat>()

    /** The own rows of the groups and of Archived. */
    private fun own(vm: DrawerViewModel) = vm.rows.value.chats() to vm.archivedRows.value.chats()

    private fun noOther(vm: DrawerViewModel) = vm.rows.value.others().isEmpty() && vm.archivedRows.value.others().isEmpty()

    /** Each Other in its own projection, neither in the other one; apofis-a listed and selected, and alone in what was stored. */
    private fun assertShown(vm: DrawerViewModel, phase: String = "setup: ") {
        assertEquals("${phase}the groups do not hold the current Other alone", listOf(current), vm.rows.value.others())
        assertEquals("${phase}Archived does not hold the archived Other alone", listOf(archived), vm.archivedRows.value.others())
        assertEquals(
            "${phase}the own chat is not the one listed and selected",
            listOf(DrawerRow.Chat("apofis-a", "Garden plans", selected = true, running = false, needsInput = false)),
            vm.rows.value.chats(),
        )
        assertEquals("${phase}the own chat is not selected", "apofis-a", vm.selected.value)
        assertTrue("${phase}the stored selections are none or not own", saved.isNotEmpty() && saved.all { it == "apofis-a" })
    }

    @Test
    fun othersAreShownForDisplayOnly() = graphTest {
        val vm = openDrawer()
        assertShown(vm, phase = "")
        val other = vm.archivedRows.value.filterIsInstance<DrawerRow.Other>().single()
        val sessions = db.sessionDao()
        val seed = checkNotNull(sessions.get("apofis-a")).copy(archived = true, startedAt = 1_799_993_000.0)
        val newer = DrawerRow.Chat("apofis-b", "Trees", selected = false, running = false, needsInput = false)
        val older = DrawerRow.Chat("apofis-c", "Paths", selected = false, running = false, needsInput = false)
        sessions.upsert(seed.copy(key = older.key, currentId = older.key, title = older.title, lastActiveAt = 1_799_994_500.0))
        advanceUntilIdle()
        sessions.upsert(seed.copy(key = newer.key, currentId = newer.key, title = newer.title, lastActiveAt = 1_799_996_000.0))
        advanceUntilIdle()
        assertEquals("the own archive changed with an Other", listOf(newer, older), vm.archived.value)
        assertTrue("Archived did not merge the three rows by activity", vm.archivedRows.value == listOf(newer, other, older))
    }

    @Test
    fun noOtherWhileOffline() = graphTest {
        val online = MutableStateFlow(true)
        val vm = openDrawer(online)
        assertShown(vm)
        val own = own(vm)
        online.value = false
        advanceUntilIdle()
        assertTrue("an Other was offered offline", noOther(vm))
        assertEquals("a loss changed the own rows", own, own(vm))
        online.value = true
        advanceUntilIdle()
        assertTrue("a reconnect restored Others without a refresh", noOther(vm))
        assertEquals("a reconnect changed the own rows", own, own(vm))
        refreshDirectly()
        assertTrue(
            "a fresh refresh after a reconnect offered nothing",
            vm.rows.value.others() == listOf(current) && vm.archivedRows.value.others() == listOf(archived),
        )
        assertEquals("a fresh refresh changed the own rows", own, own(vm))
    }

    @Test
    fun aFailedRefreshRemovesTheOthers() = graphTest {
        val vm = openDrawer()
        assertShown(vm)
        val own = own(vm)
        val refused = AtomicInteger()
        routes[L0] = {
            refused.incrementAndGet()
            serverError()
        }
        val sent = requests.size
        val r = runCatching { connected.repo.refreshSessions() }
        assertTrue("setup: the second refresh sent no listing request", requests.drop(sent) == listOf(L0) && refused.get() == 1)
        val error = r.exceptionOrNull()
        assertTrue("setup: the second refresh did not fail with 500", error is ApiError.Http && error.status == 500)
        advanceUntilIdle()
        assertTrue("a failed refresh left an Other", noOther(vm))
        assertEquals("a failed refresh changed the own rows", own, own(vm))
    }

    /** The ids are ones no own row claims: this says nothing about an own row that claims another client's id. */
    @Test
    fun aStringBridgeOpensNothing() = graphTest {
        val vm = openDrawer()
        assertShown(vm)
        assertNull("setup: a prompt is open", vm.prompt.value)
        assertTrue("setup: an own row has an Other's id", db.sessionDao().get("tip-f") == null && db.sessionDao().get("pa_1") == null)
        val sent = requests.size
        val stored = saved.size
        fun assertUntouched(after: String) {
            assertNull("$after opened a prompt", vm.prompt.value)
            assertEquals("$after changed the selection", "apofis-a", vm.selected.value)
            assertEquals("$after left an action running", 0, vm.busyActions())
        }
        val bridges = listOf<Pair<String, () -> Unit>>(
            "onSelect" to { vm.onSelect("tip-f") },
            "onLongPress" to { vm.onLongPress("tip-f") },
            "onRenameRequest" to { vm.onRenameRequest("tip-f") },
            "onDeleteRequest" to { vm.onDeleteRequest("tip-f") },
            "onPin" to { vm.onPin("tip-f", true) },
            "onArchive" to { vm.onArchive("tip-f", true) },
        )
        for ((name, call) in bridges) {
            call()
            advanceUntilIdle()
            assertUntouched(name)
        }
        quiet300ms()
        advanceUntilIdle()
        assertUntouched("a quiet moment later, an Other's id")
        assertEquals("an Other's id sent a request", emptyList<String>(), requests.drop(sent))
        assertEquals("an Other's id was stored as a selection", emptyList<String>(), saved.drop(stored))
        val k = vm.onNewChat()
        advanceUntilIdle()
        val row = db.sessionDao().get(k)
        assertTrue("New chat opened an Other", k !in listOf("tip-f", "pa_1", "apofis-a") && row != null && !row.existsOnServer && vm.selected.value == k)
    }

    @Test
    fun aReadOnlyChatIsArchivedAndUnarchived() = graphTest {
        val vm = openDrawer()
        val sent = CopyOnWriteArrayList<String>()
        routes["PATCH /api/sessions/tip-f"] = { r ->
            sent += r.body!!.utf8()
            jsonResponse(envelope(listRow("tip-f")))
        }
        suspend fun ended() {
            while (true) {
                advanceUntilIdle()
                if (vm.busyActions() == 0) return
                withContext(Dispatchers.Default) { delay(5) } // the request runs off the scheduler
            }
        }
        vm.onOtherLongPress(vm.rows.value.filterIsInstance<DrawerRow.Other>().single().ref)
        advanceUntilIdle()
        val sheet = checkNotNull(vm.prompt.value) { "the read-only row opened no sheet" }
        assertEquals("the sheet names another chat or state", "Backup notes" to false, sheet.title to sheet.archived)
        vm.archive(sheet.token, true)
        ended()
        assertNull("the sheet stayed open", vm.prompt.value)
        assertEquals("the archived chat is still listed", emptyList<Any>(), vm.rows.value.others())
        assertEquals("Archived lacks the archived chat", listOf(current, archived), vm.archivedRows.value.others())
        val answer = routes.getValue("PATCH /api/sessions/tip-f")
        routes["PATCH /api/sessions/tip-f"] = { MockResponse.Builder().code(404).body("<h1>404</h1>").build() } // a proxy's
        vm.onArchiveOther(vm.archivedRows.value.filterIsInstance<DrawerRow.Other>().first().ref, false)
        ended()
        assertEquals("the failure does not show", ActionError.FAILED, vm.prompt.value?.error)
        vm.dismiss(vm.prompt.value!!.token)
        routes[L0] = { jsonResponse(page(listOf(listRow("apofis-a", source = "api_server", title = "Garden plans", messages = 2)))) }
        refreshDirectly()
        assertEquals("a proxy's 404 lost the archived chat", listOf(current), vm.archivedRows.value.others())
        routes["PATCH /api/sessions/tip-f"] = answer
        listBoth()
        refreshDirectly()
        vm.onArchiveOther(vm.rows.value.filterIsInstance<DrawerRow.Other>().single().ref, true)
        ended()
        vm.onArchiveOther(vm.archivedRows.value.filterIsInstance<DrawerRow.Other>().first().ref, false)
        ended()
        assertEquals("the chat did not come back", listOf(current) to listOf(archived), vm.rows.value.others() to vm.archivedRows.value.others())
        assertEquals("another change was sent", listOf(true, true, false).map { """{"archived":$it}""" }, sent)
    }

    @Test
    fun theOwnRowOpensItsPrompt() = graphTest {
        val vm = openDrawer()
        assertShown(vm)
        assertNull("setup: a prompt is open", vm.prompt.value)
        vm.onLongPress("apofis-a")
        advanceUntilIdle()
        assertEquals("the own row did not open its actions", PromptKind.ACTIONS to "apofis-a", vm.prompt.value?.let { it.kind to it.key })
    }

    @Test
    fun theProductionDrawerShowsCurrentAndArchivedOthers() = graphTest {
        listBoth()
        refreshDirectly()
        val held = idx.shown(flowOf(true)).first()
        assertEquals("setup: the index does not hold both Others", mapOf(current.first to false, archived.first to true), held.associate { it.ref.key to it.archived })
        val vm = drawer { productionDrawer(connected, null, {}, flowOf(true), { "Conversation" }) }
        advanceUntilIdle()
        assertTrue("setup: the production drawer does not list the own chat", vm.rows.value.chats().any { it.key == "apofis-a" })
        assertTrue("the open switch did not list the current Other", vm.rows.value.filterIsInstance<DrawerRow.Other>().any { it.ref.key == otherKey("tip-f") })
        assertFalse("an archived Other is in the groups", vm.rows.value.filterIsInstance<DrawerRow.Other>().any { it.ref.key == otherKey("pa_1") })
        assertTrue("the open switch did not list the archived Other in Archived", vm.archivedRows.value.filterIsInstance<DrawerRow.Other>().any { it.ref.key == otherKey("pa_1") })
        assertTrue("the open drawer has no transient search", vm.othersEnabled)
        val other = vm.archivedRows.value.filterIsInstance<DrawerRow.Other>().single()

        val sessions = db.sessionDao()
        val seed = checkNotNull(sessions.get("apofis-a")).copy(archived = true, pinned = false)
        val newer = DrawerRow.Chat("apofis-b", "Trees", selected = false, running = true, needsInput = false)
        val older = DrawerRow.Chat("apofis-tmp-c", "Paths", selected = false, running = false, needsInput = true)
        sessions.upsert(seed.copy(key = older.key, currentId = older.key, title = older.title, pinned = true, startedAt = 1_799_994_500.0, lastActiveAt = null))
        advanceUntilIdle()
        sessions.upsert(seed.copy(key = newer.key, currentId = newer.key, title = newer.title, startedAt = 1_799_993_000.0, lastActiveAt = 1_799_996_000.0))
        advanceUntilIdle()
        val runs = db.activeRunDao()
        runs.upsert(ActiveRunEntity("run-b", newer.key, null, "running", now))
        runs.upsert(ActiveRunEntity("run-c", older.key, null, "waiting_for_approval", now))
        advanceUntilIdle()
        assertEquals("the own archive lost its order or run marks", listOf(newer, older), vm.archived.value)
        assertTrue("Archived changed the own order or run marks", vm.archivedRows.value == listOf(newer, other, older))

        runs.delete("run-c")
        vm.onSelect(older.key)
        advanceUntilIdle()
        assertEquals("setup: the temporary chat did not open", older.key, vm.selected.value)
        val before = listOf(newer, older.copy(needsInput = false))
        assertEquals("setup: the open chat left the own archive", before, vm.archived.value)
        assertEquals("setup: the open chat left Archived", listOf(newer, other, older.copy(needsInput = false)), vm.archivedRows.value)
        // The leave is registered before fill and its deletion cannot start until fill returns.
        val next = vm.openFreshChatIf(older.key, { true }) {
            withCleanup({
                advanceUntilIdle()
                assertTrue("setup: the leaving chat is gone from storage", sessions.get(older.key)?.archived == true)
                assertEquals("setup: the leave did not change the own archive", listOf(newer), vm.archived.value)
                assertTrue("Archived still lists the leaving chat", vm.archivedRows.value == listOf(newer, other))
            }) { sessions.deleteRow(older.key) }
        }
        assertTrue("setup: no fresh chat opened", next != null && vm.selected.value == next)
        advanceUntilIdle()
    }

    @Test
    fun ownRowsAreTheSameWithAndWithoutOthers() = graphTest {
        seedOwn()
        val blank = connected.repo.createLocalSession()
        listBoth()
        val withOthers = withOthers()
        val without = drawer { DrawerViewModel(connected, lastChat = "apofis-a", now = { now }, zone = { ZoneOffset.UTC }) }
        advanceUntilIdle()
        refresh(withOthers)
        assertTrue("setup: the blank is gone or selected", db.sessionDao().get(blank) != null && withOthers.selected.value != blank && without.selected.value != blank)
        assertTrue("the Others are missing", current in withOthers.rows.value.others())
        val common = without.rows.value.chats()
        assertEquals("Others changed the own rows", common, withOthers.rows.value.chats())
        assertTrue("the common own rows lack the own chat or hold the blank", common.any { it.key == "apofis-a" } && common.none { it.key == blank })
        assertEquals("a drawer left the own chat", listOf("apofis-a", "apofis-a"), listOf(withOthers.selected.value, without.selected.value))
        assertTrue("the drawer without Others shows one", noOther(without))
    }

    // ---- the switch, in the sources

    /** Every production source by its path from the module, its comments removed: a comment may name what it explains. */
    private fun production(): Map<String, String> = File("src/main").walk().filter { it.isFile && it.extension == "kt" }
        .associate { it.invariantSeparatorsPath to it.readText().replace(Regex("/\\*[\\s\\S]*?\\*/"), " ").replace(Regex("//[^\n]*"), "") }

    /** These spellings only: the switch has one declaration and one reader, and the reader page opens only on a confirmed tap. */
    @Test
    fun theSwitchHasOneReader() {
        val sources = production()
        val drawer = "src/main/kotlin/pl/rycerz/apofis/ui/drawer/DrawerViewModel.kt"
        val nav = "src/main/kotlin/pl/rycerz/apofis/ui/AppNav.kt"
        fun countsOf(pattern: Regex) = sources.mapValues { (_, code) -> pattern.findAll(code).count() }.filterValues { it > 0 }
        fun literal(text: String) = Regex(Regex.escape(text))
        assertEquals("the switch is named outside its declaration and its one condition", mapOf(drawer to 2), countsOf(Regex("\\bOTHERS_SHOWN\\b")))
        assertEquals("the switch is not declared once", mapOf(drawer to 1), countsOf(literal("internal const val OTHERS_SHOWN = ")))
        assertEquals("the switch is not read by one condition", mapOf(drawer to 1), countsOf(literal("if (OTHERS_SHOWN) {")))
        assertEquals("a drawer is built outside the production drawer", mapOf(drawer to 3), countsOf(Regex("\\bDrawerViewModel\\(")))
        assertEquals("the tap on an Other row has another use", mapOf(nav to 3), countsOf(Regex("\\bopenOther\\b")))
        assertEquals("the reader is not opened in one place", mapOf(nav to 1), countsOf(literal("reader.open(")))
        assertEquals("the reader's open is handed on", emptyMap<String, Int>(), countsOf(literal("reader::open")))
        val code = sources.getValue(nav)
        val branch = "if (conn.others.admission.confirm(ref, ref.lease)) reader.open(ref)"
        val tap = "val openOther: (OtherRef) -> Unit = { ref -> scope.launch { $branch } }"
        val argument = "onOpenOther = openOther"
        val inArchived = code.substringAfter("ArchivedScreen(archived, ", "").substringBefore("\n")
        val inPanel = code.substringAfter(" DrawerContent(\n", "").substringBefore("onOpening = ")
        val factory = code.substringAfter("internal fun drawerOf(", "").substringAfter("productionDrawer(", "").substringBefore("\n")
        assertTrue("the drawer lost the search mode", literal("transientSearch = drawer.othersEnabled,").findAll(inPanel).count() == 1)
        assertTrue(
            "the drawer lost connectivity or the localized fallback",
            literal(", container.online, { app.getString(R.string.chat_conversation) }, now)").findAll(factory).count() == 1,
        )
        assertTrue(
            "the reader opens without a current decision",
            countsOf(literal(branch)) == mapOf(nav to 1) && countsOf(literal(tap)) == mapOf(nav to 1) && countsOf(literal(argument)) == mapOf(nav to 2) &&
                literal(argument).findAll(inArchived).count() == 1 && literal(argument).findAll(inPanel).count() == 1,
        )
    }
}
