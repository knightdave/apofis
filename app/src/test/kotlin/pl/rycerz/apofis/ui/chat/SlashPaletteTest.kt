package pl.rycerz.apofis.ui.chat

import androidx.compose.ui.test.assertIsFocused
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import java.time.ZoneOffset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.apofis.chat.Question
import pl.rycerz.apofis.api.ChatModel
import pl.rycerz.apofis.chat.AssistantReply
import pl.rycerz.apofis.chat.ChatItem
import pl.rycerz.apofis.chat.Command
import pl.rycerz.apofis.chat.UserMessage
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.ui.FIXED_NOW
import pl.rycerz.apofis.ui.FIXED_TODAY
import pl.rycerz.apofis.ui.shot
import pl.rycerz.apofis.ui.theme.ApofisTheme
import pl.rycerz.apofis.chat.Composer as DraftHolder
import org.junit.After

private val history: List<ChatItem> = (1..20).flatMap {
    listOf(UserMessage("u$it", "Question $it", steered = false, timestamp = FIXED_NOW), AssistantReply("a$it", emptyList(), "Answer $it", FIXED_NOW))
}

private fun state(draft: String) = ChatUiState("k", "Chat", StatusLine.IDLE, history, ComposerMode.SEND, draft, "hermes.example")

/** A palette row by its visible word (a slash and the command word), merged into its clickable row. */
private fun row(word: String) = hasText("/$word")

/** The slash palette above the composer on the hosted chat screen. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class SlashPaletteTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private var ui by mutableStateOf(state(""))
    private val commands = ArrayList<Command>()
    private var sends = 0
    private val scope = CoroutineScope(Job() + Dispatchers.Unconfined)
    private val holder = DraftHolder(scope)

    /** The screen's actions over the real draft holder; [ui] follows it, as the view model's state does. */
    private val actions = object : ChatActions {
        override fun onDraftChange(was: String, text: String) {
            holder.edit("k", was, text)
            sync()
        }

        override fun onCommand(command: Command, drawnRun: String?): Boolean {
            commands += command
            return true
        }

        override fun onSendClick(steerRun: String?, asked: Question?): Boolean {
            sends++
            return true
        }
    }

    @After
    fun stop() = scope.cancel()

    private fun sync() {
        ui = ui.copy(draft = holder.current("k").draft)
    }

    private fun frames(n: Int = 5) = repeat(n) {
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeByFrame()
    }

    private fun host(draft: String) {
        holder.edit("k", "", draft)
        sync()
        rule.mainClock.autoAdvance = false
        rule.setContent {
            ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
                ChatScreen(ui, actions, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY)
            }
        }
        frames(10)
    }

    private fun tap(m: SemanticsMatcher) {
        rule.onNode(m).performClick()
        frames()
    }

    private fun count(m: SemanticsMatcher) = rule.onAllNodes(m).fetchSemanticsNodes().size
    private fun bounds(m: SemanticsMatcher): Rect = rule.onNode(m).fetchSemanticsNode().boundsInRoot
    private val palette = hasTestTag("chat.palette")
    private val field get() = rule.onNode(hasTestTag(FIELD_TAG))

    @Test
    fun noArgTapRuns() {
        host("/st")
        assertEquals("the commands that start with the word", 2, count(row("stop")) + count(row("steer")))
        tap(row("stop"))
        assertEquals(listOf(Command.STOP), commands)
        assertEquals("the draft is not sent", 0, sends)
    }

    @Test
    fun argTapFillsAndTypingAppends() {
        host("/q")
        field.performClick()
        frames()
        tap(row("queue"))
        assertEquals("/queue ", holder.current("k").draft)
        assertEquals("a filled command has no matches", 0, count(palette))
        field.assertIsFocused()
        field.performTextInput("x")
        frames()
        assertEquals("/queue x", holder.current("k").draft)
        assertTrue("a text command never runs from the palette", commands.isEmpty())
    }

    @Test
    fun pressBegunOnOneRowNeverRunsAnother() {
        host("/n")
        val under = bounds(row("new"))
        rule.onNode(row("new")).performTouchInput { down(center) }
        frames(2)
        ui = ui.copy(draft = "/q")
        frames()
        assertEquals("the row under the finger is another command now", under, bounds(row("queue")))
        rule.onRoot().performTouchInput { up() }
        frames()
        assertTrue(commands.isEmpty())
        assertEquals("/n", holder.current("k").draft)
    }

    @Test
    fun paletteScrollsAndShowsOnlyForASlashWord() {
        host("/")
        rule.onNode(row("fast")).assertIsNotDisplayed()
        rule.mainClock.autoAdvance = true // the scroll action runs on clock frames
        rule.onNode(row("fast")).performScrollTo()
        rule.mainClock.autoAdvance = false
        frames()
        rule.onNode(row("fast")).assertIsDisplayed()

        ui = ui.copy(draft = "/m", choice = ChatModel("hermes-large"))
        frames()
        assertEquals("the chat's model is named", 1, count(hasText("/model") and hasText("Hermes Large")))
        ui = ui.copy(draft = "/ hello")
        frames()
        assertEquals(0, count(palette))
    }

    @Test
    fun ownCursorKeptAcrossOwnEdits() {
        host("ab")
        field.performClick()
        frames()
        field.performTextInputSelection(TextRange(1))
        frames(2)
        field.performTextInput("x")
        frames()
        field.performTextInput("y") // no new selection
        frames()
        assertEquals("axyb", holder.current("k").draft)
    }

    /** The keyboard [px] high, in a window drawn edge to edge. */
    private fun keyboard(px: Int) {
        rule.runOnUiThread {
            WindowCompat.setDecorFitsSystemWindows(rule.activity.window, false)
            val i = WindowInsetsCompat.Builder().setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, px)).setVisible(WindowInsetsCompat.Type.ime(), px > 0).build()
            ViewCompat.dispatchApplyWindowInsets(rule.activity.window.decorView, i)
        }
        frames()
    }

    /** A short window with a keyboard: the palette gives way, the field and Send stay above the keyboard. */
    @Test
    @Config(qualifiers = "w360dp-h480dp-xhdpi")
    fun paletteFitsShortWindowWithIme() {
        host("/")
        keyboard(0)
        val natural = bounds(palette).height
        for (left in listOf(230, 240, 250, 260)) { // dp above the keyboard, around the height that has no title bar
            keyboard(960 - 2 * left)
            assertTrue("$left dp: ${bounds(palette)}", bounds(palette).height >= 96f - 0.5f)
        }
        keyboard(400)
        assertTrue("the palette shrank", bounds(palette).height < natural)
        assertTrue("above the field", bounds(palette).bottom <= bounds(hasTestTag(FIELD_TAG)).top)
        assertTrue("above the keyboard", bounds(hasTestTag(SEND_TAG)).let { it.bottom <= 960f - 400f + 0.5f && it.height >= 96f - 0.5f })
    }

    /** On its side with the keyboard there is little room: the list has a whole row at least, or it is not there. */
    @Test
    @Config(qualifiers = "w760dp-h360dp-land-xhdpi")
    fun inALowWindowThePaletteIsUsableOrAbsent() {
        host("/")
        keyboard(420) // 150 dp are left
        assertTrue("${bounds(palette)}", bounds(palette).height >= 96f - 0.5f)
        tap(row("new"))
        assertEquals(listOf(Command.NEW), commands)
        keyboard(520) // 100 dp
        assertTrue("no strip of a list", rule.onAllNodes(palette).fetchSemanticsNodes().none { it.layoutInfo.isPlaced })
        assertTrue(bounds(hasTestTag(SEND_TAG)).height >= 96f - 0.5f)
    }
}

/** The palette's golden: draft "/", the first four commands and half of the next. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class SlashPaletteScreenshotTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun slash_palette() = rule.shot("slash_palette") {
        ChatScreen(state("/"), object : ChatActions {}, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY)
    }
}
