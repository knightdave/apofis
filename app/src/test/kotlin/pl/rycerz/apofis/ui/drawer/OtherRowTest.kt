package pl.rycerz.apofis.ui.drawer

import android.content.Context
import android.os.Bundle
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToKeyAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.v2.createComposeRule as createQueuedComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.time.ZoneOffset
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.apofis.Connected
import pl.rycerz.apofis.api.HermesApi
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.SessionEntity
import pl.rycerz.apofis.run.RunFollower
import pl.rycerz.apofis.settings.Credentials
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.sync.ChatRepository
import pl.rycerz.apofis.sync.L0
import pl.rycerz.apofis.sync.OtherIndex
import pl.rycerz.apofis.sync.OtherLease
import pl.rycerz.apofis.sync.OtherRef
import pl.rycerz.apofis.sync.SendQueue
import pl.rycerz.apofis.sync.jsonResponse
import pl.rycerz.apofis.sync.listRow
import pl.rycerz.apofis.sync.otherKey
import pl.rycerz.apofis.sync.page
import pl.rycerz.apofis.sync.serverError
import pl.rycerz.apofis.sync.withCleanup
import pl.rycerz.apofis.ui.theme.ApofisTheme

/** Another client's chat as a row of the drawer and of Archived: Open and the mark alone, a key of its own, nothing of it saved. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class OtherRowTest {
    @get:Rule(order = 0)
    val rule: ComposeContentTestRule =
        createQueuedComposeRule(ComposeUiTestConfig(StandardTestDispatcher(TestCoroutineScheduler()), testTimeout = Duration.INFINITE))

    /** A wait bounded at 10 s of real time on the test thread, which is Android's main thread: its paused looper is pumped at each look. */
    private fun waitPumped(message: String, condition: () -> Boolean) {
        val start = System.nanoTime()
        fun checkTime() {
            if (System.nanoTime() - start >= 10_000_000_000L) throw AssertionError(message)
        }
        try {
            rule.waitUntil(10_000L) {
                checkTime()
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                checkTime()
                val ready = condition()
                checkTime()
                ready
            }
        } catch (e: ComposeTimeoutException) {
            throw AssertionError(message, e)
        }
    }

    /** Every own action the rows asked for, with any Boolean argument and the key, in order. */
    private class RecordingActions : DrawerActions {
        val calls = ArrayList<String>()

        override fun onSelect(key: String) {
            calls += "onSelect $key"
        }

        override fun onLongPress(key: String) {
            calls += "onLongPress $key"
        }

        override fun onRenameRequest(key: String) {
            calls += "onRenameRequest $key"
        }

        override fun onPin(key: String, pinned: Boolean) {
            calls += "onPin $pinned $key"
        }

        override fun onArchive(key: String, archived: Boolean) {
            calls += "onArchive $archived $key"
        }

        override fun onDeleteRequest(key: String) {
            calls += "onDeleteRequest $key"
        }

        override fun onOtherLongPress(ref: OtherRef) {
            calls += "onOtherLongPress ${ref.key}"
        }

        override fun onArchiveOther(ref: OtherRef, archived: Boolean) {
            calls += "onArchiveOther $archived ${ref.key}"
        }
    }

    private fun ref(id: String) = OtherRef(id, OtherLease(Any()), otherKey(id))

    private fun chat(key: String, title: String = "Chat $key") = DrawerRow.Chat(key, title, selected = false, running = false, needsInput = false)

    /** [content] in the app's theme; with [registry], under that parent of its saved state. */
    private fun show(registry: SaveableStateRegistry?, content: @Composable () -> Unit) {
        rule.setContent {
            ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
                if (registry == null) content() else CompositionLocalProvider(LocalSaveableStateRegistry provides registry, content = content)
            }
        }
        rule.waitForIdle()
    }

    private fun showDrawer(
        rows: List<DrawerRow>,
        actions: DrawerActions = RecordingActions(),
        registry: SaveableStateRegistry? = null,
        hasArchived: Boolean = false,
        transientSearch: Boolean = false,
        onOpenOther: (OtherRef) -> Unit = {},
    ) = show(registry) {
        DrawerContent(
            rows, "", false, hasArchived, actions,
            onQuery = {}, onNewChat = {}, onArchived = {}, onSettings = {}, onOpenOther = onOpenOther, transientSearch = transientSearch,
        )
    }

    private fun showArchived(
        chats: List<DrawerRow>,
        actions: DrawerActions = RecordingActions(),
        registry: SaveableStateRegistry? = null,
        onOpenOther: (OtherRef) -> Unit = {},
    ) = show(registry) { ArchivedScreen(chats, actions, onBack = {}, onOpenOther = onOpenOther) }

    // ---- what a row offers

    /** The row "Backup notes" reads its title and the mark on one node, one click opens exactly [ref], and beside that it offers [label] alone. */
    private fun assertReadOnly(ref: OtherRef, actions: RecordingActions, opened: List<OtherRef>, label: String, archived: Boolean) {
        val node = rule.onNode(hasText("Backup notes", substring = true) and hasClickAction()).fetchSemanticsNode()
        assertEquals("an Other row does not read its title alone", listOf("Backup notes"), node.config[SemanticsProperties.Text].map { it.text })
        assertEquals("an Other row lacks the mark", listOf("Read only"), node.config.getOrNull(SemanticsProperties.ContentDescription))
        rule.onNode(hasText("Backup notes", substring = true) and hasClickAction()).performClick()
        rule.waitForIdle()
        assertTrue("the Other row did not open exactly its ref", opened.size == 1 && opened.single() === ref)
        assertTrue("an Other row called a drawer action", actions.calls.isEmpty())
        val custom = node.config[SemanticsActions.CustomActions]
        assertEquals("an Other row offers something else", listOf(label), custom.map { it.label })
        rule.runOnUiThread {
            node.config[SemanticsActions.OnLongClick].action!!()
            custom.single().action()
        }
        assertEquals("an Other row called the wrong action", listOf("onOtherLongPress ${ref.key}", "onArchiveOther $archived ${ref.key}"), actions.calls)
    }

    /** The own row "Garden plans" of [key] keeps its long press and the actions [labels], which call [names] with its own key. */
    private fun assertOwnActions(key: String, actions: RecordingActions, labels: List<String>, names: List<String>) {
        val node = rule.onNode(hasText("Garden plans") and hasClickAction()).fetchSemanticsNode()
        assertTrue("an own row lost its long press", SemanticsActions.OnLongClick in node.config)
        val custom = node.config[SemanticsActions.CustomActions]
        assertEquals("an own row's actions changed", labels, custom.map { it.label })
        rule.runOnUiThread {
            node.config[SemanticsActions.OnLongClick].action!!()
            custom.forEach { it.action() }
        }
        assertEquals("an own row called the wrong action or arguments", (listOf("onLongPress") + names).map { "$it $key" }, actions.calls)
    }

    @Test
    fun anOtherRowHasTheMarkAndOffersArchiveAlone() {
        val ref = ref("tip-f")
        val actions = RecordingActions()
        val opened = ArrayList<OtherRef>()
        showDrawer(listOf(DrawerRow.Header(GroupLabel.Today), chat("apofis-o", "Garden plans"), DrawerRow.Other(ref, "Backup notes")), actions) { opened += it }
        assertReadOnly(ref, actions, opened, "Archive", archived = true)
    }

    @Test
    fun theOwnRowKeepsItsActions() {
        val actions = RecordingActions()
        showDrawer(listOf(DrawerRow.Header(GroupLabel.Today), chat("apofis-o", "Garden plans"), DrawerRow.Other(ref("tip-f"), "Backup notes")), actions)
        assertOwnActions("apofis-o", actions, listOf("Rename", "Pin", "Archive", "Delete"), listOf("onRenameRequest", "onPin true", "onArchive true", "onDeleteRequest"))
    }

    @Test
    fun anArchivedOtherOffersUnarchiveAlone() {
        val ref = ref("pa_1")
        val actions = RecordingActions()
        val opened = ArrayList<OtherRef>()
        showArchived(listOf(chat("apofis-r", "Garden plans"), DrawerRow.Other(ref, "Backup notes")), actions) { opened += it }
        assertReadOnly(ref, actions, opened, "Unarchive", archived = false)
    }

    @Test
    fun anArchivedOwnRowKeepsTwoActions() {
        val actions = RecordingActions()
        showArchived(listOf(chat("apofis-r", "Garden plans"), DrawerRow.Other(ref("pa_1"), "Backup notes")), actions)
        assertOwnActions("apofis-r", actions, listOf("Unarchive", "Delete"), listOf("onArchive false", "onDeleteRequest"))
    }

    /** An untitled Other and its mark, on one node, in Polish. */
    @Test
    @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun anOtherRowReadsInPolish() {
        showDrawer(listOf(DrawerRow.Header(GroupLabel.Today), DrawerRow.Other(ref("tip-h"), "")))
        val node = rule.onNode(hasText("Rozmowa") and hasClickAction()).fetchSemanticsNode()
        assertEquals("an untitled Other row does not read in Polish", listOf("Rozmowa"), node.config[SemanticsProperties.Text].map { it.text })
        assertEquals("an untitled Other row's mark does not read in Polish", listOf("Tylko do odczytu"), node.config.getOrNull(SemanticsProperties.ContentDescription))
    }

    /** Two long titles that differ in their fourth letter and an untitled row, in Polish at double size, as wide as a panel row of a 320 dp screen. */
    @Test
    @Config(qualifiers = "pl-w320dp-h760dp-xhdpi", fontScale = 2f)
    fun longTitlesKeepFourLettersBesideTheLock() {
        val titles = listOf(
            "Plan for the long weekend: garden beds, compost, seedlings and the watering rota",
            "Plat for the long weekend: garden beds, compost, seedlings and the watering rota",
            "",
        )
        show(null) {
            Column(Modifier.width(208.dp)) { // the panel is three quarters of 320 dp, its rows 16 dp in from each side
                titles.forEachIndexed { i, title -> OtherRow(DrawerRow.Other(ref("tip-$i"), title), {}, {}, emptyList()) }
            }
        }
        for (title in titles.map { it.ifEmpty { "Rozmowa" } }) {
            val text = rule.onNode(hasText(title) and SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult), useUnmergedTree = true).fetchSemanticsNode()
            val layout = ArrayList<TextLayoutResult>().also { text.config[SemanticsActions.GetTextLayoutResult].action!!(it) }.single()
            assertTrue("the row of \"$title\" shows fewer than its first four letters", layout.getLineEnd(0, visibleEnd = true) >= 4)
            val row = rule.onNode(hasText(title) and hasClickAction()).fetchSemanticsNode()
            assertEquals("the row of \"$title\" does not read its whole title", listOf(title), row.config[SemanticsProperties.Text].map { it.text })
            assertEquals("the row of \"$title\" does not read the mark", listOf("Tylko do odczytu"), row.config.getOrNull(SemanticsProperties.ContentDescription))
            val lock = rule.onNode(hasContentDescription("Tylko do odczytu") and hasAnySibling(hasText(title)), useUnmergedTree = true).assertIsDisplayed().getBoundsInRoot()
            assertTrue("the lock beside \"$title\" is cut", lock.right - lock.left >= 16.dp && lock.bottom - lock.top >= 16.dp)
        }
    }

    // ---- the keys

    /** Rows whose bare keys, labels and ids repeat each other and the archive shortcut's key. */
    private val colliding: List<DrawerRow> = listOf(
        DrawerRow.Header(GroupLabel.Pinned), chat("Pinned"), DrawerRow.Header(GroupLabel.Today), chat("Today"), chat("header:Today"),
        chat("archived"), chat("other:x"), DrawerRow.Other(ref("x"), "X"), DrawerRow.Other(ref("apofis-o"), "Same id"),
    )

    @Test
    fun drawerRowKeysAreDistinct() {
        val keys = colliding.map(::drawerKey)
        assertTrue("two drawer rows share a key", keys.distinct().size == colliding.size)
        assertTrue("a row key equals the archive shortcut's", "archived" !in keys)
        assertEquals(
            "a row key left its kind's namespace",
            listOf("header:Pinned", "chat:Pinned", "header:Today", "chat:Today", "chat:header:Today", "chat:archived", "chat:other:x", otherKey("x"), otherKey("apofis-o")),
            keys,
        )
    }

    private fun assertEveryRowExists() {
        for (title in listOf("Chat Pinned", "Chat Today", "Chat header:Today", "Chat archived", "Chat other:x", "X", "Same id", "Archived")) {
            rule.onNode(hasText(title) and hasClickAction()).assertExists()
        }
    }

    /** The lazy list throws on a repeated key; only [drawerRowKeysAreDistinct] shows that none repeats. */
    @Test
    fun keysNeverCollideInTheLazyList() {
        showDrawer(colliding, hasArchived = true)
        assertEquals("setup: the lazy layout was not used", 1, rule.onAllNodes(hasScrollToKeyAction()).fetchSemanticsNodes().size)
        assertEveryRowExists()
    }

    @Test
    @Config(qualifiers = "w360dp-h240dp-xhdpi", fontScale = 2f)
    fun keysNeverCollideInTheShortLayout() {
        showDrawer(colliding, hasArchived = true)
        assertEquals("setup: the short layout was not used", 0, rule.onAllNodes(hasScrollToKeyAction()).fetchSemanticsNodes().size)
        assertEveryRowExists()
    }

    // ---- a row that arrives above the others

    /** Archived at the top of forty rows, about three times what it shows at once, shows the row that arrives there. */
    @Test
    fun rowsThatArriveAboveTheTopOfArchivedAreShown() {
        val older = (1..40).map { chat("apofis-r$it", "Archived chat $it") }
        var chats by mutableStateOf<List<DrawerRow>>(older)
        fun shown(title: String) = rule.onNode(hasText(title) and hasClickAction()).isDisplayed()
        show(null) { ArchivedScreen(chats, RecordingActions(), onBack = {}) }
        assertTrue("setup: Archived is not at the top of a list longer than itself", shown("Archived chat 1") && !shown("Archived chat 40"))
        rule.runOnUiThread { chats = listOf(chat("apofis-new", "New archived chat")) + older }
        rule.waitForIdle()
        assertTrue("the new row is out of view above the top of Archived", shown("New archived chat"))
    }

    // ---- the saved state

    /**
     * Every text of a saved structure: the contents of its maps, iterables, arrays and bundles at any depth, and what any other
     * value prints as. With [keys], the maps' and bundles' keys too.
     */
    @Suppress("DEPRECATION") // Bundle.get: a saved value can be of any type
    private fun textsIn(value: Any?, keys: Boolean = true): List<String> {
        if (value == null) return emptyList()
        fun entry(key: Any?, held: Any?): List<String> = (if (keys) textsIn(key) else emptyList<String>()) + textsIn(held, keys)
        return when {
            value is Bundle -> value.keySet().flatMap { entry(it, value.get(it)) }
            value is Map<*, *> -> value.entries.flatMap { entry(it.key, it.value) }
            value is Iterable<*> -> value.flatMap { textsIn(it, keys) }
            value.javaClass.isArray -> (0 until java.lang.reflect.Array.getLength(value)).flatMap { textsIn(java.lang.reflect.Array.get(value, it), keys) }
            else -> listOf(value.toString())
        }
    }

    private fun registry() = SaveableStateRegistry(null) { true }

    /** Types [title] into the drawer's one editable field, which must hold it before anything is saved. */
    private fun search(title: String) {
        val field = rule.onNode(hasSetTextAction())
        field.performTextInput(title)
        rule.waitForIdle()
        assertEquals("setup: the search does not hold the typed title", title, field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
    }

    @Test
    fun anOtherSearchIsNeverSaved() {
        val registry = registry()
        showDrawer(listOf(DrawerRow.Header(GroupLabel.Today), DrawerRow.Other(ref("tip-f"), "Backup notes")), registry = registry, transientSearch = true)
        search("Backup notes")
        val saved = rule.runOnIdle { registry.performSave() }
        assertTrue("an Other search was saved", textsIn(saved).none { "Backup notes" in it || "other:" in it })
    }

    /** The same probe finds the search a closed drawer saves, in a value and not merely in a key. */
    @Test
    fun theClosedDrawerStillSavesItsSearch() {
        val registry = registry()
        showDrawer(listOf(DrawerRow.Header(GroupLabel.Today), chat("apofis-o", "Garden plans")), registry = registry)
        search("Garden plans")
        val saved = rule.runOnIdle { registry.performSave() }
        assertTrue("the probe saw no saved search", textsIn(saved, keys = false).any { "Garden plans" in it })
    }

    @Test
    fun archivedScrolledToAnOtherSavesNothingOfIt() {
        val registry = registry()
        val ref = ref("tip-f")
        showArchived((1..30).map { n -> chat("apofis-r$n", "Archived chat $n") } + DrawerRow.Other(ref, "Backup notes"), registry = registry)
        rule.onNode(hasScrollToKeyAction()).performScrollToKey(ref.key)
        rule.waitForIdle()
        rule.onNode(markedRow).assertIsDisplayed()
        val saved = rule.runOnIdle { registry.performSave() }
        assertTrue("Archived saved an Other", textsIn(saved).none { "Backup notes" in it || "other:" in it })
    }

    /** The row of the Other "Backup notes": its mark tells it from a search field that holds the same text. */
    private val markedRow = hasText("Backup notes") and hasContentDescription("Read only") and hasClickAction()

    /** False once a test takes its content down, while its graph ends. */
    private var mounted by mutableStateOf(true)

    @Test
    fun anOpenProductionShapedDrawerSavesNoOther() {
        val graph = DrawerGraph()
        withCleanup({
            val vm = graph.openDrawer()
            val registry = registry()
            show(registry) {
                if (mounted) {
                    val rows by vm.rows.collectAsState()
                    val query by vm.query.collectAsState()
                    DrawerContent(
                        rows, query, false, hasArchived = false, actions = vm,
                        onQuery = vm::onQuery, onNewChat = {}, onArchived = {}, onSettings = {}, transientSearch = vm.othersEnabled,
                    )
                }
            }
            rule.onNode(markedRow).assertIsDisplayed()
            search("Backup notes")
            waitPumped("setup: the search did not reach the drawer") { vm.query.value == "Backup notes" }
            rule.waitForIdle()
            assertTrue("setup: the open drawer has no transient search", vm.othersEnabled)
            rule.onNode(markedRow).assertIsDisplayed()
            val saved = rule.runOnIdle { registry.performSave() }
            assertTrue("the open drawer saved an Other", textsIn(saved).none { "Backup notes" in it || "tip-f" in it || "other:" in it })
        }) { graph.finish() }
    }

    /**
     * The real graph behind one drawer: its own server, in-memory database on Room's own executors, index and connection, the
     * connection's work in an IO scope of its own. Nothing here blocks the test thread on that work: every wait pumps it.
     */
    private inner class DrawerGraph {
        private val requests = CopyOnWriteArrayList<String>()
        private val server = MockWebServer()
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val store = ViewModelStore()
        private var database: AppDatabase? = null
        private var follower: RunFollower? = null
        private var seed: Deferred<Unit>? = null
        private var model: DrawerViewModel? = null
        private val now = 1_800_000_000_000L

        /** The server's one list: own apofis-a as the phone has it, a current Other and an archived, pinned one. */
        private val list = page(
            listOf(
                listRow("apofis-a", source = "api_server", title = "Garden plans", messages = 2, lastActive = 1_799_999_000.0, startedAt = 1_799_998_000.0),
                listRow("tip-f", title = "Backup notes", messages = 3, lastActive = 1_799_997_000.0, startedAt = 1_799_996_000.0),
                listRow("pa_1", title = "Old router notes", messages = 4, pinned = true, archived = true, lastActive = 1_799_995_000.0, startedAt = 1_799_994_000.0),
            ),
        )

        private suspend fun addSession(key: String, title: String) = checkNotNull(database).sessionDao().upsert(
            SessionEntity(
                key = key, currentId = key, lineageIds = "", title = title, pinned = false, archived = false, startedAt = 1_799_998_000.0,
                lastActiveAt = 1_799_999_000.0, messageCount = 2, preview = "p", stale = false, existsOnServer = true,
            ),
        )

        /** A drawer given the index's Others over own apofis-a, its one refresh complete and the current Other listed. */
        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        fun openDrawer(): DrawerViewModel {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val target = "${request.method} ${request.target}"
                    requests += target
                    return if (target == L0) jsonResponse(list) else serverError()
                }
            }
            server.start()
            val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).allowMainThreadQueries().build()
            database = db
            val idx = OtherIndex(db)
            val credentials = Credentials(server.url("/").toString(), "secret-key")
            val api = HermesApi(credentials.baseUrl, credentials.apiKey)
            lateinit var f: RunFollower
            val queue = SendQueue(api, db, { s, r -> f.onRunStarted(s, r) }, { now })
            val open = AtomicBoolean(true)
            val repo = ChatRepository(api, db, { now }, queue, active = open::get, others = idx)
            f = RunFollower(api, db, repo, scope, delayMs = { delay(minOf(it, 20L)) })
            follower = f
            val connected = Connected(credentials, api, db, repo, queue, f, open, scope, others = idx)
            val seed = scope.async { addSession("apofis-a", "Garden plans") }
            this.seed = seed
            waitPumped("setup: the own seed did not finish") { seed.isCompleted }
            seed.getCompleted()
            val vm = rule.runOnUiThread {
                ViewModelProvider.create(
                    store,
                    viewModelFactory {
                        initializer {
                            DrawerViewModel(connected, lastChat = "apofis-a", now = { now }, zone = { ZoneOffset.UTC }, others = idx.shown(flowOf(true)), fallbackTitle = { "Conversation" })
                        }
                    },
                ).get(DrawerViewModel::class)
            }
            model = vm
            val previous = vm.refreshJob
            rule.runOnUiThread { vm.onOpen() }
            val job = vm.refreshJob
            assertTrue("setup: the open drawer refresh did not start", job != null && job !== previous)
            val started = checkNotNull(job)
            val message = "setup: the open drawer did not list the Other"
            fun listed() = vm.rows.value.any {
                it is DrawerRow.Other && it.ref.key == otherKey("tip-f") && it.title == "Backup notes"
            }
            waitPumped(message) {
                started.isCompleted && (started.isCancelled || vm.refreshFailed.value || listed())
            }
            assertTrue(
                message,
                vm.refreshJob === started && started.isCompleted && !started.isCancelled &&
                    !vm.refreshFailed.value && listed(),
            )
            assertEquals("setup: the open drawer made other requests", listOf(L0), requests.toList())
            return vm
        }

        /**
         * Ends the graph from any point of its setup: the content unmounted, the drawer, its refresh and the seed cancelled and seen
         * complete, then the connection's scope, then the database and the server closed. Every step runs, also after one failed;
         * the first failure is thrown with the later ones suppressed behind it. A database some user of which did not finish stays
         * open.
         */
        fun finish() {
            val failures = ArrayList<Throwable>()
            fun step(action: () -> Unit) {
                try {
                    action()
                } catch (t: Throwable) {
                    failures += t
                }
            }
            step {
                rule.runOnUiThread { mounted = false }
                rule.waitForIdle()
            }
            val jobs: List<Job> = listOfNotNull(model?.viewModelScope?.coroutineContext?.job, model?.refreshJob, seed)
            val graphJob = scope.coroutineContext.job
            step { seed?.cancel() }
            step { rule.runOnUiThread { store.clear() } }
            step { follower?.pauseAll() }
            step { graphJob.cancel() }
            step { waitPumped("setup: drawer work did not finish") { jobs.all { it.isCompleted } } }
            step { waitPumped("setup: graph work did not finish") { graphJob.isCompleted } }
            step {
                database?.let { db ->
                    check(jobs.all { it.isCompleted } && graphJob.isCompleted) { "setup: the database stays open, its users did not finish" }
                    val closed = CompletableFuture.runAsync { db.close() }
                    waitPumped("setup: the database did not close") { closed.isDone }
                    closed.join()
                }
            }
            step { server.close() }
            failures.firstOrNull()?.let { first ->
                failures.drop(1).forEach { first.addSuppressed(it) }
                throw first
            }
        }
    }
}
