package pl.rycerz.apofis.sync

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import pl.rycerz.apofis.api.HermesApi
import pl.rycerz.apofis.chat.AssistantReply
import pl.rycerz.apofis.chat.ChatItem
import pl.rycerz.apofis.chat.UserMessage
import pl.rycerz.apofis.db.ActiveRunEntity
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.PendingSendEntity
import pl.rycerz.apofis.db.SessionEntity
import pl.rycerz.apofis.run.RunFollower

private const val KEY = "apofis-s"
private const val RUN = "run_1"
private const val DB_FILE = "bindings.db"
private val D1 = "a1".repeat(32)
private val D2 = "b2".repeat(32)

/**
 * The delivery match, when a server row shows a started send, and the photos bound by it: they show only through a binding
 * written at an unambiguous delivery of this phone's send and checked on every sync.
 */
@RunWith(RobolectricTestRunner::class)
class ImageBindingTest {
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var server: MockWebServer
    private lateinit var db: AppDatabase
    private lateinit var repo: ChatRepository
    private val routes = ConcurrentHashMap<String, () -> MockResponse>()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                routes[request.target.substringBefore('?')]?.invoke() ?: MockResponse.Builder().code(500).build()
        }
        server.start()
        app.deleteDatabase(DB_FILE)
        open()
    }

    @After
    fun tearDown() {
        db.close()
        server.close()
    }

    private fun open() {
        db = Room.databaseBuilder(app, AppDatabase::class.java, DB_FILE).allowMainThreadQueries().build()
        repo = ChatRepository(HermesApi(server.url("/").toString(), "secret-key"), db, now = { 1_000L })
    }

    /** A new process over the same database file. */
    private fun restart() {
        db.close()
        open()
    }

    private fun hint(digest: String) = "[Image attached at: /home/h/.hermes/cache/native-inputs/api_${digest.take(32)}.jpg]"

    private fun block(vararg digests: String) =
        "\n\n" + digests.joinToString("\n") { hint(it) } + "\n" + digests.joinToString("\n") { "[screenshot]" }

    /** A user row has the kind the server gives every user row of a run ("internal_notification") unless [kind] says otherwise. */
    private fun row(id: Long, content: String, role: String = "user", kind: String? = if (role == "user") "internal_notification" else null) =
        buildJsonObject {
            put("id", id); put("role", role); put("content", content); put("timestamp", 1.0)
            if (kind != null) put("display_kind", kind)
        }.toString()

    private fun serve(vararg rows: String) {
        val body = """{"object":"list","session_id":"$KEY","data":[${rows.joinToString(",")}]}"""
        routes["/api/sessions/$KEY/messages"] = { MockResponse.Builder().body(body).addHeader("Content-Type", "application/json").build() }
    }

    private suspend fun sync(vararg rows: String) {
        serve(*rows)
        assertTrue(repo.syncMessages(KEY))
    }

    /** The sync a run end makes: its settlement removes the delivered send inside the same transaction. */
    private suspend fun runEnd(vararg rows: String) {
        serve(*rows)
        assertTrue(repo.syncMessages(KEY, afterReplace = { _ -> db.pendingSendDao().rows(KEY).forEach { db.pendingSendDao().delete(it.idempotencyKey) } }))
    }

    private suspend fun seed(key: String, text: String, images: List<String>, createdAt: Long = 1_000L) {
        db.sessionDao().upsert(
            SessionEntity(
                key = KEY, currentId = KEY, lineageIds = "", title = "t", pinned = false, archived = false, startedAt = 1.0,
                lastActiveAt = 2.0, messageCount = 0, preview = null, stale = false, existsOnServer = true,
            ),
        )
        db.pendingSendDao().upsert(PendingSendEntity(key, KEY, text, "{}", createdAt, "sending", RUN, null, images = images.joinToString(",")))
    }

    private suspend fun shown() = repo.transcript(KEY).first()

    private suspend fun users() = shown().filterIsInstance<UserMessage>()

    private suspend fun bindings() = db.imageBindingDao().forSession(KEY).associate { it.messageId to it.digests }

    @Test
    fun photosStayThroughRunAndSettlement() = runTest {
        seed("k", "cap", listOf(D1, D2))
        val seen = CopyOnWriteArrayList<List<ChatItem>>()
        val latest = MutableStateFlow<List<ChatItem>?>(null)
        backgroundScope.launch(Dispatchers.IO) { repo.transcript(KEY).collect { seen += it; latest.value = it } }
        suspend fun awaitShown(condition: (List<ChatItem>) -> Boolean) =
            withContext(Dispatchers.IO) { withTimeout(10_000) { latest.filterNotNull().first(condition) } }

        awaitShown { items -> items.any { it.key == "pk" } } // the pending bubble
        sync(row(1, "cap" + block(D1, D2)), row(2, "Looking", role = "assistant")) // during the live run
        awaitShown { items -> items.any { it.key == "u1" } }
        runEnd(row(1, "cap" + block(D1, D2)), row(2, "Two cats.", role = "assistant"))
        awaitShown { items -> items.any { it is AssistantReply && it.text == "Two cats." } }

        assertTrue(seen.size >= 3)
        for (items in seen) {
            val bubble = items.filterIsInstance<UserMessage>().single() // never two bubbles
            assertEquals(listOf(D1, D2), bubble.images) // never a placeholder
            assertEquals("cap", bubble.text)
        }
    }

    /** The row the server stores for an image send through its run API, in its observed shape: bound, and kept on the next sync. */
    @Test
    fun runRowIsBoundAndKept() = runTest {
        seed("k", "Look at this", listOf(D1))
        val run = row(1, "Look at this\n\n[Image attached at: /srv/hermes/cache/documents/native-inputs/$D1/api_${D1.take(32)}.jpg]\n[screenshot]")
        runEnd(run, row(2, "A cat.", role = "assistant"))
        assertEquals(mapOf(1L to D1), bindings())
        sync(run, row(2, "A cat.", role = "assistant"))
        assertEquals(mapOf(1L to D1), bindings())
        restart()
        val message = users().single()
        assertEquals("Look at this", message.text)
        assertEquals(listOf(D1), message.images)
    }

    @Test
    fun foreignRowWithImagesShowsPlaceholders() = runTest {
        seed("k", "mine", listOf(D1))
        // Another client's rows: one with the same photo under another caption, one with another photo.
        sync(row(1, "theirs" + block(D1)), row(2, "mine" + block(D2)))

        assertEquals(listOf("u1", "u2", "pk"), shown().map { it.key })
        assertEquals(listOf(listOf(null), listOf(null), listOf(D1)), users().map { it.images })
        assertEquals(emptyMap<Long, String>(), bindings())
    }

    @Test
    fun ambiguousMatchBindsNothing() = runTest {
        // Two rows match one send.
        seed("k", "cap", listOf(D1))
        sync(row(1, "cap" + block(D1)), row(2, "cap" + block(D1)))
        assertEquals(listOf("u1", "u2"), shown().map { it.key }) // confirmed once
        assertEquals(emptyMap<Long, String>(), bindings())

        // One row matches two sends (the same photo sent twice).
        seed("k1", "again", listOf(D2))
        seed("k2", "again", listOf(D2), createdAt = 2_000L)
        sync(row(1, "cap" + block(D1)), row(2, "cap" + block(D1)), row(3, "again" + block(D2)))
        assertEquals(listOf("u1", "u2", "u3", "pk2"), shown().map { it.key })
        assertEquals(emptyMap<Long, String>(), bindings())
    }

    @Test
    fun rewrittenSameIdDropsBinding() = runTest {
        seed("k1", "one", listOf(D1))
        seed("k2", "two", listOf(D2))
        runEnd(row(1, "one" + block(D1)), row(2, "two" + block(D2)))
        assertEquals(mapOf(1L to D1, 2L to D2), bindings())

        // Row 1 rewritten without its block, row 2 with another photo's hint, under the same ids.
        sync(row(1, "one"), row(2, "two" + block(D1)))
        assertEquals(emptyMap<Long, String>(), bindings())
        assertEquals(listOf(emptyList(), listOf(null)), users().map { it.images })
    }

    // ---- a run's end, through the follower ----

    /** A real run follower follows the run of send "k" to its end; the server then returns [rows]. */
    private suspend fun TestScope.runEndsWith(text: String, images: List<String>, vararg rows: String) {
        serve(*rows)
        routes["/v1/runs/$RUN/events"] = {
            MockResponse.Builder().body(": open\n\nid: 0\ndata: {\"event\":\"run.completed\",\"seq\":0}\n\n")
                .addHeader("Content-Type", "text/event-stream").build()
        }
        val done = CompletableDeferred<Unit>()
        val follower = RunFollower(HermesApi(server.url("/").toString(), "secret-key"), db, repo, backgroundScope, onRunFinished = { done.complete(Unit) })
        follower.resumeAll() // before the run is stored, so only the start below follows it (as RunFollowerTest's started)
        seed("k", text, images)
        db.activeRunDao().upsert(ActiveRunEntity(RUN, KEY, null, "running", 1L))
        follower.onRunStarted(KEY, RUN)
        done.await()
    }

    @Test
    fun settlementUsesRaw() = runTest {
        runEndsWith("caption", listOf(D1), row(10, "caption\n\n${hint(D1)}\n[screenshot]"), row(11, "A cat.", role = "assistant"))

        assertNull(db.pendingSendDao().get("k")) // confirmed and removed, not marked unconfirmed
        assertEquals(listOf("u10", "r11"), shown().map { it.key })
        assertEquals(mapOf(10L to D1), bindings()) // bound by the sync before the settlement removed the send
    }

    @Test
    fun settlementRefusesTheSameCaptionWithAnotherPhoto() = runTest {
        runEndsWith("caption", listOf(D1), row(10, "caption\n\n${hint(D2)}\n[screenshot]"), row(11, "A dog.", role = "assistant"))

        val left = db.pendingSendDao().get("k")!!
        assertEquals("failed", left.state)
        assertEquals("unconfirmed", left.error)
        assertEquals(emptyMap<Long, String>(), bindings())
    }
}
