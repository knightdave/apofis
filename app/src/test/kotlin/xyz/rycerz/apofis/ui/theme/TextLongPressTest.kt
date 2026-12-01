package xyz.rycerz.apofis.ui.theme

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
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
 * Where a press ends with nothing, the same press held long enough is run first, so a missed press cannot pass.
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

    private class Change(val id: PointerId, val pressed: Boolean, val consumed: Boolean)

    private var calls = 0
    private var answer = true
    private var provided by mutableStateOf(true)
    private var competing = false // a handler above the text that consumes every move in the Main pass
    private val links = ArrayList<String>()
    private val changes = ArrayList<Change>()
    private var timeout = 0L
    private var slop = 0f
    private val press: () -> Boolean = { calls++; answer }

    private fun show(chunk: DisplayChunk = DisplayChunk.Blocks(parseMarkdown(source, links = true))) {
        rule.mainClock.autoAdvance = false // every wait is an explicit step of the test clock
        rule.setContent {
            ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
                val view = LocalViewConfiguration.current
                timeout = view.longPressTimeoutMillis
                slop = view.touchSlop
                Box(
                    Modifier.pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent()
                                for (change in event.changes) {
                                    changes += Change(change.id, change.pressed, change.isConsumed)
                                    if (competing && change.pressed && change.previousPressed) change.consume()
                                }
                            }
                        }
                    },
                ) {
                    CompositionLocalProvider(LocalTextLongPress provides press.takeIf { provided }) {
                        MarkdownChunk(chunk, onLink = { links += it })
                    }
                }
            }
        }
        frames()
    }

    private fun frames() = repeat(3) { rule.mainClock.advanceTimeByFrame() }

    private fun advance(ms: Long) = rule.mainClock.advanceTimeBy(ms, ignoreFrameDuration = true)

    private fun textNode() = rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult), useUnmergedTree = true).fetchSemanticsNode()

    /**
     * The centre of the glyph [at] characters into [label] in the shown text, in the root that gets the gesture: the
     * text's own layout coordinates carry the glyph's box to the root, and the point must lie on the visible text.
     */
    private fun glyph(label: String, at: Int = label.length / 2): Offset {
        val node = textNode()
        val results = ArrayList<TextLayoutResult>()
        node.config[SemanticsActions.GetTextLayoutResult].action!!(results)
        val layout = results.single()
        val index = layout.layoutInput.text.text.indexOf(label)
        assertTrue("$label is not in ${layout.layoutInput.text.text}", index >= 0)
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
    }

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
    fun aRefusedHoldConsumesNothing() {
        show()
        answer = false
        pointerDown(glyph("now", 1))
        advance(100)
        touch { moveBy(Offset(1f, 0f)) } // jitter inside the slop, before the timeout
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

    @Test
    fun linkGlyphsTapOpenAndHoldSelects() {
        // Mounted once, with no provider. The provider is switched on only after real gestures have run: in this
        // fixture the first gesture on a link after a switch that came before any gesture is lost by the platform
        // (the link takes the down and never the up), with or without a detector in the chain.
        provided = false
        show()
        val glyphs = listOf(named to glyph("site"), bare to glyph("example.org/x"))
        fun linksDuring(action: () -> Unit): List<String> {
            val before = links.size
            action()
            return links.drop(before)
        }

        // The platform alone: what a real tap and the same hold do to each link with no provider.
        val tapDelta = HashMap<String, List<String>>()
        val holdDelta = HashMap<String, List<String>>()
        for ((url, p) in glyphs) {
            tapDelta[url] = linksDuring { tap(p) }
            assertEquals("a real tap opens $url", listOf(url), tapDelta[url])
            holdDelta[url] = linksDuring { hold(p) }
        }
        assertEquals("no provider: nothing is pressed", 0, calls)

        // Accepted: a tap still opens the link and presses nothing; a hold presses once and opens nothing.
        provided = true
        answer = true
        frames()
        for ((url, p) in glyphs) {
            val before = calls
            assertEquals("a real tap with a provider, $url", tapDelta[url], linksDuring { tap(p) })
            assertEquals("a tap is no press, $url", before, calls)
            val held = linksDuring { hold(p) }
            assertEquals("an accepted hold presses once, $url", before + 1, calls)
            assertEquals("an accepted hold opens no link, $url (the same hold with no provider opened ${holdDelta[url]})", emptyList<String>(), held)
        }

        // Refused: the hold is called once and leaves the link as the platform does.
        answer = false
        for ((url, p) in glyphs) {
            val before = calls
            val held = linksDuring { hold(p) }
            assertEquals("a refused hold presses once, $url", before + 1, calls)
            assertEquals("a refused hold leaves the link to the platform, $url", holdDelta[url], held)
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
        show()
        for (provider in listOf(true, false)) {
            provided = provider
            frames()
            val paragraph = textNode().config
            assertFalse("a click action with provider=$provider", SemanticsActions.OnClick in paragraph)
            assertFalse("a long click with provider=$provider", SemanticsActions.OnLongClick in paragraph)
            assertFalse("custom actions with provider=$provider", SemanticsActions.CustomActions in paragraph)
            val anywhere = rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick), useUnmergedTree = true)
            assertEquals("no node of the text has a long click, provider=$provider", 0, anywhere.fetchSemanticsNodes().size)
            val clicks = rule.onAllNodes(hasClickAction(), useUnmergedTree = true).fetchSemanticsNodes()
            assertEquals("the two link click nodes, provider=$provider", 2, clicks.size)
        }
    }
}
