package pl.rycerz.apofis.ui.markdown

import androidx.compose.ui.text.AnnotatedString
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.node.ListBlock
import org.commonmark.node.Node
import pl.rycerz.apofis.ui.text.graphemeCut

/** Longest chunk of text laid out as one row, so one streamed token never re-lays out a whole long block. */
internal const val CHUNK = 1500

enum class BlockKind { TEXT, TABLE, CODE }

/**
 * One block of a reply, from the line at [start] of the reply text (line endings LF): markdown with no blank line in it
 * (or lists in a row), a table or a fenced code block. [closed] (CODE): the closing fence was seen, or nothing more can
 * arrive. [source] (CODE and TABLE): what Copy gives.
 */
data class LogicalBlock(val start: Int, val kind: BlockKind, val lang: String, val closed: Boolean, val source: String, val chunks: List<DisplayChunk>)

/** The most markdown handed to the parser at once; more shows as plain text. */
const val PARSE_MAX_CHARS = 100_000

/** The most `[` handed to the parser: completing a link walks every pending bracket, so their cost multiplies. */
const val PARSE_MAX_BRACKETS = 5_000
const val TABLE_MAX_CELLS = 4000
const val TABLE_ROWS_PER_CHUNK = 40

/** A wider table is plain text: even one row of it would be too many cells for one display row. */
const val TABLE_MAX_COLUMNS = 100

/** Cells one table slice lays out at most (fewer rows per slice for wide tables). */
private const val SLICE_CELLS = 400

/** The longest code line kept whole in one row. */
private const val LINE_MAX = 20_000

/** What a block or list item costs in a display row besides its characters: a whole row holds at most about 50. */
private const val NODE_COST = 30

private const val FENCE = "```"

/** What one display row shows. */
sealed interface DisplayChunk {
    /** Whole [MdBlock]s, or one slice of a long paragraph or list (spans clipped, numbering kept). */
    data class Blocks(val blocks: List<MdBlock>) : DisplayChunk

    /** Rows [from, to) of [table]; [widths] in characters, computed once from all cells and shared by every slice. */
    data class TableSlice(val table: MdBlock.Table, val from: Int, val to: Int, val widths: List<Int>, val first: Boolean, val last: Boolean) : DisplayChunk

    /** Plain text, shown without parsing its markup. */
    data class Literal(val text: String) : DisplayChunk

    /**
     * Monospace code; [start] is the offset of this slice in the reply text. [highlighted]: [text] with theme-free
     * syntax annotations (see [tokens]), sliced from the whole block; null while the fence is open, for a plain language
     * or over [HIGHLIGHT_MAX_CHARS].
     */
    data class Code(val text: String, val start: Int, val highlighted: AnnotatedString? = null) : DisplayChunk
}

/**
 * The blocks of the reply [text] (line endings LF) from [from], the start of a block. Only fences (at any indent, also
 * inside a list) and the end of a table are found here; the text between them is parsed as markdown. [done]: nothing
 * more can arrive, so an open fence is closed. [links]: bare web addresses become links. A closed code block that
 * [known] holds is taken from there, not highlighted again.
 */
fun replyBlocks(text: String, from: Int = 0, done: Boolean = false, links: Boolean = false, known: List<LogicalBlock> = emptyList()): List<LogicalBlock> {
    val out = ArrayList<LogicalBlock>()
    var prose = from // where the markdown not yet parsed starts
    var table = false // a delimiter row since the last blank line, of a table that is not inside a list
    var pipeAbove = false
    var pos = from
    while (pos < text.length) {
        val end = lineEnd(text, pos)
        val first = firstNonSpace(text, pos, end)
        if (text.startsWith(FENCE, first)) {
            textBlocks(text, prose, pos, links, out)
            val body = minOf(end + 1, text.length)
            var line = body
            var close = -1
            var last = end
            while (line < text.length && close < 0) {
                last = lineEnd(text, line)
                val f = firstNonSpace(text, line, last)
                if (text.startsWith(FENCE, f) && firstNonSpace(text, f + FENCE.length, last) == last) close = line
                line = last + 1
            }
            val code = text.substring(body, if (close < 0) text.length else maxOf(body, close - 1))
            out += codeBlock(pos, body, code, infoWord(text, first + FENCE.length, end), done || close >= 0, known)
            prose = minOf(last + 1, text.length)
            pos = prose
            table = false
            pipeAbove = false
            continue
        }
        val blank = first == end
        val pipe = !blank && (first until end).any { text[it] == '|' }
        // A table ends before a line without a pipe; the parser alone would take that line as one more row.
        if (table && !blank && !pipe) {
            textBlocks(text, prose, pos, links, out)
            prose = pos
        }
        table = pipe && (table || (pipeAbove && first == pos && isDelimiterRow(text, first, end)))
        pipeAbove = pipe
        pos = end + 1
    }
    textBlocks(text, prose, text.length, links, out)
    return out
}

private fun isDelimiterRow(text: String, first: Int, end: Int) =
    (first until end).all { text[it] in "|-: \t" } && (first until end).any { text[it] == '-' }

private fun lineEnd(text: String, from: Int) = text.indexOf('\n', from).let { if (it < 0) text.length else it }

private fun firstNonSpace(text: String, from: Int, end: Int): Int {
    var k = from
    while (k < end && text[k].isWhitespace()) k++
    return k
}

/**
 * The blocks of the markdown text[from, to). Over the parser's bounds it is read in two parts, cut at a blank line; where
 * there is none, it is one block of plain text (a table too large: its source), as it is should parsing fail: a stored
 * reply always opens.
 */
private fun textBlocks(text: String, from: Int, to: Int, links: Boolean, out: MutableList<LogicalBlock>) {
    val source = text.substring(from, to)
    val fits = source.length <= PARSE_MAX_CHARS && source.count { it == '[' } <= PARSE_MAX_BRACKETS
    var document = if (fits) parseDocument(source) else null
    if (document == null) {
        val middle = from + source.length / 2
        val blank = text.lastIndexOf("\n\n", middle).takeIf { it > from } ?: text.indexOf("\n\n", middle).takeIf { it in middle until to - 2 }
        if (blank != null) {
            textBlocks(text, from, blank + 1, links, out)
            textBlocks(text, blank + 1, to, links, out)
            return
        }
        if (fits) document = parseDocument(source, tables = false)
    }
    out += document?.let { parsedBlocks(it, source, from, links) } ?: listOf(plain(from, BlockKind.TEXT, source.trim('\n')))
}

/**
 * The blocks of [document], parsed from [source], which starts at [from]; null should that fail. A block that cannot be cut
 * small enough, or a table too wide, is plain text.
 */
private fun parsedBlocks(document: Node, source: String, from: Int, links: Boolean): List<LogicalBlock>? = try {
    val out = ArrayList<LogicalBlock>()
    var next: Node? = document.firstChild
    while (next != null) {
        var node: Node = next
        val start = lineStart(source, node)
        val kind = if (node is TableBlock) BlockKind.TABLE else BlockKind.TEXT
        val content = ArrayList(blocksOf(node, links))
        while (node.next?.let { joins(source, node, it) } == true) {
            node = node.next
            content += blocksOf(node, links)
        }
        val markdown = source.substring(start, node.sourceSpans.last().let { it.inputIndex + it.length })
        val wide = content.any { it is MdBlock.Table && node is TableBlock && it.header.size > TABLE_MAX_COLUMNS }
        val chunks = if (wide) null else sliceBlocks(content)
        out += if (chunks == null || chunks.any { it is DisplayChunk.Blocks && it.blocks.sumOf(::cost) > 2 * CHUNK }) {
            plain(from + start, kind, markdown)
        } else {
            LogicalBlock(from + start, kind, "", false, if (kind == BlockKind.TABLE) markdown else "", chunks)
        }
        next = node.next
    }
    out
} catch (_: RuntimeException) {
    null
}

private fun plain(start: Int, kind: BlockKind, markdown: String) =
    LogicalBlock(start, kind, "", false, if (kind == BlockKind.TABLE) markdown else "", literal(markdown))

private fun lineStart(source: String, node: Node) = source.lastIndexOf('\n', node.sourceSpans.first().inputIndex) + 1

/**
 * Whether two neighbouring nodes make one block: no blank line between them, or two lists in a row. A table is always a
 * block of its own.
 */
private fun joins(source: String, a: Node, b: Node): Boolean {
    if (a is TableBlock || b is TableBlock) return false
    if (a is ListBlock && b is ListBlock) return true
    val start = lineStart(source, b)
    return source.substring(source.lastIndexOf('\n', start - 2) + 1, start).isNotBlank()
}

private fun literal(text: String): List<DisplayChunk> {
    val out = ArrayList<DisplayChunk>()
    chunkRanges(text) { s, e -> out += DisplayChunk.Literal(text.substring(s, e)) }
    return out
}

/** A fenced block: highlighted once closed, over its whole source, so a comment or string keeps its colour across cuts. */
private fun codeBlock(start: Int, body: Int, code: String, lang: String, closed: Boolean, known: List<LogicalBlock>): LogicalBlock {
    if (closed) {
        known.firstOrNull { it.kind == BlockKind.CODE && it.closed && it.start == start && it.lang == lang && it.source == code }?.let { return it }
    }
    val language = languageOf(lang)
    val whole = if (closed && code.length <= HIGHLIGHT_MAX_CHARS && language != null) tokens(code, language) else null
    val chunks = ArrayList<DisplayChunk>()
    codeRanges(code) { s, e -> chunks += DisplayChunk.Code(code.substring(s, e), body + s, whole?.subSequence(s, e)) }
    return LogicalBlock(start, BlockKind.CODE, lang, closed, code, chunks)
}

/** [end] moved off the middle of a surrogate pair. */
private fun whole(text: String, end: Int) = if (Character.isHighSurrogate(text[end - 1])) end - 1 else end

/** The last line break within [CHUNK] after [s], or [s] or less. Looks no further back than that. */
private fun lastBreak(text: String, s: Int) = s + text.substring(s, s + CHUNK + 1).lastIndexOf('\n')

/**
 * Cuts [text] into pieces of at most [CHUNK] characters, after the last line break within the bound (the break itself
 * is dropped) or else at the bound. A piece before the last depends only on the characters before its cut.
 */
internal fun chunkRanges(text: String, emit: (start: Int, end: Int) -> Unit) {
    var s = 0
    while (text.length - s > CHUNK) {
        val line = lastBreak(text, s)
        val end = if (line > s) line else whole(text, s + CHUNK)
        emit(s, end)
        s = if (line > s) end + 1 else end
    }
    emit(s, text.length)
}

/** Like [chunkRanges], but a line longer than [CHUNK] stays whole up to [LINE_MAX], so code is cut only between lines. */
internal fun codeRanges(text: String, emit: (start: Int, end: Int) -> Unit) {
    var s = 0
    while (text.length - s > CHUNK) {
        var end = lastBreak(text, s)
        if (end <= s) end = text.indexOf('\n', s + CHUNK).let { if (it < 0) text.length else it }
        if (end - s > LINE_MAX) {
            end = whole(text, s + LINE_MAX)
            emit(s, end)
            s = end
        } else if (end < text.length) {
            emit(s, end)
            s = end + 1
        } else {
            break
        }
    }
    emit(s, text.length)
}

/**
 * Packs whole blocks into chunks costing about [CHUNK] (characters plus [NODE_COST] per block and list item); a long
 * paragraph, list or quote is sliced, and every table. [room] is what one chunk may cost: a display row's two [CHUNK]s,
 * less what the list items and quotes around [blocks] cost.
 */
internal fun sliceBlocks(blocks: List<MdBlock>, room: Int = 2 * CHUNK): List<DisplayChunk> {
    val out = ArrayList<DisplayChunk>()
    val pending = ArrayList<MdBlock>()
    var pendingCost = 0
    fun flush() {
        if (pending.isEmpty()) return
        out += DisplayChunk.Blocks(pending.toList())
        pending.clear()
        pendingCost = 0
    }
    for (b in blocks) {
        val cost = cost(b)
        when {
            b is MdBlock.Table -> {
                flush()
                out += tableSlices(b)
            }
            b is MdBlock.Paragraph && cost > CHUNK -> {
                flush()
                sliceText(b.text).mapTo(out) { DisplayChunk.Blocks(listOf(MdBlock.Paragraph(it))) }
            }
            b is MdBlock.Heading && cost > CHUNK -> {
                flush()
                sliceText(b.text).mapTo(out) { DisplayChunk.Blocks(listOf(MdBlock.Heading(b.level, it))) }
            }
            b is MdBlock.ListBlock && cost > CHUNK -> {
                flush()
                out += sliceList(b, room)
            }
            b is MdBlock.Quote && cost > CHUNK -> {
                flush()
                // Only blocks go in a quote; a slice of a long table is shown as it is.
                sliceBlocks(b.blocks, room - NODE_COST).mapTo(out) { if (it is DisplayChunk.Blocks) DisplayChunk.Blocks(listOf(MdBlock.Quote(it.blocks))) else it }
            }
            else -> {
                if (pendingCost + cost > CHUNK) flush()
                pending += b
                pendingCost += cost
            }
        }
    }
    flush()
    return out
}

/** What a block costs in one display row: its characters and [NODE_COST] for it and each block and item inside. */
internal fun cost(b: MdBlock): Int = NODE_COST + when (b) {
    is MdBlock.Paragraph -> b.text.text.length
    is MdBlock.Heading -> b.text.text.length
    is MdBlock.Quote -> b.blocks.sumOf(::cost)
    is MdBlock.ListBlock -> b.items.sumOf(::cost)
    is MdBlock.Table -> b.rows.size * NODE_COST + b.header.sumOf { it.text.length } + b.rows.sumOf { r -> r.sumOf { it.text.length } }
    is MdBlock.Image -> if (b.data.isEmpty()) b.alt.length else CHUNK // a decoded picture: a row of its own
    MdBlock.Rule -> 0
}

private fun cost(item: MdListItem) = NODE_COST + item.blocks.sumOf(::cost)

/** [text] in slices of at most [CHUNK] characters, cut after the last space or line break before the bound. */
internal fun sliceText(text: MdText): List<MdText> {
    val s = text.text
    val out = ArrayList<MdText>()
    var a = 0
    while (s.length - a > CHUNK) {
        val bound = a + CHUNK
        var cut = bound
        while (cut > a && s[cut - 1] != ' ' && s[cut - 1] != '\n') cut--
        cut = graphemeCut(s, a, if (cut == a) bound else cut, up = false)
        out += clip(text, a, cut)
        a = cut
    }
    out += clip(text, a, s.length)
    return out
}

private fun clip(text: MdText, a: Int, b: Int) = MdText(
    text.text.substring(a, b),
    text.spans.mapNotNull { if (it.start < b && it.end > a) it.copy(start = maxOf(it.start, a) - a, end = minOf(it.end, b) - a) else null },
)

/**
 * [list] cut between items; each later slice starts at its first item's number. An item that alone in its list would
 * cost more than [room] is cut inside its blocks ([sliceBlocks]) into one-item slices with its number, each after the
 * first [MdListItem.continued].
 */
private fun sliceList(list: MdBlock.ListBlock, room: Int): List<DisplayChunk> {
    val out = ArrayList<DisplayChunk>()
    var firstIndex = 0 // the first item of the open group
    var pendingCost = 0
    fun slice(index: Int, items: List<MdListItem>) = DisplayChunk.Blocks(listOf(list.copy(start = list.start + index, items = items)))
    fun group(end: Int) = slice(firstIndex, list.items.subList(firstIndex, end).toList())
    list.items.forEachIndexed { i, item ->
        val s = cost(item)
        if (NODE_COST + s > room) {
            if (i > firstIndex) out += group(i)
            sliceBlocks(item.blocks, room - 2 * NODE_COST).mapIndexedTo(out) { k, piece ->
                // Only blocks go in an item; a slice of a long table is shown as it is.
                if (piece !is DisplayChunk.Blocks) piece else slice(i, listOf(item.copy(blocks = piece.blocks, continued = k > 0)))
            }
            firstIndex = i + 1
            pendingCost = 0
        } else {
            if (i > firstIndex && pendingCost + s > CHUNK) {
                out += group(i)
                firstIndex = i
                pendingCost = 0
            }
            pendingCost += s
        }
    }
    if (firstIndex < list.items.size) out += group(list.items.size)
    return out
}

/** Column widths in characters: the longest cell of each column. */
internal fun tableWidths(table: MdBlock.Table): List<Int> = table.header.indices.map { c ->
    maxOf(table.header[c].text.length, table.rows.maxOfOrNull { it[c].text.length } ?: 0)
}

private fun tableSlices(table: MdBlock.Table): List<DisplayChunk> {
    val widths = tableWidths(table)
    val n = table.rows.size
    if (n == 0) return listOf(DisplayChunk.TableSlice(table, 0, 0, widths, first = true, last = true))
    val step = (SLICE_CELLS / maxOf(1, widths.size)).coerceIn(1, TABLE_ROWS_PER_CHUNK)
    return (0 until n step step).map { from ->
        val to = minOf(n, from + step)
        DisplayChunk.TableSlice(table, from, to, widths, first = from == 0, last = to == n)
    }
}
