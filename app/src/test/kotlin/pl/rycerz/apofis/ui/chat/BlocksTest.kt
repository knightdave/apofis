package pl.rycerz.apofis.ui.chat

import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import pl.rycerz.apofis.chat.AssistantReply
import pl.rycerz.apofis.ui.markdown.BlockKind
import pl.rycerz.apofis.ui.markdown.CHUNK
import pl.rycerz.apofis.ui.markdown.replyBlocks
import pl.rycerz.apofis.ui.markdown.DisplayChunk
import pl.rycerz.apofis.ui.markdown.MdBlock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class BlocksTest {
    private fun split(text: String) = replyBlocks(text).map { b ->
        val source = b.chunks.joinToString("") { c ->
            (c as? DisplayChunk.Code)?.text ?: (c as DisplayChunk.Blocks).blocks.joinToString("") { (it as MdBlock.Paragraph).text.text }
        }
        Triple(source, b.kind == BlockKind.CODE, b.lang)
    }

    /** The plain text a row shows (paragraphs only, which is all these tests use). */
    private val TextRow.text: String
        get() = when (val c = chunk) {
            is DisplayChunk.Literal -> c.text
            is DisplayChunk.Code -> c.text
            is DisplayChunk.Blocks -> c.blocks.joinToString("\n\n") { (it as MdBlock.Paragraph).text.text }
            is DisplayChunk.TableSlice -> error("no tables here")
        }

    /** What a fresh parse of [text] renders: chunk and kind per row. */
    private fun fresh(text: String) = replyRows("r1", text).map { it.chunk to it.kind }

    @Test
    fun paragraphsAndFencedCode() {
        val text = "First line\nsame paragraph\n\n```kotlin\nval x = 1\n\nval y = 2\n```\nAfter code"
        assertEquals(
            listOf(
                Triple("First line\nsame paragraph", false, ""),
                Triple("val x = 1\n\nval y = 2", true, "kotlin"),
                Triple("After code", false, ""),
            ),
            split(text),
        )
    }

    @Test
    fun streamingMatchesAFreshParseAtEveryLength() {
        val full = "# Title\n\nOne **bold** https://a.example\nSetext\n===\n\n- a\n\n  more\n- [x] b\n\n3. c\nafter\n\n> q\n> | a |\n> |-|\n\n" +
            "| h | i |\n|:-|-:\n| 1 | 2 |\nTwo words here\n  \n---\n<div>\n**x**\n</div>\n\n![a](https://c.d/i.png)\n\n" +
            "```sh\necho hi\n```\n1. step\n   ```\n   in a list\n   ```\n2. next\n```\nopen\n  \n```\n\nab\n``\n``x\n `\n````\n" +
            "```py\ncode ``\n `\n  ```  \nafter\r\n```\r\nx\r\n```"
        val live = ReplyText()
        for (end in 1..full.length) {
            val text = full.substring(0, end)
            assertEquals("at $end", fresh(text), live.update("r1", text).map { it.chunk to it.kind })
        }
    }

    @Test
    fun appendingOneCharacterKeepsEveryClosedRow() {
        val text = "word ".repeat(19).trimEnd().plus("!!!!\n\n").repeat(1000) // 1000 closed paragraphs
        val live = ReplyText()
        val before = live.update("r1", text)
        assertEquals(1000, before.size)
        val after = live.update("r1", text + "x")
        for (i in 0 until 999) assertSame("row $i", before[i], after[i])
        assertEquals("x", after.last().text)
        assertEquals((0..1000).map { "r1/b$it/c0" }, after.map { it.key })
    }

    @Test
    fun longSingleParagraphIsChunked() {
        val text = "word ".repeat(20_000) // 100000 characters, no line break
        val rows = ReplyText().update("r1", text)
        assertTrue(rows.size > 1)
        assertTrue(rows.all { it.text.length <= CHUNK })
        assertEquals(text.trimEnd(), rows.joinToString("") { it.text })
        assertEquals(listOf(true) + List(rows.size - 1) { false }, rows.map { it.first })
        assertEquals(List(rows.size - 1) { true } + false, rows.map { it.joinBelow })
    }

    @Test
    fun longCodeBlockIsChunkedAndStaysCode() {
        val body = (1..3000).joinToString("\n") { "line $it of the listing" }
        val text = "```txt\n$body\n```\nDone"
        val rows = ReplyText().update("r1", text)
        val code = rows.filter { it.kind == BlockKind.CODE }
        assertTrue(code.size > 1)
        assertTrue(code.all { it.text.length <= CHUNK && it.lang == "txt" })
        assertEquals(body, code.joinToString("\n") { it.text })
        assertEquals("Done" to BlockKind.TEXT, rows.last().let { it.text to it.kind })

        val live = ReplyText()
        for (end in 1..text.length step 7) live.update("r1", text.substring(0, end))
        assertEquals(rows, live.update("r1", text))
    }

    @Test
    fun everyReplyHasAFooter() {
        val rows = ChatRows(ZoneId.of("UTC"))
        val finished = rows.rows(listOf(AssistantReply("r1", emptyList(), "Done.", 0.0)))
        assertEquals(FooterRow::class, finished.last()::class)
        assertEquals("r1/end", finished.last().key)
        val empty = rows.rows(listOf(AssistantReply("r2", emptyList(), "", 0.0)))
        assertEquals(listOf("r2/end"), empty.filter { it !is DateRow }.map { it.key })
    }
}
