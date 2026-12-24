package pl.rycerz.apofis.ui.chat

import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import pl.rycerz.apofis.api.PendingControl
import pl.rycerz.apofis.chat.AssistantReply
import pl.rycerz.apofis.chat.ToolStep
import pl.rycerz.apofis.chat.UserMessage
import pl.rycerz.apofis.run.Connection
import pl.rycerz.apofis.run.LiveReply

/** The rows of a live reply: its card, and the swap for the stored reply when the run finishes. */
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
        val running = rows.rows(shown) + rows.liveRows(live!!, live.text, CardWord.WORKING)
        val done = rows.rows(listOf(asked.copy(runId = null), reply("r1")))
        assertEquals(running.map { it.key }, done.map { it.key })
        assertEquals(done.size, done.map { it.key }.toSet().size)
        assertTrue(done.filterIsInstance<TextRow>().last().fenceClosed)
    }

    @Test
    fun theCardSaysWhatHermesDoes() {
        val step = ToolStep("c1", "terminal", "ls", null, resultTruncated = false, error = false, running = true)
        fun card(text: String = "", step: ToolStep? = null, status: String = "running", pending: PendingControl? = null, connection: Connection = Connection.LIVE): CardWord? {
            val live = LiveReply("run", status, text, listOfNotNull(step), pending, connection)
            val reply = merger.merge(listOf(asked), live).second!!
            return rows.liveRows(reply, reply.text, cardWord(live)).filterIsInstance<StepsRow>().singleOrNull()?.word
        }
        val request = PendingControl("approval", "ctl_1", 1, "ls", null)
        assertEquals("from the first moment", CardWord.WORKING, card())
        assertEquals("above the text until the end", CardWord.WORKING, card("Text", step))
        assertNull("a text without steps takes its place", card("Text"))
        assertEquals(CardWord.WAITING, card(step = step, pending = request))
        assertEquals("while catching up too", CardWord.WAITING, card(pending = request, connection = Connection.POLLING))
        assertEquals(CardWord.WAITING, card(status = "queued"))
        assertEquals(CardWord.CATCHING_UP, card(connection = Connection.POLLING))
        assertEquals("over, before the stored reply is here", CardWord.STEPS, card("Text", step, status = "completed"))
        assertEquals("lost by the server", CardWord.STEPS, card("Text", step, status = "unknown"))
        assertNull("lost, and nothing to show", card(status = "unknown"))
    }

    @Test
    fun theDotsGoOneTwoThree() = assertEquals(listOf(1, 1, 2, 2, 3, 3), listOf(0L, 499L, 500L, 999L, 1000L, 1499L).map(::dotsShown))
}
