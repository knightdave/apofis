package pl.rycerz.apofis.api

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class SseReaderTest {
    private lateinit var server: MockWebServer
    private lateinit var api: HermesApi

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        api = HermesApi(server.url("/").toString(), "k")
    }

    @After
    fun tearDown() = server.close()

    private suspend fun read(text: String) = SseReader.events(Buffer().writeUtf8(text)).toList()

    private fun sse(body: String) = server.enqueue(MockResponse.Builder().addHeader("Content-Type", "text/event-stream").body(body).build())

    @Test
    fun aRunsEventsAreRead() = runTest {
        val events = read(fixture("events_tool_run.sse"))
        assertEquals(RunEvent.ToolStarted(0, "call_bcfa62f8a89f42adb149a971df2bb7cf", "terminal", "sleep 20 + 1 command", 1795131287.0361226), events.first())
        assertEquals("\n\nThe command completed successfully: apofis-marker.", events.filterIsInstance<RunEvent.MessageDelta>().joinToString("") { it.delta })
        assertEquals(RunEvent.Terminal(12, "completed", "The command completed successfully: apofis-marker."), events.last())
        assertEquals(2, read(fixture("events_steer.sse")).count { it is RunEvent.Steered })
        assertEquals(RunEvent.Terminal(2, "cancelled", null), read(fixture("events_stop.sse")).last())
    }

    @Test
    fun commentsAndUnknownOrBrokenEventsDoNotStopTheStream() = runTest {
        val text = """
            |: keepalive
            |
            |id: 5
            |data: {"event": "future.thing",
            |data:  "run_id": "r", "seq": 5}
            |
            |data: {"event": "replay.truncated", "run_id": "r", "oldest_retained_seq": 40, "requested_seq": 2}
            |
            |data: not json
            |
            |id: 42
            |data: {"event": "approval.request", "run_id": "r", "kind": "approval", "prompt_id": "p", "execution_generation": 1, "seq": 42}
            |
            |id: 44
            |data: {"event": "run.failed", "run_id": "r", "error": "boom", "seq": 44}
            |
            |: stream closed
            |
        """.trimMargin()
        assertEquals(
            listOf(RunEvent.Other(5, "future.thing"), RunEvent.Truncated(-1, 40), RunEvent.ApprovalRequested(42), RunEvent.Terminal(44, "failed", null)),
            read(text),
        )
    }

    @Test
    fun aDroppedStreamIsResumedAfterTheLastEvent() = runTest {
        sse(fixture("events_tool_run.sse").substringBefore("id: 3\n"))
        sse(": open\n\n")
        assertEquals(listOf(0L, 1L, 2L), api.runEvents("run_1", null).toList().map { it.seq })
        api.runEvents("run_1", 2).toList()
        assertNull(server.takeRequest().headers["Last-Event-ID"])
        assertEquals("2", server.takeRequest().headers["Last-Event-ID"])
    }

    @Test
    fun anAnswerThatIsNoStreamIsAnError() = runTest {
        server.enqueue(MockResponse.Builder().addHeader("Content-Type", "text/html").body("<html>login</html>").build())
        server.enqueue(MockResponse.Builder().code(404).body(fixture("error_404_run.json")).build())
        assertEquals(ApiError.Protocol, runCatching { api.runEvents("run_1", null).toList() }.exceptionOrNull())
        assertEquals(ApiError.NotFound, runCatching { api.runEvents("run_1", null).toList() }.exceptionOrNull())
    }
}
