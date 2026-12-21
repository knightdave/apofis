package xyz.rycerz.apofis.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.rycerz.apofis.chat.AssistantReply
import xyz.rycerz.apofis.chat.ChatItem
import xyz.rycerz.apofis.chat.ReasoningStep
import xyz.rycerz.apofis.chat.Step
import xyz.rycerz.apofis.chat.ToolStep
import xyz.rycerz.apofis.chat.UserMessage

class StepIndexTest {
    private fun tool(id: String, name: String = "terminal", result: String? = null) =
        ToolStep(id, name, "command=$id", result, resultTruncated = false, error = false, running = result == null)

    private val user = UserMessage("u1", "hi", steered = false, timestamp = 0.0)
    private val subject = StepSubject("r2", 1, "c2", "terminal")

    private fun live(steps: List<Step>, text: String) = Joined(listOf<ChatItem>(user), listOf(AssistantReply("r2", steps, text, 0.0, live = true)))

    @Test
    fun sameStepsListIsNotRescanned() {
        val steps = listOf(tool("c1"), tool("c2"))
        val index = StepIndex()
        val a = index.find(live(steps, "a"), subject)
        val b = index.find(live(steps, "ab"), subject)
        assertSame(steps[1], a?.step)
        assertSame(steps[1], b?.step)
        assertEquals(1, index.scans)
    }

    @Test
    fun liveToStoredSwapUpdatesLiveFlag() {
        val steps = listOf(tool("c1"), tool("c2", result = "done"))
        val index = StepIndex()
        assertTrue(index.find(live(steps, "a"), subject)!!.live)
        val stored = index.find(listOf(user, AssistantReply("r2", steps, "a and b", 0.0)), subject)
        assertNotNull(stored)
        assertFalse("Found.live comes from the current reply, never from the cache", stored!!.live)
        assertSame(steps[1], stored.step)
    }

    @Test
    fun removedOrReplacedSubjectIsGone() {
        val steps = listOf(tool("c1"), tool("c2"))
        val index = StepIndex()
        assertNotNull(index.find(live(steps, "a"), subject))
        assertNull("reply gone", index.find(listOf(user), subject))
        assertNotNull(index.find(live(steps, "a"), subject))
        assertNull("call id replaced", index.find(live(listOf(tool("c1"), tool("c3")), "a"), subject))
        assertNull("step changed kind", index.find(live(listOf(tool("c1"), ReasoningStep("x")), "a"), StepSubject("r2", 1, null, "terminal")))
        assertNull("duplicate call id is ambiguous", index.find(live(listOf(tool("c2"), tool("c2")), "a"), subject))
        assertNull("other reply key", index.find(live(steps, "a"), subject.copy(replyKey = "r9")))
    }

    @Test
    fun newStepsOrSubjectScanAgainOnce() {
        val index = StepIndex()
        val steps = listOf(tool("c1"), tool("c2"))
        index.find(live(steps, "a"), subject)
        val updated = listOf(tool("c1"), tool("c2", result = "done"))
        assertEquals("done", index.find(live(updated, "a"), subject)!!.step.result)
        assertEquals(2, index.scans)
        index.find(live(updated, "ab"), subject)
        assertEquals(2, index.scans)
        assertEquals("c1", index.find(live(updated, "ab"), StepSubject("r2", 0, "c1", "terminal"))!!.step.callId)
        assertEquals(3, index.scans)
        // A miss is cached too: a token does not rescan for a step that is not there.
        val gone = StepSubject("r2", 5, "c9", "terminal")
        assertNull(index.find(live(updated, "abc"), gone))
        assertNull(index.find(live(updated, "abcd"), gone))
        assertEquals(4, index.scans)
    }

    @Test
    fun withoutCallIdTheIndexAndNameDecide() {
        val index = StepIndex()
        val steps = listOf(tool(""), tool("", name = "read"))
        assertEquals("read", index.find(live(steps, ""), StepSubject("r2", 1, null, "read"))!!.step.name)
        assertNull(index.find(live(steps, ""), StepSubject("r2", 1, null, "terminal")))
        assertNull(index.find(live(steps, ""), StepSubject("r2", 7, null, "read")))
    }

    private fun doneTool(callId: String?, name: String, result: String) = ToolStep(callId ?: "", name, "", result, false, error = false, running = false)

    private fun userRow(key: String) = UserMessage(key, key, false, 1.0)

    /** The tool sheet's cases on plain item lists (no Joined): live to stored, a reused call id, steps without call ids. */
    @Test
    fun toolSheetCases() {
        run { // toolSheetShowsItsStepAsItCompletes
            val preview = ToolStep("c1", "terminal", "command=ls", null, false, error = false, running = true)
            val full = preview.copy(args = "{\n    \"command\": \"ls\"\n}", result = "a", running = false)
            val subject = StepSubject("r2", 0, "c1", "terminal")
            val index = StepIndex()
            assertEquals(StepIndex.Found(preview, true), index.find(listOf(userRow("u1"), AssistantReply("r2", listOf(preview), "", 1.0, live = true)), subject))
            assertEquals(StepIndex.Found(full, false), index.find(listOf(userRow("u1"), AssistantReply("r2", listOf(full), "", 1.0)), subject))
            // The live key was a placeholder with no stored key to map to: the sheet closes at run end.
            assertEquals(null, index.find(listOf(userRow("u1"), AssistantReply("r2", listOf(full), "", 1.0)), subject.copy(replyKey = "live")))
        }
        run { // removingTheStepClosesTheSheetEvenIfAnotherReplyReusesItsCallId
            val subject = StepSubject("r2", 0, "c1", "terminal")
            val items = listOf(AssistantReply("r2", emptyList(), "", 1.0), AssistantReply("r5", listOf(doneTool("c1", "terminal", "other")), "", 1.0))
            assertEquals(null, StepIndex().find(items, subject))
        }
        run { // aStepWithoutCallIdIsOnlyItsPosition
            val subject = StepSubject("r2", 0, null, "terminal")
            val index = StepIndex()
            assertEquals("mine", index.find(listOf(AssistantReply("r2", listOf(doneTool(null, "terminal", "mine")), "", 1.0)), subject)!!.step.result)
            assertEquals(null, index.find(listOf(AssistantReply("r2", listOf(doneTool("c9", "terminal", "later")), "", 1.0)), subject)) // took an id
            assertEquals(null, index.find(listOf(AssistantReply("r2", listOf(doneTool(null, "browser", "later")), "", 1.0)), subject)) // another tool
        }
        run { // toolSheetStaysOnItsStepWhenAStepIsInsertedBeforeIt
            val a = doneTool("c1", "terminal", "A")
            val b = doneTool("c2", "terminal", "B")
            val subject = StepSubject("r2", 1, "c2", "terminal")
            val index = StepIndex()
            assertEquals("B", index.find(listOf(AssistantReply("r2", listOf(a, b), "", 1.0)), subject)!!.step.result)
            assertEquals("B", index.find(listOf(AssistantReply("r2", listOf(a, ReasoningStep("thinking"), b), "", 1.0)), subject)!!.step.result)
            assertEquals(null, index.find(listOf(AssistantReply("r2", listOf(a), "", 1.0)), subject)) // gone: the sheet closes
        }
        run { // toolStepsWithoutCallIdsOpenTheirOwnResults
            val items = listOf(userRow("u1"), AssistantReply("r2", listOf(doneTool(null, "terminal", "first"), doneTool(null, "terminal", "second")), "", 1.0))
            assertEquals("second", StepIndex().find(items, StepSubject("r2", 1, null, "terminal"))!!.step.result)
            assertEquals("first", StepIndex().find(items, StepSubject("r2", 0, null, "terminal"))!!.step.result)
        }
    }
}
