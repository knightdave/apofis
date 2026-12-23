package pl.rycerz.apofis.ui.chat

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.apofis.chat.AssistantReply
import pl.rycerz.apofis.chat.ChatItem
import pl.rycerz.apofis.chat.UserMessage
import pl.rycerz.apofis.run.Connection
import pl.rycerz.apofis.run.LiveReply
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.ui.FIXED_NOW
import pl.rycerz.apofis.ui.FIXED_TODAY
import pl.rycerz.apofis.ui.theme.ApofisTheme

/** Bare web addresses on the real chat screen: real taps on glyphs, and a recording link opener. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // the taps go to measured glyphs
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class ChatBareLinkTest {
    @get:Rule
    val rule = createComposeRule()

    private class Recording : UriHandler {
        val opened = ArrayList<String>()
        override fun openUri(uri: String) {
            opened += uri
        }
    }

    private val handler = Recording()
    private val actions = object : ChatActions {} // stable, as the view model is in the app
    private val sent = UserMessage("u1", "go", steered = false, timestamp = FIXED_NOW)
    private var state by mutableStateOf(idle(emptyList()))

    private fun reply(text: String) = AssistantReply("r1", emptyList(), text, FIXED_NOW)

    private fun idle(items: List<ChatItem>) = ChatUiState("k", "Chat", StatusLine.IDLE, items, ComposerMode.SEND_DISABLED, "")

    /** A run that is streaming [text] over the send that started it. */
    private fun streaming(text: String): ChatUiState {
        val run = LiveReply("run", "running", text, emptyList(), null, Connection.LIVE)
        val items = withLive(listOf(sent.copy(runId = "run")), run) { FIXED_NOW }
        return ChatUiState("k", "Chat", StatusLine.WORKING, items, ComposerMode.STOP, "", live = run)
    }

    private fun show(first: ChatUiState) {
        state = first
        rule.setContent {
            ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
                CompositionLocalProvider(LocalUriHandler provides handler) {
                    ChatScreen(state, actions, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY)
                }
            }
        }
        rule.waitForIdle()
    }

    /** Every clickable node under a node that [ancestor] matches; a link is such a node of its own under its text. */
    private fun clickables(ancestor: SemanticsMatcher) = rule.onAllNodes(hasClickAction() and hasAnyAncestor(ancestor), useUnmergedTree = true)

    private fun bounds(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

    /** The texts under row [row], each with its layout. */
    private fun texts(row: String): List<Pair<SemanticsNode, TextLayoutResult>> {
        val isText = SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult)
        return rule.onAllNodes(isText and hasAnyAncestor(hasTestTag(row)), useUnmergedTree = true).fetchSemanticsNodes().map { node ->
            val results = ArrayList<TextLayoutResult>()
            node.config[SemanticsActions.GetTextLayoutResult].action!!(results)
            node to results.single()
        }
    }

    private fun textOf(row: String) = texts(row).single().second.layoutInput.text.text

    /**
     * The centre of the glyph [at] characters into [label], in the text under row [row] that holds [label]. It must lie
     * on the visible part of that text, between the top bar and the bottom area.
     */
    private fun glyph(row: String, label: String, at: Int): Offset {
        val (node, layout) = texts(row).single { label in it.second.layoutInput.text.text }
        // Where the text is laid out: a code block's semantics node starts outside the text's padding.
        val text = node.layoutInfo.coordinates
        val point = text.positionInRoot() + layout.getBoundingBox(layout.layoutInput.text.text.indexOf(label) + at).center
        val visible = text.boundsInRoot()
        val top = bounds("chat.topbar.row").bottom
        val bottom = bounds("chat.bottom").top
        assertTrue("$point is not on $visible between $top and $bottom", visible.contains(point) && point.y > top && point.y < bottom)
        return point
    }

    /** A real pointer tap on that glyph (see [glyph]). */
    private fun tap(row: String, label: String, at: Int = 0) {
        val point = glyph(row, label, at)
        rule.onRoot().performTouchInput { click(point) }
        rule.waitForIdle()
    }

    @Test
    fun tapInsideBareLinkGlyphsOpensOnce() {
        val row = "reply:r1/b0/c0"
        show(idle(listOf(sent, reply("go HTTPS://Example.com/Path now"))))
        assertEquals("go HTTPS://Example.com/Path now", textOf(row)) // the label is shown as written
        assertEquals(emptyList<String>(), handler.opened) // nothing opens without a tap
        tap(row, "HTTPS://Example.com/Path", at = 12)
        assertEquals(listOf("https://Example.com/Path"), handler.opened)
        tap(row, "go") // the g
        tap(row, "now") // the n
        assertEquals(listOf("https://Example.com/Path"), handler.opened)
        tap(row, " HTTPS") // the space right before the address
        assertEquals("the space before", listOf("https://Example.com/Path"), handler.opened)
        tap(row, " now") // the space right after it
        assertEquals("the space after", listOf("https://Example.com/Path"), handler.opened)
    }

    @Test
    fun liveBareAddressIsNotClickable() {
        val text = "[e](https://example.org/e) and https://example.org/x now"
        show(streaming(text))
        val row = "reply:live/b0/c0"
        assertEquals("one click node, the explicit link", 1, clickables(hasTestTag(row)).fetchSemanticsNodes().size)
        tap(row, "https://example.org/x")
        assertEquals(emptyList<String>(), handler.opened)
        tap(row, "e and") // the e is the explicit link's whole label
        assertEquals(listOf("https://example.org/e"), handler.opened)

        // Control: after the run, the same tap on the address opens it.
        state = idle(listOf(sent, reply(text)))
        rule.waitForIdle()
        tap("reply:r1/b0/c0", "https://example.org/x")
        assertEquals(listOf("https://example.org/e", "https://example.org/x"), handler.opened)
    }
}
