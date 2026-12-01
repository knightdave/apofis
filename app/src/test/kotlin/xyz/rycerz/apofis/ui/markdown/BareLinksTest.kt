package xyz.rycerz.apofis.ui.markdown

import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The bare-address recognizer on its own (SPEC P02). Every expected link is asserted with its offsets and its target, and
 * `text.substring(start, end)` with the label (A3r). In each test the named rows come before the predicate checks.
 */
class BareLinksTest {
    /** One row: [text] holds one address, text[start, end) is its [label] and [url] is what a tap opens. */
    private data class Row(val text: String, val start: Int, val end: Int, val url: String, val label: String = url) {
        override fun toString() = "$start..$end url=$url label=$label of ${text.length} characters: ${text.take(70)}"
    }

    // The sets of A2, A4 and A5 (a), as the seam predicates give them to the parser (P07a1). White space is listed apart.
    private val openings = "([{<\"'*_~\u201e\u201c\u00ab\u2018"
    private val whitespace = " \t\r\n\u00a0\u2028\u3000\u202f\u2007"
    private val terminators = " \t\r\n\u00a0\u2028\u3000\u202f\u2007\u0001\u001f\u007f\u009f<>\"`"
    private val sentenceEnds = ".,:;!?'\u201d\u2019\u00bb\u2026"
    // Characters of none of the three sets.
    private val others = "abXY019@:/.>)]}\u201d\u2019\u00bb!?#%&+=;,^|`\u0001\u007f"
    // Characters that never end a token.
    private val kept = "abXY019([{*'~_.,:;!?)\\]}\u201e\u201c\u00ab\u2018\u201d\u2019\u00bb\u2026"

    private fun named(c: Char) = "\\u%04x".format(c.code)

    /** Every row: exactly one link, where the row says, with the row's target. All wrong rows are named with what came back. */
    private fun one(vararg rows: Row) {
        val wrong = rows.filter { r ->
            bareLinks(r.text) != listOf(BareLink(r.start, r.end, r.url)) || r.text.substring(r.start, r.end) != r.label
        }
        assertTrue(wrong.joinToString("\n") { "$it -> ${bareLinks(it.text)}" }, wrong.isEmpty())
    }

    /** No text holds an address. Every text that gets one is named with what came back. */
    private fun none(vararg texts: String) {
        val linked = texts.filter { bareLinks(it).isNotEmpty() }
        assertTrue(linked.joinToString("\n") { "${it.take(80)} -> ${bareLinks(it)}" }, linked.isEmpty())
    }

    @Test
    fun schemesAndCase() {
        one(
            Row("see https://a.b/x now", 4, 17, "https://a.b/x"),
            Row("HTTPS://A.B", 0, 11, "https://A.B", label = "HTTPS://A.B"),
            Row("http://h:8080/p?q=1#f", 0, 21, "http://h:8080/p?q=1#f"),
            Row("HtTpS://a.b/x", 0, 13, "https://a.b/x", label = "HtTpS://a.b/x"),
            Row("hTTp://a.b", 0, 10, "http://a.b", label = "hTTp://a.b"),
        )
    }

    @Test
    fun wwwGetsHttps() {
        one(
            Row("go www.example.com/x.", 3, 20, "https://www.example.com/x", label = "www.example.com/x"),
            Row("WWW.Example.COM", 0, 15, "https://WWW.Example.COM", label = "WWW.Example.COM"),
            Row("see WwW.a.Bb/x now", 4, 14, "https://WwW.a.Bb/x", label = "WwW.a.Bb/x"),
            // The shown host also ends at a query or a fragment.
            Row("www.example.com?q=1", 0, 19, "https://www.example.com?q=1", label = "www.example.com?q=1"),
            Row("www.example.com#top", 0, 19, "https://www.example.com#top", label = "www.example.com#top"),
            // A hyphen inside a label is part of the host.
            Row("www.a-b.bc", 0, 10, "https://www.a-b.bc", label = "www.a-b.bc"),
        )
        // The four bad hosts of A9, then a last label of one letter, one with a digit and an empty one.
        none("www.", "www.example", "www.a..b", "www.a.b_c", "www.a.b", "www.example.co1", "www.example.com./x")
        // The label rule is a second guard: this JVM's URI gives these no host, so the host equality refuses them first.
        // That holds for a hyphen at either edge of a label too: these rows stay green without the rule's edge check.
        none("www.a_b.cd", "www.a-.bc", "www.-a.bc")
        val noHost = listOf("www.a.b_c", "www.a..b", "www.a-.bc", "www.-a.bc", "www.a_b.cd")
        for (host in noHost) assertNull(host, URI("https://$host").host)
    }

    @Test
    fun wwwTargetIsTheShownHost() {
        one(
            Row("www.example.com:8080/x", 0, 22, "https://www.example.com:8080/x", label = "www.example.com:8080/x"),
            // Both ends of the port range.
            Row("www.example.com:0/x", 0, 19, "https://www.example.com:0/x", label = "www.example.com:0/x"),
            Row("www.example.com:65535/x", 0, 23, "https://www.example.com:65535/x", label = "www.example.com:65535/x"),
            // This host alone passes the dotted rule, so behind `www.example.com:80@` only the user info and the host
            // equality refuse it (B7).
            Row("www.other.example/x", 0, 19, "https://www.other.example/x", label = "www.other.example/x"),
        )
        none(
            "www.example.com:80@other.example/x", "www.example.com:80@www.other.example/x", "www.example.com:80@www.example.com/x",
            "www.example.com@other.example", "www.example.com:99999/x", "www.example.com:port/x",
            "www.example.com:65536/x", "www.example.com:-1/x",
        )
        // Preconditions of the breaks below, on java.net.URI: the shown host and the real one differ or agree, the
        // port is read although it is out of range.
        val other = URI("https://www.example.com:80@www.other.example/x")
        assertEquals("www.example.com:80", other.rawUserInfo)
        assertEquals("www.other.example", other.host)
        assertEquals(-1, other.port)
        val same = URI("https://www.example.com:80@www.example.com/x")
        assertEquals("www.example.com:80", same.rawUserInfo)
        assertEquals("www.example.com", same.host)
        assertEquals(-1, same.port)
        assertEquals(99999, URI("https://www.example.com:99999/x").port)
        assertEquals(65536, URI("https://www.example.com:65536/x").port)
        // A written minus sign leaves no host at all, so safeUrl refuses it before the port range is read.
        assertNull(URI("https://www.example.com:-1/x").host)
    }

    @Test
    fun trailingPunctuation() {
        // (a) Each character of the set is left out after the address.
        one(*sentenceEnds.map { Row("https://a.b$it", 0, 11, "https://a.b") }.toTypedArray())
        one(Row("https://a.b/x?", 0, 13, "https://a.b/x"))
        // (c) With no delimiter run before the start, a last *, _ or ~ is path data and stays.
        one(
            Row("https://a.b/x*", 0, 14, "https://a.b/x*"),
            Row("https://a.b/x_", 0, 14, "https://a.b/x_"),
            Row("https://a.b/x~", 0, 14, "https://a.b/x~"),
        )
        none("https://a.b*")
        for (c in sentenceEnds) assertTrue(named(c), isSentenceTrail(c))
        for (c in ")]}*_~<>\" \t\u00a0ab09@/") assertFalse(named(c), isSentenceTrail(c))
    }

    @Test
    fun pathSuffixesAreKept() {
        one(
            Row("see https://a.example/~ now", 4, 23, "https://a.example/~"),
            Row("see https://a.example/file_ now", 4, 27, "https://a.example/file_"),
            Row("~https://a.example/x~", 1, 20, "https://a.example/x"),
            Row("*https://a.example/x*.", 1, 20, "https://a.example/x"),
            Row("_https://a.example/file_ now", 1, 23, "https://a.example/file"),
            // A run of two before the start closes two after the address; a run of one closes one and leaves the rest as path data.
            Row("**https://a.b** x", 2, 13, "https://a.b"),
            Row("*https://a.b/x** x", 1, 15, "https://a.b/x*"),
        )
        // A30: an odd number of the last character before the start, none touching it: markup, so nothing, never a
        // shorter label.
        none("~approx https://a.example/x~", "*approx https://a.example/x*", "_approx https://a.example/x_")
        one(
            // An even number is no markup: the last tilde is path data.
            Row("~approx ~x https://a.example/x~", 11, 31, "https://a.example/x~"),
            // The count includes the characters inside an earlier address: its underscore makes the second one plain.
            Row("https://a.b/_ https://a.example/x_", 0, 13, "https://a.b/_"),
        )
    }

    @Test
    fun balancedClosers() {
        one(
            Row("https://en.wikipedia.org/wiki/X_(Y)", 0, 35, "https://en.wikipedia.org/wiki/X_(Y)"),
            Row("(see https://a.b)", 5, 16, "https://a.b"),
            Row("https://a.b/x_(y)).", 0, 17, "https://a.b/x_(y)"),
            Row("[https://a.b]", 1, 12, "https://a.b"),
            Row("{https://a.b}", 1, 12, "https://a.b"),
            // A5 repeats: punctuation inside a closer or inside a closing delimiter is left out too.
            Row("(see https://a.example/x.)", 5, 24, "https://a.example/x"),
            Row("*https://a.example/x.*", 1, 20, "https://a.example/x"),
        )
        // Balanced braces stay in the label, and the target is refused for them.
        none("https://a.b/{x}")
    }

    @Test
    fun boundaries() {
        // Any other character before the start means no match (A2).
        none("xhttps://a.b", "a@www.b.cd", "URL:https://a.b")
        one(
            Row("(https://a.b)", 1, 12, "https://a.b"),
            Row("\"https://a.b\"", 1, 12, "https://a.b"),
            Row("\u201ehttps://a.b\u201d", 1, 12, "https://a.b"),
            Row("*https://a.b*", 1, 12, "https://a.b"),
            // U+00A0 before the address.
            Row("a\u00a0https://a.b", 2, 13, "https://a.b"),
        )
        // Every opening and every white space after a word lets the address start; every other character keeps it plain.
        one(*(openings + whitespace).map { Row("x${it}https://a.b", 2, 13, "https://a.b") }.toTypedArray())
        none(*others.map { "x${it}https://a.b" }.toTypedArray())
        for (c in openings + whitespace) assertTrue(named(c), isBareLinkBoundary(c))
        for (c in others) assertFalse(named(c), isBareLinkBoundary(c))
    }

    @Test
    fun eachTerminatorEndsTheToken() {
        // G10: what follows the terminator is no part of the address.
        one(
            Row("https://a.b x", 0, 11, "https://a.b"),
            Row("https://a.b\u00a0x", 0, 11, "https://a.b"),
            Row("https://a.b\u0001x", 0, 11, "https://a.b"),
            Row("https://a.b<x", 0, 11, "https://a.b"),
            Row("https://a.b>x", 0, 11, "https://a.b"),
            Row("https://a.b\"x", 0, 11, "https://a.b"),
            Row("https://a.b`x", 0, 11, "https://a.b"),
            Row("<https://a.b>", 1, 12, "https://a.b"),
        )
        for (c in terminators) assertTrue(named(c), isBareLinkTerminator(c))
        for (c in kept) assertFalse(named(c), isBareLinkTerminator(c))
    }

    @Test
    fun openStartAndEnd() {
        assertEquals(emptyList<BareLink>(), bareLinks("https://a.b", openStart = false))
        assertEquals(emptyList<BareLink>(), bareLinks("https://a.b", openEnd = false))
        val before = "https://a.b x"
        assertEquals(listOf(BareLink(0, 11, "https://a.b")), bareLinks(before, openEnd = false))
        assertEquals("https://a.b", before.substring(0, 11))
        // Only position 0 is closed by openStart; a token that reaches the text end untrimmed is refused by openEnd.
        val after = "see https://a.b"
        assertEquals(listOf(BareLink(4, 15, "https://a.b")), bareLinks(after, openStart = false))
        assertEquals("https://a.b", after.substring(4, 15))
        assertEquals(emptyList<BareLink>(), bareLinks("https://a.b.", openEnd = false))
    }

    @Test
    fun refusedStartKeepsItsTokenPlain() {
        // A start that A2 or A3 refuses claims its token up to the next terminator: an opening inside it starts nothing.
        val refused = listOf(
            "xhttps://a.b/(www.c.de" to true,
            "URL:https://a.example/?u='https://b.example" to true,
            "https://a.b/(www.c.de" to false, // refused by openStart
        )
        val linked = refused.filter { (text, openStart) -> bareLinks(text, openStart = openStart).isNotEmpty() }
        assertEquals(emptyList<Pair<String, Boolean>>(), linked)
        one(
            // Only an A1 start claims a token: an opening in ordinary text still counts.
            Row("x(www.c.de", 2, 10, "https://www.c.de", label = "www.c.de"),
            // The pass goes on at the terminator.
            Row("xhttps://a.b/(www.c.de www.example.com", 23, 38, "https://www.example.com", label = "www.example.com"),
        )
        // The delimiters of a refused token are counted too (A30).
        none("xhttps://a.b/_ https://a.example/x_")
    }

    @Test
    fun refusedSchemesAndHosts() {
        // A1: only the three starts. A9: a scheme address must pass safeUrl, so a raw Unicode host is refused.
        none(
            "ftp://a.b", "file:///x", "javascript:alert(1)", "mailto:a@b.c", "intent://a.b/x", "data:text/plain,x", "//a.b",
            "example.com", "https://", "https://:80/", "a@b.c", "https://zażółć.pl",
            // An older java.net.URI throws NumberFormatException on these; they are plain either way.
            "https://[::99999999999.1.1.1]", "https://[1:99999999999.1]",
        )
        one(
            Row("https://xn--e1afmkfd.xn--p1ai/", 0, 30, "https://xn--e1afmkfd.xn--p1ai/"),
            Row("https://pl.wikipedia.org/wiki/Łódź", 0, 34, "https://pl.wikipedia.org/wiki/Łódź"),
        )
    }

    @Test
    fun capIsExact() {
        assertEquals(2048, BARE_LINK_MAX_CHARS)
        val atCap = "https://a.example/" + "p".repeat(2_030)
        val over = atCap + "p"
        assertEquals(2_048, atCap.length)
        assertEquals(2_049, over.length)
        // The cap is on the label: a www target is 8 units longer.
        val www = "www.example.com/" + "p".repeat(2_032)
        assertEquals(2_048, www.length)
        // 2,048 links; so does 2,048 and a full stop, which is left out.
        one(Row(atCap, 0, 2_048, atCap), Row("$atCap.", 0, 2_048, atCap), Row(www, 0, 2_048, "https://$www", label = www))
        // 2,049 links nothing, never a prefix; 2,049 and a full stop neither.
        none(over, "$over.", www + "p")
    }

    @Test
    fun longNonMatchIsLinear() {
        // Each character is read a constant number of times (A10), so these end at once. No time is asserted.
        val letters = "h".repeat(200_000)
        val almost = "https:/".repeat(28_572).take(200_000)
        val overCap = "https://" + "h".repeat(100_000 - "https://".length)
        assertEquals(200_000, almost.length)
        assertEquals(100_000, overCap.length)
        none(letters, almost, overCap)
        // One token of 100,000 characters that trims down to an address: its label is the trimmed one.
        one(Row("https://a.b" + ".".repeat(100_000 - "https://a.b".length), 0, 11, "https://a.b"))
    }

    @Test
    fun twoLinksOrdered() {
        val text = "https://a.b and www.c.de"
        assertEquals(listOf(BareLink(0, 11, "https://a.b"), BareLink(16, 24, "https://www.c.de")), bareLinks(text))
        assertEquals("https://a.b", text.substring(0, 11))
        assertEquals("www.c.de", text.substring(16, 24))
        // Never overlapping and never a shorter form: a refused token is left whole, and the pass goes on at its end.
        one(Row("https://(www.c.de www.example.com", 18, 33, "https://www.example.com", label = "www.example.com"))
        none("https://(www.c.de")
    }
}
