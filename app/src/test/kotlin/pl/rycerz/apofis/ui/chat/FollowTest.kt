package pl.rycerz.apofis.ui.chat

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.text.TextLayoutResult
import kotlin.math.abs
import androidx.compose.foundation.gestures.scrollBy
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.apofis.chat.AssistantReply
import pl.rycerz.apofis.chat.ChatItem
import pl.rycerz.apofis.chat.SendState
import pl.rycerz.apofis.chat.UserMessage
import pl.rycerz.apofis.run.Connection
import pl.rycerz.apofis.run.LiveReply
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.ui.FIXED_NOW
import pl.rycerz.apofis.ui.FIXED_TODAY
import pl.rycerz.apofis.ui.theme.ApofisTheme
import pl.rycerz.apofis.ui.theme.Motion

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class FollowTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun rules() {
        val density = 2f // xhdpi
        val threshold = 56 * density
        val following = FollowState(following = true, holdUntilMs = 0)
        val released = onUserDrag(following)
        assertFalse(released.following)
        assertTrue(onScrollSettled(released, 55 * density, threshold).following)
        assertTrue(onScrollSettled(released, 56 * density, threshold).following) // the boundary is inside
        assertFalse(onScrollSettled(released, 57 * density, threshold).following)
        assertFalse(onScrollSettled(following, 57 * density, threshold).following)
        // A reader released outside the zone loses any hold: an external scroll cancels the handoff.
        assertEquals(FollowState(false, 0), onScrollSettled(onRunEnded(following, 1000), 57 * density, threshold))
        assertEquals(1000L + Motion.FOLLOW_HOLD, onScrollSettled(onRunEnded(following, 1000), 55 * density, threshold).holdUntilMs)

        assertFalse(shouldPin(released, contentGrew = true, atBottom = false, nowMs = 1000))
        assertTrue(shouldPin(following, contentGrew = true, atBottom = false, nowMs = 1000))
        assertFalse(shouldPin(following, contentGrew = true, atBottom = true, nowMs = 1000))
        assertFalse(shouldPin(following, contentGrew = false, atBottom = false, nowMs = 1000))

        val held = onRunEnded(following, nowMs = 1000)
        assertEquals(1000L + Motion.FOLLOW_HOLD, held.holdUntilMs)
        assertTrue(shouldPin(held, contentGrew = false, atBottom = false, nowMs = 1000 + Motion.FOLLOW_HOLD - 1L))
        assertFalse(shouldPin(held, contentGrew = false, atBottom = false, nowMs = 1000L + Motion.FOLLOW_HOLD))
        assertFalse(shouldPin(held.copy(following = false), contentGrew = true, atBottom = false, nowMs = 1000L + Motion.FOLLOW_HOLD))

        // A reader who scrolled away is not caught by the hold, and a drag inside the hold releases at once.
        assertEquals(released, onRunEnded(released, nowMs = 1000))
        assertFalse(shouldPin(onUserDrag(held), contentGrew = true, atBottom = false, nowMs = 1001))
    }

    // ---- on the real screen ----

    private val history: List<ChatItem> = (1..12).flatMap {
        listOf(
            UserMessage("u$it", "Question $it", steered = false, timestamp = FIXED_NOW),
            AssistantReply("r$it", emptyList(), (1..4).joinToString("\n\n") { p -> "Answer $it, paragraph $p, long enough to wrap onto a second line." }, FIXED_NOW),
        )
    } + UserMessage("u13", "Write a lot", steered = false, timestamp = FIXED_NOW, runId = "run_1")

    private fun state(live: LiveReply?, items: List<ChatItem> = history) =
        ChatUiState("apofis-1", "Follow", if (live != null) StatusLine.WORKING else StatusLine.IDLE, withLive(items, live) { FIXED_NOW }, ComposerMode.STOP, "", "hermes.example", live)

    private fun live(text: String) = LiveReply("run_1", "running", text, emptyList(), null, Connection.LIVE)

    /** Paragraphs of 100 characters, so growth adds new display rows below the anchored one. */
    private fun text(chars: Int) = buildString {
        var p = 0
        while (length < chars) append("Paragraph ${p++} ").append("x".repeat(80)).append("\n\n")
    }.take(chars)

    private fun frames(n: Int = 1) = repeat(n) {
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeByFrame()
    }

    private fun settle() {
        frames(600) // a fling ends and the scroll button hides; whole frames only
    }

    private lateinit var list: LazyListState

    private fun show(initial: ChatUiState, index: Int = 0, offset: Int = 0, reduceMotion: Boolean = true): (ChatUiState) -> Unit {
        rule.mainClock.autoAdvance = false
        var ui by mutableStateOf(initial)
        val actions = object : ChatActions {} // stable, as the view model is in the app
        rule.setContent {
            ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = reduceMotion, blur = false) {
                list = androidx.compose.foundation.lazy.rememberLazyListState(index, offset)
                val now = ui
                // As the app does: a new current-state reader with every state (it must not reach the composer or header).
                ChatScreen(now, actions, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY, listState = list, currentState = { now })
            }
        }
        frames(10)
        return { ui = it }
    }

    /** How far the bottom row is shifted from its resting place; large when it is off screen. */
    private fun distanceFromBottom() = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == 0 }?.let { -it.offset } ?: 100_000

    private fun atBottom() = list.firstVisibleItemIndex == 0 && list.firstVisibleItemScrollOffset == 0

    /** A real drag of [dy] px on the list (positive moves the content down, away from the bottom of the reversed list). */
    private fun drag(dy: Float) {
        rule.onNode(hasScrollToIndexAction()).performTouchInput {
            down(Offset(centerX, centerY - dy / 2))
            repeat(30) { moveBy(Offset(0f, dy / 30)) }
            advanceEventTime(200) // the finger rests before lifting: no fling
            up()
        }
        settle()
    }

    /** A scroll that is not a drag (as layout drift would be): following is not released by it. */
    private fun nudge(px: Float) {
        rule.runOnUiThread { runBlocking { list.scrollBy(px) } } // positive moves away from the bottom of the reversed list
        frames(2)
    }

    @Test
    fun growingTailStaysPinned() {
        val set = show(state(live(text(100))))
        assertTrue(atBottom())
        for (i in 1..20) {
            set(state(live(text(100 + i * 100))))
            frames()
            assertTrue("frame $i: ${list.firstVisibleItemIndex}/${list.firstVisibleItemScrollOffset}", atBottom())
        }
        // The reply's end row anchors the bottom by itself; a follower 30 dp up (inside the 56 dp zone) is pinned by the rules.
        nudge(60f)
        assertEquals(60, distanceFromBottom())
        for (i in 21..40) {
            set(state(live(text(100 + i * 100))))
            frames()
            assertTrue("frame $i: ${list.firstVisibleItemIndex}/${list.firstVisibleItemScrollOffset}", atBottom())
        }
    }

    @Test
    fun readerIsNotPulledBack() {
        val set = show(state(live(text(400))))
        drag(600f) // 300 dp at xhdpi
        val index = list.firstVisibleItemIndex
        val offset = list.firstVisibleItemScrollOffset
        val anchored = list.layoutInfo.visibleItemsInfo.first().key
        assertFalse(atBottom())
        for (i in 1..40) {
            set(state(live(text(400 + i * 100))))
            frames()
        }
        // New rows are added below the reader, so the anchored row keeps its place on screen, never moved to the bottom.
        assertFalse(atBottom())
        assertEquals(anchored, list.layoutInfo.visibleItemsInfo.first().key)
        assertTrue("index $index -> ${list.firstVisibleItemIndex}", list.firstVisibleItemIndex >= index)
        assertEquals(offset, list.firstVisibleItemScrollOffset)
    }

    @Test
    fun reacquireWithin56dp() {
        val set = show(state(live(text(400))))
        drag(400f)
        assertFalse(atBottom())
        assertTrue("${distanceFromBottom()}", distanceFromBottom() > 112)
        // Back to 40 dp (80 px) from the bottom; both drags lose the same touch slop, so it cancels.
        drag(-320f)
        assertTrue("distance ${distanceFromBottom()}", distanceFromBottom() in 1..112)
        for (i in 1..5) {
            set(state(live(text(400 + i * 100))))
            frames()
        }
        assertTrue("${list.firstVisibleItemIndex}/${list.firstVisibleItemScrollOffset}", atBottom())
    }

    @Test
    fun handoffStaysPinned() {
        val set = show(state(live(text(1200))))
        assertTrue(atBottom())
        set(state(null, history + AssistantReply("r99", emptyList(), text(1600), FIXED_NOW))) // the stored reply, longer
        frames()
        assertTrue("${list.firstVisibleItemIndex}/${list.firstVisibleItemScrollOffset}", atBottom())
        nudge(60f) // the stored rows settle during the hold and shift the list without any new content
        frames(Motion.FOLLOW_HOLD / 16)
        assertTrue("${list.firstVisibleItemIndex}/${list.firstVisibleItemScrollOffset}", atBottom())
        nudge(60f) // after the hold nothing pulls the list back without new content
        frames(10)
        assertEquals(60, distanceFromBottom())
    }

    /** The row on screen at the reader's position and its offset (the index shifts as rows are added below). */
    private fun anchor() = list.layoutInfo.visibleItemsInfo.first().key to list.firstVisibleItemScrollOffset

    /** I1: a position restored many rows up (recreation) is a reader, not a follower: growth and the run end leave it. */
    @Test
    fun restoredReaderIsNotPulled() {
        val set = show(state(live(text(400))), index = 12, offset = 40)
        assertFalse(atBottom())
        val key = list.layoutInfo.visibleItemsInfo.first().key
        val offset = list.firstVisibleItemScrollOffset
        for (i in 1..20) {
            set(state(live(text(400 + i * 100))))
            frames()
            assertEquals("frame $i", key, list.layoutInfo.visibleItemsInfo.first().key)
            assertEquals("frame $i", offset, list.firstVisibleItemScrollOffset)
        }
        set(state(null, history + AssistantReply("r99", emptyList(), text(2400), FIXED_NOW)))
        for (f in 0..(Motion.FOLLOW_HOLD / 16 + 4)) {
            frames()
            assertEquals("hold frame $f", key, list.layoutInfo.visibleItemsInfo.first().key)
            assertEquals("hold frame $f", offset, list.firstVisibleItemScrollOffset)
        }
    }

    /** I2: a scroll without a drag (TalkBack's scroll action) is not cancelled by streamed growth. */
    @Test
    fun semanticsScrollIsNotCancelledByGrowth() {
        val set = show(state(live(text(400))))
        assertTrue(atBottom())
        rule.onNode(hasScrollToIndexAction()).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 800f) }
        for (i in 1..120) {
            if (i in 2..30) set(state(live(text(400 + i * 100))))
            frames()
        }
        assertTrue("distance ${distanceFromBottom()}", distanceFromBottom() > 112)
    }

    /** I2: the button's animation owns the scroll: growth during it requests no pin, even for a follower within 56 dp. */
    @Test
    fun noPinDuringTheButtonAnimation() {
        val set = show(state(live(text(400))))
        nudge(100f) // 50 dp up: still following, and the scroll shows the button
        assertTrue(list.canScrollBackward)
        rule.onNodeWithContentDescription("Scroll to the latest message").performClick()
        frames(2)
        assertTrue("the animation runs", list.isScrollInProgress)
        val pins = ChromeProbe.pins
        for (i in 1..5) {
            set(state(live(text(400 + i * 100))))
            frames()
        }
        assertEquals("a pin was requested during the button's animation", pins, ChromeProbe.pins)
        frames(120)
        assertTrue(atBottom())
    }

    /** I2: a handoff hold ends when the reader scrolls (without a drag) more than 56 dp away before it expires. */
    @Test
    fun externalScrollCancelsTheHandoffHold() {
        val set = show(state(live(text(1200))))
        assertTrue(atBottom())
        set(state(null, history + AssistantReply("r99", emptyList(), text(1600), FIXED_NOW)))
        frames(6) // the hold has started; still inside its 450 ms
        rule.runOnUiThread { runBlocking { list.scrollBy(600f) } } // a keyboard or wheel scroll: 300 dp away
        val held = anchor() // right after it: the next frames must not pull it back
        assertFalse(atBottom())
        for (f in 0..(Motion.FOLLOW_HOLD / 16 + 4)) {
            frames()
            assertEquals("frame $f: pulled back", held, anchor())
        }
    }

    /** I1: restored with a saved position while the transcript is still empty, the reader stays a reader once it loads. */
    @Test
    fun restoredOverAnEmptyFirstLayoutStaysAReader() {
        val set = show(ChatUiState("apofis-1", "Follow", StatusLine.IDLE, emptyList(), ComposerMode.SEND, "", "hermes.example"), index = 12, offset = 40)
        frames(5)
        set(state(live(text(400))))
        frames(5)
        assertFalse(atBottom())
        val held = anchor()
        for (i in 1..20) {
            set(state(live(text(400 + i * 100))))
            frames()
            assertEquals("growth frame $i", held, anchor())
        }
        val position = list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset
        set(state(null, history + AssistantReply("r99", emptyList(), text(2400), FIXED_NOW)))
        for (f in 0..(Motion.FOLLOW_HOLD / 16 + 4)) {
            frames()
            assertTrue("hold frame $f: moved to the bottom", !atBottom())
        }
    }

    /** The drag itself releases following: with the finger still down, growth and the run end move nothing. */
    @Test
    fun heldDragReleasesFollowing() {
        val set = show(state(live(text(400))))
        nudge(40f) // following, 20 dp up: growth alone would pin this
        frames(4)
        val node = rule.onNode(hasScrollToIndexAction())
        node.performTouchInput {
            down(center)
            repeat(10) { moveBy(Offset(0f, 30f)) } // away, about 150 dp
        }
        frames(4)
        val held = anchor()
        for (i in 1..10) {
            set(state(live(text(400 + i * 100))))
            frames()
            assertEquals("growth frame $i", held, anchor())
        }
        val position = list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset
        set(state(null, history + AssistantReply("r99", emptyList(), text(1600), FIXED_NOW)))
        for (f in 0..(Motion.FOLLOW_HOLD / 16 + 4)) { // the reply's keys change at the swap: the position must hold
            frames()
            assertEquals("hold frame $f", position, list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset)
        }
        node.performTouchInput {
            advanceEventTime(200)
            up()
        }
        settle()
    }

    /** Settling just outside the 56 dp zone leaves the reader; just inside resumes following (with [reacquireWithin56dp]). */
    @Test
    fun settleJustOutside56dpStaysReleased() {
        val set = show(state(live(text(400))))
        drag(400f)
        drag(-254f) // back to 146 px (73 dp) from the bottom: both drags lose the same touch slop
        val now = distanceFromBottom()
        assertTrue("distance $now", now in 113..170)
        for (i in 1..5) {
            set(state(live(text(400 + i * 100))))
            frames()
            assertTrue("frame $i: pulled to ${distanceFromBottom()}", distanceFromBottom() > 112)
        }
    }

    /** I11: a streamed token recomposes only the transcript: not the header, not the composer, and no root measure. */
    @Test
    fun streamedTokensLeaveTheChromeAlone() {
        val set = show(state(live(text(100))))
        frames(5)
        val bar = ChromeProbe.barCompositions
        val bottom = ChromeProbe.bottomCompositions
        val root = ChromeProbe.rootMeasures
        for (i in 1..100) {
            set(state(live(text(100 + i * 40))))
            frames()
        }
        assertEquals("header recomposed by tokens", bar, ChromeProbe.barCompositions)
        assertEquals("composer recomposed by tokens", bottom, ChromeProbe.bottomCompositions)
        assertEquals("root measured by tokens", root, ChromeProbe.rootMeasures)
        // Control: real chrome changes still reach them.
        set(state(live(text(4200))).copy(title = "Renamed", draft = "typed"))
        frames(2)
        assertTrue(ChromeProbe.barCompositions > bar)
        assertTrue(ChromeProbe.bottomCompositions > bottom)
    }

    // ---- reveal ticks (motion on): the follow rules see what is revealed, not what arrived ----

    @Test
    fun revealTicksKeepAFollowerPinned() {
        val set = show(state(live(text(100))), reduceMotion = false)
        set(state(live(text(1000)))) // one token of 900 characters, revealed over the next ticks with no new token
        frames()
        val pins = ChromeProbe.pins
        for (f in 1..12) {
            frames()
            assertTrue("frame $f", atBottom())
        }
        nudge(60f) // a follower 30 dp up, inside the 56 dp zone
        frames(12)
        assertTrue("${distanceFromBottom()}", atBottom())
        assertTrue("the ticks pinned", ChromeProbe.pins > pins)
    }

    @Test
    fun revealTicksLeaveAReader() {
        val set = show(state(live(text(400))), reduceMotion = false)
        drag(600f)
        val (key, offset) = anchor()
        set(state(live(text(1300))))
        for (f in 1..40) {
            frames()
            assertEquals("frame $f", key to offset, anchor())
        }
    }

    @Test
    fun revealTicksDoNotCancelASemanticsScroll() {
        val set = show(state(live(text(400))), reduceMotion = false)
        set(state(live(text(1300))))
        frames()
        // 150 dp up: outside the 56 dp zone, with the live reply still on screen, so its ticks keep coming.
        rule.onNode(hasScrollToIndexAction()).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 300f) }
        for (i in 1..60) { // more text keeps arriving and being revealed while and after the scroll runs
            if (i % 6 == 0) set(state(live(text(1300 + i * 20))))
            frames()
        }
        assertTrue("distance ${distanceFromBottom()}", distanceFromBottom() > 112)
    }

    /** Reveal ticks recompose the transcript only, like tokens. */
    @Test
    fun revealTicksLeaveTheChromeAlone() {
        val set = show(state(live(text(100))), reduceMotion = false)
        frames(5)
        val bar = ChromeProbe.barCompositions
        val bottom = ChromeProbe.bottomCompositions
        val root = ChromeProbe.rootMeasures
        set(state(live(text(1100))))
        frames(40) // ticks with no new token
        for (i in 1..50) {
            set(state(live(text(1100 + i * 40))))
            frames()
        }
        assertEquals("header recomposed by ticks", bar, ChromeProbe.barCompositions)
        assertEquals("composer recomposed by ticks", bottom, ChromeProbe.bottomCompositions)
        assertEquals("root measured by ticks", root, ChromeProbe.rootMeasures)
    }

    // ---- fix round 2: growth per component, and a direct run replacement holds like a run end ----

    private fun polling() = LiveReply("run_1", "running", "", emptyList(), null, Connection.POLLING)

    @Test
    fun aNewStoredReplyWhilePollingPinsAFollower() {
        val set = show(state(polling()))
        assertTrue(atBottom())
        nudge(60f) // a follower 30 dp up
        // A short new reply for the run arrives by polling, after a much longer older reply: an item was added.
        set(state(polling(), history + AssistantReply("r99", emptyList(), "Done", FIXED_NOW)))
        frames(3)
        assertTrue("${distanceFromBottom()}", atBottom())
    }

    @Test
    fun aNewStoredReplyWhilePollingLeavesAReader() {
        val set = show(state(polling()))
        drag(600f)
        val before = anchor()
        set(state(polling(), history + AssistantReply("r99", emptyList(), "Done", FIXED_NOW)))
        frames(3)
        assertEquals(before, anchor())
    }

    private val next = UserMessage("u14", "And more", steered = false, timestamp = FIXED_NOW, runId = "run_2")

    /** Run A's reply is stored and run B starts in the same update: no frame without a run. */
    private fun replaced() = ChatUiState(
        "apofis-1", "Follow", StatusLine.WORKING,
        withLive(history + AssistantReply("r99", emptyList(), text(1600), FIXED_NOW) + next, LiveReply("run_2", "running", "", emptyList(), null, Connection.LIVE)) { FIXED_NOW },
        ComposerMode.STOP, "", "hermes.example", LiveReply("run_2", "running", "", emptyList(), null, Connection.LIVE),
    )

    @Test
    fun aDirectReplacementHoldsAFollowerLikeARunEnd() {
        val set = show(state(live(text(1200))))
        assertTrue(atBottom())
        set(replaced())
        frames()
        nudge(60f) // the stored rows settle during the hold
        frames(Motion.FOLLOW_HOLD / 16)
        assertTrue("${list.firstVisibleItemIndex}/${list.firstVisibleItemScrollOffset}", atBottom())
    }

    @Test
    fun aDirectReplacementLeavesAReader() {
        val set = show(state(live(text(1200))))
        drag(600f) // released
        nudge(3000f) // further up, into the history, so the anchored row outlives the swap of the reply's rows
        settle()
        val before = anchor()
        set(replaced())
        frames(Motion.FOLLOW_HOLD / 16 + 4)
        assertEquals(before, anchor())
    }

    // ---- a run starting after a send: the working indicator is shown, and a reader is not moved ----

    private val base = history.dropLast(1) // without u13, which carries run_1
    private val lastLine = "Line 8 ends the question"
    /** The one sent text of every test here: 8 short lines, under USER_COLLAPSED_LINES, so the bubble shows all of it and no fold. */
    private val sentText = (1..7).joinToString("\n") { "Line $it of the question" } + "\n" + lastLine
    private val storedSend = UserMessage("new", sentText, steered = false, timestamp = FIXED_NOW, idempotencyKey = "q1", runId = "run_1")
    private val firstLive = LiveReply("run_1", "running", "", emptyList(), null, Connection.LIVE) // the run's first value: no text, no steps

    private fun idle() = ChatUiState("apofis-1", "Follow", StatusLine.IDLE, base, ComposerMode.SEND, "", "hermes.example")
    private fun sent() = idle().copy(items = base + storedSend, storedSends = 1, storedKey = "q1")
    private fun running(live: LiveReply) = sent().copy(status = StatusLine.WORKING, composer = ComposerMode.STOP, items = withLive(base + storedSend, live) { FIXED_NOW }, live = live)

    /** A run's first empty live value under the idle base transcript. */
    private fun runStart() = idle().copy(status = StatusLine.WORKING, composer = ComposerMode.STOP, items = withLive(base, firstLive) { FIXED_NOW }, live = firstLive)

    /** A node's uncut rectangle in root px: its position plus its measured size, never cut by a clipping ancestor. */
    private fun uncut(n: SemanticsNode) = Rect(n.positionInRoot, n.size.toSize())

    private fun nodeOf(m: SemanticsMatcher) = rule.onAllNodes(m, useUnmergedTree = true).fetchSemanticsNodes().singleOrNull()

    /** What the reader sees of the transcript: below the top bar, above the bottom area (root px). */
    private fun band(): ClosedFloatingPointRange<Float> {
        val bar = uncut(rule.onNode(hasTestTag("chat.topbar"), useUnmergedTree = true).fetchSemanticsNode())
        val bottom = uncut(rule.onNode(hasTestTag("chat.bottom"), useUnmergedTree = true).fetchSemanticsNode())
        return bar.bottom..bottom.top
    }

    private fun boundsOf(m: SemanticsMatcher) = nodeOf(m)?.let(::uncut)

    private fun where() = "first ${list.layoutInfo.visibleItemsInfo.firstOrNull()?.key} at ${list.firstVisibleItemIndex}/${list.firstVisibleItemScrollOffset}"

    private fun ltrb(r: Rect) = "${r.left},${r.top},${r.right},${r.bottom}"

    /** Equal to the pixel: layout positions are whole pixels, so a real difference is at least one. */
    private fun near(a: Rect, b: Rect) =
        abs(a.left - b.left) <= 0.5f && abs(a.top - b.top) <= 0.5f && abs(a.right - b.right) <= 0.5f && abs(a.bottom - b.bottom) <= 0.5f

    /**
     * A text node as read: its uncut node box, its own text layout, and the witness of where that layout really is: the
     * uncut root bounds of the layout coordinates that hold the text content itself (the node's innermost coordinates,
     * which the text modifier measures at the layout's size and places at its own origin, where it draws the text). The
     * witness is read from the layout, never from the semantics node's bounds nor by arithmetic on them.
     */
    private class TextRead(val node: SemanticsNode, val layout: TextLayoutResult, val box: Rect, val content: Rect, val contentSize: IntSize)

    private fun textRead(n: SemanticsNode, layout: TextLayoutResult): TextRead {
        val c = n.layoutInfo.coordinates
        return TextRead(n, layout, uncut(n), Rect(c.positionInRoot(), c.size.toSize()), c.size)
    }

    /** The one text node matching [m] with its layout and witness; null when there is not exactly one or it cannot be read. */
    private fun readText(m: SemanticsMatcher): TextRead? = runCatching {
        val nodes = rule.onAllNodes(m, useUnmergedTree = true).fetchSemanticsNodes()
        if (nodes.size != 1) return null
        val layouts = ArrayList<TextLayoutResult>()
        rule.onNode(m, useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        textRead(nodes.single(), layouts.singleOrNull() ?: return null)
    }.getOrNull()

    /** The sent bubble's padding around its text: 12 dp rounded to px at the test's density. */
    private fun bubblePadding() = with(rule.density) { 12.dp.roundToPx() }

    /**
     * The sent text's calibration for the bubble's padding p, asserted with its actual values: the node is the text layout
     * plus 2p each way, and the text layout's own uncut root bounds (the witness) are the node's uncut root bounds inset by
     * p on all four sides. Returns the content box, where the text layout really is.
     */
    private fun sentContent(what: String, r: TextRead): Rect {
        val p = bubblePadding()
        val node = r.node.size
        val text = r.layout.size
        val inset = Rect(r.box.left + p, r.box.top + p, r.box.right - p, r.box.bottom - p)
        assertTrue(
            "calibration ($what): the node is the text layout plus 2p, p = $p: node ${node.width} x ${node.height}, layout ${text.width} x ${text.height}",
            node.width == text.width + 2 * p && node.height == text.height + 2 * p,
        )
        assertTrue(
            "calibration ($what): the text layout's own root bounds are the node's inset by p = $p on all four sides: ${ltrb(r.content)} vs ${ltrb(inset)} (node ${ltrb(r.box)})",
            near(r.content, inset),
        )
        return r.content
    }

    /** Rendered line [line] of [layout] in its content box: top and bottom from the content's top, left and right from its left edge. */
    private fun lineAt(content: Rect, layout: TextLayoutResult, line: Int) =
        Rect(content.left, content.top + layout.getLineTop(line), content.left + layout.size.width, content.top + layout.getLineBottom(line))

    /**
     * The sent text's final rendered line in root px, from the bubble's own text layout placed at its content box; null when
     * the bubble is not composed. Asserts the calibration first: the bubble's padding around the layout ([sentContent]),
     * every sent line is one rendered line, nothing is cut, the last rendered line is [lastLine], and no fold control is shown.
     */
    private fun lastLineOf(what: String): Rect? {
        val text = hasText(lastLine, substring = true)
        val n = nodeOf(text) ?: return null
        val layouts = ArrayList<TextLayoutResult>()
        rule.onNode(text, useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        val last = layout.lineCount - 1
        val shown = layout.layoutInput.text.text.substring(layout.getLineStart(last), layout.getLineEnd(last, visibleEnd = true))
        val content = sentContent(what, textRead(n, layout))
        assertEquals("calibration ($what): every sent line is one rendered line", sentText.lines().size, layout.lineCount)
        assertTrue("calibration ($what): the sent text is under the collapse threshold", layout.lineCount < USER_COLLAPSED_LINES)
        assertFalse("calibration ($what): the bubble cuts nothing", layout.hasVisualOverflow)
        assertEquals("calibration ($what): the final rendered line is the sent text's last line", lastLine, shown.trimEnd())
        assertEquals("calibration ($what): no fold control", 0, rule.onAllNodes(hasText("Show more") or hasText("Show less"), useUnmergedTree = true).fetchSemanticsNodes().size)
        return lineAt(content, layout, last)
    }

    private fun assertSentEndShown(what: String) {
        val b = band()
        val end = lastLineOf(what)
        assertTrue("$what: the end of the sent text is inside the band $b: $end, ${where()}", end != null && end.height > 0f && end.top >= b.start && end.bottom <= b.endInclusive)
    }

    private fun assertDotsShown(what: String) {
        val b = band()
        val node = nodeOf(hasContentDescription("Hermes is replying"))
        val dots = node?.let(::uncut)
        val drawn = node?.boundsInRoot // clipped: equal in size to the uncut rectangle only when the whole cue is drawn
        val width = rule.onRoot().fetchSemanticsNode().size.width
        assertTrue(
            "$what: the working dots are inside the band $b: $dots (drawn $drawn), ${where()}",
            dots != null && drawn != null && dots.width > 0f && dots.height > 0f && dots.top >= b.start && dots.bottom <= b.endInclusive &&
                dots.left >= 0f && dots.right <= width && abs(drawn.width - dots.width) <= 0.5f && abs(drawn.height - dots.height) <= 0.5f,
        )
        val end = lastLineOf(what)
        assertTrue("$what: the end of the sent text is inside the band, above the dots: $end, $dots", end != null && end.top >= b.start && end.bottom <= b.endInclusive && end.bottom <= dots!!.top + 0.5f)
    }

    private var readerRange: Pair<Int, Int>? = null // the followed line's text range (end exclusive), fixed at a test's first read
    private var readerInset: Rect? = null // the text layout's inset in its own node, measured at a test's first read

    /**
     * A reader's line: the last rendered line of the text matching [text] in the row with lazy key [key] (its row tag is
     * "reply:" and the key), followed by its text range and placed at the text layout's own root bounds (the witness); null
     * when it cannot be read. The text's inset in its node is measured, not assumed, at a test's first read, and asserted
     * at every read with the witness's size.
     */
    private fun readerLine(key: String, text: SemanticsMatcher, what: String): Rect? {
        val r = readText(hasAnyAncestor(hasTestTag("reply:$key")) and text) ?: return null
        val layout = r.layout
        val inset = Rect(r.content.left - r.box.left, r.content.top - r.box.top, r.box.right - r.content.right, r.box.bottom - r.content.bottom)
        if (readerRange == null) {
            val last = layout.lineCount - 1
            readerRange = layout.getLineStart(last) to layout.getLineEnd(last)
            readerInset = inset
        }
        val (start, end) = readerRange!!
        val line = layout.getLineForOffset(start)
        assertEquals("calibration (reader line, $what): the text layout's own root bounds have the layout's size", layout.size, r.contentSize)
        assertTrue("calibration (reader line, $what): the text layout lies inside its node: inset ${ltrb(inset)}", inset.left >= 0f && inset.top >= 0f && inset.right >= 0f && inset.bottom >= 0f)
        assertTrue("calibration (reader line, $what): the text layout's inset in its node is the one measured at the first sample: ${ltrb(inset)} vs ${ltrb(readerInset!!)}", near(inset, readerInset!!))
        assertTrue(
            "calibration (reader line, $what): the followed line keeps its text range $start..$end as the last rendered line: line $line of ${layout.lineCount}, ${layout.getLineStart(line)}..${layout.getLineEnd(line)}",
            line == layout.lineCount - 1 && layout.getLineStart(line) == start && layout.getLineEnd(line) == end,
        )
        return lineAt(r.content, layout, line)
    }

    /** The run's first value, empty, arrives while the stored send is pinned: its footer with the working dots is shown. */
    @Test
    fun firstLiveFooterAfterAStoredSendIsShown() {
        val set = show(idle(), index = 10)
        set(sent())
        frames(10)
        assertSentEndShown("stimulus: the stored send was pinned")
        val b = band()
        val pins = ChromeProbe.pins
        set(running(firstLive))
        frames(10)
        assertEquals("the band changed", b, band())
        assertDotsShown("the run's first footer")
        assertEquals("the run start pinned once", pins + 1, ChromeProbe.pins)
    }

    /** The run's first value already has a long text: the list is at the end and the reply's last line is shown. */
    @Test
    fun firstNonemptyReplyAfterAStoredSendIsAtTheEnd() {
        val set = show(idle(), index = 10)
        set(sent())
        frames(10)
        assertSentEndShown("stimulus: the stored send was pinned")
        set(running(firstLive.copy(text = (1..30).joinToString("\n\n") { "Reply paragraph $it of the answer" })))
        frames(10)
        assertTrue("the first nonempty reply is at the end: ${where()}", list.firstVisibleItemIndex == 0 && list.firstVisibleItemScrollOffset == 0)
        val b = band()
        val reply = readText(hasText("Reply paragraph 30 of the answer"))
        val tail = reply?.let { lineAt(it.content, it.layout, it.layout.lineCount - 1) }
        assertTrue("the first nonempty reply: its last line is inside the band $b: $tail, ${where()}", tail != null && tail.top >= b.start && tail.bottom <= b.endInclusive)
    }

    @Test
    fun firstCompositionWithAnEmptyRunShowsTheDots() {
        show(running(firstLive))
        frames(10)
        assertDotsShown("a run live from the first composition")
    }

    @Test
    fun sameRunGrowthAfterAStoredSendReachesTheReply() {
        val set = show(idle(), index = 10)
        set(sent())
        frames(10)
        assertSentEndShown("stimulus: the stored send was pinned")
        set(running(firstLive))
        frames(10)
        set(running(firstLive.copy(text = "Hello")))
        frames(10)
        val b = band()
        val hello = boundsOf(hasText("Hello"))
        assertTrue("later growth shows the reply: $hello in $b, ${where()}", hello != null && hello.top >= b.start && hello.bottom <= b.endInclusive)
        assertSentEndShown("after growth")
    }

    /** A reader who dragged away after the send keeps the same line at the same place when the run starts, and no pin is made. */
    @Test
    fun readerWhoLeftAfterTheSendIsNotPulledByTheRunStart() {
        val set = show(idle(), index = 10)
        set(sent())
        frames(10)
        assertSentEndShown("stimulus")
        drag(600f)
        assertFalse("the reader left the bottom", atBottom())
        val key = list.layoutInfo.visibleItemsInfo.first { it.index == list.firstVisibleItemIndex }.key
        assertTrue("stimulus: the first visible row is a reply's text row: $key, ${where()}", key == "r12/b3/c0")
        val b = band()
        val held = readerLine("r12/b3/c0", hasText("Answer 12, paragraph 4,", substring = true), "before the run start")
        assertTrue("stimulus: the reader's line is inside the band $b: $held, ${where()}", held != null && held.top >= b.start && held.bottom <= b.endInclusive)
        val pins = ChromeProbe.pins
        set(running(firstLive))
        frames(10)
        val now = readerLine("r12/b3/c0", hasText("Answer 12, paragraph 4,", substring = true), "after the run start")
        assertTrue("a reader was moved by the run start: $held -> $now, ${where()}", now != null && near(now, held!!))
        assertEquals("the run start pinned a reader who left", pins, ChromeProbe.pins)
    }

    /** A seeded position with a reply's text row first, wholly inside the band: a run start pins nothing and moves its line nowhere. */
    @Test
    fun runStartUnderASeededReaderPinsNothing() {
        val set = show(idle(), index = 13, offset = 0)
        frames(5)
        val b = band()
        val first = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == list.firstVisibleItemIndex }?.key
        val row = boundsOf(hasTestTag("reply:r10/b3/c0"))
        assertEquals("stimulus: the first visible row is a reply's text row, not a footer", "r10/b3/c0", first)
        assertTrue("stimulus: that row lies wholly inside the band $b: $row", row != null && row.top >= b.start && row.bottom <= b.endInclusive)
        val held = readerLine("r10/b3/c0", hasText("Answer 10, paragraph 4,", substring = true), "before the run start")
        assertTrue("stimulus: the reader's line is readable", held != null)
        val pins = ChromeProbe.pins
        set(runStart())
        frames(10)
        assertEquals("run start pinned a seeded reader", pins, ChromeProbe.pins)
        val now = readerLine("r10/b3/c0", hasText("Answer 10, paragraph 4,", substring = true), "after the run start")
        assertTrue("a seeded reader was moved by the run start: $held -> $now, ${where()}", now != null && near(now, held!!))
    }

    /** No run of this phone: another program asks and gets its reply in the open chat. The end stays in view, a reader stays put. */
    @Test
    fun anotherProgramsMessagesKeepTheEndButMoveNoReader() {
        val set = show(idle())
        settle()
        assertTrue("stimulus: at the end", atBottom())
        val theirs = UserMessage("u14", "Asked at the desk", steered = false, timestamp = FIXED_NOW)
        set(idle().copy(items = base + theirs))
        frames(10)
        assertTrue("their question: ${where()}", atBottom())
        val reply = AssistantReply("r14", emptyList(), (1..12).joinToString("\n\n") { "Paragraph $it of the reply to the desk" }, FIXED_NOW)
        set(idle().copy(items = base + theirs + reply))
        frames(10)
        assertTrue("their reply: ${where()}", atBottom())

        drag(600f)
        settle()
        val before = anchor()
        set(idle().copy(items = base + theirs + reply + UserMessage("u15", "One more", steered = false, timestamp = FIXED_NOW)))
        frames(10)
        assertEquals("a reader was moved", before, anchor())
    }

    /** A steered message is stored while the run stays live: the reply's tail stays on screen. */
    @Test
    fun aSteerWhileLiveKeepsTheReplyTail() {
        val hello = firstLive.copy(text = "Hello")
        val set = show(running(hello))
        frames(10)
        assertTrue(atBottom())
        val pins = ChromeProbe.pins
        val steer = UserMessage("steer", "And one more thing", steered = true, timestamp = FIXED_NOW, idempotencyKey = "q2")
        set(running(hello).copy(items = withLive(base + storedSend + steer, hello) { FIXED_NOW }, storedSends = 2, storedKey = "q2"))
        frames(10)
        val b = band()
        val tail = boundsOf(hasText("Hello"))
        assertTrue("a steer replaced the reply tail: $tail in $b, ${where()}", tail != null && tail.top >= b.start && tail.bottom <= b.endInclusive)
        assertEquals("a steer changed the pins", 0, ChromeProbe.pins - pins)
    }

    /** A queued send enters while the run stays live, then its own run replaces the first one directly. */
    @Test
    fun aQueuedSendWhileLiveKeepsTheReplyTail() {
        val hello = firstLive.copy(text = "Hello")
        val set = show(running(hello))
        frames(10)
        assertTrue(atBottom())
        val pins = ChromeProbe.pins
        val queued = UserMessage("queued", "And then this", steered = false, timestamp = FIXED_NOW, state = SendState.QUEUED, idempotencyKey = "q3")
        set(running(hello).copy(items = withLive(base + storedSend + queued, hello) { FIXED_NOW }, storedSends = 2, storedKey = "q3"))
        frames(10)
        val b = band()
        val tail = boundsOf(hasText("Hello"))
        assertTrue("a queued send replaced the reply tail: $tail in $b, ${where()}", tail != null && tail.top >= b.start && tail.bottom <= b.endInclusive)
        val live2 = LiveReply("run_2", "running", "", emptyList(), null, Connection.LIVE)
        set(
            running(live2).copy(
                items = withLive(base + storedSend + AssistantReply("r99", emptyList(), "Hello", FIXED_NOW) + queued.copy(runId = "run_2", state = SendState.SENT), live2) { FIXED_NOW },
                storedSends = 2,
                storedKey = "q3",
            ),
        )
        frames(Motion.FOLLOW_HOLD / 16)
        assertTrue("the replacement left the end: ${where()}", atBottom())
        assertEquals("a queued send changed the pins", 0, ChromeProbe.pins - pins)
    }
}
