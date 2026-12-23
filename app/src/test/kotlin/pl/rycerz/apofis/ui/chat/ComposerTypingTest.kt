package pl.rycerz.apofis.ui.chat

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.apofis.api.ChatModel
import pl.rycerz.apofis.api.ModelOptions
import pl.rycerz.apofis.api.ProviderModels
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.ui.FIXED_TODAY
import pl.rycerz.apofis.ui.theme.ApofisTheme

/** The composer while the user is typing: the text above, and under it Plus, the model and the actions. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class ComposerTypingTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private var ui by mutableStateOf(
        ChatUiState(
            "k", "Chat", StatusLine.IDLE, emptyList(), ComposerMode.SEND_DISABLED, "",
            models = ModelOptions("gpt-6.2-sol", "home", listOf(ProviderModels("home", listOf("gpt-6.2-sol")))),
        ),
    )

    @Before
    fun edgeToEdge() = rule.runOnUiThread { WindowCompat.setDecorFitsSystemWindows(rule.activity.window, false) }

    /** The keyboard's height, as the system would report it; 0: closed. */
    private fun keyboard(dp: Int) {
        rule.runOnUiThread {
            val ime = WindowInsetsCompat.Type.ime()
            val insets = WindowInsetsCompat.Builder().setInsets(ime, Insets.of(0, 0, 0, dp * 2)).setVisible(ime, dp > 0).build()
            ViewCompat.dispatchApplyWindowInsets(rule.activity.window.decorView, insets)
        }
        rule.waitForIdle()
    }

    private lateinit var inputMode: InputModeManager

    private fun show(fontScale: Float = 1f) {
        rule.setContent {
            inputMode = LocalInputModeManager.current
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
                    ChatScreen(ui, object : ChatActions {}, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY)
                }
            }
        }
        rule.waitForIdle()
    }

    private fun tapTheField() {
        rule.onNodeWithTag(FIELD_TAG).performClick()
        settle()
    }

    /** Past the wait for a keyboard and the growth. */
    private fun settle() {
        rule.mainClock.advanceTimeBy(600)
        rule.waitForIdle()
    }

    private fun bounds(m: SemanticsMatcher): Rect = rule.onNode(m, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

    private val field get() = bounds(hasTestTag(FIELD_TAG))
    private val plus get() = bounds(hasContentDescription("Add photos"))
    private val send get() = bounds(hasTestTag(SEND_TAG))
    private val model get() = bounds(hasTestTag(MODEL_TAG))

    private fun hasModel() = rule.onAllNodes(hasTestTag(MODEL_TAG), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun assertOneLine() {
        assertFalse(hasModel())
        assertTrue("the text right of Plus: $field, $plus", field.left >= plus.right && field.center.y in plus.top..plus.bottom)
    }

    private fun assertTwoLines() {
        assertTrue("the text above, from the card's start: $field, $plus", field.bottom <= plus.top && field.left < plus.center.x)
        assertTrue("the model between Plus and Send: $plus, $model, $send", model.left >= plus.right && model.right <= send.left)
        assertEquals(listOf(plus.center.y, plus.center.y), listOf(model.center.y, send.center.y))
    }

    @Test
    fun theModelComesWithTypingAndGoesWithTheKeyboard() {
        show()
        assertOneLine()
        val corners = plus to send
        tapTheField() // no keyboard comes: it is a hardware or a floating one
        assertTwoLines()
        assertEquals("Plus and Send keep their places", corners, plus to send)
        rule.onNode(hasTestTag(MODEL_TAG) and hasText("GPT-6.2 Sol")).assertIsDisplayed()
        keyboard(300)
        assertTwoLines()
        keyboard(0) // closed by the user, while the field keeps the focus
        assertOneLine()
        rule.onNodeWithTag(FIELD_TAG).performTextInput("a") // typed on another keyboard
        settle()
        assertTwoLines()
        ui = ui.copy(composer = ComposerMode.ANSWER) // an answer goes to the run that asked, whatever its model
        rule.waitForIdle()
        assertOneLine()
    }

    @Test
    @Config(qualifiers = "w760dp-h360dp-land-xhdpi")
    fun aLowWindowKeepsTheOneLine() {
        show()
        rule.onNodeWithTag(FIELD_TAG).performClick()
        rule.mainClock.advanceTimeBy(100) // the keyboard takes a moment to come
        assertOneLine()
        keyboard(200)
        assertOneLine() // it never opened and closed again
        settle()
        assertOneLine()
        rule.onNodeWithTag(SEND_TAG).assertIsDisplayed()
        assertTrue("Send stays above the keyboard: $send", send.bottom <= (360 - 200) * 2 && send.height >= 96)
    }

    @Test
    fun aHardwareKeyboardReachesTheModel() {
        show()
        rule.runOnUiThread { inputMode.requestInputMode(InputMode.Keyboard) }
        rule.onNodeWithTag(FIELD_TAG).requestFocus()
        keyboard(300) // the one on the screen opens as well
        settle()
        rule.onNodeWithTag(MODEL_TAG).requestFocus()
        keyboard(0) // and closes, for the focus left the field
        settle()
        rule.onNodeWithTag(MODEL_TAG).assertIsFocused()
        assertTwoLines()
    }

    @Test
    fun aFullLineNeverLeavesTheCardNorCoversPlus() {
        ui = ui.copy(draft = "words ".repeat(30), composer = ComposerMode.SEND)
        show()
        rule.mainClock.autoAdvance = false
        rule.onNodeWithTag(FIELD_TAG).performClick()
        repeat(40) {
            rule.mainClock.advanceTimeByFrame()
            assertTrue("frame $it: $field, $plus", field.right <= 360 * 2 - 40 && !field.overlaps(plus))
        }
        rule.mainClock.autoAdvance = true
        settle()
        assertTwoLines()
    }

    @Test
    @Config(qualifiers = "w320dp-h760dp-xhdpi")
    fun aLongNameAndALevelShareTheRoom() {
        ui = ui.copy(choice = ChatModel("nvidia/nemotron-3-super-120b-a12b", "other", "xhigh"))
        show(fontScale = 2f)
        tapTheField()
        assertTwoLines()
        assertTrue("$send", send.width >= 96)
        for (text in listOf("Nemotron 3 Super 120B A12B", "Extra high")) assertTrue("$text is cut with an ellipsis, not lost", isCut(text) && bounds(hasText(text)).width >= 2 * 40)
        ui = ui.copy(choice = ChatModel("k3", "other", "medium"))
        rule.waitForIdle()
        for (text in listOf("K3", "Medium")) assertFalse("$text fits", isCut(text))
    }

    private fun isCut(text: String): Boolean {
        val node = rule.onNode(hasText(text), useUnmergedTree = true).fetchSemanticsNode()
        return ArrayList<TextLayoutResult>().also { node.config[SemanticsActions.GetTextLayoutResult].action!!(it) }.single().isLineEllipsized(0)
    }
}
