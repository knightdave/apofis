package pl.rycerz.apofis.api

import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import pl.rycerz.apofis.images.ImageFormat
import pl.rycerz.apofis.images.REPLY_FORMATS
import pl.rycerz.apofis.media.APP_PROTOCOL
import pl.rycerz.apofis.media.AddonLimits
import pl.rycerz.apofis.media.AddonStatus
import pl.rycerz.apofis.media.ServerSpeech

class HermesApiMediaTest {
    private lateinit var server: MockWebServer
    private lateinit var api: HermesApi

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        api = HermesApi(server.url("/").toString(), "secret-key")
    }

    @After
    fun tearDown() = server.close()

    private fun respond(code: Int, body: String, type: String = "application/json") =
        server.enqueue(MockResponse.Builder().code(code).body(body).addHeader("Content-Type", type).build())

    private fun picture(bytes: ByteArray, type: String, chunked: Boolean = false) {
        val builder = MockResponse.Builder().addHeader("Content-Type", type)
        if (chunked) builder.chunkedBody(Buffer().write(bytes), 16) else builder.body(Buffer().write(bytes))
        server.enqueue(builder.build())
    }

    private fun taken() = server.takeRequest(10, TimeUnit.SECONDS)!!

    private fun pingBody(protocol: Int = APP_PROTOCOL, ready: Boolean = true, maxBytes: Long = 10485760) =
        """{"name":"apofis-media","protocol":$protocol,"ready":$ready,"max_bytes":$maxBytes,"types":["png","jpg","bmp"]}"""

    private suspend fun fileError(): ApiError {
        try {
            api.mediaFile(PATH, small)
        } catch (e: ApiError) {
            return e
        }
        fail("expected an ApiError")
        throw AssertionError()
    }

    @Test
    fun aReadyAddonGivesItsLimitsWithinTheAppsOwn() = runTest {
        respond(200, pingBody(maxBytes = 52428800))
        val ping = HermesApi(server.url("/prefix/").toString(), "secret-key").mediaPing()
        assertEquals(AddonStatus.READY to AddonLimits(10485760, setOf(ImageFormat.PNG, ImageFormat.JPEG)), ping.status to ping.limits)
        val request = taken()
        assertEquals("GET /prefix/apofis-media/v1/ping", "${request.method} ${request.target}")
        assertEquals("Bearer secret-key", request.headers["Authorization"])
    }

    @Test
    fun theAddonsStateIsToldFromItsAnswer() = runTest {
        val answers = listOf(
            Triple(404, "404: Not Found", AddonStatus.NEEDED),
            Triple(200, pingBody(protocol = APP_PROTOCOL + 1), AddonStatus.APP_OLD),
            Triple(200, """{"name":"apofis-media","protocol":${APP_PROTOCOL + 1},"types":{"png":1}}""", AddonStatus.APP_OLD),
            Triple(200, pingBody(protocol = 0), AddonStatus.NOT_READY),
            Triple(200, pingBody(ready = false), AddonStatus.NOT_READY),
            Triple(200, pingBody().replace("apofis-media", "other"), AddonStatus.ERROR),
            Triple(200, "<html>login</html>", AddonStatus.ERROR),
            Triple(401, fixture("error_401.json"), AddonStatus.ERROR),
        )
        for ((code, body, expected) in answers) {
            respond(code, body)
            assertEquals("$code $body", expected to null, api.mediaPing().let { it.status to it.limits })
        }
    }

    @Test
    fun thePingTellsWhatTheServerDoesWithSpeech() = runTest {
        val with = { more: String -> pingBody().dropLast(1) + ",$more}" }
        for ((code, body, expected) in listOf(
            Triple(200, with(""""speech":true,"voice":false"""), ServerSpeech.READY to ServerSpeech.OFF),
            Triple(200, with(""""speech":false,"voice":true"""), ServerSpeech.OFF to ServerSpeech.READY),
            Triple(200, with(""""speech":true"""), ServerSpeech.READY to ServerSpeech.ADDON_OLD), // from before it read aloud
            Triple(200, pingBody(), ServerSpeech.ADDON_OLD to ServerSpeech.ADDON_OLD),
            Triple(200, pingBody(ready = false), ServerSpeech.NOT_WORKING to ServerSpeech.NOT_WORKING),
            Triple(404, "404: Not Found", ServerSpeech.ADDON_NEEDED to ServerSpeech.ADDON_NEEDED),
            Triple(500, "", null to null), // no answer about it
        )) {
            respond(code, body)
            assertEquals("$code $body", expected, api.mediaPing().let { it.speech to it.voice })
        }
    }

    @Test
    fun aRecordingIsSentAsItIsAndAnsweredWithItsWords() = runTest {
        val recording = File.createTempFile("speech", ".ogg").apply {
            writeText("OggS")
            deleteOnExit()
        }
        respond(200, """{"text":"Usu\u0144 to."}""")
        assertEquals("Usuń to.", api.transcribe(recording))
        val request = taken()
        assertEquals("POST /apofis-media/v1/transcribe audio/ogg OggS", "${request.method} ${request.target} ${request.headers["Content-Type"]} ${request.body!!.utf8()}")
        for ((code, body, expected) in listOf(
            Triple(404, "404: Not Found", ApiError.NotFound),
            Triple(501, """{"error":{"code":"speech_off"}}""", ApiError.Http(501, "speech_off")),
            Triple(200, "<html>login</html>", ApiError.Protocol),
        )) {
            respond(code, body)
            assertEquals(expected, runCatching { api.transcribe(recording) }.exceptionOrNull())
        }
    }

    @Test
    fun aTextIsAnsweredWithItsSound() = runTest {
        val sound = File.createTempFile("voice", "").apply { deleteOnExit() }
        respond(200, "ID3 sound")
        api.speak("Usuń \"to\".", sound)
        assertEquals("ID3 sound", sound.readText())
        val request = taken()
        assertEquals("""POST /apofis-media/v1/speak {"text":"Usuń \"to\"."}""", "${request.method} ${request.target} ${request.body!!.utf8()}")
        respond(502, """{"error":{"code":"voice_failed"}}""")
        assertEquals(ApiError.Http(502, "voice_failed"), runCatching { api.speak("a", sound) }.exceptionOrNull())
        respond(404, "404: Not Found")
        assertEquals(ApiError.NotFound, runCatching { api.speak("a", sound) }.exceptionOrNull())
    }

    @Test
    fun aPictureIsFetchedByItsPath() = runTest {
        picture(PNG, "image/png")
        val file = api.mediaFile(PATH, small)
        assertArrayEquals(PNG, file.bytes)
        assertEquals(ImageFormat.PNG, file.format)
        val request = taken()
        assertEquals("POST /apofis-media/v1/file", "${request.method} ${request.target}")
        assertEquals("Bearer secret-key", request.headers["Authorization"])
        assertEquals("""{"path":"$PATH"}""", request.body!!.utf8())
    }

    @Test
    fun aPictureOverTheSizeLimitIsRefused() = runTest {
        val atCap = PNG + ByteArray(64 - PNG.size)
        picture(atCap, "image/png", chunked = true)
        assertArrayEquals(atCap, api.mediaFile(PATH, small).bytes)
        picture(atCap + 0, "image/png")
        assertEquals(ApiError.Http(413, null), fileError())
        picture(atCap + 0, "image/png", chunked = true)
        assertEquals(ApiError.Http(413, null), fileError())
    }

    @Test
    fun onlyWhatItSaysItIsCountsAsAPicture() = runTest {
        picture(PNG, "image/jpeg")
        picture(PNG, "text/plain")
        picture("hello, not a picture".encodeToByteArray(), "image/png")
        repeat(3) { assertEquals("case $it", ApiError.Protocol, fileError()) }
    }

    @Test
    fun aRefusedPictureKeepsTheServersReason() = runTest {
        respond(404, """{"error":{"code":"file_unavailable"}}""")
        assertEquals(ApiError.Http(404, "file_unavailable"), fileError())
        respond(415, """{"error":{"code":"not_a_picture"}}""")
        assertEquals(ApiError.Http(415, "not_a_picture"), fileError())
        respond(401, fixture("error_401.json"))
        assertEquals(ApiError.Unauthorized, fileError())
        server.enqueue(MockResponse.Builder().addHeader("Content-Type", "image/png").body(Buffer().write(PNG)).onResponseBody(SocketEffect.CloseSocket()).build())
        assertEquals("Network", fileError().javaClass.simpleName)
    }

    private companion object {
        const val PATH = "/srv/out/chart.png"
        val small = AddonLimits(64, REPLY_FORMATS)
        val PNG = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + "data".encodeToByteArray()
    }
}
