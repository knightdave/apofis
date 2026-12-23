package pl.rycerz.apofis.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which file paths in an agent reply become attachments. */
class AttachmentScanTest {
    private fun pic(path: String) = Attachment(path, AttachmentKind.PICTURE)

    private fun check(text: String, vararg paths: String, tagOnly: Boolean = false) =
        assertEquals(text, AttachmentScan(paths.map(::pic), tagOnly), scanAttachments(text))

    private val a = "/srv/out/a.png"

    @Test
    fun aMediaTagNamesAFile() {
        for (text in listOf("MEDIA:$a", "MEDIA: $a", "- MEDIA:$a.", "1) MEDIA:`$a`")) check(text, a, tagOnly = true)
        check("MEDIA:\"/srv/out/my chart.png\"", "/srv/out/my chart.png", tagOnly = true)
        check("Here it is.\nMEDIA:$a", a)
        assertEquals(listOf(Attachment("/srv/out/report.pdf", AttachmentKind.FILE)), scanAttachments("MEDIA:/srv/out/report.pdf").attachments)
    }

    @Test
    fun aPicturePathInProseIsFound() {
        for (text in listOf("I saved it at $a.", "Saved to `$a`.", "Saved as \"$a\".", "| chart | $a |", "The ` key, then $a")) check(text, a)
        check("/srv/b.PNG then $a then /srv/b.PNG", "/srv/b.PNG", a)
    }

    @Test
    fun quotedCodeAndLinkedPathsAreNotAttachments() {
        for (text in listOf(
            "```\n$a\n```", "```text\nMEDIA:$a", "Run `cp $a /tmp/b.png` ", "Write \"MEDIA:$a\" on its own line.", "> MEDIA:$a",
            "user@host:~$ cp $a /tmp/b.png", "See [the chart]($a) now.", "![chart]($a)", "See MEDIA:$a today",
        )) check(text)
    }

    @Test
    fun whatIsNotAServerPicturePathIsIgnored() {
        check("https://example.com/a.png //host/a.png ~/a.png ./a.png /srv/a.png.bak /srv/a.pdf data:image/png;base64,iVBORw0KGgo")
        check("MEDIA:/srv/a\u0001.png")
        check("MEDIA:/srv/a\u200B.png") // an invisible character could show another name than it opens
    }

    @Test
    fun atMostSixteenAttachments() {
        val paths = (1..17).map { "/srv/p$it.png" }
        check(paths.joinToString("\n") { "MEDIA:$it" }, *paths.take(16).toTypedArray())
    }

    /** The text as a counting sequence: the scanner gets no other way to it. */
    private class Metered(private val src: String, private val from: Int, override val length: Int, val reads: LongArray) : CharSequence {
        override fun get(index: Int): Char {
            if (index !in 0 until length) throw IndexOutOfBoundsException("$index of $length")
            reads[0]++
            return src[from + index]
        }

        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = Metered(src, from + startIndex, endIndex - startIndex, reads)

        override fun toString(): String {
            reads[0] += length.toLong()
            return src.substring(from, from + length)
        }
    }

    /** A long answer once froze the chat: the scan stays linear, also with many unmatched openers. */
    @Test
    fun aLongReplyIsScannedInLinearTime() {
        val words = "plain words of a long answer with nothing special in them at all "
        val line = words.repeat(4000 / words.length)
        val openers = listOf(" 'x", " \"x", " ](x", " `x").map { it.repeat(4000 / it.length) }
        val backticks = "x " + (1..60).joinToString(" ") { "`".repeat(it) }
        val text = (List(13) { line } + openers + backticks).joinToString("\n") + "\nand the last one is $a"
        val reads = LongArray(1)
        assertEquals(listOf(pic(a)), scanNormalized(Metered(text, 0, text.length, reads)).attachments)
        assertTrue("${reads[0]} reads for ${text.length}", reads[0] <= 8L * text.length) // about 3.5 reads per unit
    }
}
