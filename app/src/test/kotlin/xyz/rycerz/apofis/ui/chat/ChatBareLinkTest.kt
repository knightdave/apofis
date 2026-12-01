package xyz.rycerz.apofis.ui.chat

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.AccessibilityAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ApplicationProvider
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import xyz.rycerz.apofis.R
import xyz.rycerz.apofis.chat.AssistantReply
import xyz.rycerz.apofis.chat.ChatItem
import xyz.rycerz.apofis.chat.UserMessage
import xyz.rycerz.apofis.run.Connection
import xyz.rycerz.apofis.run.LiveReply
import xyz.rycerz.apofis.settings.ThemeMode
import xyz.rycerz.apofis.ui.FIXED_NOW
import xyz.rycerz.apofis.ui.FIXED_TODAY
import xyz.rycerz.apofis.ui.markdown.Align
import xyz.rycerz.apofis.ui.markdown.BlockKind
import xyz.rycerz.apofis.ui.markdown.DisplayChunk
import xyz.rycerz.apofis.ui.markdown.MdBlock
import xyz.rycerz.apofis.ui.markdown.MdListItem
import xyz.rycerz.apofis.ui.markdown.MdSpan
import xyz.rycerz.apofis.ui.markdown.MdText
import xyz.rycerz.apofis.ui.markdown.SpanKind
import xyz.rycerz.apofis.ui.theme.ApofisTheme

/**
 * Bare web addresses on the real chat screen (Milestone 6, P07b): real pointer taps on glyphs, and a recording link
 * opener, so nothing real is opened. Which replies get such links is proved row by row in [BareLinkRowsTest].
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // the taps go to measured glyphs
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class ChatBareLinkTest {
    @get:Rule
    val rule = createComposeRule()

    private class Recording : UriHandler {
        var fail = false
        val opened = ArrayList<String>()
        override fun openUri(uri: String) {
            if (fail) throw IllegalArgumentException("no activity for $uri")
            opened += uri
        }
    }

    private val handler = Recording()
    private val actions = object : ChatActions {} // stable, as the view model is in the app
    private val sent = UserMessage("u1", "go", steered = false, timestamp = FIXED_NOW)
    // Referential: the default policy would drop a new state equal to the old one, and the screen would keep the old items.
    private var state by mutableStateOf(idle(emptyList()), referentialEqualityPolicy())
    private var generation by mutableIntStateOf(0) // a new value remounts the screen, as reopening the chat does

    private fun reply(text: String) = AssistantReply("r1", emptyList(), text, FIXED_NOW)

    private fun idle(items: List<ChatItem>) = ChatUiState("k", "Chat", StatusLine.IDLE, items, ComposerMode.SEND_DISABLED, "")

    /** A run that is streaming [text] over [transcript], by default only the send that started it. */
    private fun streaming(text: String, transcript: List<ChatItem> = listOf(sent.copy(runId = "run"))): ChatUiState {
        val run = LiveReply("run", "running", text, emptyList(), null, Connection.LIVE)
        val items = withLive(transcript, run) { FIXED_NOW }
        return ChatUiState("k", "Chat", StatusLine.WORKING, items, ComposerMode.STOP, "", live = run)
    }

    private fun show(first: ChatUiState) {
        state = first
        rule.setContent {
            ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
                CompositionLocalProvider(LocalUriHandler provides handler) {
                    key(generation) { ChatScreen(state, actions, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY) }
                }
            }
        }
        rule.waitForIdle()
    }

    private fun string(id: Int) = ApplicationProvider.getApplicationContext<Context>().getString(id)

    /** Every clickable node under a node that [ancestor] matches; a link is such a node of its own under its text. */
    private fun clickables(ancestor: SemanticsMatcher) = rule.onAllNodes(hasClickAction() and hasAnyAncestor(ancestor), useUnmergedTree = true)

    private fun bounds(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

    private fun scrollTo(row: String) {
        rule.onNode(hasScrollToIndexAction()).performScrollToKey(row.removePrefix("reply:"))
        rule.waitForIdle()
    }

    /** The texts under row [row], each with its layout; the row is scrolled in first. */
    private fun texts(row: String): List<Pair<SemanticsNode, TextLayoutResult>> {
        scrollTo(row)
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
     * on the visible part of that text and between the top bar and the bottom area. That excludes clipped text, the top
     * bar and the bottom area, not a floating control inside that band, such as the scroll-to-bottom button: a caller on
     * a surface that such a control can overlap chooses or scrolls to an unobstructed glyph. The button keeps to the end
     * edge and this class taps only left of it, so a tap here that opens nothing was a tap on that glyph.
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
    fun aSplitBareLinkOpensTheSameTargetFromEverySlice() {
        val url = "https://a.example/" + "p".repeat(2000)
        show(idle(listOf(sent, reply("see $url"))))
        assertEquals("see ", textOf("reply:r1/b0/c0"))
        assertEquals(url.take(1500), textOf("reply:r1/b0/c1"))
        assertEquals(url.drop(1500), textOf("reply:r1/b0/c2"))
        // The middle row is taller than the screen, and scrolling to it shows its end: tap its last glyph.
        tap("reply:r1/b0/c1", url.take(1500), at = 1499)
        assertEquals("c1", listOf(url), handler.opened)
        tap("reply:r1/b0/c2", url.drop(1500))
        assertEquals("c2", listOf(url, url), handler.opened)
    }

    @Test
    fun aRefusedLaunchShowsTheNote() {
        val row = "reply:r1/b0/c0"
        val url = "https://example.org/a"
        show(idle(listOf(sent, reply("see $url now"))))
        val note = string(R.string.settings_link_no_app)
        fun notes() = rule.onAllNodes(hasText(note)).fetchSemanticsNodes().size
        assertEquals(0, notes())

        handler.fail = true
        tap(row, url)
        assertEquals(1, notes())
        rule.onNode(hasText(note)).assertIsDisplayed() // on the screen, not only composed
        assertEquals(emptyList<String>(), handler.opened)

        handler.fail = false
        tap(row, url)
        assertEquals(listOf(url), handler.opened)
        assertEquals(0, notes())
    }

    @Test
    fun bareAndExplicitLinksShareSemantics() {
        val urls = listOf("https://example.org/a", "https://example.org/b")
        show(idle(listOf(sent, reply("[site](https://example.org/a) and https://example.org/b"))))
        val links = clickables(hasTestTag("reply:r1/b0/c0"))
        val nodes = links.fetchSemanticsNodes()
        assertEquals(2, nodes.size)
        // Every action key, and the custom actions' key: its value is a list, not an action.
        fun actionKeys(node: SemanticsNode) =
            node.config.filter { it.value is AccessibilityAction<*> || it.key == SemanticsActions.CustomActions }.map { it.key.name }.toSet()
        val (explicit, bare) = nodes // the text's order, as the opened addresses below confirm
        assertTrue("${actionKeys(explicit)}", SemanticsActions.OnClick.name in actionKeys(explicit))
        assertEquals(actionKeys(explicit), actionKeys(bare))
        for (node in nodes) {
            assertFalse("a role: ${node.config}", SemanticsProperties.Role in node.config)
            assertFalse("a long click: ${node.config}", SemanticsActions.OnLongClick in node.config)
            assertFalse("custom actions: ${node.config}", SemanticsActions.CustomActions in node.config)
        }

        links[0].performClick() // a touch in the middle of the node
        assertEquals("touch, first", urls.take(1), handler.opened)
        links[1].performClick()
        assertEquals("touch, second", urls, handler.opened)
        handler.opened.clear()
        links[0].performSemanticsAction(SemanticsActions.OnClick) // the click a screen reader sends
        assertEquals("OnClick, first", urls.take(1), handler.opened)
        links[1].performSemanticsAction(SemanticsActions.OnClick)
        assertEquals("OnClick, second", urls, handler.opened)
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

    @Test
    fun fencedAndLiteralRowsNeverLink() {
        // 101 columns are one over the table budget, so this table stays literal text.
        val table = "|" + "h|".repeat(101) + "\n|" + "-|".repeat(101) + "\n|https://a.example/t|" + "c|".repeat(100)
        val items = listOf(sent, reply("```\nhttps://a.example/code\n```\n\n$table\n\nsee https://a.example/ok now"))
        show(idle(items))
        val (code, literal, last) = listOf("reply:r1/b0/c0", "reply:r1/b1/c0", "reply:r1/b2/c0")
        for (row in listOf(code, literal, last)) rule.onNodeWithTag(row, useUnmergedTree = true).assertExists() // all composed
        val anyRow = SemanticsMatcher("a reply's text row") { it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("reply:") == true }
        // Besides the code header's Copy button, one node of all the reply's rows can be clicked: the last row's link.
        val copy = hasContentDescription(string(R.string.code_copy))
        val links = rule.onAllNodes(hasClickAction() and hasAnyAncestor(anyRow) and !copy, useUnmergedTree = true)
        assertEquals(1, links.fetchSemanticsNodes().size)
        links[0].assert(hasAnyAncestor(hasTestTag(last)))

        tap(code, "https://a.example/code")
        tap(literal, "https://a.example/t")
        assertEquals(emptyList<String>(), handler.opened)
        tap(last, "https://a.example/ok")
        assertEquals(listOf("https://a.example/ok"), handler.opened)

        val rows = ChatRows(ZoneOffset.UTC).rows(items).filterIsInstance<TextRow>()
        assertEquals(listOf(BlockKind.CODE, BlockKind.TABLE, BlockKind.TEXT), rows.map { it.kind })
        assertEquals(listOf("Code", "Literal", "Blocks"), rows.map { it.chunk.javaClass.simpleName })
    }

    /** Ruling F1's mixed reply: what its four rows hold, the last paragraph with [links]. */
    private fun mixed(vararg links: MdSpan): List<DisplayChunk> {
        fun paragraph(text: String, vararg spans: MdSpan) = MdBlock.Paragraph(MdText(text, spans.toList()))
        fun blocks(block: MdBlock) = DisplayChunk.Blocks(listOf(block))
        fun cell(text: String) = MdText(text, emptyList())
        fun task(checked: Boolean, text: String) = MdListItem(task = true, checked = checked, blocks = listOf(paragraph(text)))
        fun item(vararg inside: MdBlock) = MdListItem(task = false, checked = false, blocks = inside.toList())
        val tasks = MdBlock.ListBlock(ordered = false, start = 1, items = listOf(task(true, "done task"), task(false, "open task")), tight = true)
        val list = MdBlock.ListBlock(ordered = true, start = 1, items = listOf(item(paragraph("First"), tasks), item(paragraph("Second"))), tight = true)
        val table = MdBlock.Table(listOf(cell("Name"), cell("Value")), listOf(Align.START, Align.START), listOf(listOf(cell("a"), cell("1"))))
        val intro = paragraph(
            "Plain strong italic both text.",
            MdSpan(6, 12, SpanKind.STRONG),
            MdSpan(13, 19, SpanKind.EMPHASIS),
            MdSpan(20, 24, SpanKind.EMPHASIS), // the pair of ***both***
            MdSpan(20, 24, SpanKind.STRONG),
        )
        return listOf(
            blocks(intro),
            blocks(list),
            DisplayChunk.TableSlice(table, 0, 1, listOf(4, 5), first = true, last = true),
            blocks(paragraph("See docs or https://example.org/bare now.", *links)),
        )
    }

    @Test
    fun aMixedReplyLiveFinishedAndReopened() {
        val docs = "https://example.org/docs"
        val bare = "https://example.org/bare"
        val text = "Plain **strong** *italic* ***both*** text.\n\n" +
            "1. First\n   - [x] done task\n   - [ ] open task\n2. Second\n\n" +
            "| Name | Value |\n|---|---|\n| a | 1 |\n\n" +
            "See [docs]($docs) or $bare now."
        assertEquals(listOf(BlockKind.TEXT, BlockKind.TEXT, BlockKind.TABLE, BlockKind.TEXT), parseBlocks(text).map { it.kind })
        val explicitSpan = MdSpan(4, 8, SpanKind.LINK, docs)
        val bareSpan = MdSpan(12, 36, SpanKind.LINK, bare)
        fun textRows(builder: ChatRows, items: List<ChatItem>) = builder.rows(items).filterIsInstance<TextRow>()
        fun settled() = listOf(sent.copy(), reply(text)) // new items on each call; the send carries no run id
        // The log is checked after each tap: the first alone says which address "docs" opened.
        fun tapBoth(phase: String, row: String, afterDocs: List<String>, afterBare: List<String>) {
            tap(row, "docs")
            assertEquals("$phase, docs", afterDocs, handler.opened)
            tap(row, bare)
            assertEquals("$phase, bare", afterBare, handler.opened)
        }
        val kept = ChatRows(ZoneOffset.UTC) // as one open screen keeps its builder, from live to finished

        // Live: every format and the explicit link, no bare link.
        show(streaming(text))
        assertEquals("live", mixed(explicitSpan), textRows(kept, state.items).map { it.chunk })
        assertEquals(emptyList<String>(), handler.opened)
        tapBoth("live", "reply:live/b3/c0", listOf(docs), listOf(docs))

        // Settling, the app's run end: the settled transcript is shown while the live item is still up. The chat is still
        // open, so the stored reply (the upper copy) has no bare link yet.
        val transcript = settled() // one list instance, here and when the live item is cleared
        state = streaming(text, transcript)
        rule.waitForIdle()
        // The explicit link first: it opens in this very row and state, so the bare tap after it is a tap that arrived.
        tapBoth("settling", "reply:r1/b3/c0", listOf(docs, docs), listOf(docs, docs))
        assertEquals("settling", mixed(explicitSpan) + mixed(explicitSpan), textRows(kept, state.items).map { it.chunk })

        // Finished: the live item is cleared from that same instance. The same, plus the bare link.
        val first = idle(transcript)
        state = first
        rule.waitForIdle()
        assertEquals("the change to finished opens nothing", listOf(docs, docs), handler.opened)
        tapBoth("finished", "reply:r1/b3/c0", listOf(docs, docs, docs), listOf(docs, docs, docs, bare)) // the screen first
        val done = textRows(kept, first.items)
        assertEquals("finished", mixed(explicitSpan, bareSpan), done.map { it.chunk })

        // Reopened: a new screen on new, equal items.
        val again = idle(settled())
        assertEquals(first.items, again.items)
        for (i in first.items.indices) assertNotSame(first.items[i], again.items[i])
        generation++
        state = again
        rule.waitForIdle()
        assertSame("the holder took the new state, so the new screen got it", again, state)
        assertEquals("reopening opens nothing", listOf(docs, docs, docs, bare), handler.opened)
        assertEquals("reopened", done, textRows(ChatRows(ZoneOffset.UTC), again.items))
        tapBoth("reopened", "reply:r1/b3/c0", listOf(docs, docs, docs, bare, docs), listOf(docs, docs, docs, bare, docs, bare))
    }
}
