package pl.rycerz.apofis.ui.text

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import pl.rycerz.apofis.ui.chat.TEXT_PAGE_CHARS
import pl.rycerz.apofis.ui.chat.pageEnd
import pl.rycerz.apofis.ui.chat.selectPieceEnd

/** Robolectric gives the segmenter the phone has (ICU). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class GraphemesTest {
    @Test
    fun aCutNeverSplitsAnEmojiFlagOrAccent() {
        for (cluster in listOf("\uD83D\uDC69\u200D\uD83D\uDCBB", "\uD83C\uDDF5\uD83C\uDDF1", "e\u0301", "\r\n")) {
            val text = "ab" + cluster + "cd"
            for (limit in 3 until 2 + cluster.length) {
                assertEquals("down $limit in $text", 2, graphemeCut(text, 0, limit, up = false))
                assertEquals("up $limit in $text", 2 + cluster.length, graphemeCut(text, 0, limit, up = true))
            }
        }
        // A cluster longer than the whole window is cut between code points, never inside one.
        val long = "a" + "\uDB40\uDD00".repeat(3_000)
        assertEquals(1_999, graphemeCut(long, 1, 2_000, up = false))
    }

    /** Text that exists only as arithmetic, as long as a text can be. */
    private class Virtual(override val length: Int) : CharSequence {
        override fun get(index: Int): Char = if (index in 0 until length) 'a' else throw IndexOutOfBoundsException("$index")
        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence {
            if (startIndex < 0 || endIndex > length || startIndex > endIndex) throw IndexOutOfBoundsException("$startIndex, $endIndex")
            return Virtual(endIndex - startIndex)
        }
        override fun toString() = "a".repeat(length)
    }

    @Test
    fun pagesNearTheEndOfTheLargestTextReachItsEnd() {
        val huge = Virtual(Int.MAX_VALUE - 100)
        val n = huge.length
        assertEquals(n, pageEnd(huge, n - TEXT_PAGE_CHARS + 500))
        assertEquals(n, selectPieceEnd(huge, n - 1))
    }
}
