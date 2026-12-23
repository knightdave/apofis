package pl.rycerz.apofis.ui.chat

import android.icu.text.BreakIterator
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The reveal stepped tick by tick. Robolectric for the platform's ICU. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class TextSmootherTest {
    @get:Rule
    val rule = createComposeRule()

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

    /** The live reply off the screen, or polled, is shown whole; once it is revealed in slices again, nothing goes away. */
    @Test
    fun whatWasShownWholeStaysShown() {
        var text by mutableStateOf("x")
        var whole by mutableStateOf(false)
        var shown = 0
        rule.setContent { shown = rememberSmoothedText("run", text, snap = whole).length }
        rule.runOnIdle {
            text = "x".repeat(801)
            whole = true
        }
        rule.runOnIdle { whole = false }
        rule.waitForIdle()
        assertEquals(801, shown)
    }

    @Test
    fun aBurstIsShownAtOnce() {
        assertEquals(2_000, nextShown("x".repeat(2_000), 0))
    }
}
