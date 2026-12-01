package xyz.rycerz.apofis.ui.chat

import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.rycerz.apofis.api.MessageDto
import xyz.rycerz.apofis.chat.AssistantReply
import xyz.rycerz.apofis.chat.ChatItem
import xyz.rycerz.apofis.chat.ReplyOutcome
import xyz.rycerz.apofis.chat.SendState
import xyz.rycerz.apofis.chat.UserMessage
import xyz.rycerz.apofis.chat.buildTranscript
import xyz.rycerz.apofis.run.Connection
import xyz.rycerz.apofis.run.LiveReply
import xyz.rycerz.apofis.ui.markdown.BlockKind
import xyz.rycerz.apofis.ui.markdown.BlockMode
import xyz.rycerz.apofis.ui.markdown.DisplayChunk
import xyz.rycerz.apofis.ui.markdown.MdBlock
import xyz.rycerz.apofis.ui.markdown.MdSpan
import xyz.rycerz.apofis.ui.markdown.MdText
import xyz.rycerz.apofis.ui.markdown.SpanKind

/**
 * Which replies show bare web addresses as links (Milestone 6, P07a2), read from the rows [ChatRows] builds. A reply
 * gains them only when it is mapped while the chat is idle and is not live, not shortened and without an outcome, and it
 * keeps them while it is unchanged. A refusal takes only those links: the reply's formatting and explicit links stay.
 */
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

    @Test
    fun finishedReplyLinks() {
        assertEquals(listOf(addressLink), links(textRows(listOf(u0, reply("r1", address)))))
    }

    @Test
    fun liveReplyDoesNot() {
        val live = AssistantReply("live", emptyList(), address, 0.0, live = true)
        // As the live item of a shown run, which goes through the live path.
        assertParsedWithoutLinks(textRows(Joined(listOf<ChatItem>(u0), listOf<ChatItem>(live))))
        // As an item of a plain list, which is mapped like a stored one.
        assertParsedWithoutLinks(fresh(listOf(u0, live)))
    }

    @Test
    fun liveToStoredSwapLinks() {
        val streaming = merger.merge(listOf(u), LiveReply("run", "running", address, emptyList(), null, Connection.LIVE))
        assertParsedWithoutLinks(textRows(streaming))
        val stored = listOf(u.copy(runId = null), reply(streaming.last().key, address))
        assertEquals(listOf(addressLink), links(textRows(stored)))
    }

    @Test
    fun anOpenRunsStoredReplyDoesNotLink() {
        val partial = "see https://exam" // a link here would name another host than the finished address
        // (1) The run's stored reply, growing.
        val head1 = listOf<ChatItem>(u, reply("r1", partial))
        assertParsedWithoutLinks(textRows(merger.merge(head1, polling)))
        // (2) A later poll brings the whole reply.
        val head2 = listOf<ChatItem>(u.copy(), reply("r1", address))
        assertParsedWithoutLinks(textRows(merger.merge(head2, polling)))
        // (3) The live item is gone while the send is not settled.
        assertParsedWithoutLinks(textRows(merger.merge(head2, null)))
        // (4) Settled: the bubble and the same reply instance are mapped once each, and the reply is linked.
        val head3 = listOf<ChatItem>(u.copy(runId = null), head2[1])
        var mapped = rows.mapped
        val parses = Work.markdownParses
        val settled = textRows(merger.merge(head3, null))
        assertEquals(listOf(addressLink), links(settled))
        assertEquals(2, rows.mapped - mapped)
        assertEquals(1, Work.markdownParses - parses)
        // (5) Reopened: the same rows.
        assertEquals(settled, fresh(head3))
        // (6) The settled list again.
        mapped = rows.mapped
        textRows(merger.merge(head3, null))
        assertEquals(0, rows.mapped - mapped)

        // A run that ends on the same head instance.
        val head = listOf<ChatItem>(reply("r1", address))
        val sameHead = ChatRows(ZoneOffset.UTC)
        assertParsedWithoutLinks(textRows(withLive(head, polling) { 0.0 }, sameHead))
        assertEquals(listOf(addressLink), links(textRows(head, sameHead)))

        // Clock skew: the marked bubble comes after the partial reply and still keeps the chat open.
        fun skewed(runId: String?) = listOf<ChatItem>(
            u0, reply("r1", partial), UserMessage("p1", "go again", false, 0.0, SendState.SENT, "k", runId = runId),
        )
        val marked = ChatRows(ZoneOffset.UTC)
        assertParsedWithoutLinks(textRows(skewed("run"), marked))
        assertEquals(listOf(link(4, 16, "https://exam")), links(textRows(skewed(null), marked)))
    }

    @Test
    fun anUnchangedLinkedReplyKeepsItsLinksThroughARun() {
        val r0 = reply("r0", address)
        val r1 = reply("r1", "see https://b.example/y now")
        val idle = listOf<ChatItem>(u0, r0)
        val kept = textRows(idle)
        assertEquals(listOf(addressLink), links(kept))
        assertEquals(r0.text, actionable(idle, "r0"))
        fun own(rows: List<TextRow>, key: String) = rows.filter { replyKeyOf(it.key) == key }
        fun assertKept(rows: List<TextRow>) {
            val now = own(rows, "r0")
            assertEquals(kept.size, now.size)
            for (i in kept.indices) assertSame("row $i", kept[i], now[i])
            assertEquals(listOf(addressLink), links(now))
        }
        // Polled: the old reply keeps its rows and link, the run's stored reply has none, and Select is refused.
        val polled = merger.merge(listOf(u0.copy(), r0.copy(), u, r1), polling)
        val during = textRows(polled)
        assertKept(during)
        assertParsedWithoutLinks(own(during, "r1"))
        assertNull(actionable(polled, "r0"))
        // Settled: the run's reply is linked; only it and the settled bubble are mapped.
        val mapped = rows.mapped
        val settled = textRows(listOf(u0, r0, u.copy(runId = null), r1))
        assertKept(settled)
        assertEquals(listOf(link(4, 23, "https://b.example/y")), links(own(settled, "r1")))
        assertEquals(2, rows.mapped - mapped)
    }

    @Test
    fun stoppedReplyDoesNotLink() {
        for (outcome in ReplyOutcome.entries) {
            val items = listOf(u0, reply("r1", address).copy(outcome = outcome))
            assertParsedWithoutLinks(fresh(items))
            assertEquals("$outcome", address, actionable(items, "r1")) // Select is allowed, links are not
        }
        assertEquals(listOf(addressLink), links(fresh(listOf(u0, reply("r1", address).copy(outcome = null)))))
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
        assertEquals(reply.text, actionable(items, reply.key))
        // Whole rows: both addresses link.
        assertEquals(
            listOf(link(4, 24, "https://a.example/pa"), link(5, 24, "https://b.example/x")),
            links(fresh(buildTranscript(stored))),
        )
    }

    @Test
    fun aLongFinalBlockLinksAtFinish() {
        val long = "see https://a.example/x " + "word ".repeat(1_800)
        assertEquals(9_024, long.length)
        val block = parseBlocks(long).single()
        assertEquals(Triple(BlockKind.TEXT, false, BlockMode.LITERAL), Triple(block.kind, block.stable, block.mode))
        // Idle: the one finishing parse finds the link.
        var parses = Work.markdownParses
        assertEquals(listOf(addressLink), links(fresh(listOf(u0, reply("r1", long)))))
        assertEquals(1, Work.markdownParses - parses)
        // Polled: literal after today's one data-image probe.
        val r1 = reply("r1", long)
        parses = Work.markdownParses
        val polled = textRows(merger.merge(listOf(u, r1), polling))
        assertTrue(polled.isNotEmpty() && polled.all { it.chunk is DisplayChunk.Literal })
        assertEquals(1, Work.markdownParses - parses)
        // Settled: one finishing parse.
        parses = Work.markdownParses
        assertEquals(listOf(addressLink), links(textRows(listOf(u.copy(runId = null), r1))))
        assertEquals(1, Work.markdownParses - parses)
    }

    @Test
    fun aLongFinalTableLinksAtFinish() {
        val table = (listOf("| a | b |", "|---|---|", "| https://a.example/x | z |") + List(220) { "| " + "y".repeat(30) + " | z |" })
            .joinToString("\n")
        val block = parseBlocks(table).single()
        assertEquals(Triple(BlockKind.TABLE, false, BlockMode.LITERAL), Triple(block.kind, block.stable, block.mode))
        val shown = fresh(listOf(u0, reply("r1", table)))
        assertTrue(shown.size > 1 && shown.all { it.chunk is DisplayChunk.TableSlice })
        assertEquals(listOf(link(0, 19, "https://a.example/x")), links(shown))
    }

    /** Short parsed blocks of each kind: no finishing parse, they get their links where every other parsed block does. */
    @Test
    fun everyBlockKindLinksInAFinishedReply() {
        val text = listOf(
            "# see https://a.example/heading",
            "see https://a.example/paragraph",
            "- see https://a.example/item",
            "> see https://a.example/quote",
            "| a |\n|---|\n| https://a.example/cell |",
        ).joinToString("\n\n", postfix = "\n\n") // the closing blank line makes the table stable
        val table = parseBlocks(text).last()
        assertEquals(Triple(BlockKind.TABLE, true, BlockMode.PARSED), Triple(table.kind, table.stable, table.mode))
        // Per row: the one block a parsed row holds, or the chunk itself (a table slice; a literal row would show here).
        fun kinds(rows: List<TextRow>) =
            rows.map { ((it.chunk as? DisplayChunk.Blocks)?.blocks?.single() ?: it.chunk).javaClass.simpleName }
        val parsed = listOf("Heading", "Paragraph", "ListBlock", "Quote", "TableSlice")
        val finished = fresh(listOf(u0, reply("r1", text)))
        assertEquals(parsed, kinds(finished))
        assertEquals(
            listOf(
                link(4, 29, "https://a.example/heading"),
                link(4, 31, "https://a.example/paragraph"),
                link(4, 26, "https://a.example/item"),
                link(4, 27, "https://a.example/quote"),
                link(0, 22, "https://a.example/cell"),
            ),
            links(finished),
        )
        val stopped = fresh(listOf(u0, reply("r1", text).copy(outcome = ReplyOutcome.STOPPED)))
        assertEquals(parsed, kinds(stopped))
        assertEquals(emptyList<MdSpan>(), links(stopped))
    }

    @Test
    fun fencedCodeNeverLinks() {
        val parses = Work.markdownParses
        val shown = textRows(listOf(u0, reply("r1", "```\nhttps://a.example/x\n```")))
        assertEquals(listOf(DisplayChunk.Code("https://a.example/x", 4, first = true, last = true)), shown.map { it.chunk })
        assertEquals(0, Work.markdownParses - parses)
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

    /** A refusal takes only the bare link: the long final block is still parsed at finish, with its explicit link. */
    @Test
    fun aRefusedReplyIsStillFinishedWithItsExplicitLink() {
        val long = "[docs](https://example.org/d) https://a.example/x " + "word ".repeat(1_800)
        val explicit = link(0, 4, "https://example.org/d")
        val intact = reply("r1", long)
        for (refused in listOf(intact.copy(shortened = true)) + ReplyOutcome.entries.map { intact.copy(outcome = it) }) {
            val shown = fresh(listOf(u0, refused))
            assertTrue(shown.all { it.chunk is DisplayChunk.Blocks })
            assertEquals(listOf(explicit), links(shown))
            assertEquals(replyRows("r1", long, closeFences = true, finish = true), shown)
        }
        assertEquals(listOf(explicit, link(5, 24, "https://a.example/x")), links(fresh(listOf(u0, intact))))
    }
}
