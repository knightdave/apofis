package pl.rycerz.apofis.ui.chat

import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.rycerz.apofis.chat.AssistantReply
import pl.rycerz.apofis.chat.ChatItem
import pl.rycerz.apofis.chat.UserMessage
import pl.rycerz.apofis.run.Connection
import pl.rycerz.apofis.run.LiveReply
import pl.rycerz.apofis.ui.markdown.DisplayChunk
import pl.rycerz.apofis.ui.markdown.MdBlock

/** A reply over the live cutoff stays plain text while its run is open and gets its formatting once the chat is idle. */
class SettlementRowsTest {
    private val long = "**bold** " + "word ".repeat(1_799) // over the live cutoff of 8,000 characters
    private val polling = LiveReply("run", "running", "", emptyList(), null, Connection.POLLING)
    private val asked = UserMessage("u1", "go", false, 0.0, runId = "run")
    private val merger = LiveMerger { 0.0 }
    private val rows = ChatRows(ZoneOffset.UTC)

    private fun reply(key: String, text: String) = AssistantReply(key, emptyList(), text, 0.0)

    private fun textRows(items: List<ChatItem>) = rows.rows(items).filterIsInstance<TextRow>()

    private fun blocks(row: TextRow) = (row.chunk as? DisplayChunk.Blocks)?.blocks.orEmpty()

    @Test
    fun aPolledReplyIsFormattedOnlyOnceSettledAndEarlierRepliesStayFormatted() {
        val earlier = reply("r0", long)
        val idle = textRows(listOf(UserMessage("u0", "go", false, 0.0), earlier))
        assertTrue(idle.all { it.chunk is DisplayChunk.Blocks })
        val history = listOf(UserMessage("u0", "go", false, 0.0), earlier, asked, reply("r1", long))
        val open = textRows(merger.merge(history, polling))
        assertEquals(idle, open.filter { it.key.startsWith("r0/") })
        assertTrue(open.filter { it.key.startsWith("r1/") }.all { it.chunk is DisplayChunk.Literal })
        val settled = textRows(merger.merge(history.map { if (it === asked) asked.copy(runId = null) else it }, null))
        assertTrue(settled.all { it.chunk is DisplayChunk.Blocks })
    }

    @Test
    fun aDataImageShowsWhileTheRunIsOpen() {
        val text = "Here:\n\n![late](data:image/png;base64," + "A".repeat(9_000) + ")"
        val images = textRows(merger.merge(listOf(asked, reply("r1", text)), polling)).flatMap(::blocks).filterIsInstance<MdBlock.Image>()
        assertEquals(listOf("late"), images.map { it.alt })
    }
}
