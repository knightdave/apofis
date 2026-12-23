package pl.rycerz.apofis.ui.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The blocks of [text], as the rows of a reply get them. */
internal fun parseMarkdown(text: String, links: Boolean = false): List<MdBlock> =
    generateSequence(parseDocument(text)!!.firstChild) { it.next }.flatMap { blocksOf(it, links) }.toList()

class MarkdownTest {
    private fun plain(text: String) = MdText(text, emptyList())
    private fun para(text: String, vararg spans: MdSpan) = MdBlock.Paragraph(MdText(text, spans.toList()))

    @Test
    fun headingsStylesLinksAndRules() {
        assertEquals(
            listOf(
                MdBlock.Heading(2, plain("Title")),
                para(
                    "b i s c l",
                    MdSpan(0, 1, SpanKind.STRONG),
                    MdSpan(2, 3, SpanKind.EMPHASIS),
                    MdSpan(4, 5, SpanKind.STRIKE),
                    MdSpan(6, 7, SpanKind.CODE),
                    MdSpan(8, 9, SpanKind.LINK, "https://x.y"),
                ),
                MdBlock.Rule,
                para("~5 min~"), // one tilde is text
            ),
            parseMarkdown("## Title\n**b** *i* ~~s~~ `c` [l](https://x.y)\n\n---\n\n~5 min~"),
        )
    }

    @Test
    fun listsKeepNumbersNestingAndTaskBoxes() {
        fun item(text: String, task: Boolean = false, checked: Boolean = false) = MdListItem(task, checked, listOf(para(text)))
        assertEquals(
            listOf(MdBlock.ListBlock(false, 1, listOf(item("open", task = true), item("done", task = true, checked = true), item("plain")))),
            parseMarkdown("- [ ] open\n- [x] done\n- plain"),
        )
        val list = parseMarkdown("3. c\n\n   more\n\n4. d\n   - nested").single() as MdBlock.ListBlock
        assertEquals(listOf(true, 3, 2), listOf(list.ordered, list.start, list.items.size))
        assertEquals(listOf(para("c"), para("more")), list.items[0].blocks)
        assertTrue(list.items[1].blocks[1] is MdBlock.ListBlock)
    }

    @Test
    fun tablesKeepAlignmentAndHaveOneCellPerColumn() {
        assertEquals(
            listOf(MdBlock.Table(listOf(plain("a"), plain("b"), plain("c")), listOf(Align.START, Align.CENTER, Align.END), listOf(listOf(plain("1"), plain("2"), plain(""))))),
            parseMarkdown("| a | b | c |\n|:--|:-:|--:|\n| 1 | 2 |"),
        )
        assertEquals(listOf(listOf(plain("1"))), (parseMarkdown("| a |\n|---|\n| 1 | 2 | 3 |").single() as MdBlock.Table).rows)
    }

    @Test
    fun aPictureAloneIsAPictureAndOneInTextIsALink() {
        assertEquals(listOf(MdBlock.Image("alt", "https://x.y/i.png")), parseMarkdown("![alt](https://x.y/i.png)"))
        assertEquals(listOf(MdBlock.Image("alt", "")), parseMarkdown("![alt](javascript:x)"))
        assertEquals(listOf(para("see alt here", MdSpan(4, 7, SpanKind.LINK, "https://x.y/i.png"))), parseMarkdown("see ![alt](https://x.y/i.png) here"))
    }

    @Test
    fun onlyHttpAndHttpsWithAHostBecomeLinks() {
        for (source in listOf("[x](javascript:alert(1))", "[x](data:text/html,hi)", "[x](mailto:a@b.c)", "[x](/relative)", "<javascript:alert(1)>")) {
            val text = (parseMarkdown(source).single() as MdBlock.Paragraph).text
            assertTrue(source, text.spans.isEmpty())
        }
        // Android matches schemes case-sensitively.
        assertEquals("https://Example.com/P?q=1", safeUrl("HtTpS://Example.com/P?q=1"))
        for (url in listOf("http://", "https://:80/", "ftp://a.b", "https://a b", "//a.b/c", "https:a.b", "javascript://a.b/%0Aalert(1)")) {
            assertNull(url, safeUrl(url))
        }
    }

    @Test
    fun deepNestingIsCappedAndKeepsItsText() {
        fun depth(blocks: List<MdBlock>): Int = blocks.maxOfOrNull { if (it is MdBlock.Quote) 1 + depth(it.blocks) else 0 } ?: 0
        val quotes = parseMarkdown("> ".repeat(500) + "innermost")
        assertEquals(MAX_NESTING, depth(quotes))
        assertTrue("innermost" in quotes.toString())
        assertTrue("item499" in parseMarkdown((0 until 500).joinToString("\n") { "  ".repeat(it) + "- item$it" }).toString())
    }
}
