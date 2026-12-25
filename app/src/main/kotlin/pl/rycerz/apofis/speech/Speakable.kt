package pl.rycerz.apofis.speech

import java.text.BreakIterator
import pl.rycerz.apofis.ui.chat.lf
import pl.rycerz.apofis.ui.markdown.BlockKind
import pl.rycerz.apofis.ui.markdown.DisplayChunk
import pl.rycerz.apofis.ui.markdown.LogicalBlock
import pl.rycerz.apofis.ui.markdown.MdBlock
import pl.rycerz.apofis.ui.markdown.MdText
import pl.rycerz.apofis.ui.markdown.replyBlocks

private const val FIRST = 120 // characters of the first piece, about eight seconds; each further one may have twice as many
private const val PIECE = 500
private const val ALONE = 100 // a paragraph this long is not read in one piece with the next: that one may be in another language
private const val LONGEST = 1500 // of a text without an end of a sentence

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
    for (line in replyBlocks(lf(reply), done = true).flatMap(::linesOf).mapNotNull(::spoken)) {
        for (sentence in sentences(line)) {
            if (piece.length + sentence.length > minOf(PIECE, FIRST shl minOf(pieces.size, 8))) end()
            piece.append(sentence)
        }
        piece.append(' ')
        if (piece.length > ALONE) end()
    }
    end()
    return pieces
}

private fun linesOf(block: LogicalBlock): List<String> = block.chunks.flatMap { chunk ->
    when (chunk) {
        is DisplayChunk.Blocks -> chunk.blocks.flatMap(::linesOf)
        is DisplayChunk.TableSlice -> rowsOf(chunk.table.header.takeIf { chunk.first }, chunk.table.rows.subList(chunk.from, chunk.to))
        is DisplayChunk.Literal -> if (block.kind == BlockKind.TABLE) emptyList() else chunk.text.lines()
        is DisplayChunk.Code -> emptyList()
    }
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

/** [line] as it is said, ended so that the voice pauses after it; null when nothing is left to say. */
private fun spoken(line: String): String? {
    val said = line.replace(ADDRESS, "$1").replace(PATH, "$1").replace(EMOJI, "").replace(SPACE, " ").trim()
    if (said.none(Char::isLetterOrDigit)) return null
    return if (said.last().isLetterOrDigit() || said.last() in ")]\"'%") "$said." else said
}

private fun sentences(line: String): List<String> {
    val ends = BreakIterator.getSentenceInstance().apply { setText(line) }
    val out = ArrayList<String>()
    var from = ends.first()
    var to = ends.next()
    while (to != BreakIterator.DONE) {
        out += line.substring(from, to).chunked(LONGEST)
        from = to
        to = ends.next()
    }
    return out
}
