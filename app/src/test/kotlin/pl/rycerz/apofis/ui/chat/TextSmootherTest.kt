package pl.rycerz.apofis.ui.chat

import android.icu.text.BreakIterator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** [TextSmoother] stepped tick by tick: no clock, every boundary exact. Robolectric for the platform's ICU (in [cutAt]). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class TextSmootherTest {
    @Test
    fun revealsInBoundedSlices() {
        val target = "x".repeat(1000)
        val s = TextSmoother("")
        var previous = 0
        var steps = 0
        while (s.visible.length < target.length) {
            val before = s.visible.length
            s.step(target)
            steps++
            val slice = s.visible.length - before
            assertTrue("strictly growing", slice >= 1)
            assertTrue("slice $slice at most 240", slice <= 240)
            if (previous > 2) assertTrue("slice $slice at most 1.5 x $previous", slice <= previous * 1.5)
            assertTrue(target.startsWith(s.visible))
            previous = slice
        }
        assertTrue("reached in $steps steps", steps <= 40)
        assertSame("caught up is the target itself", target, s.visible)
    }

    @Test
    fun largeBurstSnaps() {
        val target = "a" + "b".repeat(99_999)
        val s = TextSmoother("a")
        assertSame(target, s.step(target))
    }

    @Test
    fun correctionsSnap() {
        val shorter = TextSmoother("abcdef")
        assertEquals("abc", shorter.step("abc"))
        val rewrite = TextSmoother("abcdef")
        val other = "abX" + "y".repeat(500)
        assertEquals(other, rewrite.step(other))
        val forced = TextSmoother("abc")
        val long = "abc" + "z".repeat(500)
        assertEquals(long, forced.step(long, snap = true))
        // A rewrite of the part not yet shown keeps what is shown (still a prefix) and reveals the new text from there.
        val hidden = TextSmoother("")
        val first = "q".repeat(600)
        hidden.step(first)
        val shown = hidden.visible
        assertEquals(150, shown.length)
        val rewritten = "q".repeat(300) + "R".repeat(400)
        hidden.accept(rewritten, snap = false)
        assertEquals(shown, hidden.visible)
        hidden.step()
        assertTrue(rewritten.startsWith(hidden.visible) && hidden.visible.length > shown.length)
        // A rewrite of what is shown shows the new text at once, whatever the timer.
        val r2 = "q".repeat(100) + "Z".repeat(10)
        hidden.accept(r2, snap = false)
        assertEquals(r2, hidden.visible)
        // A snap is committed: turning it off again never takes back what was shown.
        val s = TextSmoother("")
        val t = "s".repeat(800)
        s.accept(t, snap = true)
        assertEquals(t, s.visible)
        s.accept(t + "more", snap = false)
        assertEquals(t, s.visible)
    }

    @Test
    fun cutsOnlyAtGraphemeBoundaries() {
        // Flags, a ZWJ family, combining marks and CRLF: every shown end is a grapheme boundary of the target.
        val unit = "🇵🇱" + "👨‍👩‍👧" + "é́" + "\r\n" + "ab"
        val target = unit.repeat(60)
        val boundaries = BreakIterator.getCharacterInstance().apply { setText(target) }
        val s = TextSmoother("")
        while (s.visible.length < target.length) {
            s.step(target)
            assertTrue("cut at ${s.visible.length}", boundaries.isBoundary(s.visible.length))
        }
    }
}
