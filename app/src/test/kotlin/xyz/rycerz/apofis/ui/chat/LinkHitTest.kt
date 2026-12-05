package xyz.rycerz.apofis.ui.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import xyz.rycerz.apofis.chat.AssistantReply
import xyz.rycerz.apofis.settings.ThemeMode
import xyz.rycerz.apofis.ui.FIXED_NOW
import xyz.rycerz.apofis.ui.FIXED_TODAY
import xyz.rycerz.apofis.ui.theme.ApofisTheme

/**
 * Where a tap opens a named link: only on the link's own laid-out glyphs, in the layout shown now. Real pointer taps at
 * points measured in the text's current layout and carried to the root. The single-line plain neighbours of a link are
 * pinned by [ChatBareLinkTest.tapInsideBareLinkGlyphsOpensOnce]; the first tap on a link node's centre by [ChatLinkTest].
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // the taps go to measured glyphs
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class LinkHitTest {
    @get:Rule
    val rule = createComposeRule()

    private val row = "reply:r1/b0/c0"
    private val url = "https://example.org/d"
    private val opened = ArrayList<String>()
    private var width by mutableStateOf(360.dp)

    private fun show(markdown: String) {
        rule.setContent {
            ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
                Box(Modifier.width(width)) {
                    MessageList(
                        listOf(AssistantReply("r1", emptyList(), markdown, FIXED_NOW)), null, emptyMap(), answering = false,
                        actions = object : ChatActions {}, onCancel = {}, onStep = {}, listState = rememberLazyListState(),
                        contentPadding = PaddingValues(), zone = ZoneOffset.UTC, today = FIXED_TODAY, onLink = { opened += it },
                    )
                }
            }
        }
        rule.waitForIdle()
    }

    /** The row's one text as laid out now: where it sits in the root, its visible bounds there, and its layout. */
    private class Shown(val origin: Offset, val visible: Rect, val layout: TextLayoutResult) {
        val text get() = layout.layoutInput.text.text
        fun root(local: Offset) = origin + local
        /** The character whose own box holds [local], or -1. */
        fun charAt(local: Offset) = text.indices.firstOrNull { layout.getBoundingBox(it).contains(local) } ?: -1
    }

    private fun shown(): Shown {
        val isText = SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult)
        val node = rule.onAllNodes(isText and hasAnyAncestor(hasTestTag(row)), useUnmergedTree = true).fetchSemanticsNodes().single()
        val results = ArrayList<TextLayoutResult>()
        node.config[SemanticsActions.GetTextLayoutResult].action!!(results)
        val coordinates = node.layoutInfo.coordinates
        return Shown(coordinates.positionInRoot(), coordinates.boundsInRoot(), results.single())
    }

    /** A real tap at [local] of the text shown now; first apart from the last tap by more than a double-tap timeout. */
    private fun tap(shown: Shown, local: Offset) {
        val point = shown.root(local)
        assertTrue("$point is not on the visible text ${shown.visible}", shown.visible.contains(point))
        rule.mainClock.advanceTimeBy(1_000)
        rule.onRoot().performTouchInput { click(point) }
        rule.waitForIdle()
    }

    private fun Shown.center(index: Int) = layout.getBoundingBox(index).center

    @Test
    fun aWrappedLinkOpensFromEachLineButNotFromTheGapOrPlainTextInsideItsBounds() {
        width = 220.dp
        val long = "a".repeat(60) // longer than a line: the line before it ends early, leaving a gap
        show("see [docs $long]($url) tail")
        val s = shown()
        val start = s.text.indexOf("docs")
        val end = start + "docs $long".length
        val first = s.layout.getLineForOffset(start)
        val last = s.layout.getLineForOffset(end - 1)
        assertTrue("the link wraps: lines $first to $last", last > first)
        // The link's accessible node is sized from the range's path: the gap and the plain text tapped below lie inside it.
        val bounds = s.layout.getPathForRange(start, end).getBounds()

        val firstLineRight = (s.layout.getLineStart(first) until s.layout.getLineEnd(first)).maxOf { s.layout.getBoundingBox(it).right }
        val y = (s.layout.getLineTop(first) + s.layout.getLineBottom(first)) / 2
        val gap = Offset((firstLineRight + s.layout.size.width) / 2, y)
        assertTrue("a gap of ${gap.x - firstLineRight} px after line $first", gap.x - firstLineRight >= 16f)
        assertTrue("the gap $gap is inside the link's bounds $bounds and holds no glyph", bounds.contains(gap) && s.charAt(gap) == -1)
        val plainBefore = s.center(s.text.indexOf("see") + 1)
        val plainAfter = s.center(s.text.indexOf("tail") + 1)
        assertTrue("plain text $plainBefore and $plainAfter is inside the link's bounds $bounds", bounds.contains(plainBefore) && bounds.contains(plainAfter))

        tap(s, gap)
        assertEquals("the gap after the first part opens nothing", emptyList<String>(), opened)
        tap(s, plainBefore)
        assertEquals("plain text before the link opens nothing", emptyList<String>(), opened)
        tap(s, plainAfter)
        assertEquals("plain text after the link opens nothing", emptyList<String>(), opened)
        tap(s, s.center(start + 1))
        assertEquals("the part on line $first opens", listOf(url), opened)
        tap(s, s.center(end - 2))
        assertEquals("the part on line $last opens", listOf(url, url), opened)
    }

    @Test
    fun afterAReflowALinkOpensWhereItIsNowDrawnAndNotWhereItWas() {
        width = 200.dp
        val words = "one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen sixteen seventeen"
        // Wider than a narrow line and narrower than a wide one: the link moves to another line and place.
        show("alpha beta gamma delta epsilon [docs]($url) $words")
        val narrow = shown()
        val start = narrow.text.indexOf("docs")
        val was = narrow.center(start + 1)
        tap(narrow, was)
        assertEquals("before the reflow the link opens where it is drawn", listOf(url), opened) // the gesture loop is now running

        width = 360.dp
        rule.waitForIdle()
        val wide = shown()
        assertNotSame("the text was laid out again", narrow.layout, wide.layout)
        val now = wide.center(start + 1)
        val wasNow = wide.charAt(was)
        assertTrue("where the link was is plain text now (character $wasNow)", wasNow != -1 && wasNow !in start until start + 4)
        assertTrue("where the link is now held no character of it before", narrow.charAt(now) !in start until start + 4)

        tap(wide, was)
        assertEquals("where the link was opens nothing", listOf(url), opened)
        tap(wide, now)
        assertEquals("the link opens where it is drawn now", listOf(url, url), opened)
    }
}
