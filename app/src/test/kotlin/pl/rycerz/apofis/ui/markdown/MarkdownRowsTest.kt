package pl.rycerz.apofis.ui.markdown

import androidx.compose.ui.graphics.Color
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import pl.rycerz.apofis.chat.AssistantReply
import pl.rycerz.apofis.ui.chat.ChatRows
import pl.rycerz.apofis.ui.chat.ReplyText
import pl.rycerz.apofis.ui.chat.TextRow
import pl.rycerz.apofis.ui.chat.replyRows

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class MarkdownRowsTest {
    private fun allRows(text: String) =
        ChatRows(ZoneId.of("UTC")).rows(listOf(AssistantReply("r1", emptyList(), text, 0.0))).filterIsInstance<TextRow>()

    private fun chunks(text: String) = replyBlocks(text).single().chunks

    private fun para(text: String) = MdBlock.Paragraph(MdText(text, emptyList()))
    private fun cells(vararg t: String) = t.map { MdText(it, emptyList()) }

    private fun blocksOf(rows: List<TextRow>) = rows.flatMap { (it.chunk as DisplayChunk.Blocks).blocks }

    private fun allLiteral(rows: List<TextRow>) = rows.isNotEmpty() && rows.all { it.chunk is DisplayChunk.Literal }
    private fun allBlocks(rows: List<TextRow>) = rows.isNotEmpty() && rows.all { it.chunk is DisplayChunk.Blocks }

    private fun codeChunks(rows: List<TextRow>) = rows.filter { it.kind == BlockKind.CODE }.map { it.chunk as DisplayChunk.Code }

    /** Feeds [text] in steps of [step] characters; every step must look like a fresh parse of that prefix. */
    private fun streamed(text: String, step: Int): List<TextRow> {
        val live = ReplyText()
        var rows = emptyList<TextRow>()
        for (end in (step until text.length step step) + text.length) {
            rows = live.update("r1", text.substring(0, end))
            assertEquals("at $end", replyRows("r1", text.substring(0, end)), rows)
            assertEquals("unique keys at $end", rows.size, rows.map { it.key }.toSet().size)
        }
        return rows
    }

    @Test
    fun aReplyArrivingInPiecesLooksAsItDoesStored() {
        val sample = "# Title\n\nIntro with **bold** and [a link](https://example.com).\n\n" +
            "word ".repeat(290) + "*emphasis across the cut " + "more ".repeat(10) + "end*\n\n" +
            "1. first\n\n   more about first\n\n2. second\n   - nested\n     - deeper\n\n" +
            "| a | b |\n|:-|-:|\n| 1 | 2 |\n\n> quoted\n> text\n\n" +
            "```sh\necho 'a\n``` not a closer\n```\n\n## Code\n\n```kotlin\nval x = 1\n```"
        val rows = streamed(sample, 1)
        assertEquals(allRows(sample), rows)
        assertTrue(rows.any { it.chunk is DisplayChunk.TableSlice })
        assertEquals(2, codeChunks(rows).size)
    }

    @Test
    fun aLongParagraphAndListKeepTheirStylesAndNumbersAcrossCuts() {
        val text = "word ".repeat(290) + "**strong across the cut " + "more ".repeat(10) + "end**" + " tail".repeat(480)
        val slices = chunks(text).map { ((it as DisplayChunk.Blocks).blocks.single() as MdBlock.Paragraph).text }
        assertTrue(slices.size >= 3)
        assertEquals((parseMarkdown(text).single() as MdBlock.Paragraph).text.text, slices.joinToString("") { it.text })
        // the style is on both sides of the cut
        assertEquals(SpanKind.STRONG, slices[0].spans.single().kind)
        assertEquals(slices[0].text.length, slices[0].spans.single().end)
        assertEquals(0, slices[1].spans.single().start)

        val numbered = (7 until 207).joinToString("\n") { "$it. item number $it with a few words" } + "\n\n"
        val lists = chunks(numbered).map { (it as DisplayChunk.Blocks).blocks.single() as MdBlock.ListBlock }
        assertTrue(lists.size > 2)
        var next = 7
        for (list in lists) {
            assertEquals(next, list.start)
            next += list.items.size
        }
        assertEquals(207, next)
    }

    @Test
    fun aHugeListItemIsCutIntoPiecesThatKeepItsNumberAndCheck() {
        val rows = allRows("9. a\n10. [x] " + "word ".repeat(700) + "end\n11. b\n\n")
        val lists = blocksOf(rows).map { it as MdBlock.ListBlock }
        assertEquals(listOf(9, 10, 10, 10, 11), lists.map { it.start })
        val pieces = lists.slice(1..3).map { it.items.single() }
        assertEquals(listOf(false, true, true), pieces.map { it.continued })
        assertTrue(pieces.all { it.task && it.checked })
        assertEquals("word ".repeat(700) + "end", pieces.joinToString("") { (it.blocks.single() as MdBlock.Paragraph).text.text })
    }

    @Test
    fun aCutNeverSplitsACharacterFromItsCombiningMark() {
        val text = MdText("x".repeat(CHUNK - 1) + "a\u0301" + "y".repeat(800), emptyList())
        val slices = sliceText(text)
        assertEquals(text.text, slices.joinToString("") { it.text })
        assertTrue(slices.drop(1).none { Character.getType(it.text[0]) == Character.NON_SPACING_MARK.toInt() })
    }

    @Test
    fun aTableIsSeenInsideTextAndInAQuoteOrList() {
        val rows = allRows("Intro\n`name` | b\n:-|-:\n| 1 | 2 |\nafter")
        assertEquals(listOf(BlockKind.TEXT, BlockKind.TABLE, BlockKind.TEXT), rows.map { it.kind })
        val table = (rows[1].chunk as DisplayChunk.TableSlice).table
        assertEquals(listOf(MdText("name", listOf(MdSpan(0, 4, SpanKind.CODE))), MdText("b", emptyList())), table.header)
        assertEquals(listOf(Align.START, Align.END), table.align)
        assertEquals(listOf(cells("1", "2")), table.rows)

        for (nested in listOf("> | a |\n> |---|\n> | 1 |\n", "- item\n\n  | a |\n  |---|\n  | 1 |\n")) {
            assertTrue(nested, "Table(" in blocksOf(allRows(nested)).toString())
        }
        // the end of a table inside an item is not the end of the list
        val options = "1. **A**\n   | a | b |\n   |---|---|\n   | 1 | 2 |\n   Good for speed.\n2. **B**\n   Slow.\n3. **C**\n"
        assertEquals(3, (blocksOf(allRows(options)).single() as MdBlock.ListBlock).items.size)
    }

    @Test
    fun aLongTableIsSlicedWithOneSetOfWidthsAndAnOversizedOneIsPlainText() {
        fun table(rows: Int) = "| n | name |\n|---|---|\n" + (1..rows).joinToString("") { "| $it | item $it |\n" } + "\n"
        val slices = chunks(table(120)).map { it as DisplayChunk.TableSlice }
        assertEquals(listOf(0 to 40, 40 to 80, 80 to 120), slices.map { it.from to it.to })
        assertEquals(listOf(listOf(3, 8)), slices.map { it.widths }.distinct())
        assertEquals(listOf(true, false, false), slices.map { it.first })
        assertEquals(listOf(false, false, true), slices.map { it.last })

        // over the cell limit the table is its source, and what stands around it stays formatted, a small table too
        val over = allRows("**bold**\n\n" + table(3) + table(2_000))
        assertEquals(1, over.count { it.chunk is DisplayChunk.TableSlice })
        assertEquals(SpanKind.STRONG, (blocksOf(over.take(1)).single() as MdBlock.Paragraph).text.spans.single().kind)
        assertTrue(allLiteral(allRows("|" + "h|".repeat(101) + "\n|" + "-|".repeat(101) + "\n")))
    }

    @Test
    fun aLongReplyIsFormattedWhileItArrivesAndWhenItIsStored() {
        assertTrue(allBlocks(ReplyText().update("r1", "**bold** " + "word ".repeat(1_800))))
        // longer than the parser gets at once: read in parts, cut at blank lines
        val paragraphs = "**bold** and some more\n\n".repeat(5_000)
        assertEquals(ReplyText().apply { update("r1", paragraphs.take(paragraphs.length / 2)) }.update("r1", paragraphs), allRows(paragraphs))
        assertTrue(allBlocks(allRows(paragraphs)))
        // without a blank line it is plain
        assertTrue(allLiteral(allRows("**bold** " + "word ".repeat(20_001))))
    }

    @Test
    fun rawHtmlShowsAsItsSource() {
        for (html in listOf(
            "<div>\n**hi** [site](https://x.y)\n</div>",
            "<!--\n\n**b** [l](https://x.y)\n-->",
        )) {
            assertEquals(html, listOf(DisplayChunk.Blocks(listOf(para(html)))), allRows(html).map { it.chunk })
            streamed(html, 1)
        }
    }

    @Test
    fun hostileRepliesNeverThrow() {
        val inputs = listOf(
            "| a | b |\n|---|---|\n| 1 | 2 |\r\r> | c | d |\r> |---|---|\r> | 3 | 4 |\r\n\n",
            "|" + "h|".repeat(1000) + "\n|" + "-|".repeat(1000) + "\n",
            "| " + "y".repeat(30_000) + " |\n|---|\n| z |\n",
            "a|b\n" + "-".repeat(50_000) + "|-\n",
            "> ".repeat(300) + "| a |\n|---|\n| 1 |\n",
            "<!-- unterminated\n\n# not a heading\n\n| a |\n|---|\n",
            "\uD800 \uDC00 [x](https://\uD800.a/) \u0000 \t|\t|\n|-|-|\n",
            "x".repeat(9000) + "\n-\n\n",
            "```\r\n" + "y".repeat(20_000) + "\r\nshort\r\n```\r\n",
        )
        for (text in inputs) assertEquals(text.take(40), allRows(text), streamed(text, maxOf(1, text.length / 100)))
        // Many open brackets before many links would hang the parser: shown as plain text.
        assertTrue(allLiteral(allRows("[".repeat(6000) + "[a](https://x.y) ".repeat(300) + "\n\n")))
    }

    @Test
    fun codeIsColouredOnceItsFenceCloses() {
        val open = "Intro\n\n```py\n" + "x = 'a' # c\n".repeat(300)
        val live = ReplyText()
        assertTrue(codeChunks(live.update("r1", open)).all { it.highlighted == null })
        val closed = codeChunks(live.update("r1", "$open```\n\nafter"))
        assertTrue(closed.size > 1 && closed.all { it.highlighted?.text == it.text })
        // a finished reply whose fence never closed is coloured too
        assertTrue(codeChunks(allRows(open)).all { it.highlighted != null })
    }

    @Test
    fun aCommentKeepsItsColourAcrossCuts() {
        val pre = "val a = 1\n".repeat(130)
        val comment = "/*\n" + "comment line\n".repeat(40) + "*/"
        val text = "```kotlin\n$pre$comment\nval b = 2\n```"
        val from = text.indexOf("/*")
        val to = from + comment.length
        val colors = syntaxColors(false, Color(0xFFF9F9F9), Color(0xFF202020))
        var crossing = 0
        for (c in codeChunks(allRows(text))) {
            val shown = styled(c.highlighted!!, colors).spanStyles
            val part = maxOf(from, c.start) until minOf(to, c.start + c.text.length)
            if (part.isEmpty()) continue
            crossing++
            for (k in part) assertEquals("at $k", colors[Tone.COMMENT.ordinal], shown.single { k - c.start in it.start until it.end }.item.color)
        }
        assertTrue("the comment crosses a cut", crossing >= 2)
    }

    @Test
    fun copyGivesTheWholeBlockWithLfLineEndingsAndACodeLineIsNeverBroken() {
        val body = (1..200).joinToString("\n") { "val v$it = $it" }
        val table = "| a | b |\n|---|---|\n| 1 | 2 |"
        val text = "Para\n\n```kotlin\n$body\n```\n\n$table".replace("\n", "\r\n")
        val items = listOf(AssistantReply("r1", emptyList(), text, 0.0))
        val rows = ChatRows(ZoneId.of("UTC")).rows(items).filterIsInstance<TextRow>()
        val code = rows.filter { it.kind == BlockKind.CODE }
        assertTrue(code.size > 1) // the block is split over rows, each copies all of it
        for (row in code) assertEquals(body, row.source)
        assertEquals(table, rows.first { it.kind == BlockKind.TABLE }.source)

        val line = "x".repeat(5000)
        assertEquals(listOf(line), codeChunks(allRows("```\n$line\n```")).map { it.text })
    }
}
