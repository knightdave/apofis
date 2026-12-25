package pl.rycerz.apofis.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** What is read of a reply, and in which pieces. */
@RunWith(RobolectricTestRunner::class)
class SpeakableTest {
    @Test
    fun aReplyIsReadAsItShows() {
        val reply = """
            # Disk space

            See [the **guide**](https://example.com/guide) or https://www.example.com/a?b=1, saved in ~/docs/disk/notes.txt. 🚀

            ```sh
            rm -rf /tmp/x
            ```

            3. Check `df`
            4. Clean up

            | Folder | Size |
            |---|---|
            | Downloads | 94 GB |

            > Mind the backups!

            ![chart](https://example.com/c.png)

            MEDIA:/srv/cache/images/chart.png
        """.trimIndent()
        assertEquals(
            "Disk space. See the guide or example.com, saved in notes.txt. 3: Check df. 4: Clean up. Folder, Size. Downloads, 94 GB. Mind the backups!",
            speakable(reply).joinToString(" "),
        )
        for (nothing in listOf("", "```\ncode\n```", "👍", "---", "MEDIA:/srv/a.png")) assertEquals(nothing, emptyList<String>(), speakable(nothing))
    }

    @Test
    fun theFirstPieceIsShortAndAPieceEndsWithASentence() {
        val sentence = "This is one sentence of a rather long paragraph about nothing. "
        val pieces = speakable(sentence.repeat(30) + "\n\nKrótko.\n\nTo jest drugi akapit, w innym języku.")
        assertTrue("$pieces", pieces.first().length <= 120 && pieces.all { it.length <= 500 && it.last() == '.' })
        assertTrue("$pieces", pieces.zipWithNext().all { (one, next) -> next.length <= maxOf(120, 2 * one.length) })
        assertEquals("Krótko. To jest drugi akapit, w innym języku.", pieces.last()) // never in one piece with the long one before
        assertEquals(30, pieces.dropLast(1).sumOf { it.split("nothing.").size - 1 })
        val list = speakable("Oto wynik sprawdzenia dysku, które uruchomiłem dziś rano na serwerze.\n\n1. Kopia zapasowa jest aktualna i ma wszystkie pliki.")
        assertEquals("1: Kopia zapasowa jest aktualna i ma wszystkie pliki.", list.last()) // the number is not left behind
        assertTrue(speakable("- " + "letters ".repeat(300)).all { it.endsWith("letters.") }) // no word is cut
        val cell = "https://a/" + "!".repeat(20_000) + "x " + "a".repeat(20_000)
        assertTrue(speakable("| A |\n|---|\n| $cell |").all { it.length <= 1_502 }) // no end of a sentence in sight
    }
}
