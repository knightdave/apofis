package pl.rycerz.apofis.ui.markdown

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Bare addresses inside parsed Markdown: what becomes a link, and what never does. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class MarkdownAutolinkTest {
    private val a = "https://a.example"

    /** The link targets in [blocks], each with the text that shows it. */
    private fun links(blocks: List<MdBlock>): List<Pair<String, String?>> = blocks.flatMap { block ->
        fun of(t: MdText) = t.spans.filter { it.kind == SpanKind.LINK }.map { t.text.substring(it.start, it.end) to it.url }
        when (block) {
            is MdBlock.Paragraph -> of(block.text)
            is MdBlock.Heading -> of(block.text)
            is MdBlock.Quote -> links(block.blocks)
            is MdBlock.ListBlock -> block.items.flatMap { links(it.blocks) }
            is MdBlock.Table -> (block.header + block.rows.flatten()).flatMap(::of)
            is MdBlock.Image, MdBlock.Rule -> emptyList()
        }
    }

    private fun links(source: String) = links(parseMarkdown(source, links = true))

    @Test
    fun aBareAddressIsALinkWhereverTextStands() {
        for (source in listOf("see $a.", "# h $a", "| h |\n|---|\n| $a |", "- item $a", "> q $a", "**$a**.", "<$a>")) {
            assertEquals(source, listOf(a to a), links(source))
        }
        assertEquals(listOf("www.c.de" to "https://www.c.de"), links("go to www.c.de"))
    }

    @Test
    fun noLinkInCodeOrHtmlBlocksOrAcrossAStyle() {
        for (source in listOf(
            "`$a`",
            "<div>\n$a\n</div>",
            "[text](javascript:x)",
            // markup splits the address: what is shown is not what was written
            "**$a**/path",
            "$a/_x_",
        )) {
            assertEquals(source, emptyList<Pair<String, String?>>(), links(source))
        }
        // a markup link keeps its own target, without a second link over it
        assertEquals(listOf(a to "https://c.d"), links("[$a](https://c.d)"))
        // a refused link or picture shows its text, and an address there opens what it shows
        assertEquals(listOf(a to a), links("[$a](javascript:x)"))
        assertEquals(listOf(a to a), links("![see $a](x.png) now"))
    }

    @Test
    fun aLongAddressCutOverRowsStillOpensTheWholeAddress() {
        val address = "https://a.example/" + "p".repeat(2_000)
        val pieces = sliceBlocks(parseMarkdown("see $address", links = true))
            .map { ((it as DisplayChunk.Blocks).blocks.single() as MdBlock.Paragraph).text }
        val linked = pieces.filter { it.spans.isNotEmpty() }
        assertEquals(address, linked.joinToString("") { it.text })
        assertEquals(listOf(address), linked.map { it.spans.single().url }.distinct())
    }
}
