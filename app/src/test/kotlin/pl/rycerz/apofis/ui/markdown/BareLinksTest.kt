package pl.rycerz.apofis.ui.markdown

import org.junit.Assert.assertEquals
import org.junit.Test

/** The bare-address recognizer on its own: the label shown and the address a tap opens. */
class BareLinksTest {
    private fun found(text: String) = bareLinks(text).map { text.substring(it.start, it.end) to it.url }

    @Test
    fun anAddressIsFoundWithoutThePunctuationAroundIt() {
        val wiki = "https://en.wikipedia.org/wiki/X_(Y)"
        val cases = mapOf(
            "see https://a.b/x now" to ("https://a.b/x" to "https://a.b/x"),
            "HTTPS://A.B" to ("HTTPS://A.B" to "https://A.B"),
            "go www.example.com/x." to ("www.example.com/x" to "https://www.example.com/x"),
            "(see $wiki)." to (wiki to wiki),
            "**https://a.b** x" to ("https://a.b" to "https://a.b"),
        )
        for ((text, link) in cases) assertEquals(text, listOf(link), found(text))
        assertEquals(2, found("https://a.b and www.c.de").size)
    }

    @Test
    fun noOtherSchemeAndNoAddressThatLooksLikeAnotherOne() {
        for (text in listOf(
            "ftp://a.b", "file:///x", "javascript:alert(1)", "intent://a.b/x", "data:text/plain,x", "a@b.c", "example.com",
            "xhttps://a.b", "URL:https://a.b",
            // a shown host that is only the user name of another one
            "www.example.com:80@other.example/x",
        )) {
            assertEquals(text, emptyList<Pair<String, String>>(), found(text))
        }
    }

    @Test
    fun anOverlongAddressIsNeverCutToAShorterOne() {
        val atCap = "https://a.example/" + "p".repeat(BARE_LINK_MAX_CHARS - 18)
        assertEquals(listOf(atCap to atCap), found(atCap))
        assertEquals(emptyList<Pair<String, String>>(), found(atCap + "p"))
    }
}
