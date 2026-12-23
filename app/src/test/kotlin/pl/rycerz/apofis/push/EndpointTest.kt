package pl.rycerz.apofis.push

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The shared vectors of the hook script, read as Task 1 wrote them; the app must give the same verdicts and reasons. */
class EndpointTest {
    private val vectors = Json.parseToJsonElement(File("../server/apofis-push/vectors.json").readText()).jsonObject
    private val release = setOf(NTFY_ORIGIN)

    @Test
    fun releaseVerdicts() {
        assertEquals(NTFY_ORIGIN, vectors.getValue("origin").jsonPrimitive.content)
        vectors.getValue("valid").jsonArray.map { it.jsonPrimitive.content }.forEachIndexed { i, v ->
            assertTrue("valid $i", validateEndpoint(v, release, null) == v) // compared, never printed
        }
        vectors.getValue("negatives").jsonArray.forEachIndexed { i, n ->
            val url = n.jsonObject.getValue("url").jsonPrimitive.content
            val got = checkEndpoint(url, release, null)
            assertTrue("negative $i", got.url == null)
            assertEquals("negative $i", n.jsonObject.getValue("reason").jsonPrimitive.content, got.reason)
        }
        val tooLong = vectors.getValue("tooLong").jsonObject
        val prefix = tooLong.getValue("prefix").jsonPrimitive.content
        val length = tooLong.getValue("length").jsonPrimitive.int
        val url = prefix + tooLong.getValue("pad").jsonPrimitive.content.repeat(length - prefix.length)
        assertEquals(length, url.length)
        assertEquals(EndpointCheck(null, tooLong.getValue("reason").jsonPrimitive.content), checkEndpoint(url, release, null))
    }
}
