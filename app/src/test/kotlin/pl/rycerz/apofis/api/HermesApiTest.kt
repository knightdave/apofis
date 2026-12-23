package pl.rycerz.apofis.api

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import okhttp3.OkHttpClient
import okio.ByteString.Companion.encodeUtf8
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class HermesApiTest {
    private lateinit var server: MockWebServer
    private lateinit var api: HermesApi
    private val key = "k3y_secret_value"

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        api = HermesApi(server.url("/").toString(), key)
    }

    @After
    fun tearDown() = server.close()

    private fun respond(code: Int, body: String = "", vararg headers: Pair<String, String>) {
        val builder = MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json")
        headers.forEach { (k, v) -> builder.addHeader(k, v) }
        server.enqueue(builder.build())
    }

    private fun serve(name: String, code: Int = 200) = respond(code, fixture(name))

    private fun taken() = server.takeRequest(10, TimeUnit.SECONDS)!!

    private suspend fun errorOf(block: suspend () -> Unit): ApiError? = try {
        block()
        null
    } catch (e: ApiError) {
        e
    }

    @Test
    fun requestsGoUnderTheBaseAddressWithTheKey() = runTest {
        serve("sessions_list.json")
        HermesApi(server.url("/p/work").toString(), key).listSessions()
        val request = taken()
        assertEquals("/p/work/api/sessions?limit=200&offset=0", request.target)
        assertEquals("Bearer $key", request.headers["Authorization"])
    }

    @Test
    fun chatsAndMessagesAreRead() = runTest {
        serve("sessions_list.json")
        val chats = api.listSessions()
        assertTrue(chats.data.isNotEmpty() && chats.data[0].pinned)
        assertEquals(1795134090.0827117, chats.data[0].lastActive!!, 0.0)
        serve("session_get_archived.json")
        assertTrue(api.getSession("x").archived)

        serve("messages_tool_run.json")
        val page = api.messages("x")
        assertEquals(7, page.messages.size)
        assertEquals("terminal", page.messages[2].toolName)
        assertEquals("call_bcfa62f8a89f42adb149a971df2bb7cf", page.messages[2].toolCallId)
        assertTrue(page.messages[1].toolCallsJson!!.contains("call_bcfa62f8a89f42adb149a971df2bb7cf"))
        assertEquals("", page.messages[4].content) // content null
        serve("messages_after_stop.json")
        assertTrue(api.messages("x").messages.any { !it.reasoning.isNullOrEmpty() })
    }

    @Test
    fun runsAreStartedAndFollowed() = runTest {
        serve("run_start.json", 202)
        assertEquals(RunStart("run_ef57074dc1694db39e37045230b1425c"), api.startRun("{}", "k"))
        serve("run_start_replayed.json", 202)
        assertEquals(RunStart("run_ef57074dc1694db39e37045230b1425c"), api.startRun("{}", "k"))
        serve("run_status_running.json")
        assertEquals(1L, api.runStatus("r").executionGeneration)
        serve("run_status_completed.json")
        val done = api.runStatus("r")
        assertEquals("completed", done.status)
    }

    @Test
    fun aRunIsSentWithItsIdempotencyKeyAndTheBodyUnchanged() = runTest {
        serve("run_start.json", 202)
        val body = "{ \"session_id\" :\"apofis-1\",\n\t\"input\":   \"caf\u00e9 \\\"hi\\\"\" }  "
        api.startRun(body, "idem-123")
        val request = taken()
        assertEquals("POST /v1/runs", "${request.method} ${request.url.encodedPath}")
        assertEquals("idem-123", request.headers["Idempotency-Key"])
        assertEquals(body.encodeUtf8(), request.body)
    }

    @Test
    fun aChatIsCreatedOnceAndADeletedIdIsRefused() = runTest {
        serve("session_create.json", 201)
        assertEquals("apofis-probe 489a6b04aeee sessions-a f83c52", api.createSession("apofis-1", "Hello")!!.title)
        serve("session_exists_409.json", 409)
        assertNull(api.createSession("apofis-1", "Hello"))
        serve("session_recreate_deleted_409.json", 409)
        assertEquals(ApiError.Conflict("session_deleted"), errorOf { api.createSession("apofis-1", null) })
        assertEquals("""{"id":"apofis-1","title":"Hello"}""", taken().body!!.utf8())
    }

    @Test
    fun eachKindOfRefusalHasItsError() = runTest {
        val answers = listOf(
            Triple(401, fixture("error_401_wrong_key.json"), ApiError.Unauthorized),
            Triple(404, fixture("error_404_run.json"), ApiError.NotFound),
            Triple(409, fixture("run_foreign_source.json"), ApiError.Conflict("permission_denied")),
            Triple(400, fixture("session_patch_unsupported_400.json"), ApiError.Http(400, "unsupported_session_field")),
            Triple(500, "<html>oops</html>", ApiError.Http(500, null)),
            Triple(200, "<html>login</html>", ApiError.Protocol),
            Triple(200, """{"object":"hermes.run"}""", ApiError.Protocol),
        )
        for ((code, body, expected) in answers) {
            respond(code, body)
            assertEquals("$code $body", expected, errorOf { api.runStatus("r") })
        }
        respond(503, "", "Retry-After" to "7")
        assertEquals(ApiError.Unavailable, errorOf { api.runStatus("r") })
        repeat(3) { server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()) }
        assertTrue(errorOf { api.runStatus("r") } is ApiError.Network)
    }

    /** The server closes the connection while a too large body is still arriving: the status alone must do. */
    @Test
    fun aRefusedKeyIsSaidUntilAnAnswerSucceeds() = runTest {
        assertFalse(api.keyRefused.value)
        serve("error_401.json", 401)
        errorOf { api.capabilities() }
        assertTrue(api.keyRefused.value)
        respond(500)
        errorOf { api.capabilities() } // another failure says nothing about the key
        assertTrue(api.keyRefused.value)
        serve("capabilities.json")
        api.capabilities()
        assertFalse(api.keyRefused.value)
    }

    @Test
    fun aTooLargeSendIsKnownWithoutTheAnswersBody() = runTest {
        server.enqueue(MockResponse.Builder().code(413).body("""{"error":{"code":"body_too_large"}}""").onResponseBody(SocketEffect.CloseSocket()).build())
        assertEquals(ApiError.Http(413, null), errorOf { api.startRun("{}", "k") })
    }

    @Test
    fun theKeyIsNeverInAnError() = runTest {
        val reflected = """{"error":{"message":"bad key $key","code":"$key"}}"""
        val failing = OkHttpClient.Builder().addInterceptor { throw java.io.IOException("connect to $key failed") }.build()
        val errors = listOf(409, 400, 200).map { code ->
            respond(code, reflected)
            errorOf { api.runStatus("r") }!!
        } + errorOf { HermesApi("http://h:8642", key, failing).runStatus("r") }!!
        for (e in errors) assertFalse(e.toString(), key in "$e ${e.message}")
    }

    @Test
    fun aRedirectIsNotFollowed() = runTest {
        MockWebServer().use { other ->
            other.start()
            respond(307, "", "Location" to other.url("/v1/runs").toString())
            assertEquals(ApiError.Http(307, null), errorOf { api.startRun("""{"input":"private"}""", "idem") })
            assertEquals(0, other.requestCount)
        }
    }

    @Test
    fun anIdCannotChangeWhatIsAddressed() = runTest {
        for (bad in listOf("a/b", "..", "")) {
            assertThrows(bad, IllegalArgumentException::class.java) { runBlocking { api.deleteSession(bad) } }
            assertThrows(bad, IllegalArgumentException::class.java) { runBlocking { api.runEvents(bad, null).toList() } }
        }
        assertEquals(0, server.requestCount)
        serve("session_get_archived.json")
        api.getSession("a b?#%")
        assertEquals("/api/sessions/a%20b%3F%23%25", taken().target)
    }

    @Test
    fun aChatCountsAsDeletedOnlyWhenTheServerSaysSo() = runTest {
        val gone = """{"object":"hermes.session.deleted","id":"s","deleted":true}"""
        respond(200, gone)
        api.deleteSession("s")
        assertEquals("DELETE /api/sessions/s", taken().let { "${it.method} ${it.target}" })
        respond(404, """{"error":{"code":"session_not_found"}}""")
        api.deleteSession("s")

        val notGone = listOf(
            Triple(200, gone.replace("\"s\"", "\"other\""), ApiError.Protocol),
            Triple(200, gone.replace("true", "false"), ApiError.Protocol),
            Triple(200, "<html>login</html>", ApiError.Protocol),
            Triple(404, "<html>not here</html>", ApiError.Http(404, null)), // a proxy's 404
            Triple(409, """{"error":{"code":"session_active_turn"}}""", ApiError.Conflict("session_active_turn")),
        )
        for ((code, body, expected) in notGone) {
            respond(code, body)
            assertEquals(body, expected, errorOf { api.deleteSession("s") })
        }
    }

    @Test
    fun answersToARunAreSentAsTheServerExpects() = runTest {
        serve("session_patch.json")
        respond(200, """{"run_id":"r1","status":"resolved","prompt_id":"p1"}""")
        respond(200, """{"run_id":"r1","status":"already_resolved","prompt_id":"p2"}""")
        repeat(3) { respond(200, "{}") }
        api.patchSession("a b", pinned = true)
        assertEquals(ControlResult.RESOLVED, api.approve("r1", "p1", 3, ApprovalChoice.SESSION))
        assertEquals(ControlResult.ALREADY_RESOLVED, api.clarify("r1", "p2", 3, "blue"))
        api.resolveUnknown("r1", "adm", 4)
        api.steer("r1", "more")
        api.stop("r1")

        fun next() = taken().let { "${it.method} ${it.target} ${it.body?.utf8().orEmpty()}" }
        assertEquals("""PATCH /api/sessions/a%20b {"pinned":true}""", next())
        assertEquals("""POST /v1/runs/r1/approval {"request_id":"p1","execution_generation":3,"choice":"session"}""", next())
        assertEquals("""POST /v1/runs/r1/clarify {"request_id":"p2","execution_generation":3,"answer":"blue"}""", next())
        assertEquals("""POST /v1/runs/r1/resolve-unknown {"admission_id":"adm","execution_generation":4}""", next())
        assertEquals("""POST /v1/runs/r1/steer {"text":"more"}""", next())
        assertEquals("POST /v1/runs/r1/stop {}", next())
    }

    @Test
    fun anAnswerCountsOnlyWhenTheServerConfirmsThisPrompt() = runTest {
        for (body in listOf(
            "{}",
            """{"run_id":"r1","status":"weird","prompt_id":"p1"}""",
            """{"run_id":"r1","status":"resolved","prompt_id":"p2"}""",
            """{"run_id":"r2","status":"resolved","prompt_id":"p1"}""",
        )) {
            respond(200, body)
            assertEquals(body, ApiError.Protocol, errorOf { api.approve("r1", "p1", 3, ApprovalChoice.ONCE) })
        }
    }
}
