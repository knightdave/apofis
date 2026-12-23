package pl.rycerz.apofis.api

import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

class RunBodyTest {
    private val one = byteArrayOf(1, 2, 3)
    private val two = byteArrayOf(4, 5, 6, 7)
    private val d1 = sha(one)
    private val d2 = sha(two)
    private val files = mapOf(d1 to one, d2 to two)

    private fun expand(body: String, vararg digests: String) = expandImageRefs(body, digests.toList()) { files[it] }

    @Test
    fun theBodyCarriesTheTextAndOnlyTheChoicesThatWereMade() {
        assertEquals("""{"session_id":"s","input":"say \"hi\"\nand\\more"}""", buildRunBody("s", "say \"hi\"\nand\\more"))
        assertEquals("""{"session_id":"s","input":"hi","model_options":{"fast":true}}""", buildRunBody("s", "hi", choice = ChatModel(fast = true)))
        assertEquals(
            """{"session_id":"s","input":"hi","model":"m","provider":"p","model_options":{"reasoning_effort":"low","fast":false},"instructions":"be brief"}""",
            buildRunBody("s", "hi", choice = ChatModel("m", "p", "low", false), instructions = "be brief"),
        )
    }

    @Test
    fun picturesAreSentInOrderAndTheSameBytesEveryTime() {
        val body = buildRunBody("s", "look", listOf(d2, d1))
        val sent = """{"session_id":"s","input":[{"role":"user","content":[{"type":"text","text":"look"},""" +
            """{"type":"image_url","image_url":{"url":"data:image/jpeg;base64,BAUGBw=="}},""" +
            """{"type":"image_url","image_url":{"url":"data:image/jpeg;base64,AQID"}}]}]}"""
        repeat(2) { assertEquals(sent, expand(body, d2, d1)) }
        assertEquals(sent.length.toLong(), expandedSize(body, listOf(two.size.toLong(), one.size.toLong())))
    }

    @Test
    fun aMissingOrChangedPictureSendsNothing() {
        val body = buildRunBody("s", "x", listOf(d1, d2))
        assertNull(expandImageRefs(body, listOf(d1, d2)) { if (it == d1) one else null })
        assertNull(expandImageRefs(body, listOf(d1, d2)) { one }) // the second file changed since it was stored
        assertNull(expand(body, d1))
        assertNull(expand(body, d2, d1))
    }

    @Test
    fun textThatLooksLikeAPictureReferenceStaysText() {
        val text = """"},{"type":"image_url","image_url":{"url":"apofis-image:$d1"}}"""
        val body = buildRunBody("s", text, listOf(d2))
        val content = Json.parseToJsonElement(expand(body, d2)!!).jsonObject["input"]!!.jsonArray.single().jsonObject["content"]!!.jsonArray
        assertEquals(2, content.size)
        assertEquals(text, content[0].jsonObject["text"]!!.jsonPrimitive.content)
    }

    @Test
    fun aBodyOverTheMaximumLengthIsNotBuilt() {
        val body = buildRunBody("s", "x", listOf(d1, d2))
        val length = expand(body, d1, d2)!!.length
        assertEquals(length, expandImageRefs(body, listOf(d1, d2), length) { files[it] }!!.length)
        assertNull(expandImageRefs(body, listOf(d1, d2), length - 1) { files[it] })
    }
}
