package pl.rycerz.apofis.ui.chat

import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import pl.rycerz.apofis.api.MessageDto
import pl.rycerz.apofis.chat.AssistantReply
import pl.rycerz.apofis.chat.ChatItem
import pl.rycerz.apofis.chat.ReplyOutcome
import pl.rycerz.apofis.chat.UserMessage
import pl.rycerz.apofis.chat.buildTranscript
import pl.rycerz.apofis.run.Connection
import pl.rycerz.apofis.run.LiveReply
import pl.rycerz.apofis.ui.markdown.DisplayChunk
import pl.rycerz.apofis.ui.markdown.MdBlock
import pl.rycerz.apofis.ui.markdown.MdSpan
import pl.rycerz.apofis.ui.markdown.MdText
import pl.rycerz.apofis.ui.markdown.SpanKind

/** Which replies show bare web addresses as links, read from the rows [ChatRows] builds. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class BareLinkRowsTest {
    private val polling = LiveReply("run", "running", "", emptyList(), null, Connection.POLLING)
    private val u0 = UserMessage("u0", "go", false, 0.0)
    private val u = UserMessage("u1", "go", false, 0.0, runId = "run")
    private val merger = LiveMerger { 0.0 }
    private val rows = ChatRows(ZoneOffset.UTC)

    private val address = "see https://a.example/x now"
    private val addressLink = link(4, 23, "https://a.example/x")

    private fun link(start: Int, end: Int, url: String) = MdSpan(start, end, SpanKind.LINK, url)

    private fun reply(key: String, text: String) = AssistantReply(key, emptyList(), text, 0.0)

    private fun textRows(items: List<ChatItem>, builder: ChatRows = rows) = builder.rows(items).filterIsInstance<TextRow>()

    /** [items] on a chat of their own, so that no earlier call's entries are involved. */
    private fun fresh(items: List<ChatItem>) = textRows(items, ChatRows(ZoneOffset.UTC))

    /** Every parsed text of [rows] in reading order: paragraphs, headings, list items, quotes and table cells. */
    private fun texts(rows: List<TextRow>): List<MdText> = rows.flatMap { row ->
        when (val chunk = row.chunk) {
            is DisplayChunk.Blocks -> chunk.blocks.flatMap(::blockTexts)
            is DisplayChunk.TableSlice ->
                (if (chunk.first) chunk.table.header else emptyList()) + chunk.table.rows.subList(chunk.from, chunk.to).flatten()
            is DisplayChunk.Literal, is DisplayChunk.Code -> emptyList()
        }
    }

    private fun blockTexts(block: MdBlock): List<MdText> = when (block) {
        is MdBlock.Paragraph -> listOf(block.text)
        is MdBlock.Heading -> listOf(block.text)
        is MdBlock.Quote -> block.blocks.flatMap(::blockTexts)
        is MdBlock.ListBlock -> block.items.flatMap { it.blocks.flatMap(::blockTexts) }
        is MdBlock.Table -> block.header + block.rows.flatten()
        is MdBlock.Image, MdBlock.Rule -> emptyList()
    }

    private fun links(rows: List<TextRow>) = texts(rows).flatMap { it.spans }.filter { it.kind == SpanKind.LINK }

    /** The rows are parsed, not literal, and hold no link. */
    private fun assertParsedWithoutLinks(rows: List<TextRow>) {
        assertTrue("$rows", rows.isNotEmpty() && rows.all { it.chunk is DisplayChunk.Blocks })
        assertEquals(emptyList<MdSpan>(), links(rows))
    }

    /** What the server stored is whole, so it links while a later run goes on; the live text never does. */
    @Test
    fun aStoredReplyLinksDuringARunAndTheLiveOneDoesNot() {
        val history = listOf(u0, reply("r0", address), u)
        val live = LiveReply("run", "running", address, emptyList(), null, Connection.LIVE)
        val (shown, reply) = merger.merge(history, live)
        assertEquals(listOf(addressLink), links(textRows(shown)))
        assertEquals(emptyList<MdSpan>(), links(rows.liveRows(reply!!, reply.text, CardWord.WORKING).filterIsInstance<TextRow>()))
    }

    @Test
    fun aStoppedReplyKeepsOnlyItsExplicitLink() {
        val text = "[docs](https://example.org/d) https://a.example/x"
        val explicit = link(0, 4, "https://example.org/d")
        for (outcome in ReplyOutcome.entries) {
            assertEquals("$outcome", listOf(explicit), links(fresh(listOf(u0, reply("r1", text).copy(outcome = outcome)))))
        }
        assertEquals(listOf(explicit, link(5, 24, "https://a.example/x")), links(fresh(listOf(u0, reply("r1", text)))))
    }

    @Test
    fun shortenedTwoRowShape() {
        val stored = listOf(
            MessageDto(1, "user", null, "go", null, null, null, null, 1.0, null),
            MessageDto(2, "assistant", null, "see https://a.example/pa", null, null, null, null, 2.0, null),
            MessageDto(3, "assistant", null, "next https://b.example/x", null, null, null, null, 3.0, null),
        )
        // The first assistant row was stored cut, so its address may be a part of the real one; the reply joins both rows.
        val items = buildTranscript(stored, cuts = listOf(0 to false, 0 to true, 0 to false))
        val reply = items.filterIsInstance<AssistantReply>().single()
        assertTrue(reply.shortened)
        val shown = fresh(items)
        assertEquals(2, shown.size)
        assertParsedWithoutLinks(shown) // the intact second row too
        // Whole rows: both addresses link.
        assertEquals(
            listOf(link(4, 24, "https://a.example/pa"), link(5, 24, "https://b.example/x")),
            links(fresh(buildTranscript(stored))),
        )
    }

    @Test
    fun everyBlockKindLinksInAFinishedReply() {
        val text = listOf("# see https://a.example/heading", "- see https://a.example/item", "> see https://a.example/quote", "| a |\n|---|\n| https://a.example/cell |")
            .joinToString("\n\n")
        assertEquals(
            listOf("https://a.example/heading", "https://a.example/item", "https://a.example/quote", "https://a.example/cell"),
            links(fresh(listOf(u0, reply("r1", text)))).map { it.url },
        )
    }

    @Test
    fun fencedCodeNeverLinks() {
        val shown = textRows(listOf(u0, reply("r1", "```\nhttps://a.example/x\n```")))
        assertEquals(listOf(DisplayChunk.Code("https://a.example/x", 4)), shown.map { it.chunk })
    }

    /** The inputs of the parser's slicing tests: a paragraph cut into rows and a list item cut inside. */
    @Test
    fun aSplitLinkKeepsItsTargetInEveryRow() {
        val inParagraph = "https://a.example/" + "p".repeat(2000)
        val inItem = "https://a.example/" + "p".repeat(1500)
        for ((text, url) in listOf("see $inParagraph" to inParagraph, "- " + "word ".repeat(400) + inItem to inItem)) {
            val parts = texts(fresh(listOf(u0, reply("r1", text)))).flatMap { t ->
                t.spans.filter { it.kind == SpanKind.LINK }.map { t.text.substring(it.start, it.end) to it.url }
            }
            assertEquals(listOf(url, url), parts.map { it.second })
            assertEquals(url, parts.joinToString("") { it.first })
        }
    }
}
