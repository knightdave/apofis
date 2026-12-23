package pl.rycerz.apofis.ui.chat

import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.ui.test.swipeDown
import java.time.ZoneOffset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.apofis.chat.AssistantReply
import pl.rycerz.apofis.chat.ChatItem
import pl.rycerz.apofis.chat.Question
import pl.rycerz.apofis.chat.UserMessage
import pl.rycerz.apofis.run.Connection
import pl.rycerz.apofis.run.LiveReply
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.ui.FIXED_NOW
import pl.rycerz.apofis.ui.FIXED_TODAY
import pl.rycerz.apofis.ui.theme.ApofisTheme

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class FollowTest {
    @get:Rule
    val rule = createComposeRule()

    private val history: List<ChatItem> = (1..12).flatMap {
        listOf(
            UserMessage("u$it", "Question $it", steered = false, timestamp = FIXED_NOW),
            AssistantReply("r$it", emptyList(), (1..4).joinToString("\n\n") { p -> "Answer $it, paragraph $p, long enough to wrap onto a second line." }, FIXED_NOW),
        )
    } + UserMessage("u13", "Write a lot", steered = false, timestamp = FIXED_NOW, runId = "run_1")

    private fun state(live: LiveReply?, items: List<ChatItem> = history) =
        ChatUiState("apofis-1", "Follow", if (live != null) StatusLine.WORKING else StatusLine.IDLE, items, ComposerMode.STOP, "", "hermes.example", live).withLive { FIXED_NOW }

    private fun live(text: String) = LiveReply("run_1", "running", text, emptyList(), null, Connection.LIVE)

    /** Paragraphs of 100 characters, so growth adds new display rows below the anchored one. */
    private fun text(chars: Int) = buildString {
        var p = 0
        while (length < chars) append("Paragraph ${p++} ").append("x".repeat(80)).append("\n\n")
    }.take(chars)

    private fun stored(chars: Int) = state(null, history + AssistantReply("r99", emptyList(), text(chars), FIXED_NOW))

    private fun frames(n: Int = 1) = repeat(n) {
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeByFrame()
    }

    private lateinit var list: LazyListState
    private lateinit var scope: CoroutineScope

    private fun show(initial: ChatUiState, index: Int = 0, reduceMotion: Boolean = true): (ChatUiState) -> Unit {
        rule.mainClock.autoAdvance = false
        var ui by mutableStateOf(initial)
        val actions = object : ChatActions {
            override fun onSendClick(steerRun: String?, asked: Question?): Boolean = true
        }
        rule.setContent {
            ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = reduceMotion, blur = false) {
                list = rememberLazyListState(index)
                scope = rememberCoroutineScope()
                val now = ui
                ChatScreen(now, actions, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY, listState = list)
            }
        }
        frames(10)
        return { ui = it }
    }

    /** How far the bottom row is shifted from its resting place; large when it is off screen. */
    private fun distanceFromBottom() = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == 0 }?.let { -it.offset } ?: 100_000

    private fun atBottom() = list.firstVisibleItemIndex == 0 && list.firstVisibleItemScrollOffset == 0

    /** The row on screen at the reader's position and its offset. */
    private fun anchor() = list.layoutInfo.visibleItemsInfo.first().key to list.firstVisibleItemScrollOffset

    /** A real drag of [dy] px; positive moves away from the bottom. */
    private fun drag(dy: Float) {
        rule.onNode(hasScrollToIndexAction()).performTouchInput {
            down(Offset(centerX, centerY - dy / 2))
            repeat(30) { moveBy(Offset(0f, dy / 30)) }
            advanceEventTime(200) // the finger rests before lifting: no fling
            up()
        }
        frames(600)
    }

    /** A scroll that is not a drag, as layout drift would be. */
    private fun nudge(px: Float) {
        rule.runOnUiThread { runBlocking { list.scrollBy(px) } }
        frames(2)
    }

    @Test
    fun aStreamingReplyIsFollowedAtTheEnd() {
        val set = show(state(live(text(100))), reduceMotion = false)
        set(state(live(text(1000)))) // one token of 900 characters, revealed over the next ticks
        repeat(20) {
            frames()
            assertTrue("frame $it", atBottom())
        }
        nudge(60f) // 30 dp up, inside the 56 dp zone
        set(state(live(text(2000))))
        frames(20)
        assertTrue("${distanceFromBottom()}", atBottom())
        set(stored(2400)) // the run ends: the stored reply takes the live one's place
        frames(3)
        assertTrue("${distanceFromBottom()}", atBottom())
    }

    @Test
    fun aReaderWhoScrolledUpIsNotPulledBackUntilTheyReturnToTheEnd() {
        val set = show(state(live(text(400))))
        drag(400f)
        assertTrue("${distanceFromBottom()}", distanceFromBottom() > 112)
        drag(-320f) // back within 56 dp of the end; both drags lose the same touch slop
        set(state(live(text(900))))
        frames(3)
        assertTrue("followed again", atBottom())
        repeat(5) { drag(600f) } // up into the history, past the live reply
        val held = anchor()
        assertTrue("$held", held.first.toString().startsWith("r") || held.first.toString().startsWith("u") || held.first.toString().startsWith("d/"))
        for (i in 1..10) {
            set(state(live(text(900 + i * 100))))
            frames()
            assertEquals("frame $i", held, anchor())
        }
        val ended = history + AssistantReply("r99", emptyList(), text(1900), FIXED_NOW)
        set(state(null, ended))
        frames(10)
        assertEquals("the run ended", held, anchor())
        set(state(null, ended + UserMessage("u14", "Asked at the desk", steered = false, timestamp = FIXED_NOW)))
        frames(10)
        assertEquals("another program wrote", held, anchor())
    }

    /** A mouse wheel scrolls without a drag: growth does not pull against it. */
    @Test
    fun aScrollWithoutADragIsNotPulledBack() {
        val set = show(state(live(text(400))))
        rule.runOnUiThread { scope.launch { list.animateScrollBy(1_500f, tween(500)) } }
        for (i in 1..10) {
            set(state(live(text(400 + i * 100))))
            frames(3)
        }
        frames(60)
        assertTrue("${distanceFromBottom()}", distanceFromBottom() > 112)
    }

    @Test
    fun aRestoredPositionStays() {
        val set = show(state(live(text(100))), index = 10)
        val held = anchor()
        set(state(live(text(900))))
        frames(10)
        assertEquals(held, anchor())
    }

    @Test
    fun aSendScrollsDownAndACommandThatStoresNothingDoesNot() {
        val base = history.dropLast(1)
        fun idle(draft: String) = ChatUiState("apofis-1", "Follow", StatusLine.IDLE, base, ComposerMode.SEND, draft, "hermes.example")
        val send = UserMessage("new", "My question", steered = false, timestamp = FIXED_NOW, idempotencyKey = "q1", runId = "run_1")
        val set = show(idle("/model"), index = 10)
        val held = anchor()
        tapSend()
        set(idle("/model").copy(items = base + UserMessage("u14", "Asked at the desk", steered = false, timestamp = FIXED_NOW)))
        frames(10)
        assertEquals(held, anchor())
        set(idle("My question"))
        frames(3)
        tapSend()
        set(idle("").copy(items = base + send))
        frames(10)
        set(state(live(""), base + send))
        frames(10)
        val dots = rule.onNode(hasContentDescription("Hermes is replying"), useUnmergedTree = true).fetchSemanticsNode()
        val composerTop = rule.onNode(hasTestTag("chat.bottom"), useUnmergedTree = true).fetchSemanticsNode().positionInRoot.y
        assertTrue(dots.positionInRoot.y + dots.size.height <= composerTop)
    }

    @Test
    fun aSendDuringAFlingScrollsDownToo() {
        val base = history.dropLast(1)
        val idle = ChatUiState("apofis-1", "Follow", StatusLine.IDLE, base, ComposerMode.SEND, "My question", "hermes.example")
        val set = show(idle)
        rule.onNode(hasScrollToIndexAction()).performTouchInput { swipeDown(startY = height * 0.3f, endY = height * 0.7f, durationMillis = 60) }
        frames(3)
        assertTrue("still moving", list.isScrollInProgress)
        tapSend()
        set(idle.copy(draft = "", items = base + UserMessage("new", "My question", steered = false, timestamp = FIXED_NOW, idempotencyKey = "q1", runId = "run_1")))
        frames(600)
        assertTrue("${list.firstVisibleItemIndex}", atBottom())
    }

    private fun tapSend() {
        rule.onNode(hasTestTag(SEND_TAG), useUnmergedTree = true).performClick()
        frames(3)
    }
}
