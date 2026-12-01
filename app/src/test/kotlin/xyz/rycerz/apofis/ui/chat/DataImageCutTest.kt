package xyz.rycerz.apofis.ui.chat

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import xyz.rycerz.apofis.api.MessageDto
import xyz.rycerz.apofis.chat.AssistantReply
import xyz.rycerz.apofis.chat.buildTranscript
import xyz.rycerz.apofis.ui.FIXED_NOW
import xyz.rycerz.apofis.ui.image.LocalImageOpen
import xyz.rycerz.apofis.ui.image.LocalThumbCache
import xyz.rycerz.apofis.ui.image.ThumbCache
import xyz.rycerz.apofis.ui.image.ViewerImage
import xyz.rycerz.apofis.ui.markdown.DisplayChunk
import xyz.rycerz.apofis.ui.markdown.MdBlock
import xyz.rycerz.apofis.ui.markdown.RecordingClipboard
import xyz.rycerz.apofis.ui.markdown.Themed
import xyz.rycerz.apofis.ui.markdown.dataUrl
import xyz.rycerz.apofis.ui.markdown.pngBytes

private const val SHORTENED = "Shortened on this phone; the full text is on the server"

/** The repository's bound on one stored row. Its cutter is private, so a change there is not caught here. */
private const val STORED = 400_000

/**
 * A `data:` image in a reply whose stored row was cut: the reply is built by the real [buildTranscript] from the stored
 * rows and their cut pairs. The limit: a data image draws only while its block is within the parser's 20,000 characters
 * (about 15 KB of image). References only: upstream issues #143666, #140588, #73537.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class DataImageCutTest {
    @get:Rule
    val rule = createComposeRule()

    private val links = ArrayList<String>()
    private val opened = ArrayList<ViewerImage>()
    private val clipboard = RecordingClipboard()
    private val dot = dataUrl(pngBytes(4, 3))

    private fun dto(id: Long, content: String) = MessageDto(id, "assistant", null, content, null, null, null, null, FIXED_NOW, null)

    /** The one reply two stored assistant rows fold into. */
    private fun fold(row1: String, row2: String, cuts: List<Pair<Int, Boolean>>) =
        buildTranscript(listOf(dto(1, row1), dto(2, row2)), cuts = cuts).single() as AssistantReply

    private fun rows(reply: AssistantReply) = ChatRows(ZoneOffset.UTC).rows(listOf(reply))

    private fun blocks(row: Row) = ((row as? TextRow)?.chunk as? DisplayChunk.Blocks)?.blocks.orEmpty()

    private fun images(rows: List<Row>) = rows.flatMap(::blocks).filterIsInstance<MdBlock.Image>()

    private fun show(content: @Composable () -> Unit) {
        val cache = ThumbCache()
        rule.setContent {
            Themed {
                CompositionLocalProvider(LocalThumbCache provides cache, LocalImageOpen provides { image -> opened += image }, LocalClipboard provides clipboard) {
                    Column(Modifier.width(360.dp)) { content() }
                }
            }
        }
    }

    @Composable
    private fun Footer(reply: AssistantReply) = ReplyFooter(reply, null, emptyMap(), answering = false, actions = object : ChatActions {})

    @Test
    fun aCutDataImageIsTextWithTheNotice() {
        val full = "Look:\n\n![a](data:image/png;base64," + "A".repeat(400_100) + ")"
        assertEquals(400_135, full.length)
        val row1 = full.substring(0, STORED)
        val reply = fold(row1, "After.", listOf(0 to true, 0 to false))
        assertTrue("shortened", reply.shortened)
        assertEquals(400_008, reply.text.length)
        assertEquals(STORED, reply.text.indexOf("\n\n", STORED))
        assertTrue(reply.text.endsWith("After."))

        val rows = rows(reply)
        assertEquals(emptyList<MdBlock.Image>(), images(rows))
        val literals = rows.filterIsInstance<TextRow>().filter { it.chunk is DisplayChunk.Literal }
        // The image's block is shown as text, every character of it up to the cut.
        assertEquals(row1.substring("Look:\n\n".length), literals.joinToString("") { (it.chunk as DisplayChunk.Literal).text })
        val first = literals.first { "base64,AAAA" in (it.chunk as DisplayChunk.Literal).text }
        assertTrue(rows.none { it is AttachmentRow })
        assertEquals(1, rows.count { it is FooterRow })

        val decodes = Work.imageDecodes
        show {
            Footer(reply) // above the tall literal row, so it is on screen
            TextBlock(first, onLink = { links += it })
        }
        rule.onNodeWithText(SHORTENED).assertIsDisplayed()
        rule.onNodeWithText("base64,", substring = true).performClick()
        rule.waitForIdle()
        assertTrue("$links", links.isEmpty())
        assertTrue("$opened", opened.isEmpty())
        assertTrue("${clipboard.writes}", clipboard.writes.isEmpty())
        assertEquals(decodes, Work.imageDecodes)
    }

    @Test
    fun aCutAtTheClosingParenthesisIsText() {
        val img = "![a]($dot)"
        val closedRow = "x".repeat(STORED - 2 - img.length) + "\n\n" + img
        assertEquals(STORED, closedRow.length)
        val whole = "x".repeat(STORED - 1 - img.length) + "\n\n" + img
        assertEquals(STORED + 1, whole.length)
        val cutRow = whole.substring(0, STORED) // only the `)` is past the cut
        assertTrue(cutRow.endsWith(dot))

        val cut = fold(cutRow, "After.", listOf(0 to true, 0 to false))
        val cutRows = rows(cut)
        assertEquals("cut: tiles", emptyList<MdBlock.Image>(), images(cutRows))
        assertEquals(
            "cut: the paragraph",
            listOf("![a]($dot"),
            cutRows.flatMap(::blocks).filterIsInstance<MdBlock.Paragraph>().map { it.text.text }.filter { "![a](" in it },
        )
        assertTrue("cut: shortened", cut.shortened)

        val closed = fold(closedRow, "After.", listOf(0 to false, 0 to false))
        assertFalse("closed: shortened", closed.shortened)
        val closedRows = rows(closed)
        assertEquals("closed: tiles", listOf(dot), images(closedRows).map { it.data })
        val tileRow = closedRows.filterIsInstance<TextRow>().single { row -> blocks(row).any { it is MdBlock.Image } }
        show { TextBlock(tileRow, onLink = { links += it }) }
        val tile = hasContentDescription("a") and hasClickAction()
        rule.waitUntil(10_000) { rule.onAllNodes(tile).fetchSemanticsNodes().isNotEmpty() }
        rule.onNode(tile).performClick()
        rule.waitUntil(10_000) { opened.isNotEmpty() }
        rule.waitForIdle()
        assertTrue("$opened", opened.single() is ViewerImage.Data)
        assertTrue("$links", links.isEmpty())
    }

    @Test
    fun anUncutReplyHasNoNotice() {
        val reply = fold("Look:\n\n![a]($dot)", "After.", listOf(0 to false, 0 to false))
        assertFalse("shortened", reply.shortened)
        assertEquals(listOf(dot), images(rows(reply)).map { it.data })
        show { Footer(reply) }
        rule.onNodeWithText(SHORTENED).assertDoesNotExist()
    }
}
