package pl.rycerz.apofis.ui.drawer

import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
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
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.ui.theme.ApofisTheme
import pl.rycerz.apofis.LocalChat
import pl.rycerz.apofis.plansChat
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

    @get:Rule(order = 0)
    val chat = LocalChat()
    private val routes = chat.routes
    private val requests = chat.requests
    private val db get() = chat.db
    private val connected get() = chat.connected
    private val created = CopyOnWriteArrayList<DrawerViewModel>()

    @Before
    fun storeTheChat() = runBlocking<Unit> {
        db.sessionDao().upsert(plansChat(KEY).copy(title = null, pinned = true)) // pinned, so listed
    }

    /** Before the rule ends the world: a list refresh in flight ends first. */
    @After
    fun refreshed() = runBlocking<Unit> { withTimeout(60_000) { created.forEach { it.refreshJob?.join() } } }

    private fun vm(): DrawerViewModel = chat.model(DrawerViewModel::class) { DrawerViewModel(connected, lastChat = KEY, zone = { ZoneOffset.UTC }) }
        .also { created += it }

    private suspend fun <T> StateFlow<T>.await(condition: (T) -> Boolean): T =
        withContext(Dispatchers.Default) { withTimeout(60_000) { first(condition) } }

    /** Renames the local chat through the drawer's dialog and waits until the prompt has closed (the rename ended). */
    private suspend fun DrawerViewModel.rename(title: String) {
        rows.await { rows -> rows.filterIsInstance<DrawerRow.Chat>().any { it.key == KEY } }
        onRenameRequest(KEY)
        confirmRename(title)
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
            override fun confirmRename(title: String) {
                confirmed += title
            }
        }
        val stored = FACE.repeat(100) // valid on the server (100 code points), longer than this app gives
        rule.setContent {
            ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
                PromptHost(Prompt(PromptKind.RENAME, KEY, stored, pinned = false, archived = false, running = false), actions)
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
