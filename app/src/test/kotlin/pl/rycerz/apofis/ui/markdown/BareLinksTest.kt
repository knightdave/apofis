package pl.rycerz.apofis.ui.markdown

import org.junit.Assert.assertEquals
import org.junit.Test

/** The bare-address search on its own: the label shown and the address a tap opens. */
class BareLinksTest {
    private fun found(text: String) = bareLinks(text).map { text.substring(it.start, it.end) to it.url }

    @Test
    fun whatATapOpensIsWhatTheLabelShows() {
        val wiki = "https://en.wikipedia.org/wiki/X_(Y)"
        val cases = mapOf(
            "see https://a.b/x now" to "https://a.b/x",
            "HTTPS://A.B" to "HTTPS://A.B",
            "go www.example.com/x." to "www.example.com/x",
            "(see $wiki)." to wiki,
            "[https://a.b/x]," to "https://a.b/x",
            "\u201chttps://a.b\u201d" to "https://a.b",
            "**https://a.b** x" to "https://a.b",
            "url=https://a.b/?q=1&u=https://c.d" to "https://a.b/?q=1&u=https://c.d",
            "https://a.b\u00a0end" to "https://a.b",
            "www.a.example:8080/x" to "www.a.example:8080/x",
        )
        for ((text, label) in cases) {
            val url = when {
                label.startsWith("www.") -> "https://$label"
                else -> label.replaceFirst("HTTPS", "https")
            }
            assertEquals(text, listOf(label to url), found(text))
        }
        assertEquals(2, found("https://a.b and www.c.de").size)
    }

    @Test
    fun noOtherSchemeAndNoAddressThatLooksLikeAnotherOne() {
        for (text in listOf(
            "ftp://a.b", "file:///x", "javascript:alert(1)", "intent://a.b/x", "data:text/plain,x", "a@b.c", "example.com",
            "xhttps://a.b", "URL:https://a.b", "https://", "www.a", "www.${"a.".repeat(5_000)}de",
            // a shown host that is only the user name of another one
            "www.example.com:80@other.example/x", "www.example.com@other.example",
        )) {
            assertEquals(text.take(60), emptyList<Pair<String, String>>(), found(text))
        }
    }

    @Test
    fun aLongRunOfPunctuationAfterAnAddressIsDroppedAtOnce() {
        assertEquals(listOf("https://a.b" to "https://a.b"), found("https://a.b" + ").".repeat(100_000)))
    }
}
