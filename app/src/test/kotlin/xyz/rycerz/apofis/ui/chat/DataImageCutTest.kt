package xyz.rycerz.apofis.ui.chat

import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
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
import xyz.rycerz.apofis.ui.markdown.DisplayChunk
import xyz.rycerz.apofis.ui.markdown.MdBlock
import xyz.rycerz.apofis.ui.markdown.TapMount
import xyz.rycerz.apofis.ui.markdown.dataUrl
import xyz.rycerz.apofis.ui.markdown.pngBytes
import xyz.rycerz.apofis.ui.markdown.tapGlyph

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

    private val dot = dataUrl(pngBytes(4, 3))

    private fun dto(id: Long, content: String) = MessageDto(id, "assistant", null, content, null, null, null, null, FIXED_NOW, null)

    /** The one reply two stored assistant rows fold into. */
    private fun fold(row1: String, row2: String, cuts: List<Pair<Int, Boolean>>) =
        buildTranscript(listOf(dto(1, row1), dto(2, row2)), cuts = cuts).single() as AssistantReply

    private fun rows(reply: AssistantReply) = ChatRows(ZoneOffset.UTC).rows(listOf(reply))

    private fun blocks(row: Row) = ((row as? TextRow)?.chunk as? DisplayChunk.Blocks)?.blocks.orEmpty()

    private fun images(rows: List<Row>) = rows.flatMap(::blocks).filterIsInstance<MdBlock.Image>()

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
        // This also holds because the block is over the parser's 20,000 characters: aCutAtTheClosingParenthesisIsText shows the cut alone removes the tile.
        assertEquals(emptyList<MdBlock.Image>(), images(rows))
        val literals = rows.filterIsInstance<TextRow>().filter { it.chunk is DisplayChunk.Literal }
        // The image's block is shown as text, every character of it up to the cut.
        assertEquals(row1.substring("Look:\n\n".length), literals.joinToString("") { (it.chunk as DisplayChunk.Literal).text })
        val first = literals.first { "base64,AAAA" in (it.chunk as DisplayChunk.Literal).text }
        assertTrue(rows.none { it is AttachmentRow })
        assertEquals(1, rows.count { it is FooterRow })

        val decodes = Work.imageDecodes
        val mount = TapMount(rule)
        mount.mount(listOf(first)) { Footer(reply) } // above the tall literal row, so it is on screen
        rule.onNodeWithText(SHORTENED).assertIsDisplayed()
        rule.onNodeWithText("base64,", substring = true).tapGlyph("data:")
        rule.waitForIdle()
        mount.assertNoCall("cut")
        assertEquals(decodes, Work.imageDecodes)
        mount.calibrate()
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
        val mount = TapMount(rule)
        mount.mount(listOf(tileRow))
        mount.tapTile("a")
        mount.calibrate()
    }

    @Test
    fun anUncutReplyHasNoNotice() {
        val reply = fold("Look:\n\n![a]($dot)", "After.", listOf(0 to false, 0 to false))
        assertFalse("shortened", reply.shortened)
        assertEquals(listOf(dot), images(rows(reply)).map { it.data })
        TapMount(rule).mount(emptyList()) { Footer(reply) }
        rule.onNodeWithText(SHORTENED).assertDoesNotExist()
    }
}
