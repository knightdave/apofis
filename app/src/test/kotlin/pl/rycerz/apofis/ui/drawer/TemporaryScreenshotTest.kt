package pl.rycerz.apofis.ui.drawer

import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createComposeRule
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.apofis.chat.AssistantReply
import pl.rycerz.apofis.chat.UserMessage
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.ui.DrawerButton
import pl.rycerz.apofis.ui.FIXED_NOW
import pl.rycerz.apofis.ui.FIXED_TODAY
import pl.rycerz.apofis.ui.NewChatButton
import pl.rycerz.apofis.ui.chat.ChatActions
import pl.rycerz.apofis.ui.chat.ChatScreen
import pl.rycerz.apofis.ui.chat.ChatUiState
import pl.rycerz.apofis.ui.chat.ComposerMode
import pl.rycerz.apofis.ui.chat.StatusLine
import pl.rycerz.apofis.ui.shot
import pl.rycerz.apofis.ui.theme.ApofisTheme

/** The temporary chat's marks in the bar: the fixed title and the toggle's state. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class TemporaryScreenshotTest {
    @get:Rule
    val rule = createComposeRule()

    private val question = UserMessage("u1", "Which plants can share a raised bed with tomatoes?", steered = false, timestamp = FIXED_NOW)
    private val answer = AssistantReply("r1", emptyList(), "Basil, marigolds and lettuce grow well beside tomatoes.", FIXED_NOW)

    private fun chatShot(name: String, state: ChatUiState, button: NewChatState, mode: ThemeMode = ThemeMode.LIGHT) = rule.shot(name, mode) {
        ChatScreen(
            state, object : ChatActions {}, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY,
            navigationIcon = { DrawerButton {} }, appBarActions = { NewChatButton(button) {} },
        )
    }

    private fun chat(key: String, title: String, items: List<pl.rycerz.apofis.chat.ChatItem>) =
        ChatUiState(key, title, StatusLine.IDLE, items, ComposerMode.SEND_DISABLED, "", "hermes.example")

    @Test
    fun chat_temporary_empty() = chatShot("chat_temporary_empty", chat("apofis-tmp-1", "", emptyList()), NewChatState.TEMPORARY_ON)

    @Test
    fun chat_temporary_with_message() =
        chatShot("chat_temporary_with_message", chat("apofis-tmp-1", "Which plants can share a raised bed", listOf(question, answer)), NewChatState.NEW)

    @Test
    fun chat_ordinary_empty_topbar() = chatShot("chat_ordinary_empty_topbar", chat("apofis-1", "", emptyList()), NewChatState.TEMPORARY_OFF)

    /** The bar's two buttons on the dark page: they were black on it. */
    @Test
    fun chat_ordinary_empty_topbar_dark() =
        chatShot("chat_ordinary_empty_topbar_dark", chat("apofis-1", "", emptyList()), NewChatState.TEMPORARY_OFF, ThemeMode.DARK)

    /** The bar gives both slots the theme's content colour: in the dark theme that is not black. */
    @Test
    fun barSlotsTakeTheThemeContentColour() {
        var expected = Color.Unspecified
        var navigation = Color.Unspecified
        var action = Color.Unspecified
        rule.setContent {
            ApofisTheme(ThemeMode.DARK, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
                expected = MaterialTheme.colorScheme.onSurface
                ChatScreen(
                    chat("apofis-1", "", emptyList()), object : ChatActions {}, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY,
                    navigationIcon = { navigation = LocalContentColor.current }, appBarActions = { action = LocalContentColor.current },
                )
            }
        }
        rule.waitForIdle()
        assertNotEquals(Color.Black, expected)
        assertEquals(expected, navigation)
        assertEquals(expected, action)
    }
}
