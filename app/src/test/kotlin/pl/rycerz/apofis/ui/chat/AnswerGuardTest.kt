package pl.rycerz.apofis.ui.chat

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.apofis.chat.Question
import pl.rycerz.apofis.run.Connection
import pl.rycerz.apofis.run.LiveReply
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.ui.FIXED_TODAY
import pl.rycerz.apofis.ui.theme.ApofisTheme

/** Stop appears where Send was: the second tap of a double tap on Send must not stop the run it started. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class AnswerGuardTest {
    @get:Rule
    val rule = createComposeRule()

    private val sends = ArrayList<String>()
    private val stops = ArrayList<String>()
    private var ui by mutableStateOf(ChatUiState("apofis-1", "Chat", StatusLine.IDLE, emptyList(), ComposerMode.SEND, "Hello", "hermes.example"))
    private val actions = object : ChatActions {
        override fun onSendClick(steerRun: String?, asked: Question?): Boolean = sends.add(ui.draft)
        override fun onStopClick(runId: String) {
            stops += runId
        }
    }

    private fun tick(ms: Long = 16) {
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(ms)
    }

    @Test
    fun theSecondTapOfADoubleTapOnSendDoesNotStopTheRun() {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
                CompositionLocalProvider(LocalAnswerClock provides { rule.mainClock.currentTime }) {
                    ChatScreen(ui, actions, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY)
                }
            }
        }
        tick(1_000)
        rule.onNode(hasTestTag(SEND_TAG)).performClick()
        assertEquals(listOf("Hello"), sends)
        ui = ui.copy(composer = ComposerMode.STOP, draft = "", live = LiveReply("run_1", "running", "", emptyList(), null, Connection.LIVE))
        tick()
        tick(100)
        rule.onNode(hasTestTag(STOP_TAG)).performClick()
        tick(100)
        rule.onNode(hasTestTag(STOP_TAG)).performTouchInput { down(center) } // begun early, lifted late
        tick(200)
        rule.onNode(hasTestTag(STOP_TAG)).performTouchInput { up() }
        assertEquals(emptyList<String>(), stops)
        tick(400)
        rule.onNode(hasTestTag(STOP_TAG)).performClick()
        assertEquals(listOf("run_1"), stops)
        // Beside Send it stands where the microphone was, or the check that ended a recording.
        ui = ui.copy(composer = ComposerMode.STEER, draft = "Also this")
        tick()
        tick(100)
        rule.onNode(hasTestTag(STOP_TAG)).performClick()
        assertEquals(1, stops.size)
        tick(400)
        rule.onNode(hasTestTag(STOP_TAG)).performClick()
        assertEquals(2, stops.size)
    }
}
