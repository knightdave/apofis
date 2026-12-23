package pl.rycerz.apofis.ui.chat

import androidx.compose.material3.Text
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.geometry.Offset
import pl.rycerz.apofis.ui.drawer.PushDrawer
import pl.rycerz.apofis.ui.drawer.rememberPushDrawerState
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.ExperimentalTestApi
import org.junit.Before
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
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
import androidx.compose.ui.test.isDialog

/** An approval accepts only a press that began 300 ms after it was shown, with no window opened over the chat since. */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class AnswerGuardTest {
    @get:Rule
    val rule = createComposeRule()

    @Before
    fun manualClock() {
        rule.mainClock.autoAdvance = false
    }

    private val approvals = ArrayList<Triple<String, Long, ApprovalChoice>>()
    private val actions = object : ChatActions {
        override fun onApproval(runId: String, requestId: String, executionGeneration: Long, choice: ApprovalChoice) {
            approvals += Triple(requestId, executionGeneration, choice)
        }
    }

    @Composable
    private fun Themed(content: @Composable () -> Unit) =
        ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
            CompositionLocalProvider(LocalAnswerClock provides { rule.mainClock.currentTime }, content = content)
        }

    private val approval = PendingControl("approval", "ctl_1", 1, "rm -rf ~/old", null)
    private val reply = AssistantReply("live", emptyList(), "Checking.", 0.0, live = true)
    private fun live(pending: PendingControl?) = LiveReply("run_1", "running", "Checking.", emptyList(), pending, Connection.LIVE)

    @Composable
    private fun Footer(pending: PendingControl?) {
        ReplyFooter(reply, live(pending), emptyMap(), answering = false, actions)
    }

    private fun tick(ms: Long) {
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(ms)
    }

    private fun settle() = tick(16)

    @Test
    fun aPressBegunBeforeTheIntervalEndsNeverAnswersEvenIfReleasedAfter() {
        rule.setContent { Themed { Footer(approval) } }
        tick(200)
        rule.onNodeWithText("Allow once").performTouchInput { down(center) } // begun early
        tick(200)
        rule.onNodeWithText("Allow once").performTouchInput { up() } // released late
        settle()
        assertTrue("$approvals", approvals.isEmpty())
        rule.onNodeWithText("Allow once").performClick() // a fresh press after the interval
        assertEquals(listOf(Triple("ctl_1", 1L, ApprovalChoice.ONCE)), approvals)
    }

    /** A drawer drag that starts on an answer control answers nothing; a fresh tap afterwards answers once. */
    @Test
    fun aDrawerDragOnAnAnswerControlAnswersNothing() {
        rule.setContent {
            Themed {
                PushDrawer(rememberPushDrawerState(), drawerContent = { Text("Drawer") }) { drag -> Box(drag) { Footer(approval) } }
            }
        }
        tick(1_000)
        rule.onNodeWithText("Allow once").performTouchInput {
            down(center)
            repeat(10) { moveBy(Offset(8f, 0f)) }
            repeat(10) { moveBy(Offset(-8f, 0f)) }
            up()
        }
        tick(400)
        assertTrue("$approvals", approvals.isEmpty())
        rule.onNodeWithText("Allow once").performClick()
        assertEquals(1, approvals.size)
    }

    private fun windows() = rule.onAllNodes(isDialog()).fetchSemanticsNodes().size

    @Test
    fun theBlocksOwnReaderBlocksAPressBegunBeforeIt() {
        rule.setContent { Themed { Footer(approval.copy(command = "x".repeat(ONE_LINE_MAX + 1))) } }
        tick(1_000)
        rule.onNodeWithText("Allow once").performTouchInput { down(center) }
        tick(50)
        rule.onNodeWithText("Show full command").performSemanticsAction(SemanticsActions.OnClick)
        tick(48)
        assertEquals(1, windows())
        rule.onNodeWithContentDescription("Back").performSemanticsAction(SemanticsActions.OnClick)
        tick(48)
        assertEquals(0, windows())
        rule.onNodeWithText("Allow once").performTouchInput { up() }
        settle()
        assertTrue("$approvals", approvals.isEmpty())
        rule.onNodeWithText("Allow once").performClick()
        assertEquals(1, approvals.size)
    }
}
