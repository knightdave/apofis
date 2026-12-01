package xyz.rycerz.apofis.ui.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Bare addresses inside parsed Markdown (SPEC P07a1): with `links = true` the recognizer runs in the inline parse of each
 * container. A row asserts the whole blocks of its source (types, shown text and spans in order), and every wrong row of
 * a test is named at once.
 */
class MarkdownAutolinkTest {
    private fun p(x: String) = parseMarkdown(x, links = true)

    private fun text(text: String, vararg spans: MdSpan) = MdText(text, spans.toList())
    private fun para(text: String, vararg spans: MdSpan) = MdBlock.Paragraph(text(text, *spans))
    private fun bullet(task: Boolean, vararg blocks: MdBlock) =
        MdBlock.ListBlock(false, 1, listOf(MdListItem(task, false, blocks.toList())))
    private fun table(header: List<MdText>, vararg rows: List<MdText>) = MdBlock.Table(header, header.map { Align.START }, rows.toList())

    private fun link(start: Int, end: Int, url: String) = MdSpan(start, end, SpanKind.LINK, url)
    private fun strong(start: Int, end: Int) = MdSpan(start, end, SpanKind.STRONG)
    private fun emphasis(start: Int, end: Int) = MdSpan(start, end, SpanKind.EMPHASIS)
    private fun strike(start: Int, end: Int) = MdSpan(start, end, SpanKind.STRIKE)
    private fun code(start: Int, end: Int) = MdSpan(start, end, SpanKind.CODE)

    private data class Row(val source: String, val blocks: List<MdBlock>)

    private fun row(source: String, vararg blocks: MdBlock) = Row(source, blocks.toList())

    /** A source shown exactly as written, in one paragraph with [spans]. */
    private fun literal(source: String, vararg spans: MdSpan) = row(source, para(source, *spans))

    /** On one line, a long run of one character as `p{2030}`, so a wrong row can be read. */
    private fun short(x: Any) = x.toString().replace("\n", "\\n").replace(Regex("(.)\\1{19,}")) { "${it.groupValues[1]}{${it.value.length}}" }

    /** Every row parses, with links, to exactly its blocks. */
    private fun check(vararg rows: Row) {
        val wrong = rows.mapNotNull { r ->
            val got = p(r.source)
            if (got == r.blocks) null else "${short(r.source)}\n  want ${short(r.blocks)}\n  got  ${short(got)}"
        }
        assertTrue(wrong.joinToString("\n", prefix = "\n"), wrong.isEmpty())
    }

    @Test
    fun bareAddressIsALinkEverywhere() {
        val wiki = "https://en.wikipedia.org/wiki/X_(Y)"
        check(
            row("see https://a.b/x.", para("see https://a.b/x.", link(4, 17, "https://a.b/x"))),
            row("# h https://a.b", MdBlock.Heading(1, text("h https://a.b", link(2, 13, "https://a.b")))),
            row("| a |\n|---|\n| see https://a.b |", table(listOf(text("a")), listOf(text("see https://a.b", link(4, 15, "https://a.b"))))),
            row("- item https://a.b", bullet(false, para("item https://a.b", link(5, 16, "https://a.b")))),
            row("> q https://a.b", MdBlock.Quote(listOf(para("q https://a.b", link(2, 13, "https://a.b"))))),
            row("see $wiki now", para("see $wiki now", link(4, 39, wiki))),
            row("see https://a.b/x_y!z now", para("see https://a.b/x_y!z now", link(4, 21, "https://a.b/x_y!z"))),
            row("\\<https://a.b\\>", para("<https://a.b>", link(1, 12, "https://a.b"))),
            // The angle autolink is the parser's own link: exactly one, never a second one over it.
            row("<https://a.b>", para("https://a.b", link(0, 11, "https://a.b"))),
            // Two in one run, and two in one container with a style between them.
            literal("see https://a.example and https://b.example", link(4, 21, "https://a.example"), link(26, 43, "https://b.example")),
            row(
                "https://a.example *x* https://b.example",
                para("https://a.example x https://b.example", link(0, 17, "https://a.example"), emphasis(18, 19), link(20, 37, "https://b.example")),
            ),
        )
    }

    @Test
    fun inlineHtmlRegionsStayPlain() {
        val b = "https://b.example"
        check(
            literal("before <b>see https://a.example now</b> after $b", link(46, 63, b)),
            row(
                "<span><b>**https://a.example**</b></span> and $b",
                para("<span><b>https://a.example</b></span> and $b", strong(9, 26), link(42, 59, b)),
            ),
            literal("<span title=\"https://a.example\">x</span> then $b", link(46, 63, b)),
            literal("line<br>see https://a.example now", link(12, 29, "https://a.example")),
            literal("x <img src=\"a.png\"/> https://a.example", link(21, 38, "https://a.example")),
            literal("see <!-- https://a.example --> $b", link(31, 48, b)),
            literal("<b>see https://a.example"),
            literal("see https://a.example </b> and $b", link(31, 48, b)),
            literal("<b> see https://a.b now </b>"),
            // A region holds across a soft and a hard line break of its container.
            literal("before <b>one\nsee https://a.example now</b> after $b", link(50, 67, b)),
            row("before <b>one  \nsee https://a.example now</b> after $b", para("before <b>one\nsee https://a.example now</b> after $b", link(50, 67, b))),
            // Without a closer, which would exclude the text before it whatever the break did.
            literal("<b>one\nsee https://a.example"),
            row("<b>one  \nsee https://a.example", para("<b>one\nsee https://a.example")),
            // Each open tag of one name counts: the second `</b>` crosses `<i>`.
            literal("x <b><b></b><i>x</b></i></b> after $b"),
            // The stray closer excludes both earlier text nodes, not only the last.
            row(
                "see https://a.example *x* and https://c.example </b> and $b",
                para("see https://a.example x and https://c.example </b> and $b", emphasis(22, 23), link(55, 72, b)),
            ),
        )
    }

    @Test
    fun crossedTagsStayPlainToTheContainerEnd() {
        val next = para("next https://b.example", link(5, 22, "https://b.example"))
        check(
            row("before <b><i>inside</b> see https://a.example now\n\nnext https://b.example", para("before <b><i>inside</b> see https://a.example now"), next),
            // The cross alone suppresses only what comes after the crossed closer.
            literal("see https://x.example <b><i>in</b> then https://a.example", link(4, 21, "https://x.example")),
            // A stray closer after the cross still excludes what came before it.
            row("see https://x.example <b><i>x</b></u>\n\nnext https://b.example", para("see https://x.example <b><i>x</b></u>"), next),
        )
    }

    @Test
    fun blockBoundariesKeepTheirOrigin() {
        val b = "https://b.example"
        val image = "![see https://a.example](https://x.y/i.png)"
        assertEquals(parseMarkdown(image), p(image))
        check(
            row("<div>\nhttps://a.example\n</div>\n\nafter $b", para("<div>\nhttps://a.example\n</div>"), para("after $b", link(6, 23, b))),
            // A line that starts with a comment is an HTML block.
            literal("<!-- https://a.example --> $b"),
            row("<b>open https://a.example\n\nnext $b", para("<b>open https://a.example"), para("next $b", link(5, 22, b))),
            row(image, MdBlock.Image("see https://a.example", "https://x.y/i.png")),
            row("see ![https://a.example](x.png) now", para("see https://a.example now")),
            row("see ![https://a.example](https://x.y/i.png) now", para("see https://a.example now", link(4, 21, "https://x.y/i.png"))),
            row("see `https://a.example` and $b", para("see https://a.example and $b", code(4, 21), link(26, 43, b))),
            row("[https://a.example](https://c.d) and $b", para("https://a.example and $b", link(0, 17, "https://c.d"), link(22, 39, b))),
            row("[https://a.example](relative) and $b", para("https://a.example and $b", link(22, 39, b))),
        )
    }

    @Test
    fun splitByMarkupIsPlain() {
        check(
            row("https://a.b/_x_", para("https://a.b/x", emphasis(12, 13))),
            row("https://a.b/*x*", para("https://a.b/x", emphasis(12, 13))),
            row("**https://a.b**/path", para("https://a.b/path", strong(0, 11))),
            row("**https://a.b**.other/path", para("https://a.b.other/path", strong(0, 11))),
            row("~~https://a.b~~x", para("https://a.bx", strike(0, 11))),
            row("~~see **https://a.b**.~~/path", para("see https://a.b./path", strike(0, 16), strong(4, 15))),
            row("see https://a.b`/path` now", para("see https://a.b/path now", code(15, 20))),
            row("**https://a.b/(x**)", para("https://a.b/(x)", strong(0, 14))),
        )
    }

    @Test
    fun styledAddressesLinkLikeBodyText() {
        val a = "https://a.b"
        check(
            row("(**https://a.b**)", para("($a)", strong(1, 12), link(1, 12, a))),
            row("**https://a.b**.", para("$a.", strong(0, 11), link(0, 11, a))),
            row("**https://a.b** x", para("$a x", strong(0, 11), link(0, 11, a))),
            row("*see https://a.b*", para("see $a", emphasis(0, 15), link(4, 15, a))),
            row("~~see **https://a.b**.~~", para("see $a.", strike(0, 16), strong(4, 15), link(4, 15, a))),
            row("(~~see **https://a.b**~~)", para("(see $a)", strike(1, 16), strong(5, 16), link(5, 16, a))),
            row("see https://a.b `code` now", para("see $a code now", link(4, 15, a), code(16, 20))),
        )
    }

    @Test
    fun sourceCapCountsTheMarkdownSource() {
        fun shown(source: String) = source.replace("&amp;", "&").replace("\\_", "_")
        fun address(start: String, p: Int, length: Int) = (start + "p".repeat(p)).also { assertEquals(length, it.length) }
        val entity = "https://a.example/?x=1&amp;y="
        val escape = "https://a.example/x\\_"
        val entityAtCap = address(entity, 2_019, 2_048)
        val entityOver = address(entity, 2_020, 2_049)
        val escapeAtCap = address(escape, 2_027, 2_048)
        val escapeOver = address(escape, 2_028, 2_049)
        // What is shown is shorter than the source: the cap is not on it.
        assertEquals(2_045, shown(entityOver).length)
        check(
            row("see $entityAtCap now", para("see ${shown(entityAtCap)} now", link(4, 2_048, shown(entityAtCap)))),
            row("see $entityOver now", para("see ${shown(entityOver)} now")),
            row("see $escapeAtCap now", para("see ${shown(escapeAtCap)} now", link(4, 2_051, shown(escapeAtCap)))),
            row("see $escapeOver now", para("see ${shown(escapeOver)} now")),
            row("see https://a.b/?x=1&amp;y=2 now", para("see https://a.b/?x=1&y=2 now", link(4, 24, "https://a.b/?x=1&y=2"))),
        )
    }

    @Test
    fun aTaskMarkerOverchargeDeclinesLocally() {
        fun addr(n: Int) = ("https://a.example/" + "p".repeat(n - 18)).also { assertEquals(n, it.length) }
        fun task(address: String, vararg spans: MdSpan) = bullet(true, para("see $address", *spans))
        check(
            // The marker's 4 units are charged to the run that held them: bound 2,052, declined, plain text.
            row("- [ ] see ${addr(2_048)}", task(addr(2_048))),
            // Ruling N59: the first bound over the cap is 2,049, which any charge under four would miss.
            row("- [ ] see ${addr(2_045)}", task(addr(2_045))),
            row("- [ ] see ${addr(2_044)}", task(addr(2_044), link(4, 2_048, addr(2_044)))),
            row("- see ${addr(2_048)}", bullet(false, para("see ${addr(2_048)}", link(4, 2_052, addr(2_048))))),
            // A styled run is its own: its source is 2,048, the marker is not in it.
            row("- [ ] see **${addr(2_048)}**", task(addr(2_048), strong(4, 2_052), link(4, 2_052, addr(2_048)))),
        )
    }

    @Test
    fun defaultIsOff() {
        assertEquals(listOf(para("https://a.b")), parseMarkdown("https://a.b"))
    }

    /** The inputs of the older parser tests, none with a bare address: links change nothing in them (A34). */
    @Test
    fun linksOnlyAddLinkSpans() {
        val inputs = listOf(
            "**b** *i* ~~s~~ `c` [l](https://x.y)", // inlineSpans
            "- [ ] open\n- [x] done\n- plain", // taskItems
            "| a | b | c |\n|:--|:-:|--:|\n| 1 | 2 |", "| a |\n|---|\n| 1 | 2 | 3 |", // tableWithAlignment
            "<div>\n**hi** [site](https://x.y)\n</div>", "<details>\n<summary>*s*</summary>\n\ntext", // rawHtmlBlocksAreLiteral
            "![alt](https://x.y/i.png)", "![alt](javascript:x)", "see ![alt](https://x.y/i.png) here", "[![alt](https://x.y/i.png)](https://a.b)", // imageOnlyParagraph
            "1. one\n\n   two\n2. three", "- a\n  - b\n- c", // looseAndTightLists
            "<script>alert(1)</script>", "a <b>c</b>", "<div>\nx\n</div>", // htmlIsLiteral
        )
        for (x in inputs) assertEquals(x, parseMarkdown(x), p(x))
    }

    @Test
    fun aSplitBareLinkKeepsItsTarget() {
        val address = "https://a.example/" + "p".repeat(2_000)
        val pieces = sliceBlocks(p("see $address")).map { ((it as DisplayChunk.Blocks).blocks.single() as MdBlock.Paragraph).text }
        // Cuts at 4 and at 1,504.
        assertEquals(listOf(4, 1_500, 518), pieces.map { it.text.length })
        assertEquals(emptyList<MdSpan>(), pieces[0].spans)
        for (piece in pieces.drop(1)) assertEquals(listOf(link(0, piece.text.length, address)), piece.spans)
        assertEquals(address, pieces[1].text + pieces[2].text)
    }

    @Test
    fun aBareLinkInACutListItemKeepsItsTarget() {
        val address = "https://a.example/" + "p".repeat(1_500)
        assertEquals(1_518, address.length)
        val chunks = sliceBlocks(p("- " + "word ".repeat(400) + address))
        assertTrue("no literal: ${chunks.map { it::class.simpleName }}", chunks.all { it is DisplayChunk.Blocks })
        val pieces = chunks.map { chunk ->
            val list = (chunk as DisplayChunk.Blocks).blocks.single() as MdBlock.ListBlock
            (list.items.single().blocks.single() as MdBlock.Paragraph).text
        }
        // The paragraph of 3,518 is cut at 1,500, 2,000 and 3,500: the address spans the last two pieces.
        assertEquals(listOf(1_500, 500, 1_500, 18), pieces.map { it.text.length })
        assertEquals(listOf(emptyList<MdSpan>(), emptyList()), pieces.take(2).map { it.spans })
        for (piece in pieces.drop(2)) assertEquals(listOf(link(0, piece.text.length, address)), piece.spans)
        assertEquals(address, pieces[2].text + pieces[3].text)
    }

    // ---- Added to the specification's tests ----

    /** A tap opens what the recognizer made of the address: `https://` before `www.`, the scheme in lower case (A17). */
    @Test
    fun theTargetIsTheRecognizersNotTheShownLabel() {
        check(
            literal("www.c.de", link(0, 8, "https://www.c.de")),
            literal("HTTPS://A.B", link(0, 11, "https://A.B")),
            // Styled and followed by a full stop: found only if the tail is read for these starts too.
            row("**www.a.example**.", para("www.a.example.", strong(0, 13), link(0, 13, "https://www.a.example"))),
            row("**HTTPS://a.b**.", para("HTTPS://a.b.", strong(0, 11), link(0, 11, "https://a.b"))),
        )
    }

    /**
     * In a table cell `\|` shows as `|`, and the source spans of the cell's text are one unit short for each. A shortfall
     * beside a label cancels out of its bound, and no address holding a `|` links (the target gate refuses it): the cap
     * holds in a cell too (A35).
     */
    @Test
    fun anEscapedPipeInACellCannotPassTheCap() {
        fun address(p: Int) = "https://a.example/?x=1&amp;y=" + "p".repeat(p)
        fun shown(source: String) = source.replace("&amp;", "&").replace("\\|", "|")
        fun cell(source: String) = "| h |\n|---|\n| $source |"
        fun cellShows(source: String, vararg spans: MdSpan) = table(listOf(text("h")), listOf(text(shown(source), *spans)))
        val atCap = address(2_019)
        val over = address(2_020)
        // 2,049 source units and 2,048 shown, the extra one a backslash: a link here would be over the cap.
        val piped = "https://a.example/a\\|" + "p".repeat(2_028)
        assertEquals(listOf(2_048, 2_049, 2_049), listOf(atCap.length, over.length, piped.length))
        check(
            row(cell("a\\|b $atCap"), cellShows("a\\|b $atCap", link(4, 2_048, shown(atCap)))),
            row(cell("a\\|b $over"), cellShows("a\\|b $over")),
            row(cell("see $piped"), cellShows("see $piped")),
        )
    }

    /** Position 0 of a run starts an address only behind a boundary in the shown text, whatever node holds it. */
    @Test
    fun aRunStartsOnlyAtAShownBoundary() {
        val a = "https://a.example"
        check(
            row("`x`$a", para("x$a", code(0, 1))),
            row("**x**www.example.com", para("xwww.example.com", strong(0, 1))),
            row("`x(`$a", para("x($a", code(0, 2), link(2, 19, a))),
            row("**x**  \n$a", para("x\n$a", strong(0, 1), link(2, 19, a))),
        )
    }

    /** Tags inside a link's text or an image's alt open and close regions too, and each table cell has its own (A12). */
    @Test
    fun htmlRegionsReachLinkTextAndStayInTheirCell() {
        val a = "https://a.example"
        val b = "https://b.example"
        check(
            row("[<b>x](https://c.d) see $a", para("<b>x see $a", link(0, 4, "https://c.d"))),
            row("![<i>](x.png) see $a", para("<i> see $a")),
            row("<b>[</b>](https://c.d) see $a", para("<b></b> see $a", link(3, 7, "https://c.d"), link(12, 29, a))),
            row(
                "| <b> $a | $b |\n|---|---|\n| $a </b> | $b |",
                table(
                    listOf(text("<b> $a"), text(b, link(0, 17, b))),
                    listOf(text("$a </b>"), text(b, link(0, 17, b))),
                ),
            ),
        )
    }

    /** A self-closing tag opens nothing whatever its name, and tag names match in any case. */
    @Test
    fun tagNamesMatchInAnyCaseAndASelfClosingTagOpensNothing() {
        val a = "https://a.example"
        check(
            literal("x <span/> $a", link(10, 27, a)),
            literal("<B>x</b> $a", link(9, 26, a)),
            literal("<BR> $a", link(5, 22, a)),
        )
    }

    /** What may follow an address inside the closing style: every closer and delimiter, not only punctuation (A13). */
    @Test
    fun aStyledAddressMayBeFollowedByAnyCloserOrDelimiter() {
        val a = "https://a.b"
        check(
            row("[**$a**]", para("[$a]", strong(1, 12), link(1, 12, a))),
            row("{**$a**}", para("{$a}", strong(1, 12), link(1, 12, a))),
            // The tilde in the shown text closes the one before the address.
            row("*~$a*~", para("~$a~", emphasis(0, 12), link(1, 12, a))),
        )
    }

    /** Past the nesting cap blocks are flattened into the deepest container, their links with them. */
    @Test
    fun linksSurviveTheFlatteningAtTheNestingCap() {
        val a = "https://a.example"
        var quoted: MdBlock = para(a, link(0, 17, a))
        var listed: MdBlock = quoted
        repeat(MAX_NESTING) {
            quoted = MdBlock.Quote(listOf(quoted))
            listed = MdBlock.ListBlock(true, 1, listOf(MdListItem(false, false, listOf(listed))))
        }
        check(
            row("> ".repeat(MAX_NESTING + 1) + a, quoted),
            row("1. ".repeat(MAX_NESTING + 1) + a, listed),
        )
    }

    /** The row builder parses a text block without tables: links are found there too, by their own parser. */
    @Test
    fun linksWorkWithTablesOff() {
        val source = "| a |\n|---|\n| https://a.example |"
        assertEquals(listOf(para(source, link(14, 31, "https://a.example"))), parseMarkdown(source, tables = false, links = true))
        assertEquals(listOf(para(source)), parseMarkdown(source, tables = false))
    }

    // ---- One shown token and one delimiter count in a container, whatever nodes show the text ----

    /**
     * The first `http://`, `https://` or `www.` of a shown token claims it up to the next terminator: only an address that
     * starts there may link, and nothing later in the token gets a second try.
     */
    @Test
    fun theFirstStartInAShownTokenClaimsItAcrossNodes() {
        val a = "https://a.example/"
        val inner = "(www.b.example"
        val www = "https://www.b.example"
        check(
            // Unstyled, the whole outer address, as in the recognizer alone.
            literal("$a$inner", link(0, 32, "$a$inner")),
            // The outer address reaches over two runs: it links nothing, and neither does the one inside it.
            row("$a**$inner**", para("$a$inner", strong(18, 32))),
            row("$a*(https://b.example*", para("$a(https://b.example", emphasis(18, 36))),
            // The first start stands in text that is never searched: code, a link, a refused link, a picture.
            row("`$a`$inner", para("$a$inner", code(0, 18))),
            row("[$a](https://c.d)$inner", para("$a$inner", link(0, 18, "https://c.d"))),
            row("[$a](relative)$inner", para("$a$inner")),
            row("![$a](https://x.y/i.png)$inner", para("$a$inner", link(0, 18, "https://x.y/i.png"))),
            // A refused start claims too.
            literal("x$a$inner"),
            row("x$a**$inner**", para("x$a$inner", strong(19, 33))),
            // A start split over two nodes claims its token, from code or from a style.
            row("`ht`tps://a.example/$inner", para("$a$inner", code(0, 2))),
            row("**ht**tps://a.example/$inner", para("$a$inner", strong(0, 2))),
            // Unsearched text in the middle of the token does not end the claim.
            row("$a`x`$inner", para("${a}x$inner", code(18, 19))),
            // A real terminator ends it, whatever node shows it, and the next token is judged afresh.
            row("$a**x** www.b.example", para("${a}x www.b.example", strong(18, 19), link(20, 33, www))),
            row("x$a**x** www.b.example", para("x${a}x www.b.example", strong(19, 20), link(21, 34, www))),
            row("$a`x y`$inner", para("${a}x y$inner", code(18, 21), link(22, 35, www))),
            row("`$a`\n$inner", para("$a\n$inner", code(0, 18), link(20, 33, www))),
            row("$a**x**\"www.b.example", para("${a}x\"www.b.example", strong(18, 19), link(20, 33, www))),
            // A terminator need not be a boundary: behind `>` nothing starts.
            row("$a**x**>www.b.example", para("${a}x>www.b.example", strong(18, 19))),
            // The next paragraph or table cell is free of the claim.
            row("`$a`\n\n$inner", para(a, code(0, 18)), para(inner, link(1, 14, www))),
            row("| `$a` | $inner |\n|---|---|", table(listOf(text(a, code(0, 18)), text(inner, link(1, 14, www))))),
            // Only the three starts claim: another scheme, an unfinished start and an ordinary word do not.
            row("ftp://a.example/**$inner**", para("ftp://a.example/$inner", strong(16, 30), link(17, 30, www))),
            row("https:/**$inner**", para("https:/$inner", strong(7, 21), link(8, 21, www))),
            literal("see(www.c.de)", link(4, 12, "https://www.c.de")),
            row("**see**(www.c.de)", para("see(www.c.de)", strong(0, 3), link(4, 12, "https://www.c.de"))),
        )
    }

    /**
     * `*`, `_` and `~` are counted over the shown text of the container: after an odd number of one, an address ending in it
     * stays plain (A30), and a run of it right before an address takes as many off its end (A5).
     */
    @Test
    fun delimitersAreCountedOverTheShownTextOfTheContainer() {
        val x = "https://a.example/x"
        val tilde = "$x~"
        check(
            // One earlier tilde: plain, with styled words between as without.
            literal("~approx b $tilde"),
            row("~approx **b** $tilde", para("~approx b $tilde", strong(8, 9))),
            // A line break ends a token, not the count.
            literal("~approx\n$tilde"),
            // Text that is never searched is counted: code, a link, raw HTML, a refused address.
            row("`~` $tilde", para("~ $tilde", code(0, 1))),
            row("[~](https://c.d) $tilde", para("~ $tilde", link(0, 1, "https://c.d"))),
            literal("<i title=\"~\"></i> $tilde"),
            row("xhttps://q.example/~ **b** $tilde", para("xhttps://q.example/~ b $tilde", strong(21, 22))),
            // The star and the underscore alike, and the delimiter of an earlier address counts.
            row("\\*approx **b** $x*", para("*approx b $x*", strong(8, 9))),
            row("snake_case **b** ${x}_", para("snake_case b ${x}_", strong(11, 12))),
            row("https://a.example/_ **b** ${x}_", para("https://a.example/_ b ${x}_", link(0, 19, "https://a.example/_"), strong(20, 21))),
            // After an even number it is part of the path, wherever the two are shown.
            row("~a **~b** $tilde", para("~a ~b $tilde", strong(3, 5), link(6, 26, tilde))),
            row("~a **b** ~c $tilde", para("~a b ~c $tilde", strong(3, 4), link(8, 28, tilde))),
            // The markers of a style are not shown, so they are not counted.
            row("~~a~~ *b* __c__ $tilde", para("a b c $tilde", strike(0, 1), emphasis(2, 3), strong(4, 5), link(6, 26, tilde))),
            row("_a_ ${x}_", para("a ${x}_", emphasis(0, 1), link(2, 22, "${x}_"))),
            // A run right before the address, shown by other nodes: its copies leave the end of the address.
            literal("~$tilde", link(1, 20, x)),
            row("`~`**$tilde**", para("~$tilde", code(0, 1), strong(1, 21), link(1, 20, x))),
            row("`~`**~$x~~**", para("~~$x~~", code(0, 1), strong(1, 23), link(2, 21, x))),
            row("`**`$x**", para("**$x**", code(0, 2), link(2, 21, x))),
            // The next paragraph or table cell counts from nothing.
            row("~approx\n\n**b** $tilde", para("~approx"), para("b $tilde", strong(0, 1), link(2, 22, tilde))),
            row("| ~ | **b** $tilde |\n|---|---|", table(listOf(text("~"), text("b $tilde", strong(0, 1), link(2, 22, tilde))))),
        )
    }

    /** The same two rules over thousands of short runs in one container. */
    @Test
    fun thousandsOfShortStyledRunsShareOneTokenAndOneCount() {
        fun shown(source: String) = (p(source).single() as MdBlock.Paragraph).text
        fun links(of: MdText) = of.spans.filter { it.kind == SpanKind.LINK }

        // 4,999 styled runs of one tilde and one of a letter: the number before the first address is odd, the number before
        // the second, with the first one's own tilde, even.
        val counted = shown("*~* ".repeat(4_999) + "*a* **https://a.example/x~** **https://a.example/y~**")
        val second = link(10_021, 10_041, "https://a.example/y~")
        assertEquals(listOf(second), links(counted))
        val countedStyles = List(5_000) { emphasis(2 * it, 2 * it + 1) } + strong(10_000, 10_020) + strong(10_021, 10_041)
        assertEquals(MdText("~ ".repeat(4_999) + "a https://a.example/x~ https://a.example/y~", countedStyles + second), counted)

        // One shown token over 10,001 runs. Its first start claims it and links nothing, so the start deep inside is never
        // tried; the token after the space links.
        val claimed = shown("https://a.example/" + "*a*.".repeat(5_000) + "**(www.b.example** www.c.de")
        val after = link(10_033, 10_041, "https://www.c.de")
        assertEquals(listOf(after), links(claimed))
        val claimedStyles = List(5_000) { emphasis(18 + 2 * it, 19 + 2 * it) } + strong(10_018, 10_032)
        assertEquals(MdText("https://a.example/" + "a.".repeat(5_000) + "(www.b.example www.c.de", claimedStyles + after), claimed)
    }
}
