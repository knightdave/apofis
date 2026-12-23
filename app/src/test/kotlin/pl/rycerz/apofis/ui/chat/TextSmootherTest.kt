package pl.rycerz.apofis.ui.chat

import android.icu.text.BreakIterator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The reveal stepped tick by tick. Robolectric for the platform's ICU. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class TextSmootherTest {
    @Test
    fun theRevealReachesTheEndAndCutsNoCharacterInTwo() {
        // Flags, a ZWJ family, combining marks and CRLF.
        val target = ("🇵🇱" + "👨‍👩‍👧" + "é́" + "\r\n" + "ab").repeat(60)
        val boundaries = BreakIterator.getCharacterInstance().apply { setText(target) }
        var shown = 0
        var ticks = 0
        while (shown < target.length) {
            val next = nextShown(target, shown)
            assertTrue("grows", next > shown)
            assertTrue("cut at $next", boundaries.isBoundary(next))
            shown = next
            assertTrue(++ticks < 60)
        }
        assertEquals(target.length, shown)
    }

    @Test
    fun aBurstIsShownAtOnce() {
        assertEquals(2_000, nextShown("x".repeat(2_000), 0))
    }
}
