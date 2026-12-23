package pl.rycerz.apofis.ui.chat

import androidx.compose.ui.test.junit4.v2.createComposeRule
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
import pl.rycerz.apofis.api.MessageDto
import pl.rycerz.apofis.chat.AssistantReply
import pl.rycerz.apofis.chat.buildTranscript
import pl.rycerz.apofis.ui.FIXED_NOW
import pl.rycerz.apofis.ui.markdown.DisplayChunk
import pl.rycerz.apofis.ui.markdown.MdBlock
import pl.rycerz.apofis.ui.markdown.TapMount
import pl.rycerz.apofis.ui.markdown.dataUrl
import pl.rycerz.apofis.ui.markdown.pngBytes

/** The repository's bound on one stored row. Its cutter is private, so a change there is not caught here. */
private const val STORED = 400_000

/** A `data:` image in a reply whose stored row was cut shows as text, never as a broken tile. */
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

    @Test
    fun aCutAtTheClosingParenthesisIsText() {
        val img = "![a]($dot)"
        // The filler is a code block, so the text with the image stays within what the parser is given.
        fun filled(length: Int) = "```\n" + "x".repeat(length - 8) + "\n```"
        val closedRow = filled(STORED - 2 - img.length) + "\n\n" + img
        assertEquals(STORED, closedRow.length)
        val whole = filled(STORED - 1 - img.length) + "\n\n" + img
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
}
