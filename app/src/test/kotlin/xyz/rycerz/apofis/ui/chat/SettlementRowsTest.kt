package xyz.rycerz.apofis.ui.chat

import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.rycerz.apofis.chat.AssistantReply
import xyz.rycerz.apofis.chat.ChatItem
import xyz.rycerz.apofis.chat.SendState
import xyz.rycerz.apofis.chat.UserMessage
import xyz.rycerz.apofis.run.Connection
import xyz.rycerz.apofis.run.LiveReply
import xyz.rycerz.apofis.ui.markdown.BlockKind
import xyz.rycerz.apofis.ui.markdown.BlockMode
import xyz.rycerz.apofis.ui.markdown.DisplayChunk
import xyz.rycerz.apofis.ui.markdown.MdBlock
import xyz.rycerz.apofis.ui.markdown.MdSpan
import xyz.rycerz.apofis.ui.markdown.SpanKind

/**
 * The settlement seam of [ChatRows] (Milestone 6, P05). The chat is open while a send is unsettled or a live reply is
 * shown: a stored reply mapped then keeps the rows it has today and gains its final formatting once, when the chat is
 * idle. An unchanged reply mapped while idle keeps its rows through a later run. An unchanged head is not read again,
 * and no entry is held besides the head's and the tail's.
 *
 * `p9` is one paragraph of 9,004 characters: over the live cutoff (8,000), so literal while the reply streams, and
 * within the parser's bounds, so parsed once the reply is finished.
 */
class SettlementRowsTest {
    private val p9 = "**bold** " + "word ".repeat(1_799)
    private val polling = LiveReply("run", "running", "", emptyList(), null, Connection.POLLING)
    private val u = UserMessage("u1", "go", false, 0.0, runId = "run")
    private val u0 = UserMessage("u0", "go", false, 0.0)
    private val merger = LiveMerger { 0.0 }
    private val rows = ChatRows(ZoneOffset.UTC)

    /** A list that counts reads of its items. */
    private class Counting(val items: List<ChatItem>) : AbstractList<ChatItem>() {
        var reads = 0
        override val size get() = items.size
        override fun get(index: Int): ChatItem = items[index].also { reads++ }
    }

    /** The work counters at one point: the deltas prove what the calls since then did. */
    private inner class Counters {
        private var mapped = rows.mapped
        private var parses = Work.markdownParses

        fun mappedSince() = rows.mapped - mapped
        fun parsesSince() = Work.markdownParses - parses
        fun mark() {
            mapped = rows.mapped
            parses = Work.markdownParses
        }
    }

    private fun reply(key: String, text: String) = AssistantReply(key, emptyList(), text, 0.0)

    private fun textRows(items: List<ChatItem>) = rows.rows(items).filterIsInstance<TextRow>()

    private fun allLiteral(rows: List<TextRow>) = rows.isNotEmpty() && rows.all { it.chunk is DisplayChunk.Literal }

    private fun allBlocks(rows: List<TextRow>) = rows.isNotEmpty() && rows.all { it.chunk is DisplayChunk.Blocks }

    /** Replies r0 and r1 are both shown, each with rows of the one [kind] only. */
    private fun assertBothReplies(rows: List<TextRow>, kind: (List<TextRow>) -> Boolean) {
        val byReply = rows.groupBy { replyKeyOf(it.key) }
        assertEquals(setOf("r0", "r1"), byReply.keys)
        for ((key, own) in byReply) assertTrue(key, kind(own))
    }

    /** The spans of the first paragraph of a row's first block. */
    private fun firstSpans(row: TextRow) = ((row.chunk as DisplayChunk.Blocks).blocks.first() as MdBlock.Paragraph).text.spans

    private val strong = listOf(MdSpan(0, 4, SpanKind.STRONG))

    @Test
    fun aPolledFinalBlockWaitsForSettlement() {
        assertEquals(9_004, p9.length)
        val c = Counters()
        // (1) The run's stored reply, growing: today's rows, at the cost of today's one data-image probe.
        val head1 = listOf<ChatItem>(u, reply("r1", p9.take(8_500)))
        assertTrue(allLiteral(textRows(merger.merge(head1, polling))))
        assertEquals(1, c.parsesSince())
        assertEquals(1, rows.deferredHeld)
        c.mark()
        // (2) A later poll: new instances and a longer reply, mapped anew and literal again.
        val head2 = listOf<ChatItem>(u.copy(), reply("r1", p9))
        val polled = textRows(merger.merge(head2, polling))
        assertTrue(allLiteral(polled))
        assertEquals(1, c.parsesSince())
        assertEquals(1, c.mappedSince())
        assertTrue("${rows.held}", rows.held <= 2)
        c.mark()
        // (2b) The next poll brings equal copies: the deferred reply is found while open and keeps its rows.
        val head2b = listOf<ChatItem>(u.copy(), (head2[1] as AssistantReply).copy())
        val again = textRows(merger.merge(head2b, polling))
        assertTrue(allLiteral(again))
        assertEquals(polled.size, again.size)
        for (i in polled.indices) assertSame("row $i", polled[i], again[i])
        assertEquals(0, c.mappedSince())
        assertEquals(0, c.parsesSince())
        assertEquals(1, rows.deferredHeld)
        // (3) The live item is gone while the send is not settled: the same list, nothing happens.
        textRows(merger.merge(head2b, null))
        assertEquals(0, c.mappedSince())
        assertEquals(0, c.parsesSince())
        // (4) Settled: the same reply instance, finished.
        val head3 = listOf<ChatItem>(u.copy(runId = null), head2b[1])
        val settled = textRows(merger.merge(head3, null))
        assertTrue(allBlocks(settled))
        assertEquals(strong, firstSpans(settled.first()))
        assertEquals(1, c.parsesSince())
        assertEquals(2, c.mappedSince())
        assertEquals(0, rows.deferredHeld)
        c.mark()
        // (5) Reopened: the same rows.
        assertEquals(settled, ChatRows(ZoneOffset.UTC).rows(head3).filterIsInstance<TextRow>())
        c.mark()
        // (6) The settled list again: nothing.
        textRows(merger.merge(head3, null))
        assertEquals(0, c.mappedSince())
        assertEquals(0, c.parsesSince())
    }

    @Test
    fun aTailOnlyRunSettlesOnTheSameHeadInstance() {
        val head = listOf<ChatItem>(reply("r1", p9))
        assertTrue(allLiteral(textRows(withLive(head, polling) { 0.0 })))
        val c = Counters()
        assertTrue(allBlocks(textRows(head)))
        assertEquals(1, c.parsesSince())
        assertEquals(1, c.mappedSince())
    }

    @Test
    fun aMarkedBubbleAfterThePartialReplyKeepsItOpen() {
        // Clock skew: the marked bubble comes after the reply, which still belongs to that run.
        fun transcript(runId: String?) = listOf<ChatItem>(
            UserMessage("u0", "go", false, 0.0), reply("r1", p9),
            UserMessage("p1", "go again", false, 0.0, SendState.SENT, "k", runId = runId),
        )
        assertTrue(allLiteral(textRows(transcript("run"))))
        assertTrue(allBlocks(textRows(transcript(null))))
    }

    @Test
    fun aStreamedRunStaysLiteralAsToday() {
        val items = withLive(listOf(u), LiveReply("run", "running", p9, emptyList(), null, Connection.LIVE)) { 0.0 }
        assertTrue((items.last() as AssistantReply).live)
        assertTrue(allLiteral(textRows(items)))
    }

    @Test
    fun unchangedRepliesKeepTheirRowsThroughAPolledRun() {
        val r0 = reply("r0", p9)
        val idle = textRows(listOf<ChatItem>(u0, r0))
        assertTrue(allBlocks(idle))
        assertEquals(strong, firstSpans(idle.first()))
        val c = Counters()
        fun kept(items: List<ChatItem>) = textRows(items).filter { it.key.startsWith("r0/") }
        fun sameAsIdle(rows: List<TextRow>, at: String) {
            assertEquals(at, idle.size, rows.size)
            for (i in idle.indices) assertSame("$at, row $i", idle[i], rows[i])
        }
        val r5 = reply("r5", "part 5")
        for (k in 1..5) {
            val rk = if (k == 5) r5 else reply("r$k", "part $k")
            sameAsIdle(kept(merger.merge(listOf(u0.copy(), r0.copy(), u.copy(), rk), polling)), "poll $k")
            assertEquals("poll $k", if (k == 1) 2 else 1, c.mappedSince())
            c.mark()
            assertTrue("${rows.held}", rows.held <= 4)
            assertEquals(1, rows.deferredHeld)
        }
        sameAsIdle(kept(listOf(u0, r0, u.copy(runId = null), r5)), "settled")
        assertEquals(2, c.mappedSince())
        assertEquals(0, rows.deferredHeld)
    }

    @Test
    fun aColdOpenDuringARunWaitsAndSettlesOnce() {
        val r0 = reply("r0", p9)
        val r1 = reply("r1", p9)
        assertBothReplies(textRows(merger.merge(listOf(u0, r0, u, r1), polling)), ::allLiteral)
        assertEquals(2, rows.deferredHeld)
        val c = Counters()
        val settled = listOf(u0, r0, u.copy(runId = null), r1)
        assertBothReplies(textRows(settled), ::allBlocks)
        assertEquals(3, c.mappedSince())
        assertEquals(2, c.parsesSince())
        assertEquals(0, rows.deferredHeld)
        c.mark()
        textRows(settled)
        assertEquals(0, c.mappedSince())
        assertEquals(0, c.parsesSince())
    }

    @Test
    fun anUnchangedHeadWithAGrowingTailIsNotRevisited() {
        val h = Counting(listOf(u0, reply("r0", p9)))
        fun tok(k: Int) = AssistantReply("live", emptyList(), "a" + "b".repeat(k), 0.0, live = true)
        fun stored(items: List<ChatItem>) = textRows(items).filter { it.key.startsWith("r0/") }
        // (1) Open: the head is mapped once, its stored reply literal and deferred.
        val first = stored(Joined(h, listOf(tok(0))))
        assertTrue(allLiteral(first))
        assertEquals(2, rows.mapped)
        assertEquals(1, rows.deferredHeld)
        h.reads = 0
        // (2) Five tokens, each a new live instance: the head is not read, mapped or parsed again.
        for (k in 1..5) {
            val parses = Work.markdownParses
            val polled = stored(Joined(h, listOf(tok(k))))
            assertTrue("token $k parsed ${Work.markdownParses - parses} times", Work.markdownParses - parses <= 1)
            assertEquals(2, rows.mapped)
            assertEquals(first.size, polled.size)
            for (i in first.indices) assertSame("token $k, row $i", first[i], polled[i])
        }
        assertEquals(0, h.reads)
        // (3) The live item is gone: one walk; the deferred reply is mapped and parsed once.
        val c = Counters()
        val settled = stored(h)
        assertEquals(h.size, h.reads)
        assertEquals(1, c.mappedSince())
        assertEquals(1, c.parsesSince())
        assertTrue(allBlocks(settled))
        assertEquals(strong, firstSpans(settled.first()))
        assertEquals(0, rows.deferredHeld)
        // (4) The same list again: nothing.
        h.reads = 0
        textRows(h)
        assertEquals(0, h.reads)
        assertEquals(1, c.mappedSince())
        // (5) A later run on the same head: the finished rows stay as they are.
        for (k in 6..8) {
            val again = stored(Joined(h, listOf(tok(k))))
            assertEquals(0, h.reads)
            assertEquals(settled.size, again.size)
            for (i in settled.indices) assertSame("token $k, row $i", settled[i], again[i])
        }
        assertEquals(1, c.mappedSince())
    }

    @Test
    fun anEqualTailEntryPromotedToTheHeadKeepsItsRows() {
        val r = reply("r1", p9)
        val live = AssistantReply("live", emptyList(), "", 0.0, live = true)
        // (1) Idle, the reply in the tail: finished rows.
        val kept = textRows(Joined(listOf(u0), listOf<ChatItem>(r)))
        assertTrue(allBlocks(kept))
        assertEquals(strong, firstSpans(kept.first()))
        val c = Counters()
        // (2) An equal copy of it moves into the head while a run is live: the same rows, nothing mapped or parsed.
        val h2 = listOf(u0, r.copy())
        assertTrue(h2[1] == r && h2[1] !== r)
        val moved = textRows(Joined(h2, listOf<ChatItem>(live)))
        assertEquals(kept.size, moved.size)
        for (i in kept.indices) assertSame("row $i", kept[i], moved[i])
        assertEquals(0, c.mappedSince())
        assertEquals(0, c.parsesSince())
        assertEquals(0, rows.deferredHeld)
        assertEquals(2, rows.held)
        // (3) The run ends: the same rows again.
        val ended = textRows(h2)
        assertEquals(kept.size, ended.size)
        for (i in kept.indices) assertSame("row $i", kept[i], ended[i])
        assertEquals(0, c.mappedSince())
        assertEquals(0, c.parsesSince())

        // Control: a reply whose stored text changed during the run is mapped anew and waits for settlement.
        val other = ChatRows(ZoneOffset.UTC)
        assertTrue(allBlocks(other.rows(Joined(listOf(u0), listOf<ChatItem>(r))).filterIsInstance<TextRow>()))
        val rx = r.copy(text = p9 + " more")
        assertEquals(9_009, rx.text.length)
        assertTrue(rx != r)
        val mapped = other.mapped
        val polled = other.rows(Joined(listOf(u0, rx), listOf<ChatItem>(live))).filterIsInstance<TextRow>()
        assertTrue(allLiteral(polled))
        assertEquals(1, other.mapped - mapped)
        assertEquals(1, other.deferredHeld)
        val settled = other.rows(listOf(u0, rx)).filterIsInstance<TextRow>()
        assertTrue(allBlocks(settled))
        assertEquals(2, other.mapped - mapped)
        assertEquals(0, other.deferredHeld)
    }

    @Test
    fun theDataImageExceptionHoldsWhileOpen() {
        val text = "Here:\n\n![late](data:image/png;base64," + "A".repeat(9_000) + ")"
        val images = textRows(merger.merge(listOf(u, reply("r1", text)), polling))
            .flatMap { (it.chunk as? DisplayChunk.Blocks)?.blocks.orEmpty() }.filterIsInstance<MdBlock.Image>()
        assertEquals(listOf("late"), images.map { it.alt })
        assertTrue(images.single().data.isNotEmpty())
    }

    @Test
    fun aTailThatEmptiesIsRetired() {
        val head = listOf(u0)
        rows.rows(Joined(head, listOf(AssistantReply("t1", emptyList(), "x", 0.0))))
        assertEquals(2, rows.held)
        rows.rows(head)
        assertEquals(head.size, rows.held)
    }

    /** The tail loop matches by instance only (F13): an equal copy of a tail item is mapped, not looked up by key. */
    @Test
    fun anEqualCopyInTheTailIsMappedAnew() {
        val t1 = reply("t1", p9)
        textRows(Joined(listOf(u0), listOf(t1)))
        val c = Counters()
        val copy = t1.copy()
        assertTrue(copy == t1 && copy !== t1)
        textRows(Joined(listOf(u0), listOf(copy)))
        assertEquals(1, c.mappedSince())
    }

    /** The same rule on the tail loop (F13): a non-live tail entry built while open is mapped once more when the chat settles. */
    @Test
    fun aDeferredTailEntryIsMappedOnceAtSettlement() {
        val asked = UserMessage("u1", "go", false, 0.0, runId = "run")
        val t1 = reply("t1", p9)
        assertTrue(allLiteral(textRows(Joined(listOf(asked), listOf(t1)))))
        assertEquals(2, rows.held)
        assertEquals(1, rows.deferredHeld)
        val c = Counters()
        assertTrue(allBlocks(textRows(Joined(listOf(asked.copy(runId = null)), listOf(t1)))))
        assertEquals(2, c.mappedSince()) // the settled bubble and the reply, nothing else
        assertEquals(1, c.parsesSince())
        assertEquals(0, rows.deferredHeld)
    }

    /**
     * The same wait for a reply's last table over the live cutoff (Milestone 6, P06): the open chat's data-image probe
     * is for text only, so nothing at all is parsed until the chat is idle.
     */
    @Test
    fun aPolledFinalTableWaitsForSettlement() {
        // 100 short rows and one long one under two columns: 1,028 characters besides the 7,500 of the long cell.
        val t9 = (listOf("| a | b |", "|---|---|") + List(100) { "| 1 | 2 |" } + ("| " + "y".repeat(7_500) + " | z |")).joinToString("\n")
        assertEquals(8_528, t9.length)
        val growing = t9.take(8_300)
        assertEquals(8_300, growing.length)
        for (text in listOf(growing, t9)) {
            val block = parseBlocks(text).single()
            assertEquals(Triple(BlockKind.TABLE, false, BlockMode.LITERAL), Triple(block.kind, block.stable, block.mode))
            assertFalse("${text.length}: refused", block.refused)
        }
        fun allSlices(rows: List<TextRow>) = rows.isNotEmpty() && rows.all { it.chunk is DisplayChunk.TableSlice }
        val c = Counters()
        // (1) The run's stored reply, growing: literal, nothing parsed.
        val head1 = listOf<ChatItem>(u, reply("r1", growing))
        assertTrue(allLiteral(textRows(merger.merge(head1, polling))))
        assertEquals(0, c.parsesSince())
        assertEquals(1, rows.deferredHeld)
        c.mark()
        // (2) A later poll: new instances and the whole table, mapped anew and literal again.
        val head2 = listOf<ChatItem>(u.copy(), reply("r1", t9))
        assertTrue(allLiteral(textRows(merger.merge(head2, polling))))
        assertEquals(0, c.parsesSince())
        assertEquals(1, c.mappedSince())
        assertTrue("${rows.held}", rows.held <= 2)
        c.mark()
        // (3) The live item is gone while the send is not settled: the same list, nothing happens.
        textRows(merger.merge(head2, null))
        assertEquals(0, c.mappedSince())
        assertEquals(0, c.parsesSince())
        // (4) Settled: the same reply instance, finished.
        val head3 = listOf<ChatItem>(u.copy(runId = null), head2[1])
        val settled = textRows(merger.merge(head3, null))
        assertTrue(allSlices(settled))
        assertEquals(1, c.parsesSince())
        assertEquals(2, c.mappedSince())
        assertEquals(0, rows.deferredHeld)
        c.mark()
        // (5) Reopened: the same rows.
        assertEquals(settled, ChatRows(ZoneOffset.UTC).rows(head3).filterIsInstance<TextRow>())
        c.mark()
        // (6) The settled list again: nothing.
        textRows(merger.merge(head3, null))
        assertEquals(0, c.mappedSince())
        assertEquals(0, c.parsesSince())
    }
}
