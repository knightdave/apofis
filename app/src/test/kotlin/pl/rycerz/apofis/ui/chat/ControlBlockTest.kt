package pl.rycerz.apofis.ui.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.apofis.api.ApprovalChoice
import pl.rycerz.apofis.api.PendingControl
import pl.rycerz.apofis.chat.AssistantReply
import pl.rycerz.apofis.run.Connection
import pl.rycerz.apofis.run.LiveReply
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.ui.theme.ApofisTheme

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class ControlBlockTest {
    @get:Rule
    val rule = createComposeRule()

    private val reply = AssistantReply("live", emptyList(), "Checking.", 0.0, live = true)
    private val choices = ArrayList<Triple<String, Long, ApprovalChoice>>()
    private val runs = ArrayList<String>() // the run each answer was given for, in order
    private val actions = object : ChatActions {
        override fun onApproval(runId: String, requestId: String, executionGeneration: Long, choice: ApprovalChoice) {
            runs += runId
            choices += Triple(requestId, executionGeneration, choice)
        }
    }

    private fun live(pending: PendingControl?) = LiveReply("run_1", "running", "Checking.", emptyList(), pending, Connection.LIVE)

    @Composable
    private fun Themed(content: @Composable () -> Unit) =
        ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
            CompositionLocalProvider(LocalAnswerClock provides { rule.mainClock.currentTime }, content = content)
        }

    /** Past the double-tap interval: the request on screen has been seen. */
    private fun seen() = rule.mainClock.advanceTimeBy(400)

    @Test
    fun answersCarryTheShownRequestAndAReplacementResetsTheBlock() {
        var pending by mutableStateOf(PendingControl("approval", "ctl_1", 1, "rm -rf ~/old", null))
        rule.setContent { Themed { ReplyFooter(reply, live(pending), emptyMap(), answering = false, actions) } }
        rule.onNodeWithText("Hermes wants to run a command").assert(isHeading())
        seen()
        rule.onNodeWithText("Allow once").performClick()
        assertEquals(Triple("ctl_1", 1L, ApprovalChoice.ONCE), choices.last())

        rule.onNodeWithContentDescription("More approval options").performClick()
        rule.onNodeWithText("Always allow").assertExists()
        pending = pending.copy(executionGeneration = 2, command = "rm -rf ~/older")
        rule.waitForIdle()
        assertEquals("an open menu never carries over to a new request", 0, count("Always allow"))
        rule.onNodeWithText("rm -rf ~/older").assertExists()
        seen()
        rule.onNodeWithText("Deny").performClick()
        assertEquals(Triple("ctl_1", 2L, ApprovalChoice.DENY), choices.last())

        pending = PendingControl("approval", "ctl_2", 2, "ls", null)
        rule.waitForIdle()
        seen()
        rule.onNodeWithContentDescription("More approval options").performClick()
        rule.onNodeWithText("Allow for this chat").performClick()
        assertEquals(Triple("ctl_2", 2L, ApprovalChoice.SESSION), choices.last())
        assertEquals(3, choices.size)
        assertEquals(listOf("run_1", "run_1", "run_1"), runs)
    }

    private fun count(text: String) = rule.onAllNodes(hasText(text)).fetchSemanticsNodes().size

    @Test
    fun withoutCommandOnlyDenyAndUnknownKindsNoButtons() {
        var pending by mutableStateOf(PendingControl("approval", "ctl_1", 1, "  ", null))
        rule.setContent { Themed { ReplyFooter(reply, live(pending), emptyMap(), answering = false, actions) } }
        for (absent in listOf("  ", null)) {
            pending = PendingControl("approval", "ctl_1", 1, absent, null)
            rule.waitForIdle()
            rule.onNodeWithText("Deny").assertExists()
            assertEquals(0, count("Allow once"))
            assertEquals(0, count("Show full command"))
            assertEquals(0, rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ContentDescription) and hasClickAction()).fetchSemanticsNodes().size)
        }
        pending = PendingControl("payment", "ctl_9", 1, "pay 100", "?")
        rule.waitForIdle()
        rule.onNodeWithText("Hermes is waiting for an answer").assert(isHeading())
        assertEquals(0, rule.onAllNodes(hasClickAction()).fetchSemanticsNodes().size)
    }

    private fun guarded(pending: () -> PendingControl?, answering: () -> Boolean = { false }) = rule.setContent {
        Themed { ReplyFooter(reply, live(pending()), emptyMap(), answering(), actions) }
    }

    private fun advance(ms: Long) {
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(ms)
    }

    @Test
    fun aSuccessorDoesNotTakeTheSecondTapOfADoubleTap() {
        rule.mainClock.autoAdvance = false
        var pending by mutableStateOf(PendingControl("approval", "ctl_a", 1, "rm a", null))
        guarded({ pending })
        advance(1000)
        rule.onNodeWithText("Allow once").performClick()
        assertEquals(listOf(Triple("ctl_a", 1L, ApprovalChoice.ONCE)), choices)

        pending = PendingControl("approval", "ctl_b", 1, "rm b", null) // appears between the two taps
        advance(16)
        rule.onNodeWithText("rm b").assertExists()
        advance(100)
        rule.onNodeWithText("Allow once").performClick() // the trailing tap: answers nothing
        rule.onNodeWithText("Deny").performClick()
        rule.onNodeWithContentDescription("More approval options").performClick()
        advance(16)
        rule.onNodeWithText("Always allow").performClick()
        advance(16)
        assertEquals(1, choices.size)

        advance(400) // seen long enough: a deliberate tap answers the successor, once
        rule.onNodeWithText("Allow once").performClick()
        advance(16)
        assertEquals(listOf(Triple("ctl_a", 1L, ApprovalChoice.ONCE), Triple("ctl_b", 1L, ApprovalChoice.ONCE)), choices)
    }

    @Test
    fun aPressBegunTooEarlyAnswersNothingHoweverLateItIsLifted() {
        rule.mainClock.autoAdvance = false
        guarded({ PendingControl("approval", "ctl_a", 1, "rm a", null) })
        advance(200)
        rule.onNodeWithText("Allow once").performTouchInput { down(center) }
        advance(300)
        rule.onNodeWithText("Allow once").performTouchInput { up() }
        advance(16)
        assertTrue("$choices", choices.isEmpty())
        rule.onNodeWithText("Allow once").performClick() // a fresh press
        assertEquals(1, choices.size)
    }

    @Test
    fun aPressThatBeganBeforeTheSuccessorNeverAnswersIt() {
        rule.mainClock.autoAdvance = false
        var n = 0
        var pending by mutableStateOf(PendingControl("approval", "ctl_0", 1, "rm 0", null))
        guarded({ pending })
        advance(1000)
        for (label in listOf("Deny", "Allow once", "Always allow")) {
            val inMenu = label == "Always allow"
            if (inMenu) {
                rule.onNodeWithContentDescription("More approval options").performClick()
                advance(16)
            }
            rule.onNodeWithText(label).performTouchInput { down(center) }
            advance(16)
            pending = PendingControl("approval", "ctl_${++n}", 1, "rm $n", null)
            advance(1000) // even long after the successor appeared
            // A pill's finger lifts on the same window; a menu's window is gone with the old request.
            if (!inMenu) rule.onRoot().performTouchInput { up() }
            advance(16)
            assertTrue("$label answered the successor", choices.isEmpty())
            assertEquals("the old menu is closed", 0, count("Always allow"))
        }
    }

    @Test
    fun aClarifyChoiceAnswersOnceAndOnlyTheRunItWasPressedOn() {
        rule.mainClock.autoAdvance = false
        val answers = ArrayList<Pair<String, String>>()
        val clarifying = object : ChatActions {
            override fun onClarify(runId: String, requestId: String, executionGeneration: Long, answer: String) {
                answers += runId to answer
            }
        }
        val pending = PendingControl("clarify", "cl_1", 1, null, "Which folder?", listOf("Desktop", "Downloads"))
        var run by mutableStateOf("run_1")
        rule.setContent { Themed { ReplyFooter(reply, LiveReply(run, "running", "Checking.", emptyList(), pending, Connection.LIVE), emptyMap(), answering = false, clarifying) } }
        advance(1000)
        rule.onNodeWithText("Desktop").performTouchInput { down(center) }
        advance(16)
        run = "run_2" // the same request id and generation
        advance(1000)
        rule.onRoot().performTouchInput { up() }
        advance(16)
        assertEquals("a choice pressed on one run answered another", emptyList<Pair<String, String>>(), answers)

        rule.onNodeWithText("Desktop").performTouchInput { down(center); up() }
        advance(16)
        assertEquals(listOf("run_2" to "Desktop"), answers)
    }

    @Test
    fun answeringDisablesEveryChoice() {
        var pending by mutableStateOf(PendingControl("approval", "ctl_a", 1, "rm a", null))
        guarded({ pending }, answering = { true })
        for (label in listOf("Deny", "Allow once")) rule.onNodeWithText(label).assertIsNotEnabled().performClick()
        rule.onNodeWithContentDescription("More approval options").assertIsNotEnabled()
        assertTrue(choices.isEmpty())
    }

    /** The length of every text layout input composed now (all windows). */
    private fun layoutInputs(): List<Int> =
        rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult), useUnmergedTree = true).fetchSemanticsNodes().map { node ->
            val results = ArrayList<TextLayoutResult>()
            node.config[SemanticsActions.GetTextLayoutResult].action!!(results)
            results.single().layoutInput.text.length
        }

    private fun textOf(node: SemanticsNode) = node.config[SemanticsProperties.Text].joinToString("") { it.text }

    /** Opens the full command, reads the reader's pieces in order to the last one, and goes back. */
    private fun readWhole(): List<String> {
        rule.onNodeWithText("Show full command").performClick()
        rule.waitForIdle()
        return readOpen()
    }

    /** Reads the open reader's pieces in order to the last one, and goes back. */
    private fun readOpen(): List<String> {
        val list = rule.onNode(hasScrollToIndexAction())
        val pieces = ArrayList<String>()
        while (true) {
            if (runCatching { list.performScrollToIndex(pieces.size) }.isFailure) break // past the last piece
            rule.waitForIdle()
            pieces += textOf(rule.onAllNodes(hasTestTag("select.piece:${pieces.size}")).fetchSemanticsNodes().singleOrNull() ?: break)
        }
        rule.onNodeWithContentDescription("Back").performClick()
        rule.waitForIdle()
        return pieces
    }

    @Test
    fun aLongCommandShowsItsHeadAndTheReaderShowsAllOfIt() {
        val a = "printf '%s' " + "y".repeat(20_000) + " > /tmp/a"
        val b = a.dropLast(1) + "b" // the same command but for its last character
        var pending by mutableStateOf(PendingControl("approval", "ctl_1", 1, a, null))
        rule.setContent { Themed { ReplyFooter(reply, live(pending), emptyMap(), answering = false, actions) } }
        for ((i, command) in listOf(a, b).withIndex()) {
            pending = PendingControl("approval", "ctl_1", i + 1L, command, null)
            rule.waitForIdle()
            assertTrue("a text laid out over the bound: ${layoutInputs().max()}", layoutInputs().all { it <= ONE_LINE_MAX })
            rule.onNodeWithText(command.take(ONE_LINE_MAX)).assertExists() // the head, in the command's row
            val pieces = readWhole()
            assertTrue(pieces.size > 1)
            assertTrue("the last piece shows the difference", pieces.last().endsWith(if (i == 0) "/tmp/a" else "/tmp/b"))
            assertEquals(command, pieces.joinToString(""))
            seen()
            rule.onNodeWithText("Allow once").performClick() // Allow stays where it was
            assertEquals(Triple("ctl_1", i + 1L, ApprovalChoice.ONCE), choices.last())
        }
    }
}
