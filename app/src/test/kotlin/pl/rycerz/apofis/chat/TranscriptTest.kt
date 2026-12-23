package pl.rycerz.apofis.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.rycerz.apofis.api.HermesApi
import pl.rycerz.apofis.api.MessageDto
import pl.rycerz.apofis.api.MessagePage
import pl.rycerz.apofis.api.fixture

class TranscriptTest {
    private fun rows(name: String) = HermesApi.json.decodeFromString<MessagePage>(fixture(name)).messages

    private fun row(
        id: Long,
        role: String,
        content: String = "",
        displayKind: String? = null,
        toolCallsJson: String? = null,
        toolCallId: String? = null,
        reasoning: String? = null,
    ) = MessageDto(id, role, displayKind, content, reasoning, toolCallsJson, toolCallId, null, id.toDouble(), null)

    private fun call(id: String, args: String = """{\"command\":\"ls\"}""") =
        """[{"id":"$id","call_id":"$id","type":"function","function":{"name":"terminal","arguments":"$args"}}]"""

    private fun toolSteps(items: List<ChatItem>) = items.filterIsInstance<AssistantReply>().flatMap { it.steps }.filterIsInstance<ToolStep>()

    @Test
    fun toolRunFixture() {
        val items = buildTranscript(rows("messages_tool_run.json"))
        assertEquals(
            listOf(UserMessage::class, AssistantReply::class, UserMessage::class, AssistantReply::class),
            items.map { it::class },
        )
        // The first turn alone is [UserMessage, AssistantReply].
        val reply = items[1] as AssistantReply
        val step = reply.steps.single() as ToolStep
        assertEquals("terminal", step.name)
        assertEquals("call_bcfa62f8a89f42adb149a971df2bb7cf", step.callId)
        assertFalse(step.error)
        assertFalse(step.running)
        assertEquals("apofis-marker", step.result)
        assertEquals("command=sleep 20; echo apofis-marker, timeout=30", step.argsPreview)
        assertEquals("The command completed successfully: apofis-marker.", reply.text)
        assertEquals(listOf("u16393", "r16394", "u16398", "r16399"), items.map { it.key })
    }

    private val runHex = "3f9a".repeat(16)

    /** A user row as the server stores an image send made through its run API (observed live): the kind is not null. */
    private val runRow = "Look at this\n\n[Image attached at: /srv/hermes/cache/documents/native-inputs/$runHex/api_${runHex.take(32)}.jpg]\n[screenshot]"

    @Test
    fun aSentPictureShowsAsAPictureNotAsItsServerPath() {
        val unbound = buildTranscript(listOf(row(1, "user", runRow))).single() as UserMessage
        assertEquals(UserMessage("u1", "Look at this", false, 1.0, images = listOf(null), raw = runRow), unbound)
        val bound = buildTranscript(listOf(row(1, "user", runRow)), mapOf(1L to listOf(runHex))).single() as UserMessage
        assertEquals(listOf(runHex), bound.images)
    }

    @Test
    fun steerFixture() {
        val items = buildTranscript(rows("messages_steer.json"))
        assertEquals(
            listOf(UserMessage::class, AssistantReply::class, UserMessage::class, AssistantReply::class),
            items.map { it::class },
        )
        val steer = items[2] as UserMessage
        assertTrue(steer.steered)
        assertFalse(steer.text.contains("OUT-OF-BAND"))
        assertFalse(steer.text.contains("["))
        assertEquals("Probe steer one: also mention the word alpha.\nProbe steer two: also mention the word beta.", steer.text)
    }

    @Test
    fun aMalformedSteerWrapperIsKeptAsText() {
        val noClose = "[OUT-OF-BAND USER MESSAGE - x]\nhello"
        assertEquals(noClose, unwrapSteer(noClose))
        assertEquals("  a\r\n b ", unwrapSteer("[OUT-OF-BAND USER MESSAGE - x]\r\n  a\r\n b \r\n[/OUT-OF-BAND USER MESSAGE]"))
    }

    @Test
    fun hiddenRowsAreDroppedAndUnknownKindsAreNotices() {
        val items = buildTranscript(
            listOf(
                row(1, "user", "hi"),
                row(2, "assistant", "a"),
                row(3, "session_meta"),
                row(4, "assistant", "", displayKind = "hidden"),
                row(5, "assistant", "b"),
                row(7, "system", "Switched model", displayKind = "model_switch"),
            ),
        )
        assertEquals(listOf("u1", "r2", "n7"), items.map { it.key })
        assertEquals("a\n\nb", (items[1] as AssistantReply).text)
        assertEquals(Notice("n7", "model_switch", "Switched model"), items[2])
    }

    @Test
    fun aToolWithoutAResultIsRunningAndOneWithoutACallStillShows() {
        val items = buildTranscript(listOf(row(1, "assistant", toolCallsJson = call("c1")), row(2, "tool", "lost", toolCallId = "c9")))
        val (running, orphan) = toolSteps(items)
        assertTrue(running.running && running.result == null)
        assertEquals("command=ls", running.argsPreview)
        assertEquals(Triple("c9", "lost", false), Triple(orphan.callId, orphan.result, orphan.running))
    }

    private fun stepFor(result: String) =
        toolSteps(buildTranscript(listOf(row(1, "assistant", toolCallsJson = call("c1")), row(2, "tool", result, toolCallId = "c1")))).single()

    @Test
    fun aFailedToolIsToldFromASuccessfulOne() {
        for (result in listOf("""{"exit_code": 2}""", """{"error": "boom"}""", """{"error": true}""")) assertTrue(result, stepFor(result).error)
        for (result in listOf("""{"error": null}""", """{"error": ""}""", """{"exit_code": 0}""", """{"exit_code": "2"}""", "plain text")) {
            assertFalse(result, stepFor(result).error)
        }
        assertEquals("""{"output": 7}""", stepFor("""{"output": 7}""").result)
    }

    @Test
    fun aHugeResultIsCutAndItsFailureStillSeen() {
        val big = "x".repeat(3_000_000)
        val failed = stepFor("""{"output": "$big", "exit_code": 2}""")
        assertTrue(failed.error && failed.resultTruncated)
        assertEquals(TOOL_RESULT_DISPLAY_LIMIT, failed.result!!.length)
        assertTrue(stepFor("""{"output": "$big", "error": "boom"}""").error)
        assertFalse(stepFor("""{"meta": {"exit_code": 2}, "output": "$big", "exit_code": 0, "error": null}""").error)
    }

    @Test
    fun noticeBetweenCallAndResult() {
        val items = buildTranscript(
            listOf(
                row(1, "user", "hi"),
                row(2, "assistant", toolCallsJson = call("c1")),
                row(3, "system", "Switched model", displayKind = "model_switch"),
                row(4, "tool", """{"output": "ok", "exit_code": 0}""", toolCallId = "c1"),
                row(5, "assistant", "done"),
            ),
        )
        assertEquals(listOf("u1", "r2", "n3", "r5"), items.map { it.key })
        val step = (items[1] as AssistantReply).steps.single() as ToolStep
        assertFalse(step.running)
        assertEquals("ok", step.result)
        assertEquals("", (items[1] as AssistantReply).text)
        assertEquals(listOf(2L, 4L), (items[1] as AssistantReply).rowIds)
        assertEquals(AssistantReply("r5", emptyList(), "done", 5.0, rowIds = listOf(5L)), items[3])
    }

    @Test
    fun indentationOfTheTextIsKept() {
        val code = "    indented code\nline  \n"
        val items = buildTranscript(listOf(row(1, "user", "  hi\n"), row(2, "assistant", code), row(3, "assistant", "tail\n")))
        assertEquals("  hi\n", (items[0] as UserMessage).text)
        assertEquals("$code\n\ntail\n", (items[1] as AssistantReply).text)
    }

    @Test
    fun whatIsStoredOfAHugeToolResultShowsAsTheFullOne() {
        val big = "y".repeat(TOOL_RESULT_DISPLAY_LIMIT + 5)
        for (content in listOf("""{"output": "$big", "error": false, "exit_code": 2}""", """{"output": {"nested": "$big"}, "error": ""}""", "plain text $big")) {
            fun step(c: String) = toolSteps(buildTranscript(listOf(row(1, "assistant", toolCallsJson = call("c1")), row(2, "tool", c, toolCallId = "c1")))).single()
            assertTrue(storedToolResult(content).length <= TOOL_RESULT_DISPLAY_LIMIT + 32)
            assertEquals(content.take(40), step(content), step(storedToolResult(content)))
        }
    }

    @Test
    fun whatIsStoredOfHugeToolCallsShowsAsTheFullOnes() {
        val big = "z".repeat(TOOL_RESULT_DISPLAY_LIMIT + 5)
        val calls = """[{"id":"c1","type":"function","function":{"name":"write_file","arguments":"{\\"path\\":\\"/tmp/a\\",\\"content\\":\\"$big\\"}"}},""" +
            """{"call_id":"c2","name":"terminal","arguments":{"command":"ls"}}]"""
        fun steps(c: String?) = toolSteps(buildTranscript(listOf(row(1, "assistant", toolCallsJson = c))))
        assertEquals(steps(calls), steps(storedToolCalls(calls)))
    }

    @Test
    fun argumentsAreShownPrettyAndCutWhenHuge() {
        fun step(args: String) = toolSteps(buildTranscript(listOf(row(1, "assistant", toolCallsJson = call("c1", args))))).single()
        val short = step("""{\"command\":\"ls -la\",\"timeout\":30}""")
        assertEquals("{\n    \"command\": \"ls -la\",\n    \"timeout\": 30\n}", short.args)
        assertFalse(short.argsTruncated)
        val long = step("x".repeat(TOOL_RESULT_DISPLAY_LIMIT + 10))
        assertEquals(TOOL_RESULT_DISPLAY_LIMIT, long.args.length)
        assertTrue(long.argsTruncated)
    }
}
