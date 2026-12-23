package pl.rycerz.apofis.ui.chat

import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import pl.rycerz.apofis.chat.AssistantReply
import pl.rycerz.apofis.chat.ChatItem
import pl.rycerz.apofis.chat.UserMessage
import pl.rycerz.apofis.run.Connection
import pl.rycerz.apofis.run.LiveReply

/** A run that finishes swaps its live reply for the stored one. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class SettlementRowsTest {
    private val text = "**bold** " + "word ".repeat(1_799) + "\n\n```\ncode"
    private val asked = UserMessage("u1", "go", false, 0.0, runId = "run")
    private val merger = LiveMerger { 0.0 }
    private val rows = ChatRows(ZoneOffset.UTC)

    private fun reply(key: String) = AssistantReply(key, emptyList(), text, 0.0)

    @Test
    fun aFinishedRunSwapsTheLiveReplyForTheStoredOneWithoutADoubleRow() {
        val history = listOf(asked, reply("r1"))
        val (shown, live) = merger.merge(history, LiveReply("run", "running", text, emptyList(), null, Connection.LIVE))
        val running = rows.rows(shown) + rows.liveRows(live!!, live.text)
        val done = rows.rows(listOf(asked.copy(runId = null), reply("r1")))
        assertEquals(running.map { it.key }, done.map { it.key })
        assertEquals(done.size, done.map { it.key }.toSet().size)
        assertTrue(done.filterIsInstance<TextRow>().last().fenceClosed)
    }
}
