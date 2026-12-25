package pl.rycerz.apofis.speech

import java.text.BreakIterator
import pl.rycerz.apofis.ui.chat.lf
import pl.rycerz.apofis.ui.markdown.BlockKind
import pl.rycerz.apofis.ui.markdown.DisplayChunk
import pl.rycerz.apofis.ui.markdown.MdBlock
import pl.rycerz.apofis.ui.markdown.MdText
import pl.rycerz.apofis.ui.markdown.replyBlocks
import pl.rycerz.apofis.ui.markdown.sliceText

private const val FIRST = 120 // characters of the first piece, about eight seconds
private const val PIECE = 500
private const val ALONE = 100 // a paragraph this long is not read in one piece with the next: that one may be in another language

private val NUMBER = Regex("^(\\d+)[.)] ")
private val ADDRESS = Regex("https?://(?:www\\.)?([^\\s/?#]+)\\S*?(?=[.,;:!?)\\]\"']*(?:\\s|$))")
private val PATH = Regex("(?<![^\\s(\"'])(?:~|\\.{1,2})?/(?:[^\\s/]+/)+([^\\s/]+)/?")
private val EMOJI = Regex("[\\x{1F000}-\\x{1FAFF}\\u2600-\\u27BF\\uFE0F\\u200D]+")
private val SPACE = Regex("\\s+")

/**
 * What is read of a reply, in the pieces it is read in: its text as it shows, a table row by row, an address by its host
 * and a path by its last part; no code, pictures or emoji. Empty when there is nothing to read.
 */
internal fun speakable(reply: String): List<String> {
    val pieces = ArrayList<String>()
    val piece = StringBuilder()
    fun end() {
        if (piece.isNotBlank()) pieces += piece.trim().toString()
        piece.clear()
    }
    // Twice as long as the one before at most: a voice that needs half the time it speaks has it ready when that one ends.
    fun most() = (2 * (pieces.lastOrNull()?.length ?: 0)).coerceIn(FIRST, PIECE)
    val lines = replyBlocks(lf(reply), done = true).flatMap { block -> block.chunks.flatMap { linesOf(block.kind, it) } }
    for (line in lines.flatMap(::cut).mapNotNull(::spoken)) {
        for (sentence in sentences(line)) {
            if (piece.length + sentence.length > most()) end()
            piece.append(sentence)
        }
        piece.append(' ')
        if (piece.length > ALONE) end()
    }
    end()
    return pieces
}

/** Whether [speakable] reads anything of this [chunk] of a reply. */
internal fun hasWords(kind: BlockKind, chunk: DisplayChunk): Boolean = linesOf(kind, chunk).any { line -> cut(line).any { spoken(it) != null } }

private fun linesOf(kind: BlockKind, chunk: DisplayChunk): List<String> = when (chunk) {
    is DisplayChunk.Blocks -> chunk.blocks.flatMap(::linesOf)
    is DisplayChunk.TableSlice -> rowsOf(chunk.table.header.takeIf { chunk.first }, chunk.table.rows.subList(chunk.from, chunk.to))
    is DisplayChunk.Literal -> if (kind == BlockKind.TABLE) emptyList() else chunk.text.lines()
    is DisplayChunk.Code -> emptyList()
}

private fun linesOf(block: MdBlock): List<String> = when (block) {
    is MdBlock.Paragraph -> listOf(block.text.text.lines().filterNot { it.trimStart().startsWith("MEDIA:") }.joinToString(" ")) // the picture shows below the reply
    is MdBlock.Heading -> listOf(block.text.text)
    is MdBlock.Quote -> block.blocks.flatMap(::linesOf)
    is MdBlock.ListBlock -> block.items.flatMapIndexed { i, item ->
        val lines = item.blocks.flatMap(::linesOf)
        if (block.ordered && !item.continued && lines.isNotEmpty()) listOf("${block.start + i}. ${lines.first()}") + lines.drop(1) else lines
    }
    is MdBlock.Table -> rowsOf(block.header, block.rows)
    is MdBlock.Image, MdBlock.Rule -> emptyList()
}

private fun rowsOf(header: List<MdText>?, rows: List<List<MdText>>) =
    (listOfNotNull(header) + rows).map { row -> row.map { it.text }.filter(String::isNotBlank).joinToString(", ") }

/** A long list item or cell in parts that a voice takes and the patterns below are quick on. */
private fun cut(line: String): List<String> = sliceText(MdText(line, emptyList())).map { it.text }

/** [line] as it is said, ended so that the voice pauses after it; null when nothing is left to say. */
private fun spoken(line: String): String? {
    val said = line.replace(ADDRESS, "$1").replace(PATH, "$1").replace(EMOJI, "").replace(SPACE, " ").trim()
        .replace(NUMBER, "$1: ") // "1." would end a sentence of its own, and Hermes leaves it out
    if (said.none(Char::isLetterOrDigit)) return null
    return if (said.last().isLetterOrDigit() || said.last() in ")]\"'%") "$said." else said
}

private fun sentences(line: String): List<String> {
    val ends = BreakIterator.getSentenceInstance().apply { setText(line) }
    val out = ArrayList<String>()
    var from = ends.first()
    var to = ends.next()
    while (to != BreakIterator.DONE) {
        out += line.substring(from, to)
        from = to
        to = ends.next()
    }
    return out
}
