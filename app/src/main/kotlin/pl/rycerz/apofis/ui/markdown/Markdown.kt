package pl.rycerz.apofis.ui.markdown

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
import org.commonmark.parser.IncludeSourceSpans
import java.net.URI
import java.util.Base64
import java.net.URISyntaxException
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

// One tilde is common in prose ("~5 min"), so only ~~text~~ strikes through. Every block keeps where it came from.
private fun parser(tables: Boolean): Parser = Parser.builder()
    .extensions(
        listOfNotNull(
            if (tables) TablesExtension.builder().maxCells(TABLE_MAX_CELLS).build() else null,
            StrikethroughExtension.builder().requireTwoTildes(true).build(),
            TaskListItemsExtension.create(),
        ),
    )
    .enabledBlockTypes(blockTypes)
    .includeSourceSpans(IncludeSourceSpans.BLOCKS)
    // Deeper structure becomes plain text in the parser; the tree is flattened further to MAX_NESTING below.
    .maxOpenBlockParsers(4 * MAX_NESTING)
    .maxInlineNesting(4 * MAX_NESTING)
    .build()

private val withTables = parser(tables = true)
private val withoutTables = parser(tables = false)

/** The document of [text]; past the table cell limit its tables stay the text they are written as. */
internal fun parseDocument(text: String): Node = try {
    withTables.parse(text)
} catch (_: IllegalArgumentException) {
    withoutTables.parse(text)
}

/** What one top-level [node] shows: nothing for a link reference definition. */
internal fun blocksOf(node: Node, links: Boolean): List<MdBlock> = ArrayList<MdBlock>().also { addBlock(node, 0, links, it) }

/**
 * The markdown blocks of [text]. Raw HTML stays literal text and nothing is fetched. With [links], bare web addresses
 * in the text of a paragraph, heading or table cell become LINK spans too ([bareLinks]).
 */
fun parseMarkdown(text: String, links: Boolean = false): List<MdBlock> = blocks(parseDocument(text), 0, links)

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
    return MdBlock.Table(header, align, rows)
}

/** The text and spans of [node]'s inline children; with [links], its bare addresses are LINK spans too. */
private fun inline(node: Node, links: Boolean): MdText {
    val sb = StringBuilder()
    val spans = ArrayList<MdSpan>()
    appendInlines(node, sb, spans)
    val text = sb.toString()
    if (!links) return MdText(text, spans)
    // An address in code or in a link stays as it is, and so does one that a style starts or ends inside.
    val found = bareLinks(text).filter { l ->
        spans.all { s -> s.end <= l.start || s.start >= l.end || (s.kind != SpanKind.CODE && s.kind != SpanKind.LINK && s.start <= l.start && s.end >= l.end) }
    }
    // Both are ordered by start, so the stable sort only merges them: a found link comes after the styles around it.
    return MdText(text, if (found.isEmpty()) spans else (spans + found).sortedBy { it.start })
}

private fun appendInlines(parent: Node, sb: StringBuilder, spans: MutableList<MdSpan>, inLink: Boolean = false) {
    var node = parent.firstChild
    while (node != null) {
        appendInline(node, sb, spans, inLink)
        node = node.next
    }
}

private fun appendInline(node: Node, sb: StringBuilder, spans: MutableList<MdSpan>, inLink: Boolean) {
    when (node) {
        is Text -> sb.append(node.literal)
        is HtmlInline -> sb.append(node.literal)
        is SoftLineBreak, is HardLineBreak -> sb.append('\n')
        is Code -> span(sb, spans, SpanKind.CODE, null) { sb.append(node.literal) }
        is Emphasis -> span(sb, spans, SpanKind.EMPHASIS, null) { appendInlines(node, sb, spans, inLink) }
        is StrongEmphasis -> span(sb, spans, SpanKind.STRONG, null) { appendInlines(node, sb, spans, inLink) }
        is Strikethrough -> span(sb, spans, SpanKind.STRIKE, null) { appendInlines(node, sb, spans, inLink) }
        // An inline image is its alt text; inside a link it takes the link's target, so links never overlap.
        is Link, is Image -> {
            val url = if (inLink) null else (if (node is Link) node.destination else (node as Image).destination)?.let(::safeUrl)
            if (url == null) appendInlines(node, sb, spans, inLink) else span(sb, spans, SpanKind.LINK, url) { appendInlines(node, sb, spans, true) }
        }
        else -> appendInlines(node, sb, spans, inLink)
    }
}

/** Appends [body] and a [kind] span over it, placed before any spans inside it so spans stay ordered by start. */
private inline fun span(sb: StringBuilder, spans: MutableList<MdSpan>, kind: SpanKind, url: String?, body: () -> Unit) {
    val start = sb.length
    val at = spans.size
    body()
    if (sb.length > start) spans.add(at, MdSpan(start, sb.length, kind, url))
}
