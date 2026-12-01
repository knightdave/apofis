package xyz.rycerz.apofis.ui.markdown

import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TableHead
import org.commonmark.ext.gfm.tables.TableRow
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.ext.task.list.items.TaskListItemMarker
import org.commonmark.ext.task.list.items.TaskListItemsExtension
import org.commonmark.node.BlockQuote
import org.commonmark.node.BulletList
import org.commonmark.node.Code
import org.commonmark.node.Emphasis
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.Link
import org.commonmark.node.ListBlock
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.Text
import org.commonmark.node.ThematicBreak
import java.net.URI
import java.util.Base64
import java.util.Collections
import java.util.IdentityHashMap
import java.net.URISyntaxException
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser

enum class SpanKind { STRONG, EMPHASIS, STRIKE, CODE, LINK }

/** A style over text[start, end); [url] only for LINK, always accepted by [safeUrl]. */
data class MdSpan(val start: Int, val end: Int, val kind: SpanKind, val url: String? = null)
data class MdText(val text: String, val spans: List<MdSpan>)
enum class Align { START, CENTER, END }
/** [continued]: a later piece of a cut item, drawn with the item's indent and checked style but no marker or task state. */
data class MdListItem(val task: Boolean, val checked: Boolean, val blocks: List<MdBlock>, val continued: Boolean = false)

sealed interface MdBlock {
    data class Paragraph(val text: MdText) : MdBlock
    data class Heading(val level: Int, val text: MdText) : MdBlock
    data class Quote(val blocks: List<MdBlock>) : MdBlock
    /** [tight]: no blank line between its items or their blocks, so blocks inside an item sit close. */
    data class ListBlock(val ordered: Boolean, val start: Int, val items: List<MdListItem>, val tight: Boolean = true) : MdBlock
    data class Table(val header: List<MdText>, val align: List<Align>, val rows: List<List<MdText>>) : MdBlock

    /**
     * A paragraph that is only an image; [url] is empty unless [safeUrl] accepts it. Nothing is ever fetched. [data] is
     * the destination when it is an inline image ([dataImage]), else empty: decoded on the phone, never handed to [url]'s
     * browser path.
     */
    data class Image(val alt: String, val url: String, val data: String = "") : MdBlock
    data object Rule : MdBlock
}

/** Quotes and lists nest at most this deep; anything deeper is flattened into the deepest container. */
const val MAX_NESTING = 8

// Code is cut out before parsing (fences) or is not markdown at all (indentation). HTML blocks are recognised only
// so that their source shows as it is, never interpreted.
private val blockTypes = setOf(org.commonmark.node.Heading::class.java, BlockQuote::class.java, ListBlock::class.java, ThematicBreak::class.java, HtmlBlock::class.java)

// One tilde is common in prose ("~5 min"), so only ~~text~~ strikes through.
// [spans]: every node keeps where in the source it came from, which only the search for bare addresses reads.
private fun parser(tables: Boolean, spans: Boolean): Parser = Parser.builder()
    .extensions(
        listOfNotNull(
            if (tables) TablesExtension.builder().maxCells(TABLE_MAX_CELLS).build() else null,
            StrikethroughExtension.builder().requireTwoTildes(true).build(),
            TaskListItemsExtension.create(),
        ),
    )
    .enabledBlockTypes(blockTypes)
    .apply { if (spans) includeSourceSpans(IncludeSourceSpans.BLOCKS_AND_INLINES) }
    // Deeper structure becomes plain text in the parser; the tree is flattened further to MAX_NESTING below.
    .maxOpenBlockParsers(4 * MAX_NESTING)
    .maxInlineNesting(4 * MAX_NESTING)
    .build()

private val withTables = parser(tables = true, spans = false)
private val withoutTables = parser(tables = false, spans = false)

/**
 * What only the search for bare addresses needs. An object is built when it is first used, so a parse without links
 * builds none of it.
 */
private object LinkSearch {
    val withTables = parser(tables = true, spans = true)
    val withoutTables = parser(tables = false, spans = true)

    /** The start of an opening or closing tag; a comment, declaration or instruction does not match. */
    val tag = Regex("<(/?)([A-Za-z][A-Za-z0-9-]*)")

    /** The elements that have no closing tag. */
    val voidTags = setOf("area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "source", "track", "wbr")

    /** One of the three starts of an address ([bareLinks]), in any ASCII case. */
    val addressStart = Regex("(?i)https?://|www\\.")
}

/**
 * The markdown blocks of [text]. Tables are parsed only when [tables] is set: the row builder sets it only for a block
 * its scanner accepted as a table, within the table budgets. Raw HTML stays literal text and nothing is fetched. With
 * [links], bare web addresses in the text of a paragraph, heading or table cell become LINK spans too ([bareLinkSpans]).
 */
fun parseMarkdown(text: String, tables: Boolean = true, links: Boolean = false): List<MdBlock> {
    val parser = if (links) {
        if (tables) LinkSearch.withTables else LinkSearch.withoutTables
    } else {
        if (tables) withTables else withoutTables
    }
    val document = try {
        parser.parse(text)
    } catch (_: IllegalArgumentException) { // over the cell limit: unreachable from the row builder, which checks first
        return listOf(MdBlock.Paragraph(MdText(text, emptyList())))
    }
    return blocks(document, 0, links)
}

/**
 * [url] when it is an absolute http or https URL (scheme in any case) with a well-formed, non-empty host, with the
 * scheme in lower case (Android matches intent schemes case-sensitively); else null.
 */
fun safeUrl(url: String): String? {
    val uri = try {
        URI(url)
    } catch (_: URISyntaxException) {
        return null
    }
    val scheme = uri.scheme ?: return null
    if (!scheme.equals("http", ignoreCase = true) && !scheme.equals("https", ignoreCase = true)) return null
    if (uri.isOpaque || uri.host.isNullOrEmpty() || uri.rawAuthority == null) return null
    return scheme.lowercase() + url.substring(scheme.length)
}

private val DATA_IMAGE = Regex("data:image/(png|jpeg|gif|webp);base64,[A-Za-z0-9+/]+={0,2}")

/** [url] when it is a base64 `data:` URL of a PNG, JPEG, GIF or WebP image (lower case, as written); else null. */
internal fun dataImage(url: String): String? = url.takeIf { DATA_IMAGE.matches(it) }

/** The MIME type of a URL [dataImage] accepted, in the form the decoder's label check takes. */
internal fun dataImageType(url: String): String = url.substring("data:".length, url.indexOf(';'))

/** The bytes of a URL [dataImage] accepted, in a fresh array; null when its padding is malformed. */
internal fun dataImageBytes(url: String): ByteArray? = runCatching { Base64.getDecoder().decode(url.substring(url.indexOf(',') + 1)) }.getOrNull()

/** The blocks under [parent], which sits [depth] containers deep. */
private fun blocks(parent: Node, depth: Int, links: Boolean): List<MdBlock> {
    val out = ArrayList<MdBlock>()
    var node = parent.firstChild
    while (node != null) {
        addBlock(node, depth, links, out)
        node = node.next
    }
    return out
}

private fun addBlock(node: Node, depth: Int, links: Boolean, out: MutableList<MdBlock>) {
    when (node) {
        is Paragraph -> out += paragraph(node, links)
        is Heading -> out += MdBlock.Heading(node.level, inline(node, links))
        is ThematicBreak -> out += MdBlock.Rule
        is HtmlBlock -> out += MdBlock.Paragraph(MdText(node.literal.trimEnd('\n', '\r'), emptyList()))
        is TableBlock -> out += table(node, links)
        is BlockQuote ->
            if (depth >= MAX_NESTING) out += blocks(node, depth, links) else out += MdBlock.Quote(blocks(node, depth + 1, links))
        is ListBlock -> {
            if (depth >= MAX_NESTING) {
                var item = node.firstChild
                while (item != null) {
                    out += blocks(item, depth, links)
                    item = item.next
                }
            } else {
                val items = ArrayList<MdListItem>()
                var item = node.firstChild
                while (item != null) {
                    if (item is ListItem) items += listItem(item, depth + 1, links)
                    item = item.next
                }
                val start = (node as? OrderedList)?.markerStartNumber ?: 1
                out += MdBlock.ListBlock(node is OrderedList, start, items, node.isTight)
            }
        }
        else -> Unit // link reference definitions and anything unknown add nothing visible
    }
}

private fun listItem(item: ListItem, depth: Int, links: Boolean): MdListItem {
    val marker = item.firstChild as? TaskListItemMarker
    return MdListItem(task = marker != null, checked = marker?.isChecked == true, blocks = blocks(item, depth, links))
}

private fun paragraph(node: Paragraph, links: Boolean): MdBlock {
    val only = node.firstChild
    if (only is Image && only.next == null) {
        // A picture's alt text is never searched for addresses.
        return MdBlock.Image(inline(only, links = false).text, safeUrl(only.destination) ?: "", dataImage(only.destination) ?: "")
    }
    return MdBlock.Paragraph(inline(node, links))
}

private fun table(node: TableBlock, links: Boolean): MdBlock.Table {
    val header = ArrayList<MdText>()
    val align = ArrayList<Align>()
    val rows = ArrayList<List<MdText>>()
    var section = node.firstChild
    while (section != null) {
        var row = section.firstChild
        while (row != null) {
            if (row is TableRow) {
                val cells = ArrayList<MdText>()
                var cell = row.firstChild
                while (cell != null) {
                    if (cell is TableCell) {
                        cells += inline(cell, links)
                        if (section is TableHead) {
                            align += when (cell.alignment) {
                                TableCell.Alignment.CENTER -> Align.CENTER
                                TableCell.Alignment.RIGHT -> Align.END
                                else -> Align.START
                            }
                        }
                    }
                    cell = cell.next
                }
                if (section is TableHead) header += cells else rows += cells
            }
            row = row.next
        }
        section = section.next
    }
    // The parser already pads short rows and cuts long ones to the header; this keeps that true whatever it does.
    val padded = rows.map { r -> List(header.size) { r.getOrNull(it) ?: MdText("", emptyList()) } }
    return MdBlock.Table(header, align, padded)
}

/** The text and spans of [node]'s inline children; with [links], its bare addresses are LINK spans too. */
private fun inline(node: Node, links: Boolean): MdText {
    val sb = StringBuilder()
    val spans = ArrayList<MdSpan>()
    val auto = if (links) Autolink(htmlExcluded(node)) else null
    appendInlines(node, sb, spans, auto)
    if (auto == null) return MdText(sb.toString(), spans)
    val found = bareLinkSpans(sb, auto.runs)
    // Both lists are ordered by start, so the stable sort only merges them: a found link comes after every span that
    // starts no later than it does, which is the styles around it.
    return MdText(sb.toString(), if (found.isEmpty()) spans else (spans + found).sortedBy { it.start })
}

/** [auto]: where the text that may hold a bare address is noted; null where none is searched for. */
private fun appendInlines(parent: Node, sb: StringBuilder, spans: MutableList<MdSpan>, auto: Autolink?, inLink: Boolean = false) {
    var node = parent.firstChild
    while (node != null) {
        appendInline(node, sb, spans, auto, inLink)
        node = node.next
    }
}

private fun appendInline(node: Node, sb: StringBuilder, spans: MutableList<MdSpan>, auto: Autolink?, inLink: Boolean) {
    when (node) {
        is Text -> {
            sb.append(node.literal)
            if (auto != null && !inLink && node !in auto.excluded) auto.add(node, sb.length - node.literal.length, sb.length)
        }
        is HtmlInline -> sb.append(node.literal)
        is SoftLineBreak, is HardLineBreak -> sb.append('\n')
        is Code -> span(sb, spans, SpanKind.CODE, null) { sb.append(node.literal) }
        is Emphasis -> span(sb, spans, SpanKind.EMPHASIS, null) { appendInlines(node, sb, spans, auto, inLink) }
        is StrongEmphasis -> span(sb, spans, SpanKind.STRONG, null) { appendInlines(node, sb, spans, auto, inLink) }
        is Strikethrough -> span(sb, spans, SpanKind.STRIKE, null) { appendInlines(node, sb, spans, auto, inLink) }
        // An inline image is its alt text; inside a link it takes the link's target, so links never overlap.
        is Link, is Image -> {
            val url = if (inLink) null else (if (node is Link) node.destination else (node as Image).destination)?.let(::safeUrl)
            // The text of a refused link or picture is never searched: it must not become a link after all.
            if (url == null) appendInlines(node, sb, spans, null, inLink) else span(sb, spans, SpanKind.LINK, url) { appendInlines(node, sb, spans, auto, true) }
        }
        else -> appendInlines(node, sb, spans, auto, inLink)
    }
}

/** Appends [body] and a [kind] span over it, placed before any spans inside it so spans stay ordered by start. */
private inline fun span(sb: StringBuilder, spans: MutableList<MdSpan>, kind: SpanKind, url: String?, body: () -> Unit) {
    val start = sb.length
    val at = spans.size
    body()
    if (sb.length > start) spans.add(at, MdSpan(start, sb.length, kind, url))
}

/** Consecutive searched text nodes: [start, end) of the shown text and the summed length of their source spans. */
private class Run(val start: Int, var end: Int, var source: Int, var certified: Boolean)

/** The search for bare addresses in one inline container; [excluded]: its text nodes that raw HTML keeps out. */
private class Autolink(val excluded: Set<Text>) {
    val runs = ArrayList<Run>()

    /** Notes [node], shown at [start, end): it lengthens the run of the text node right before it, else begins one. */
    fun add(node: Text, start: Int, end: Int) {
        val source = node.sourceSpans.sumOf { it.length }
        // Spans too short to cover the shown text say nothing about the source: no address of such a run links.
        val certified = source > 0 && source >= node.literal.length
        val last = runs.lastOrNull()
        if (node.previous is Text && last != null && last.end == start) {
            last.end = end
            last.source += source
            last.certified = last.certified && certified
        } else {
            runs += Run(start, end, source, certified)
        }
    }
}

/**
 * The text nodes of [container] that raw inline HTML keeps from the search for addresses: those after an opening tag up
 * to its closer (to the end of the container without one), all after a closer that crosses another tag, and all before
 * a closer that nothing opened. Void and self-closing tags, comments and declarations open nothing. One pass.
 */
private fun htmlExcluded(container: Node): Set<Text> {
    val excluded: MutableSet<Text> = Collections.newSetFromMap(IdentityHashMap())
    val seen = ArrayList<Text>()
    var stray = 0 // seen[0, stray) come before a closer that nothing opened
    var ambiguous = false // tags crossed: nothing after that is searched
    val open = ArrayList<String>()
    val openCount = HashMap<String, Int>() // per name, so that no closer walks the stack
    fun visit(parent: Node) {
        var node = parent.firstChild
        while (node != null) {
            if (node is Text) {
                seen += node
                if (ambiguous || open.isNotEmpty()) excluded += node
            } else if (node is HtmlInline) {
                val tag = LinkSearch.tag.matchAt(node.literal, 0)
                if (tag != null) {
                    val (slash, written) = tag.destructured
                    val name = written.lowercase()
                    if (slash.isEmpty()) {
                        if (!node.literal.endsWith("/>") && name !in LinkSearch.voidTags) {
                            open += name
                            openCount[name] = (openCount[name] ?: 0) + 1
                        }
                    } else if (open.lastOrNull() == name) {
                        open.removeAt(open.lastIndex)
                        openCount[name] = openCount.getValue(name) - 1
                    } else if ((openCount[name] ?: 0) > 0) {
                        ambiguous = true
                    } else {
                        stray = seen.size
                    }
                }
            } else {
                visit(node)
            }
            node = node.next
        }
    }
    visit(container)
    excluded += seen.subList(0, stray)
    return excluded
}

/** What an address may be followed by and still end there: sentence punctuation, a closer or a delimiter. */
private fun trails(c: Char): Boolean = isSentenceTrail(c) || c in ")]}*_~"

/**
 * The LINK spans of the bare addresses in [runs] of the shown [text], in order. A start counts only behind a boundary of
 * the shown text, and the end is judged there too: from the run's end through whatever may trail an address, in any node,
 * to what really follows. An address must end inside its run, and its source must surely be within the cap.
 */
private fun bareLinkSpans(text: CharSequence, runs: List<Run>): List<MdSpan> {
    val out = ArrayList<MdSpan>()
    for (r in runs) {
        val a = r.start
        val b = r.end
        var y = b
        if (b < text.length && !isBareLinkTerminator(text[b])) {
            var last = b // where the run's last token begins
            while (last > a && !isBareLinkTerminator(text[last - 1])) last--
            // Only a start in that token can run on past the run. These look-aheads never overlap.
            if (LinkSearch.addressStart.containsMatchIn(text.subSequence(last, b))) {
                while (y < text.length && !isBareLinkTerminator(text[y]) && trails(text[y])) y++
            }
        }
        // shortcut: a start in an earlier node does not keep the rest of its shown token plain, as one within the run
        // does; judge that here if it is ruled that it must.
        val openStart = a == 0 || isBareLinkBoundary(text[a - 1])
        val openEnd = y == text.length || isBareLinkTerminator(text[y])
        for (c in bareLinks(text.subSequence(a, y), openStart, openEnd)) {
            // Each shown character of the run outside the label came from a source unit or more, so this bounds the
            // label's source from above. A cell's spans miss the backslash of `\|`, but no address holds a `|`.
            val source = r.source - ((b - a) - (c.end - c.start))
            if (c.end <= b - a && r.certified && source <= BARE_LINK_MAX_CHARS) out += MdSpan(a + c.start, a + c.end, SpanKind.LINK, c.url)
        }
    }
    return out
}
