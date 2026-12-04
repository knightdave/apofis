package xyz.rycerz.apofis.ui.drawer

import android.content.Context
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import xyz.rycerz.apofis.Connected
import xyz.rycerz.apofis.R
import xyz.rycerz.apofis.api.HermesApi
import xyz.rycerz.apofis.db.AppDatabase
import xyz.rycerz.apofis.db.SessionEntity
import xyz.rycerz.apofis.run.RunFollower
import xyz.rycerz.apofis.settings.Credentials
import xyz.rycerz.apofis.settings.ThemeMode
import xyz.rycerz.apofis.sync.ChatRepository
import xyz.rycerz.apofis.sync.SendQueue
import xyz.rycerz.apofis.ui.theme.ApofisTheme

/**
 * B2H's drawer rows (contract 10): an untouched blank draws no row and no actions beside the permanent New chat entry,
 * and a drafted blank reads as an untitled row ("New chat") with Rename, Pin, Archive and Delete beside that button. The
 * configuration and the fixture are RenameTest's: the view model runs on an unconfined Main and Room on its own executors.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // the rows settle only with native graphics, as in SessionActionsSheetTest
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class BlankRowsUiTest {
    @get:Rule
    val rule = createComposeRule()

    private lateinit var server: MockWebServer
    private lateinit var db: AppDatabase
    private lateinit var connected: Connected
    private lateinit var follower: RunFollower
    private lateinit var k: String
    private lateinit var vm: DrawerViewModel
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val requests = CopyOnWriteArrayList<RecordedRequest>()
    private val store = ViewModelStore()
    private val created = CopyOnWriteArrayList<DrawerViewModel>()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                return MockResponse.Builder().code(500).build()
            }
        }
        server.start()
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).allowMainThreadQueries().build()
        val api = HermesApi(server.url("/").toString(), "secret-key")
        lateinit var f: RunFollower
        val queue = SendQueue(api, db, { s, r -> f.onRunStarted(s, r) }, System::currentTimeMillis)
        val repo = ChatRepository(api, db, System::currentTimeMillis, queue)
        f = RunFollower(api, db, repo, scope, delayMs = { delay(minOf(it, 20L)) })
        follower = f
        connected = Connected(Credentials(server.url("/").toString(), "secret-key"), api, db, repo, queue, f, AtomicBoolean(true), scope)
        runBlocking {
            val older = System.currentTimeMillis() / 1000.0 - 60
            db.sessionDao().upsert(
                SessionEntity(
                    key = "apofis-a", currentId = "apofis-a", lineageIds = "", title = "Trip to Lisbon", pinned = false, archived = false,
                    startedAt = older, lastActiveAt = older, messageCount = 2, preview = null, stale = false, existsOnServer = true,
                ),
            )
            k = repo.createLocalSession()
        }
        vm = ViewModelProvider.create(
            store,
            viewModelFactory { initializer { DrawerViewModel(connected, lastChat = k, zone = { ZoneOffset.UTC }) } },
        ).get(DrawerViewModel::class).also { created += it }
        runBlocking {
            vm.rows.await { rows -> rows.chats().any { it.key == "apofis-a" } }
            withContext(Dispatchers.Default) { withTimeout(10_000) { vm.selected.first { it == k } } }
        }
    }

    @After
    fun tearDown() {
        val scopes = created.map { it.viewModelScope.coroutineContext.job }
        store.clear()
        runBlocking { withTimeout(60_000) { scopes.joinAll() } }
        follower.pauseAll()
        runBlocking { withTimeout(60_000) { scope.coroutineContext.job.cancelAndJoin() } }
        db.close()
        server.close()
        Dispatchers.resetMain()
    }

    private suspend fun <T> StateFlow<T>.await(condition: (T) -> Boolean): T =
        withContext(Dispatchers.Default) { withTimeout(60_000) { first(condition) } }

    private fun List<DrawerRow>.chats() = filterIsInstance<DrawerRow.Chat>()

    private fun str(id: Int) = ApplicationProvider.getApplicationContext<Context>().getString(id)

    private fun str(vararg ids: Int) = ids.map { str(it) }

    /** The real drawer over the real view model's rows. */
    private fun host() = rule.setContent {
        val rows by vm.rows.collectAsState()
        ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
            DrawerContent(rows, "", false, hasArchived = false, actions = vm, onQuery = {}, onNewChat = {}, onArchived = {}, onSettings = {})
        }
    }

    private val newChat get() = rule.onAllNodesWithText("New chat")

    private val customActions = SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions)

    private val isButton = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)

    /** Contract 10: an untouched blank has no node; the New chat entry stays a button; the titled row alone has actions. */
    @Test
    fun aPlaceholderDrawsNoRowAndNoActions() {
        host()
        newChat.assertCountEquals(1)
        newChat[0].assert(isButton)
        rule.onAllNodes(customActions).assertCountEquals(1)
        rule.onAllNodes(customActions)[0].assert(hasText("Trip to Lisbon"))
        assertEquals("the open blank is restored, only unlisted", k, vm.selected.value)
    }

    /** Contract 10: a drafted blank reads as an untitled row with its four actions beside the New chat button; cleared, it goes. */
    @Test
    fun aDraftedBlankDrawsAnUntitledRowWithItsActionsBesideTheNewAction() {
        host()
        connected.composer.edit(k, "half", connected.composer.current(k).revision)
        rule.waitUntil(10_000) { newChat.fetchSemanticsNodes().size == 2 }
        val (buttons, rows) = newChat.fetchSemanticsNodes().partition { isButton.matches(it) }
        assertEquals("one New chat node is the button", 1, buttons.size)
        assertEquals("the other is the drafted blank's row", 1, rows.size)
        assertEquals(str(R.string.drawer_rename, R.string.drawer_pin, R.string.drawer_archive, R.string.drawer_delete), rows.single().config[SemanticsActions.CustomActions].map { it.label })
        connected.composer.edit(k, "", connected.composer.current(k).revision)
        rule.waitUntil(10_000) { newChat.fetchSemanticsNodes().size == 1 }
        newChat[0].assert(isButton)
    }
}
