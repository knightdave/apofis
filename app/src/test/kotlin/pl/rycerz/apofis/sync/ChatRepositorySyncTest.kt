package pl.rycerz.apofis.sync

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import pl.rycerz.apofis.api.ApiError
import pl.rycerz.apofis.api.HermesApi
import pl.rycerz.apofis.api.HoldingQueue
import pl.rycerz.apofis.api.fixture
import pl.rycerz.apofis.chat.AssistantReply
import pl.rycerz.apofis.chat.ReplyOutcome
import pl.rycerz.apofis.chat.SendState
import pl.rycerz.apofis.chat.TOOL_RESULT_DISPLAY_LIMIT
import pl.rycerz.apofis.chat.ToolStep
import pl.rycerz.apofis.chat.UserMessage
import pl.rycerz.apofis.chat.buildTranscript
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.PendingSendEntity
import pl.rycerz.apofis.db.ReplyOutcomeEntity
import pl.rycerz.apofis.db.SessionEntity

@RunWith(RobolectricTestRunner::class)
class ChatRepositorySyncTest {
    private lateinit var server: MockWebServer
    private lateinit var db: AppDatabase
    private lateinit var repo: ChatRepository
    private val responses = HoldingQueue()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = responses
        server.start()
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = newRepo()
    }

    @After
    fun tearDown() {
        db.close()
        responses.closeAndVerify(server)
    }

    private fun respond(body: String, code: Int = 200) =
        server.enqueue(MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json").build())

    private fun sessionJson(
        id: String, source: String = "api_server", hidden: Boolean = false, archived: Boolean = false, pinned: Boolean = false, root: String? = null,
    ) = """{"id":"$id","source":"$source","title":"t $id","pinned":$pinned,"archived":$archived,"hidden":$hidden,""" +
        """"started_at":1.0,"last_active":2.0,"message_count":3,"preview":"p"""" + (root?.let { ""","_lineage_root_id":"$it"""" } ?: "") + "}"

    private fun page(vararg rows: String, hasMore: Boolean = false) =
        """{"object":"list","data":[${rows.joinToString(",")}],"has_more":$hasMore}"""

    private fun messagesJson(sessionId: String, ids: List<Long>) =
        rawMessages(sessionId, ids.map { """{"id":$it,"role":"user","content":"m$it","timestamp":$it.0}""" })

    private fun rawMessages(sessionId: String, rows: List<String>) =
        """{"object":"list","session_id":"$sessionId","data":[${rows.joinToString(",")}]}"""

    private fun newRepo(active: () -> Boolean = { true }) =
        ChatRepository(HermesApi(server.url("/").toString(), "secret-key"), db, now = { 1_000L }, active = active)

    private fun session(
        key: String,
        currentId: String = key,
        lineageIds: String = "",
        pinned: Boolean = false,
        archived: Boolean = false,
        existsOnServer: Boolean = true,
    ) = SessionEntity(
        key = key, currentId = currentId, lineageIds = lineageIds, title = "t", pinned = pinned, archived = archived,
        startedAt = 1.0, lastActiveAt = 2.0, messageCount = 3, preview = null, stale = false, existsOnServer = existsOnServer,
    )

    private fun pending(sessionKey: String, key: String, createdAt: Long = 5L) = PendingSendEntity(
        idempotencyKey = key, sessionKey = sessionKey, text = "unsent", requestBody = "{}", createdAt = createdAt,
        state = "queued", runId = null, error = null,
    )

    @Test
    fun multiMegabyteToolResultSyncsAndReadsBackThroughTheDatabase() = runTest {
        db.sessionDao().upsert(session("apofis-a"))
        val call = """[{"id":"c1","type":"function","function":{"name":"terminal","arguments":"{}"}}]""".replace("\"", "\\\"")
        val huge = """{\"output\": \"${"x".repeat(3_000_000)}\", \"exit_code\": 1}"""
        respond(
            rawMessages(
                "apofis-a",
                listOf(
                    """{"id":1,"role":"user","content":"run it","timestamp":1.0}""",
                    """{"id":2,"role":"assistant","content":"","tool_calls":"$call","timestamp":2.0}""",
                    """{"id":3,"role":"tool","content":"$huge","tool_call_id":"c1","timestamp":3.0}""",
                ),
            ),
        )
        assertTrue(repo.syncMessages("apofis-a"))

        // Read back through a Room query, as the chat screen does when the chat is opened again.
        val step = repo.transcript("apofis-a").first().filterIsInstance<AssistantReply>().single().steps.single() as ToolStep
        assertEquals(TOOL_RESULT_DISPLAY_LIMIT, step.result!!.length)
        assertTrue(step.resultTruncated)
        assertTrue(step.error) // exit_code 1, decided before the cut
        assertTrue(db.messageDao().rows("apofis-a").all { it.content.length <= TOOL_RESULT_DISPLAY_LIMIT + 100 })
    }

    @Test
    fun listsWhatCanBeOpened() = runTest {
        respond(
            page(
                sessionJson("apofis-m", source = "matrix"),
                sessionJson("apofis-c", source = "cron"),
                sessionJson("api_1_x"),
                sessionJson("apofis-push-1"),
                sessionJson("apofis-h", hidden = true),
                sessionJson("apofis-a"),
                """{"id":"sub","source":"api_server","title":"A helper's work","pinned":false,"archived":false,"hidden":false,"started_at":1.0,"message_count":4,"is_internal_child":true}""",
                // Another program's chat with no message, title or preview.
                """{"id":"empty","source":"api_server","title":null,"pinned":false,"archived":false,"hidden":false,"started_at":1.0,"message_count":0}""",
            ),
        )
        repo.refreshSessions()
        assertEquals(setOf("apofis-m", "apofis-c", "api_1_x", "apofis-a"), repo.sessions().first().map { it.key }.toSet())
    }

    @Test
    fun compressedSessionKeepsItsRootKey() = runTest {
        db.sessionDao().upsert(session("apofis-r"))
        respond(page(sessionJson("tip-9", root = "apofis-r")))
        repo.refreshSessions()
        val row = repo.sessions().first().single()
        assertEquals("apofis-r", row.key)
        assertEquals("tip-9", row.currentId)
        assertTrue(row.stale)
    }

    @Test
    fun pagesUntilHasMoreFalse() = runTest {
        val first = (0 until 200).map { sessionJson("apofis-a$it") }
        respond(page(*first.toTypedArray(), hasMore = true))
        respond(page(sessionJson("apofis-b"), hasMore = false))
        repo.refreshSessions()
        assertEquals((0 until 200).map { "apofis-a$it" }.toSet() + "apofis-b", repo.sessions().first().map { it.key }.toSet())
        assertEquals(2, server.requestCount)
        server.takeRequest()
        assertEquals("200", server.takeRequest().url.queryParameter("offset")) // the next recency window
    }

    @Test
    fun pinInsideAFullWindowDoesNotEndTheListEarly() = runTest {
        db.sessionDao().upsert(session("apofis-last"))
        val pin = sessionJson("apofis-pin", pinned = true)
        // A full window with the pin inside it: Hermes counts 199 unpinned rows and says has_more=false.
        respond(page(*((0 until 199).map { sessionJson("apofis-u$it") } + pin).toTypedArray()))
        respond(page(sessionJson("apofis-last"), pin))
        repo.refreshSessions()

        assertEquals(2, server.requestCount)
        assertNotNull(db.sessionDao().get("apofis-last"))
    }

    @Test
    fun archivedChatsSurviveRefresh() = runTest {
        val dao = db.sessionDao()
        dao.upsert(session("apofis-arch", archived = true))

        respond(page())
        respond("""{"object":"hermes.session","session":${sessionJson("apofis-arch", archived = true)}}""")
        repo.refreshSessions()
        assertEquals(listOf("apofis-arch"), repo.sessions(archived = true).first().map { it.key })
        server.takeRequest()
        assertEquals("/api/sessions/apofis-arch", server.takeRequest().url.encodedPath)

        respond(page())
        respond("""{"object":"hermes.session","session":${sessionJson("apofis-arch", archived = false)}}""")
        repo.refreshSessions()
        assertEquals(listOf("apofis-arch"), repo.sessions(archived = false).first().map { it.key })
        assertTrue(repo.sessions(archived = true).first().isEmpty())

        dao.upsert(dao.get("apofis-arch")!!.copy(archived = true))
        respond(page())
        respond(fixture("error_404.json"), code = 404)
        repo.refreshSessions()
        assertNull(dao.get("apofis-arch"))
    }

    /** A chat of another client that the server has not titled: its first question names it, also once it is archived. */
    @Test
    fun anUntitledArchivedChatKeepsItsFirstQuestion() = runTest {
        val row = """{"id":"c1","source":"api_server","title":null,"pinned":false,"archived":false,"hidden":false,"started_at":1.0,"message_count":2"""
        respond(page("""$row,"last_active":2.0,"preview":"Where is the key?"}"""))
        repo.refreshSessions()
        db.sessionDao().upsert(db.sessionDao().get("c1")!!.copy(archived = true))
        respond(page())
        respond("""{"object":"hermes.session","session":${row.replace("\"archived\":false", "\"archived\":true")}}}""") // an exact reply has no preview
        repo.refreshSessions()
        assertEquals("Where is the key?", repo.sessions(archived = true).first().single().title)
    }

    @Test
    fun unsentMessagesShowTheirState() = runTest {
        db.sessionDao().upsert(session("apofis-s"))
        val base = pending("apofis-s", "a")
        db.pendingSendDao().upsert(base.copy(state = "failed", error = "unconfirmed", attempted = true, createdAt = 1L))
        db.pendingSendDao().upsert(base.copy(idempotencyKey = "b", state = "steering", createdAt = 2L))
        db.pendingSendDao().upsert(base.copy(idempotencyKey = "c", state = "steered", createdAt = 3L))
        db.pendingSendDao().upsert(base.copy(idempotencyKey = "d", createdAt = 4L))

        val items = repo.transcript("apofis-s").first().map { it as UserMessage }

        assertEquals(listOf(SendState.FAILED, SendState.SENDING, SendState.SENT, SendState.QUEUED), items.map { it.state })
        assertEquals(listOf(false, true, true, false), items.map { it.steered })
        assertEquals("unconfirmed", items[0].error)
    }

    @Test
    fun deliveredPendingRowIsHiddenOnceTheServerShowsIt() = runTest {
        db.sessionDao().upsert(session("apofis-s"))
        // The repository clock is 1 s; rows are confirmed by the follower's rule: text, kind and the last minute.
        respond(rawMessages("apofis-s", listOf("""{"id":1,"role":"user","content":"hello ","timestamp":1.0}""")))
        repo.syncMessages("apofis-s")
        val base = pending("apofis-s", "a", createdAt = 1_000L)
        db.pendingSendDao().upsert(base.copy(text = "hello", state = "sending", runId = "run_1"))
        db.pendingSendDao().upsert(base.copy(idempotencyKey = "b", text = "hello", createdAt = 2_000L)) // queued: always shown
        db.pendingSendDao().upsert(base.copy(idempotencyKey = "c", text = "other", state = "sending", runId = "run_1", createdAt = 3_000L))

        assertEquals(listOf("u1", "pb", "pc"), repo.transcript("apofis-s").first().map { it.key })
    }

    @Test
    fun aSyncShowsTheServersTranscriptAndKeepsUnsentMessages() = runTest {
        db.sessionDao().upsert(session("apofis-s").copy(stale = true))
        respond(messagesJson("apofis-s", (1L..6L).toList()))
        repo.syncMessages("apofis-s")
        db.pendingSendDao().upsert(pending("apofis-s", "idem-1"))
        respond(messagesJson("tip-2", listOf(10L, 11L, 12L))) // compressed meanwhile
        repo.syncMessages("apofis-s")

        assertEquals(listOf(10L, 11L, 12L), db.messageDao().rows("apofis-s").map { it.id })
        assertEquals("pidem-1", repo.transcript("apofis-s").first().last().key)
        val row = db.sessionDao().get("apofis-s")!!
        assertEquals("tip-2", row.currentId)
        assertFalse(row.stale)
    }

    @Test
    fun localOnlySessionRenameMakesNoRequest() = runTest {
        val key = repo.reuseOrCreate { true }
        assertTrue(key.startsWith("apofis-"))
        repo.rename(key, "hello")
        repo.setPinned(key, true)
        repo.setArchived(key, true)
        val row = db.sessionDao().get(key)!!
        assertEquals("hello", row.title)
        assertTrue(row.pinned && row.archived)
        assertFalse(row.existsOnServer)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun aListThatBreaksOffEvictsNothing() = runTest {
        db.sessionDao().upsert(session("apofis-old"))
        respond(page(sessionJson("apofis-a"), hasMore = true))
        respond(page(hasMore = true))
        assertEquals(ApiError.Protocol, runCatching { repo.refreshSessions() }.exceptionOrNull())
        assertEquals(listOf("apofis-old"), repo.sessions().first().map { it.key })
    }

    @Test
    fun tipChangeBetweenPagesRestartsOnce() = runTest {
        db.sessionDao().upsert(session("apofis-s"))
        val full = (1L..500L).toList()
        respond(messagesJson("apofis-s", full))
        respond(messagesJson("tip-2", listOf(501L)))
        respond(messagesJson("tip-2", full))
        respond(messagesJson("tip-2", listOf(600L)))
        repo.syncMessages("apofis-s")
        assertEquals(501, db.messageDao().rows("apofis-s").size)
        assertEquals(600L, db.messageDao().rows("apofis-s").last().id)
        assertEquals("tip-2", db.sessionDao().get("apofis-s")!!.currentId)
        assertEquals("0", (1..3).map { server.takeRequest() }.last().url.queryParameter("offset"))
    }

    @Test
    fun slowRefreshDoesNotResurrectDeletedChat() = runTest {
        db.sessionDao().upsert(session("apofis-s"))
        val listed = responses.hold(
            MockResponse.Builder().code(200).body(page(sessionJson("apofis-s"))).addHeader("Content-Type", "application/json").build(),
        )
        respond("""{"object":"hermes.session.deleted","id":"apofis-s","deleted":true}""")
        val refresh = launch(Dispatchers.Default) { repo.refreshSessions() }
        withContext(Dispatchers.IO) { server.takeRequest() } // the refresh is fetching
        // A second instance over the same database: the lock must be process-wide, not per repository.
        val other = ChatRepository(HermesApi(server.url("/").toString(), "secret-key"), db)
        // Undispatched: it runs to its first suspension, the lock the refresh holds, before launch returns.
        val delete = launch(Dispatchers.Default, CoroutineStart.UNDISPATCHED) { other.delete("apofis-s") }
        listed.countDown()
        refresh.join()
        delete.join()
        assertNull(db.sessionDao().get("apofis-s"))
    }

    @Test
    fun outcomeFollowsRowOwnership() = runTest {
        db.sessionDao().upsert(session("apofis-s"))
        val call = """[{"id":"c1","type":"function","function":{"name":"t","arguments":"{}"}}]"""
        respond(
            rawMessages(
                "apofis-s",
                listOf(
                    """{"id":1,"role":"user","content":"hi","timestamp":1.0}""",
                    """{"id":2,"role":"assistant","content":"","tool_calls":$call,"timestamp":2.0}""",
                    """{"id":3,"role":"system","display_kind":"model_switch","content":"switch","timestamp":3.0}""",
                    """{"id":4,"role":"assistant","content":"newer","timestamp":4.0}""",
                    """{"id":5,"role":"tool","tool_call_id":"c1","content":"late","timestamp":5.0}""",
                ),
            ),
        )
        repo.syncMessages("apofis-s")
        db.replyOutcomeDao().upsert(ReplyOutcomeEntity("apofis-s", 5L, "interrupted", null))
        val replies = repo.transcript("apofis-s").first().filterIsInstance<AssistantReply>()
        assertEquals(listOf("r2", "r4"), replies.map { it.key })
        assertEquals(listOf(ReplyOutcome.INTERRUPTED, null), replies.map { it.outcome })

        // A row of no reply (the notice): the reply before it. A row that is not stored: the last reply.
        db.sessionDao().deleteReplyOutcomes("apofis-s")
        db.replyOutcomeDao().upsert(ReplyOutcomeEntity("apofis-s", 3L, "failed", null))
        db.replyOutcomeDao().upsert(ReplyOutcomeEntity("apofis-s", 99L, "stopped", null))
        val moved = repo.transcript("apofis-s").first().filterIsInstance<AssistantReply>()
        assertEquals(listOf(ReplyOutcome.FAILED, ReplyOutcome.STOPPED), moved.map { it.outcome })
    }

    @Test
    fun aChatGoneFromTheServerDisappearsButKeepsItsUnsentMessage() = runTest {
        db.sessionDao().upsert(session("apofis-h"))
        db.pendingSendDao().upsert(pending("apofis-h", "idem-h"))
        respond(page())
        respond(fixture("error_404.json"), code = 404)
        repo.refreshSessions()

        assertTrue(repo.sessions().first().isEmpty())
        assertEquals(listOf("idem-h"), db.pendingSendDao().rows("apofis-h").map { it.idempotencyKey })
    }

    @Test
    fun closedRepositoryTouchesNothing() = runTest {
        var open = true
        val old = newRepo(active = { open })
        val local = old.reuseOrCreate { true }
        val before = db.sessionDao().all()
        open = false

        for (call in listOf<suspend () -> Unit>({ old.reuseOrCreate { true } }, { old.delete(local) }, { old.rename(local, "phantom") })) {
            assertEquals("closed", runCatching { call() }.exceptionOrNull()?.message)
        }
        old.refreshSessions()
        assertFalse(old.syncMessages(local))

        assertEquals(before, db.sessionDao().all())
        assertEquals(0, server.requestCount)
    }

    // A stored row is bounded to fit a cursor window; the cut is marked and never decides delivery.

    private val cutD1 = "a1".repeat(32)

    private fun cutRow(id: Long, role: String, content: String, calls: String? = null) = buildJsonObject {
        put("id", id); put("role", role); put("content", content); put("timestamp", 1.0)
        if (calls != null) put("tool_calls", calls)
    }.toString()

    private suspend fun assertWithinBound() = assertTrue(
        db.messageDao().rows("apofis-a").all { it.content.length.toLong() + (it.reasoning?.length ?: 0) + (it.toolCallsJson?.length ?: 0) <= 400_000 },
    )

    @Test
    fun manyLargeToolCallsAreCutAndCounted() = runTest {
        val calls = buildJsonArray {
            repeat(30) {
                addJsonObject {
                    put("id", "c$it")
                    putJsonObject("function") {
                        put("name", "write_file")
                        put("arguments", "y".repeat(25_000))
                    }
                }
            }
        }.toString()
        db.sessionDao().upsert(session("apofis-a"))
        respond(rawMessages("apofis-a", listOf(cutRow(1, "user", "go"), cutRow(2, "assistant", "done", calls = calls))))
        assertTrue(repo.syncMessages("apofis-a"))

        assertWithinBound()
        val reply = repo.transcript("apofis-a").first().filterIsInstance<AssistantReply>().single()
        assertTrue(reply.droppedToolCalls > 0)
        assertEquals(30, reply.steps.size + reply.droppedToolCalls)
        assertEquals("done", reply.text)
    }

    @Test
    fun oversizedUserRowStillConfirmed() = runTest {
        val text = "t".repeat(450_000)
        val caption = "q".repeat(399_990) // the picture's block pushes the row past the bound
        val block = "\n\n[Image attached at: /h/api_${cutD1.take(32)}.jpg]\n[screenshot]"
        db.sessionDao().upsert(session("apofis-a"))
        db.pendingSendDao().upsert(PendingSendEntity("k1", "apofis-a", text, "{}", 1_000L, "sending", "run_1", null))
        db.pendingSendDao().upsert(PendingSendEntity("k2", "apofis-a", caption, "{}", 1_000L, "sending", "run_1", null, images = cutD1))
        respond(rawMessages("apofis-a", listOf(cutRow(1, "user", text), """{"id":2,"role":"user","content":"$caption$block","timestamp":1.0}""")))
        val confirmed = mutableSetOf<String>()
        // What a run end decides on the fetched rows.
        repo.syncMessages("apofis-a") { rows ->
            val shown = buildTranscript(rows).filterIsInstance<UserMessage>()
            val used = HashSet<String>()
            for (p in db.pendingSendDao().rows("apofis-a")) if (deliveredIn(p, shown, used)) confirmed += p.idempotencyKey
        }

        assertEquals(setOf("k1", "k2"), confirmed) // neither would be marked unconfirmed
        assertWithinBound()
        assertEquals(mapOf(2L to cutD1), db.imageBindingDao().forSession("apofis-a").associate { it.messageId to it.digests })
        val users = repo.transcript("apofis-a").first().filterIsInstance<UserMessage>()
        assertEquals(listOf(emptyList(), listOf(cutD1)), users.map { it.images })
        assertTrue(users.all { it.shortened })
    }
}
