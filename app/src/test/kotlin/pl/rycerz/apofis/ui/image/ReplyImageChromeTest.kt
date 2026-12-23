package pl.rycerz.apofis.ui.image

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performSemanticsAction
import java.time.ZoneOffset
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.apofis.chat.AssistantReply
import pl.rycerz.apofis.chat.UserMessage
import pl.rycerz.apofis.ui.FIXED_NOW
import pl.rycerz.apofis.ui.FIXED_TODAY
import pl.rycerz.apofis.ui.chat.ChatActions
import pl.rycerz.apofis.ui.chat.ChatScreen
import pl.rycerz.apofis.ui.chat.ChatUiState
import pl.rycerz.apofis.ui.chat.ComposerMode
import pl.rycerz.apofis.ui.chat.StatusLine
import androidx.compose.ui.test.junit4.StateRestorationTester
import pl.rycerz.apofis.ui.markdown.Themed
import pl.rycerz.apofis.ui.markdown.dataUrl
import pl.rycerz.apofis.ui.markdown.pngBytes

/** A picture in a reply opens large from the chat, stays open over a recreation and closes. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class ReplyImageChromeTest {
    @get:Rule
    val rule = createComposeRule()

    private val state = ChatUiState(
        "k", "Chat", StatusLine.IDLE,
        listOf(UserMessage("u1", "Draw a dot", steered = false, timestamp = FIXED_NOW), AssistantReply("r0", emptyList(), "![A dot](${dataUrl(pngBytes(4, 3))})", FIXED_NOW)),
        ComposerMode.SEND_DISABLED, "", "hermes.example",
    )

    private fun exists(m: SemanticsMatcher) = rule.onAllNodes(m).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun theViewerSurvivesRecreationInTheChat() {
        val tile = hasContentDescription("A dot") and hasClickAction()
        val tester = StateRestorationTester(rule)
        tester.setContent { Themed { ChatScreen(state, object : ChatActions {}, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY, currentState = { state }) } }
        rule.waitUntil(10_000) { exists(tile) }
        rule.onNode(tile).performSemanticsAction(SemanticsActions.OnClick)
        rule.waitUntil(10_000) { exists(hasContentDescription("Close image")) }
        tester.emulateSavedInstanceStateRestore()
        rule.waitUntil(10_000) { exists(hasContentDescription("Close image")) }
        rule.onNodeWithContentDescription("Close image").performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
        assertTrue(!exists(hasContentDescription("Close image")))
    }
}
