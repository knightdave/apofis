package xyz.rycerz.apofis.ui.theme

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import xyz.rycerz.apofis.settings.ThemeMode
import xyz.rycerz.apofis.ui.markdown.DisplayChunk
import xyz.rycerz.apofis.ui.markdown.LocalTextLongPress
import xyz.rycerz.apofis.ui.markdown.MarkdownChunk
import xyz.rycerz.apofis.ui.markdown.parseMarkdown

/**
 * The long-press detector (Milestone 6, P10a) on real link glyphs. The text is mounted once per test and never mounted
 * again between presses; a receiver above it records every change as the Main pass sees it, so what the detector
 * consumed shows. Every wait is a step of the test clock, never a wall-clock wait, and every press is a pointer
 * injected at the measured centre of a glyph (the text's own layout coordinates to the root that gets the gesture).
 * Where a press ends with nothing, the same press held long enough is run first, so a missed press cannot pass. The
 * one case a text cannot show, a handler below the detector consuming in its own Final pass, puts the same modifier on a
 * box with a descendant box.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // the presses go to measured glyphs
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class TextLongPressTest {
    @get:Rule
    val rule = createComposeRule()

    private val source = "see [site](https://example.org) and https://example.org/x now"
    private val named = "https://example.org"
    private val bare = "https://example.org/x"

    /** One change as the Main pass of a receiver saw it: where it was, the samples its batch carried, whether anyone had consumed it. */
    private class Change(val id: PointerId, val pressed: Boolean, val consumed: Boolean, val position: Offset, val history: List<Offset>)

    private var calls = 0
    private var answer = true
    private var provided by mutableStateOf(true)
    private var competing = false // a handler above the text that consumes every move in the Main pass
    private val links = ArrayList<String>()
    private val changes = ArrayList<Change>()
    private var timeout = 0L
    private var slop = 0f
    private val press: () -> Boolean = { calls++; answer }

    // Three sibling texts under the one receiver: A and B each select (two hit paths), C selects nothing.
    private val pressed = ArrayList<String>()
    private val paths = HashMap<String, ArrayList<Change>>() // what each sibling's own hit path saw
    private val texts = mapOf("A" to "Alpha hold", "B" to "Bravo hold", "C" to "Charlie rests")
    private val presses = mapOf<String, (() -> Boolean)?>("A" to { pressed += "A"; answer }, "B" to { pressed += "B"; answer }, "C" to null)

    /** Records every change of this node in the Main pass into [sink]; [main] also lets the competing handler take moves. */
    private fun Modifier.receiver(sink: MutableList<Change>, main: Boolean = false): Modifier = pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent()
                for (change in event.changes) {
                    sink += Change(change.id, change.pressed, change.isConsumed, change.position, change.historical.map { it.position })
                    if (main && competing && change.pressed && change.previousPressed) change.consume()
                }
            }
        }
    }

    private fun mount(content: @Composable () -> Unit) {
        rule.mainClock.autoAdvance = false // every wait is an explicit step of the test clock
        rule.setContent {
            ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
                val view = LocalViewConfiguration.current
                timeout = view.longPressTimeoutMillis
                slop = view.touchSlop
                Box(Modifier.receiver(changes, main = true)) { content() }
            }
        }
        frames()
    }

    private fun show(chunk: DisplayChunk = DisplayChunk.Blocks(parseMarkdown(source, links = true))) = mount {
        CompositionLocalProvider(LocalTextLongPress provides press.takeIf { provided }) {
            MarkdownChunk(chunk, onLink = { links += it })
        }
    }

    // The detector on a box with a descendant under it: the descendant takes the next move in its own Final pass.
    // Final runs from the ancestor to the descendant, so the detector has read that change before it is taken.
    private var takeNextMove = false
    private var takenByDescendant = 0

    private fun showNested() = mount {
        Box(Modifier.size(200.dp).textLongPress(press)) {
            Box(
                Modifier.size(100.dp).testTag("descendant").pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Final)
                            val moved = event.changes.firstOrNull { it.pressed && it.previousPressed && it.position != it.previousPosition }
                            if (moved != null && takeNextMove) {
                                moved.consume()
                                takeNextMove = false
                                takenByDescendant++
                            }
                        }
                    }
                },
            )
        }
    }

    private fun showSiblings() = mount {
        Column {
            for ((name, text) in texts) {
                Box(Modifier.receiver(paths.getOrPut(name) { ArrayList() })) {
                    CompositionLocalProvider(LocalTextLongPress provides presses[name]) {
                        MarkdownChunk(DisplayChunk.Blocks(parseMarkdown(text, links = true)), onLink = {})
                    }
                }
            }
        }
    }

    // One short text (a line, shorter than the minimum touch target) in a larger box, under a handler that, while [takeDown]
    // is set, consumes every down in the Initial pass: what a list that a touch stops does before its text sees the down.
    private var takeDown = false

    private fun Modifier.downTaker(): Modifier = pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (takeDown) event.changes.forEach { if (it.changedToDownIgnoreConsumed()) it.consume() }
            }
        }
    }

    private fun showShort(markdown: String = "ok") = mount {
        Box(Modifier.size(300.dp, 120.dp).downTaker()) {
            CompositionLocalProvider(LocalTextLongPress provides press.takeIf { provided }) {
                MarkdownChunk(DisplayChunk.Blocks(parseMarkdown(markdown, links = true)), onLink = { links += it })
            }
        }
    }

    // A 20 by 20 dp box (smaller than the minimum touch target in both directions) with room all round inside a larger box.
    // A receiver on the box itself, under the same node as the detector, records what reaches it, in the box's own
    // coordinates; the receiver of [mount] above everything records every down too.
    private fun showBox() = mount {
        Box(Modifier.size(200.dp)) {
            Box(Modifier.align(Alignment.Center).size(20.dp).testTag("box").receiver(paths.getOrPut("box") { ArrayList() }).textLongPress(press))
        }
    }

    private fun frames() = repeat(3) { rule.mainClock.advanceTimeByFrame() }

    private fun advance(ms: Long) = rule.mainClock.advanceTimeBy(ms, ignoreFrameDuration = true)

    private fun textNodes() = rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult), useUnmergedTree = true).fetchSemanticsNodes()

    private fun layoutOf(node: SemanticsNode): TextLayoutResult =
        ArrayList<TextLayoutResult>().also { node.config[SemanticsActions.GetTextLayoutResult].action!!(it) }.single()

    /**
     * The centre of the glyph [at] characters into [label] in the shown text that holds it, in the root that gets the
     * gesture: the text's own layout coordinates carry the glyph's box to the root, and the point must lie on the visible text.
     */
    private fun glyph(label: String, at: Int = label.length / 2): Offset {
        val node = checkNotNull(textNodes().firstOrNull { label in layoutOf(it).layoutInput.text.text }) { "$label is not in any shown text" }
        val layout = layoutOf(node)
        val index = layout.layoutInput.text.text.indexOf(label)
        val text = node.layoutInfo.coordinates // where the text is laid out
        val point = text.localToRoot(layout.getBoundingBox(index + at).center)
        val visible = text.boundsInRoot()
        assertTrue("$point is not on the visible text $visible", visible.contains(point))
        return point
    }

    private fun touch(block: TouchInjectionScope.() -> Unit) = rule.onRoot().performTouchInput(block)

    private fun pointerDown(p: Offset) = touch { down(p) }

    private fun pointerUp() = touch { up() }

    private fun tap(p: Offset) = touch { click(p) }

    /** Down at [p], held [ms] past the long-press timeout (the test clock steps), then up. */
    private fun hold(p: Offset, ms: Long = 50) {
        pointerDown(p)
        advance(timeout + ms)
        pointerUp()
    }

    private fun clear() {
        calls = 0
        changes.clear()
        pressed.clear()
        paths.values.forEach { it.clear() }
    }

    private fun idsOf(changes: List<Change>) = changes.map { it.id }.toSet()

    /** The same point in whole pixels, so that a move by a whole number of pixels is exactly that far. */
    private fun whole(p: Offset) = Offset(p.x.roundToInt().toFloat(), p.y.roundToInt().toFloat())

    /** The control of every press that ends with nothing: the same glyph held long enough does press. */
    private fun controlHold(p: Offset) {
        hold(p)
        assertEquals("the control hold presses once, so this glyph is where a press lands", 1, calls)
        clear()
    }

    @Test
    fun anAcceptedHoldConsumesTheRestOfTheGesture() {
        show()
        answer = true
        pointerDown(glyph("now", 1))
        advance(timeout + 50)
        assertEquals("the press is called once, at the timeout", 1, calls)
        touch { moveBy(Offset(50f, 0f)); up() }
        assertEquals(1, calls)
        assertEquals("down, move and up reached the receiver", 3, changes.size)
        val down = changes[0]
        assertTrue(down.pressed)
        assertFalse("the down came before the press: not consumed", down.consumed)
        assertTrue("the move", changes[1].pressed && changes[1].consumed)
        val ups = changes.filter { it.id == down.id && !it.pressed }
        assertEquals("the up of the down's pointer reached the receiver", 1, ups.size)
        assertTrue("the up is consumed", ups.single().consumed)
    }

    @Test
    fun anAcceptedHoldConsumesAnyFingerUntilAllAreUp() {
        show()
        answer = true
        val p = glyph("now", 1)
        val second = glyph("see", 1) // the same text, the same receiver
        pointerDown(p)
        advance(timeout + 50)
        assertEquals("the press is called once, at the timeout", 1, calls)
        touch { down(1, second) } // a second finger after the press
        touch { moveBy(1, Offset(30f, 0f)) }
        touch { up(0) } // the first finger lifts first
        touch { moveBy(1, Offset(30f, 0f)); up(1) } // what is left of the gesture is the second finger's
        assertEquals(1, calls)
        assertEquals("both fingers' ups reached the receiver", 2, changes.count { !it.pressed })
        assertTrue("every change after the first down, of either finger, is consumed: ${changes.map { it.consumed }}", changes.drop(1).all { it.consumed })
        clear()
        pointerDown(p)
        assertTrue("a fresh gesture starts with a down that is not consumed", changes.single().let { it.pressed && !it.consumed })
        advance(timeout + 50)
        assertEquals("and presses again", 1, calls)
        pointerUp()
    }

    @Test
    fun aRefusedHoldConsumesNothing() {
        show()
        answer = false
        pointerDown(glyph("now", 1))
        advance(100)
        touch { moveBy(Offset(slop - 1f, 0f)) } // jitter just inside the slop, before the timeout
        assertTrue("the jitter before the timeout is not consumed", changes.none { it.consumed })
        advance(timeout)
        assertEquals("the press is called once and refused", 1, calls)
        touch { moveBy(Offset(50f, 0f)); up() }
        assertEquals(1, calls)
        assertEquals("down, jitter, move and up reached the receiver", 4, changes.size)
        assertTrue("nothing is consumed: ${changes.map { it.consumed }}", changes.none { it.consumed })
    }

    @Test
    fun aLiftBeforeTheTimeoutFiresNothing() {
        show()
        answer = true
        val p = glyph("now", 1)
        controlHold(p)
        pointerDown(p)
        advance(timeout - 50)
        pointerUp()
        advance(2 * timeout)
        assertEquals("a lift before the timeout presses nothing, now or later", 0, calls)
        assertEquals("the press arrived: its down and its up", 2, changes.size)
        assertTrue(changes.none { it.consumed })
    }

    @Test
    fun aSlopCrossingDragThenAHoldNeverFires() {
        show()
        answer = true
        val p = glyph("now", 1)
        controlHold(p)
        pointerDown(p)
        advance(100)
        touch { moveBy(Offset(2 * slop, 0f)) }
        advance(2 * timeout)
        pointerUp()
        assertEquals("a drag past the slop, then a long hold, presses nothing", 0, calls)
        assertEquals("the press arrived: down, drag, up", 3, changes.size)
        assertTrue(changes.none { it.consumed })
    }

    @Test
    fun theSlopBoundaryIsExact() {
        show()
        answer = true
        val p = whole(glyph("now", 1)) // whole pixels: a move by the slop is exactly the slop
        pointerDown(p)
        advance(100)
        touch { moveBy(Offset(slop, 0f)) }
        advance(timeout)
        assertEquals("a move of exactly the slop is allowed: the hold presses once", 1, calls)
        pointerUp()
        clear()
        pointerDown(p)
        advance(100)
        touch { moveBy(Offset(slop + 1f, 0f)) }
        advance(2 * timeout)
        pointerUp()
        assertEquals("a move of the slop plus one pixel cancels the hold", 0, calls)
        assertEquals("the press arrived: down, move, up", 3, changes.size)
    }

    @OptIn(ExperimentalTestApi::class) // moveWithHistory
    @Test
    fun aBatchedMoveThatLeftTheSlopAndCameBackCancelsTheHold() {
        show()
        answer = true
        val p = whole(glyph("now", 1))
        // One move event that ends at [end] and carries three earlier samples, [via] in the middle (moveWithHistory of the
        // pinned test API): a detector that looks at only the first or only the last sample of a batch sees the two inside ones.
        val inside = p + Offset(1f, 0f)
        fun batch(via: Offset, end: Offset) = touch {
            updatePointerTo(0, end)
            moveWithHistory(listOf(-10L, -6L, -3L), listOf(inside, via, inside))
        }
        // The control: every sample of the batch within the slop (the middle one exactly at it) still presses.
        pointerDown(p)
        advance(100)
        batch(via = p + Offset(slop, 0f), end = inside)
        assertEquals("the control's batch carried its three samples to the receiver", 3, changes[1].history.size)
        advance(timeout)
        assertEquals("a batch whose samples all stay within the slop presses once", 1, calls)
        pointerUp()
        clear()
        // The middle sample past the slop, the first and the last inside it, and the last position back inside it too.
        pointerDown(p)
        advance(100)
        batch(via = p + Offset(2 * slop, 0f), end = inside)
        val origin = changes.first().position
        val samples = changes[1].history
        assertEquals("the batch carried its three samples to the receiver", 3, samples.size)
        assertTrue("the middle sample reached the receiver outside the slop: $samples", (samples[1] - origin).getDistance() > slop)
        assertTrue("the first and the last sample are inside it: $samples", samples.filterIndexed { i, _ -> i != 1 }.all { (it - origin).getDistance() <= slop })
        assertTrue("and the batch ended inside the slop", (changes[1].position - origin).getDistance() <= slop)
        advance(2 * timeout)
        pointerUp()
        assertEquals("a finger that left the slop within one batch presses nothing", 0, calls)
    }

    @Test
    fun aSecondPointerCancels() {
        show()
        answer = true
        val p = glyph("now", 1)
        val second = glyph("see", 1)
        controlHold(p)
        pointerDown(p)
        advance(100)
        touch { down(1, second) }
        advance(2 * timeout)
        touch { up(1); up(0) }
        assertEquals("a second finger cancels the press", 0, calls)
        assertEquals("both fingers reached the receiver", 2, changes.map { it.id }.distinct().size)
        assertTrue(changes.none { it.consumed })
    }

    @Test
    fun aSecondFingerOnAnotherTextCancelsBothHolds() {
        showSiblings()
        val a = glyph("Alpha", 1)
        val b = glyph("Bravo", 1)
        hold(a)
        hold(b)
        assertEquals("the control: each text alone presses once", listOf("A", "B"), pressed)
        clear()
        touch { down(0, a) }
        advance(100)
        touch { down(1, b) }
        advance(2 * timeout)
        touch { up(1); up(0) }
        assertEquals("a second finger on another text cancels both holds", emptyList<String>(), pressed)
        // Two hit paths: the first text's own path never carried the second finger, and the second text's never the first.
        assertEquals("both fingers reached the common receiver", 2, idsOf(changes).size)
        val first = changes.first().id
        val second = idsOf(changes).single { it != first }
        assertEquals(setOf(first), idsOf(paths.getValue("A")))
        assertEquals(setOf(second), idsOf(paths.getValue("B")))
        clear()
        hold(a)
        assertEquals("after both lift, a fresh single finger presses once", listOf("A"), pressed)
    }

    @Test
    fun aSecondFingerOnATextThatSelectsNothingCancelsTheHold() {
        showSiblings()
        val a = glyph("Alpha", 1)
        val c = glyph("Charlie", 1)
        hold(a)
        assertEquals("the control: the text alone presses once", listOf("A"), pressed)
        clear()
        touch { down(0, a) }
        advance(100)
        touch { down(1, c) }
        advance(2 * timeout)
        touch { up(1); up(0) }
        assertEquals("a second finger resting on another text cancels the hold", emptyList<String>(), pressed)
        assertEquals("the second finger reached the common receiver", 2, idsOf(changes).size)
        assertEquals("the first text's own path never carried the second finger", setOf(changes.first().id), idsOf(paths.getValue("A")))
        clear()
        hold(a)
        assertEquals("after both lift, a fresh single finger presses once", listOf("A"), pressed)
    }

    @Test
    fun aCancelledGestureFiresNothing() {
        show()
        answer = true
        val p = glyph("now", 1)
        controlHold(p)
        pointerDown(p)
        touch { cancel(100) }
        advance(2 * timeout)
        assertEquals("a cancelled gesture presses nothing", 0, calls)
        // Compose hands a cancel to every handler as an up that is consumed from the start, so only the down is judged.
        assertTrue("the press arrived: its down, not consumed", changes.first().let { it.pressed && !it.consumed })
    }

    @Test
    fun aMoveAnotherHandlerConsumedCancelsTheHold() {
        show()
        answer = true
        val p = glyph("now", 1)
        controlHold(p)
        competing = true // a scroll container above the text takes the moves
        pointerDown(p)
        advance(100)
        touch { moveBy(Offset(1f, 0f)) } // inside the slop, but consumed before the Final pass
        advance(2 * timeout)
        pointerUp()
        assertEquals("a change consumed by another handler cancels the press", 0, calls)
        assertEquals("the press arrived: down, move, up", 3, changes.size)
    }

    private fun descendantCentre() = rule.onNodeWithTag("descendant").fetchSemanticsNode().boundsInRoot.center

    @Test
    fun aMoveADescendantConsumedAfterTheTextReadItCancelsTheHoldWhileTheFingerStaysStill() {
        showNested()
        answer = true
        val p = descendantCentre()
        controlHold(p)
        takeNextMove = true
        pointerDown(p)
        advance(100)
        touch { moveBy(Offset(1f, 0f)) } // inside the slop: the descendant takes it after the detector has read it unconsumed
        assertEquals("the descendant consumed the move in its own Final pass", 1, takenByDescendant)
        advance(2 * timeout)
        pointerUp()
        assertEquals("a move a descendant consumed cancels the hold", 0, calls)
        assertEquals("the press arrived: down, move, up", 3, changes.size)
    }

    @Test
    fun aMoveADescendantConsumedCancelsTheHoldAlsoAfterALaterUnconsumedMove() {
        showNested()
        answer = true
        val p = descendantCentre()
        controlHold(p)
        takeNextMove = true
        pointerDown(p)
        advance(100)
        touch { moveBy(Offset(1f, 0f)) } // taken by the descendant, as above
        advance(100)
        touch { moveBy(Offset(1f, 0f)) } // a second small move that nobody takes
        assertEquals("only the first move was consumed", 1, takenByDescendant)
        advance(2 * timeout)
        pointerUp()
        assertEquals("the hold stays cancelled after a later move nobody consumed", 0, calls)
        assertEquals("the press arrived: down, two moves, up", 4, changes.size)
    }

    @Test
    fun aMoveADescendantConsumedCancelsTheHoldAlsoWhenItIsNotTheFirstMove() {
        showNested()
        answer = true
        val p = descendantCentre()
        controlHold(p)
        pointerDown(p)
        advance(100)
        touch { moveBy(Offset(1f, 0f)) } // a first small move that nobody takes: the detector keeps it
        assertEquals("the first move was not consumed", 0, takenByDescendant)
        takeNextMove = true
        advance(100)
        touch { moveBy(Offset(1f, 0f)) } // the second small move, taken by the descendant in its own Final pass
        assertEquals("the descendant consumed the second move in its own Final pass", 1, takenByDescendant)
        advance(2 * timeout) // the finger stays still
        pointerUp()
        assertEquals("the second move was consumed, so the hold is cancelled: the kept change is the latest one", 0, calls)
        assertEquals("the press arrived: down, two moves, up", 4, changes.size)
    }

    @Test
    fun aDownJustOutsideAShortTextThatTheNodeStillReceivesPressesNothing() {
        // Compose hands a contact within the minimum touch target of a node smaller than it to that node, outside its
        // bounds. The press is for contacts on the text's own rectangle (whole width: not only on a painted letter).
        showShort()
        answer = true
        val box = textNodes().single().layoutInfo.coordinates.boundsInRoot()
        assertTrue("the text is shorter than the minimum touch target: ${box.height}", box.height < with(rule.density) { 48.dp.toPx() })
        val inside = whole(Offset(box.center.x, box.bottom - 2f))
        val outside = Offset(inside.x, box.bottom + 2f) // 4 px lower: just outside the text, well within the 48 dp target
        assertTrue("one point inside the text's rectangle, one outside: $box", box.contains(inside) && !box.contains(outside))
        controlHold(inside) // the control: just inside presses once, and this is where a press lands
        hold(outside)
        assertEquals("a down just outside the text's rectangle presses nothing", 0, calls)
        assertTrue("the hold arrived: its down first and its up last", changes.let { it.size >= 2 && it.first().pressed && !it.last().pressed })
        assertTrue("and nothing of it is consumed", changes.none { it.consumed })
        clear()
        hold(inside)
        assertEquals("after it, a down just inside presses once again", 1, calls)
    }

    @Test
    fun aHoldBelowAShortLinkIsTheLinksAndOpensItOnRelease() {
        // The same hold as above, but under a short link: it is outside the text's rectangle, so the detector takes no part
        // (nothing pressed, nothing consumed), and it is inside the link's own finger target, so the link, which has no
        // long press of its own, opens on the release. (At the commit before the bounds rule the same hold selected.)
        showShort("[ok](https://example.org)")
        answer = true
        val box = textNodes().single().layoutInfo.coordinates.boundsInRoot()
        val link = rule.onAllNodes(hasClickAction(), useUnmergedTree = true).fetchSemanticsNodes().single()
        assertTrue("the text is shorter than the minimum touch target: ${box.height}", box.height < with(rule.density) { 48.dp.toPx() })
        // The text is as wide as its box, the link only as wide as its label: the points are in the middle of the link.
        val inside = whole(Offset(link.boundsInRoot.center.x, box.bottom - 2f))
        val outside = Offset(inside.x, box.bottom + 2f)
        assertTrue("one point inside the text's rectangle, one outside it, both in the link's finger target: $box ${link.touchBoundsInRoot}", box.contains(inside) && !box.contains(outside) && link.touchBoundsInRoot.contains(outside))
        controlHold(inside) // inside: presses once, and the accepted hold opens nothing on release
        assertEquals("the accepted hold on the link opened nothing", emptyList<String>(), links)
        hold(outside)
        assertEquals("a hold 2 px below the link presses nothing", 0, calls)
        assertTrue("the hold arrived: its down first and its up last", changes.let { it.size >= 2 && it.first().pressed && !it.last().pressed })
        // (The link consumes its own release in the Main pass, so the receiver above it sees a consumed up: not the detector's doing.)
        assertEquals("the link took the hold and opened on the release, once", listOf(named), links)
    }

    @Test
    fun theRectangleIsPinnedOnItsFourSidesAndItsFarEdges() {
        showBox()
        answer = true
        val box = rule.onNodeWithTag("box").fetchSemanticsNode().boundsInRoot
        val reach = with(rule.density) { 48.dp.toPx() }
        assertTrue("the box is smaller than the minimum touch target in both directions: $box", box.width < reach && box.height < reach)
        assertTrue("whole pixels: $box", listOf(box.left, box.top, box.width, box.height).all { it == it.roundToInt().toFloat() })
        val w = box.width
        val h = box.height
        assertTrue("two pixels is well inside the reach", 2f < (reach - w) / 2 && 2f < (reach - h) / 2)
        // Where a hold lands, in the box's own coordinates (the box is [0, w) by [0, h)), and how many presses it makes.
        val cases = listOf(
            Triple("the control in the middle", Offset(w / 2, h / 2), 1),
            Triple("the first pixel row", Offset(w / 2, 0f), 1),
            Triple("the last pixel row", Offset(w / 2, h - 1f), 1),
            Triple("the first pixel column", Offset(0f, h / 2), 1),
            Triple("the last pixel column", Offset(w - 1f, h / 2), 1),
            Triple("2 px above", Offset(w / 2, -2f), 0),
            Triple("2 px below", Offset(w / 2, h + 2f), 0),
            Triple("2 px to the left", Offset(-2f, h / 2), 0),
            Triple("2 px to the right", Offset(w + 2f, h / 2), 0),
            Triple("exactly at the height, the first row beyond", Offset(w / 2, h), 0),
            Triple("exactly at the width, the first column beyond", Offset(w, h / 2), 0),
        )
        for ((name, local, expected) in cases) {
            clear()
            hold(Offset(box.left + local.x, box.top + local.y))
            val reached = paths.getValue("box")
            val first = reached.firstOrNull()
            assertTrue("$name: the hold reached the box with its down first and its up last: ${reached.map { it.pressed }}", reached.size >= 2 && first!!.pressed && !reached.last().pressed)
            assertTrue("$name: the box saw the down at $local, not at ${first!!.position}", (first.position - local).getDistance() < 0.01f)
            assertTrue("$name: the larger box saw the down too", changes.firstOrNull()?.pressed == true)
            assertEquals("$name: presses", expected, calls)
            if (expected == 0) assertTrue("$name: nothing of it is consumed", changes.none { it.consumed })
        }
    }

    @Test
    fun aDownAnAncestorAlreadyConsumedPressesNothing() {
        // A list that a touch stops takes the down in the Initial pass, before the text under it reads it. A link is
        // another case: it is a child of the text and takes its down in the Main pass, after the text has read it
        // (linkGlyphsTapOpenAndHoldSelects: an accepted hold on a link presses once).
        showShort()
        answer = true
        val p = glyph("ok", 1)
        controlHold(p)
        takeDown = true
        hold(p)
        assertEquals("a down that an ancestor consumed first presses nothing", 0, calls)
        assertTrue("the down arrived, already consumed, and so did the up", changes.let { it.size >= 2 && it.first().let { c -> c.pressed && c.consumed } && !it.last().pressed })
        takeDown = false
        clear()
        hold(p)
        assertEquals("the next gesture, with nothing consuming its down, presses once", 1, calls)
    }

    @Test
    fun linkGlyphsTapOpenAndHoldSelects() {
        // Mounted once, with no provider. The provider is switched on only after real gestures have run: in this
        // fixture the first gesture on a link after a switch that came before any gesture was lost (observed with the
        // manual clock and with no detector in the chain; a gesture before it, or the default clock, avoided it). The
        // cause is not established: it is attributed to neither the platform nor the detector.
        provided = false
        show()
        val glyphs = listOf(named to glyph("site"), bare to glyph("example.org/x"))
        val edges = listOf(named to glyph("site", 3), bare to glyph("example.org/x", 12)) // the last glyph of each link
        // Text that is no link: the space right after the bare link and the first glyph of "see". Not the space right after the
        // short named link: a tap there opened that link (measured, provider on), as a 48 dp minimum touch target would.
        val outside = listOf(glyph(" now", 0), glyph("see", 0))
        fun linksDuring(action: () -> Unit): List<String> {
            val before = links.size
            action()
            return links.drop(before)
        }
        // Down at [p], held past the timeout, up: what the opener logged while the finger was still down, then what the release added.
        fun holdSplit(p: Offset): Pair<List<String>, List<String>> {
            val before = links.size
            pointerDown(p)
            advance(timeout + 50)
            val whileDown = links.drop(before)
            pointerUp()
            return whileDown to links.drop(before + whileDown.size)
        }

        // The platform alone: what a real tap and the same hold do to each link with no provider.
        val tapDelta = HashMap<String, List<String>>()
        val holdDelta = HashMap<String, Pair<List<String>, List<String>>>()
        for ((url, p) in glyphs) {
            tapDelta[url] = linksDuring { tap(p) }
            assertEquals("a real tap opens $url", listOf(url), tapDelta[url])
            holdDelta[url] = holdSplit(p)
            assertEquals("no provider: nothing opens while the finger is down past the timeout, $url", emptyList<String>(), holdDelta[url]!!.first)
            assertEquals("no provider: the link opens on release, $url", listOf(url), holdDelta[url]!!.second)
        }
        assertEquals("no provider: nothing is pressed", 0, calls)

        // Accepted: a tap still opens the link and presses nothing; a hold presses once and opens nothing.
        provided = true
        answer = true
        frames()
        // A short tap on text that is no link opens nothing and presses nothing, while a tap on the last glyph of the link right
        // before it does open it: the point is outside the link, and the tap (its down first, its up last) arrived.
        for ((url, edge) in edges) assertEquals("a tap on the last glyph of $url opens it", listOf(url), linksDuring { tap(edge) })
        for (p in outside) {
            val before = calls
            val seen = changes.size
            assertEquals("a tap on text that is no link opens nothing", emptyList<String>(), linksDuring { tap(p) })
            assertEquals("and presses nothing", before, calls)
            assertTrue("the tap arrived: its down first, its up last", changes.drop(seen).let { it.size >= 2 && it.first().pressed && !it.last().pressed })
            val held = holdSplit(p) // the control: the same point held does press, and opens nothing
            assertEquals("the same point held presses once", before + 1, calls)
            assertEquals("and opens nothing", emptyList<String>(), held.first + held.second)
        }
        for ((url, p) in glyphs) {
            val before = calls
            assertEquals("a real tap with a provider, $url", tapDelta[url], linksDuring { tap(p) })
            assertEquals("a tap is no press, $url", before, calls)
            val (whileDown, onRelease) = holdSplit(p)
            assertEquals("an accepted hold presses once, $url", before + 1, calls)
            assertEquals("an accepted hold opens no link while the finger is down, $url", emptyList<String>(), whileDown)
            assertEquals("an accepted hold opens no link on release, $url (the same hold with no provider opened ${holdDelta[url]!!.second})", emptyList<String>(), onRelease)
        }

        // Refused: the hold is called once and leaves the link as the platform does: nothing while down, the link on release.
        answer = false
        for ((url, p) in glyphs) {
            val before = calls
            val (whileDown, onRelease) = holdSplit(p)
            assertEquals("a refused hold presses once, $url", before + 1, calls)
            assertEquals("a refused hold opens nothing while the finger is down, $url", holdDelta[url]!!.first, whileDown)
            assertEquals("a refused hold leaves the link to the platform: it opens on release, $url", holdDelta[url]!!.second, onRelease)
        }
    }

    @Test
    fun aLiteralChunkTakesTheSamePress() {
        show(DisplayChunk.Literal("a table the parser kept as text, now"))
        answer = true
        val p = glyph("now", 1)
        hold(p)
        assertEquals("a held literal text presses once", 1, calls)
        clear()
        provided = false // no provider: no detector, the press never reaches anyone
        frames()
        hold(p)
        assertEquals("the same hold with no provider presses nothing", 0, calls)
        assertTrue("the hold arrived: its down", changes.first().pressed)
        assertTrue("and nothing of it is consumed", changes.none { it.consumed })
    }

    @Test
    fun noSemanticsAdded() {
        // The paragraph (the two links) and a literal chunk, each under the same provider.
        mount {
            CompositionLocalProvider(LocalTextLongPress provides press.takeIf { provided }) {
                Column {
                    MarkdownChunk(DisplayChunk.Blocks(parseMarkdown(source, links = true)), onLink = { links += it })
                    MarkdownChunk(DisplayChunk.Literal("a table the parser kept as text, now"), onLink = { links += it })
                }
            }
        }
        for (provider in listOf(true, false)) {
            provided = provider
            frames()
            val texts = textNodes()
            assertEquals("the paragraph and the literal text, provider=$provider", 2, texts.size)
            val added = ArrayList<String>()
            for (text in texts) {
                val of = "'${layoutOf(text).layoutInput.text.text.take(12)}'"
                if (SemanticsActions.OnClick in text.config) added += "a click action on $of"
                if (SemanticsActions.OnLongClick in text.config) added += "a long click on $of"
                if (SemanticsActions.CustomActions in text.config) added += "custom actions on $of"
            }
            assertEquals("semantics added to a text with provider=$provider", emptyList<String>(), added)
            val anywhere = rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick), useUnmergedTree = true)
            assertEquals("no node of the text has a long click, provider=$provider", 0, anywhere.fetchSemanticsNodes().size)
            val clicks = rule.onAllNodes(hasClickAction(), useUnmergedTree = true).fetchSemanticsNodes()
            assertEquals("the two link click nodes, provider=$provider", 2, clicks.size)
        }
    }
}
