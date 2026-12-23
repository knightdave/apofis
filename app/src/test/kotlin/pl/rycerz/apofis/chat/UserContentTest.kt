package pl.rycerz.apofis.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class UserContentTest {
    private val a = "a".repeat(32)
    private val b = "0123456789abcdef".repeat(2)

    private fun hint(prefix: String) = "[Image attached at: /home/h/.hermes/cache/native-inputs/api_$prefix.jpg]"

    private fun plain(content: String) = UserContent(content, emptyList())

    @Test
    fun theServersPictureLinesBecomePicturesInOrder() {
        assertEquals(UserContent("look", listOf(a)), parseUserContent("look\n\n${hint(a)}\n[screenshot]"))
        assertEquals(UserContent("", listOf(a)), parseUserContent("\n\n${hint(a)}\n[screenshot detail=high]"))
        val mixed = "m\n\n[Image attached: https://example.org/x.png]\n${hint(b)}\n${hint(a)}\n[screenshot]\n[screenshot]\n[screenshot]"
        assertEquals(UserContent("m", listOf(null, b, a)), parseUserContent(mixed))
    }

    @Test
    fun textThatOnlyLooksLikeAPictureLineStaysText() {
        for (content in listOf(
            "hi\n\n[screenshot]",
            "x\n\n${hint(a)}",
            "x\n${hint(a)}\n[screenshot]",
            "x\n\n${hint(a)}\n[screenshot]\n[screenshot]",
            "x\n\n[Image attached at: /tmp/photo.jpg]\n[screenshot]",
            "before\n\n${hint(a)}\n[screenshot]\nafter",
            "t\n\n" + "${hint(a)}\n".repeat(11) + "[screenshot]\n".repeat(10) + "[screenshot]", // more than a message carries
            "[".repeat(200_000),
        )) {
            assertEquals(content.take(60), plain(content), parseUserContent(content))
        }
    }

    @Test
    fun aCaptionEndingLikeAPictureLineIsKept() {
        assertEquals(UserContent("caption\n[screenshot]", listOf(a)), parseUserContent("caption\n[screenshot]\n\n${hint(a)}\n[screenshot]"))
    }
}
