package pl.rycerz.apofis.ui.chat

import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The bottom area's one height budget: what stays on screen when the window is short (split screen, keyboard). */
class BottomSharesTest {
    private val d = Density(2f, 1f).bottomDims(TextStyle(fontSize = 15.sp, lineHeight = 1.3.em))

    private fun shares(available: Int, strip: Int = 0, palette: Int = 0) =
        bottomShares(available, 112, 60, false, false, null, d, strip, palette) { minOf(it, d.field(1)) }

    @Test
    fun nothingIsCutOffInAnyWindowAndSendKeeps48dp() {
        for (available in 0..1600 step 10) {
            val s = shares(available, strip = 214, palette = 436)
            assertEquals("$available", available, s.bar + s.notes + s.palette + s.composer + s.transcript)
            assertTrue("$available: $s", listOf(s.bar, s.notes, s.palette, s.row, s.field, s.actions, s.transcript).all { it >= 0 })
            assertTrue("$available: $s", s.field <= s.row && s.actions <= s.row)
            if (available >= d.row1) assertEquals("$available: Send", d.target, minOf(s.actions, d.target))
        }
    }

    @Test
    fun inAShortWindowThePaletteGivesWayFirstThenTheAttachmentStrip() {
        val roomy = shares(1520, strip = 214, palette = 436)
        assertEquals(214, roomy.strip)
        assertEquals(436, roomy.palette)
        val bare = shares(1520)
        val needed = bare.bar + bare.notes + bare.composer + d.transcriptMin + 214
        assertEquals(214, shares(needed, strip = 214, palette = 436).strip)
        assertEquals(0, shares(needed, strip = 214, palette = 436).palette)
        assertEquals(0, shares(needed - 1, strip = 214).strip)
    }
}
