package pl.rycerz.apofis.ui.drawer

import android.content.Context
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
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
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.ui.theme.ApofisTheme
import pl.rycerz.apofis.Connected
import pl.rycerz.apofis.api.HermesApi
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.SessionEntity
import pl.rycerz.apofis.run.RunFollower
import pl.rycerz.apofis.settings.Credentials
import pl.rycerz.apofis.sync.ChatRepository
import pl.rycerz.apofis.sync.SendQueue
import pl.rycerz.apofis.sync.TITLE_MAX

private const val KEY = "apofis-a"
private const val FACE = "😀" // one code point, two UTF-16 units

/** The drawer's rename: counted in code points, cleaned as the server cleans, and short enough for a create suffix. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // the dialog's window settles only with native graphics, as in SessionActionsSheetTest
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class RenameTest {
    @get:Rule
    val rule = createComposeRule()

    private lateinit var server: MockWebServer
    private lateinit var db: AppDatabase
    private lateinit var connected: Connected
    private lateinit var follower: RunFollower
    private lateinit var queue: SendQueue
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val routes = ConcurrentHashMap<String, (RecordedRequest) -> MockResponse>()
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
                return routes["${request.method} ${request.target.substringBefore('?')}"]?.invoke(request) ?: MockResponse.Builder().code(500).build()
            }
        }
        server.start()
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).allowMainThreadQueries().build()
        val api = HermesApi(server.url("/").toString(), "secret-key")
        lateinit var f: RunFollower
        queue = SendQueue(api, db, { s, r -> f.onRunStarted(s, r) }, System::currentTimeMillis)
        val repo = ChatRepository(api, db, System::currentTimeMillis, queue)
        f = RunFollower(api, db, repo, scope, delayMs = { delay(minOf(it, 20L)) })
        follower = f
        connected = Connected(Credentials(server.url("/").toString(), "secret-key"), api, db, repo, queue, f, AtomicBoolean(true), scope)
        runBlocking {
            db.sessionDao().upsert(
                SessionEntity(
                    key = KEY, currentId = KEY, lineageIds = "", title = null, pinned = false, archived = false, startedAt = 1.0,
                    lastActiveAt = null, messageCount = 0, preview = null, stale = false, existsOnServer = false,
                ),
            )
        }
    }

    @After
    fun tearDown() {
        val scopes = created.map { it.viewModelScope.coroutineContext.job }
        runBlocking { withTimeout(60_000) { created.forEach { it.refreshJob?.join() } } }
        store.clear()
        runBlocking { withTimeout(60_000) { scopes.joinAll() } }
        follower.pauseAll()
        runBlocking { withTimeout(60_000) { scope.coroutineContext.job.cancelAndJoin() } }
        db.close()
        server.close()
        Dispatchers.resetMain()
    }

    private fun vm(): DrawerViewModel = ViewModelProvider.create(
        store,
        viewModelFactory { initializer { DrawerViewModel(connected, lastChat = KEY, zone = { ZoneOffset.UTC }) } },
    ).get(DrawerViewModel::class).also { created += it }

    private suspend fun <T> StateFlow<T>.await(condition: (T) -> Boolean): T =
        withContext(Dispatchers.Default) { withTimeout(60_000) { first(condition) } }

    /** Renames the local chat through the drawer's dialog and waits until the prompt has closed (the rename ended). */
    private suspend fun DrawerViewModel.rename(title: String) {
        rows.await { rows -> rows.filterIsInstance<DrawerRow.Chat>().any { it.key == KEY } }
        onRenameRequest(KEY)
        confirmRename(prompt.value!!.token, title)
        prompt.await { it == null }
    }

    private suspend fun title() = db.sessionDao().get(KEY)!!.title

    @Test
    fun renameTrimsAndCutsWithoutHalfACharacter() = runBlocking<Unit> {
        val vm = vm()
        vm.rename("  a" + FACE.repeat(120))
        assertEquals("a" + FACE.repeat((TITLE_MAX - 1) / 2), title())
        assertEquals(0, requests.count { it.method == "PATCH" }) // a local-only chat makes no request
    }

    @Test
    fun theStoredTitleIsTheOneTheServerKept() = runBlocking<Unit> {
        db.sessionDao().upsert(db.sessionDao().get(KEY)!!.copy(existsOnServer = true))
        routes["PATCH /api/sessions/$KEY"] = {
            MockResponse.Builder().body(
                """{"object":"hermes.session","session":{"id":"$KEY","source":"api_server","title":"Plans","pinned":false,""" +
                    """"archived":false,"hidden":false,"started_at":1.0,"message_count":0}}""",
            ).build()
        }
        vm().rename("Plans\u200B")
        assertEquals("Plans", title())
    }

    /** The dialog's field keeps at most TITLE_MAX characters, never half a pair; Save needs a new, visible title. */
    @Test
    fun theRenameDialogOffersSaveOnlyForANewTitle() {
        val confirmed = CopyOnWriteArrayList<String>()
        val actions = object : PromptActions {
            override fun confirmRename(token: Long, title: String) {
                confirmed += title
            }
        }
        val stored = FACE.repeat(100) // valid on the server (100 code points), longer than this app gives
        rule.setContent {
            ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
                PromptHost(Prompt(PromptKind.RENAME, KEY, stored, pinned = false, archived = false, running = false, token = 1), actions)
            }
        }
        rule.onNodeWithText("Save").assertIsNotEnabled() // unchanged
        rule.onNode(hasSetTextAction()).performTextReplacement(" \n ") // nothing visible
        rule.onNodeWithText("Save").assertIsNotEnabled()
        rule.onNode(hasSetTextAction()).performTextReplacement("a" + FACE.repeat(200))
        rule.onNodeWithText("Save").assertIsEnabled().performClick()
        assertEquals(listOf("a" + FACE.repeat((TITLE_MAX - 1) / 2)), confirmed)
    }
}
