package pl.rycerz.apofis.sync

import androidx.room.withTransaction
import kotlinx.coroutines.async
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.runTest
import java.util.concurrent.ConcurrentLinkedQueue
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import pl.rycerz.apofis.api.ApiError
import pl.rycerz.apofis.api.HermesApi
import pl.rycerz.apofis.db.ActiveRunEntity
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.MessageEntity
import pl.rycerz.apofis.db.PendingSendEntity
import pl.rycerz.apofis.db.ReplyOutcomeEntity
import pl.rycerz.apofis.db.SessionEntity

/** The drawer's Delete: one DELETE per recorded server id, newest first and the key last, local rows only after all. */
@RunWith(RobolectricTestRunner::class)
class ChatDeleteTest {
    private lateinit var server: MockWebServer
    private lateinit var db: AppDatabase
    private lateinit var repo: ChatRepository
    private val answers = ConcurrentLinkedQueue<MockResponse>()
    private var taken = 0

    // Each afterDelete call records how many rows of KEY it saw, read synchronously at the moment of the call.
    private val afterDeleteSaw = mutableListOf<Int>()

    @Before
    fun setUp() {
        server = MockWebServer()
        // An unexpected request gets a 500 at once instead of waiting for an answer that never comes.
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = answers.poll() ?: MockResponse.Builder().code(500).build()
        }
        server.start()
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = ChatRepository(api(), db, now = { 1_000L }, afterDelete = { afterDeleteSaw += rowsOf(KEY) })
    }

    @After
    fun tearDown() {
        db.close()
        server.close()
    }

    private fun api() = HermesApi(server.url("/").toString(), "secret-key")

    private fun respond(code: Int, body: String) =
        answers.add(MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json").build())

    private fun deleted(id: String) = respond(200, """{"object":"hermes.session.deleted","id":"$id","deleted":true}""")

    private fun notFound(id: String) = respond(
        404,
        """{"error":{"message":"Session not found: $id","type":"invalid_request_error","param":null,"code":"session_not_found"}}""",
    )

    private fun session(currentId: String, lineageIds: String, existsOnServer: Boolean = true, createStarted: Boolean = false) =
        SessionEntity(
            key = KEY, currentId = currentId, lineageIds = lineageIds, title = "t", pinned = false, archived = false,
            startedAt = 1.0, lastActiveAt = 2.0, messageCount = 1, preview = null, stale = false,
            existsOnServer = existsOnServer, createStarted = createStarted,
        )

    /** The row of [KEY] with one message, one unsent message and one outcome. */
    private suspend fun seed(row: SessionEntity) {
        db.sessionDao().upsert(row)
        db.messageDao().insertAll(
            listOf(MessageEntity(KEY, 0, 1L, "user", null, "hi", null, null, null, null, 1.0, null)),
        )
        db.pendingSendDao().upsert(
            PendingSendEntity(
                idempotencyKey = "p1", sessionKey = KEY, text = "unsent", requestBody = "{}", createdAt = 5L,
                state = "queued", runId = null, error = null,
            ),
        )
        db.replyOutcomeDao().upsert(ReplyOutcomeEntity(KEY, 1L, "failed", null))
    }

    /** Rows of [key] in every table a Delete clears. */
    private fun rowsOf(key: String): Int {
        val sql = "SELECT (SELECT COUNT(*) FROM SessionEntity WHERE `key` = ?) + " +
            "(SELECT COUNT(*) FROM MessageEntity WHERE sessionKey = ?) + " +
            "(SELECT COUNT(*) FROM PendingSendEntity WHERE sessionKey = ?) + " +
            "(SELECT COUNT(*) FROM ActiveRunEntity WHERE sessionKey = ?) + " +
            "(SELECT COUNT(*) FROM ReplyOutcomeEntity WHERE sessionKey = ?)"
        return db.openHelper.readableDatabase.query(sql, arrayOf(key, key, key, key, key)).use { it.moveToFirst(); it.getInt(0) }
    }

    /** The ids of the requests since the last call; each must be a DELETE. */
    private fun deletedPaths(): List<String> = List(server.requestCount - taken) {
        taken++
        server.takeRequest().also { assertEquals("DELETE", it.method) }.url.encodedPath.removePrefix("/api/sessions/")
    }

    @Test
    fun deletesNewestFirstRootLast() = runTest {
        // Repeated ids in the stored lineage still give one DELETE each.
        val row = session(currentId = "s2", lineageIds = "s0,s0,s1,s1,s2")
        seed(row)
        db.activeRunDao().upsert(ActiveRunEntity("run_1", KEY, null, "running", 1L))
        listOf("s2", "s1", "s0", KEY).forEach(::deleted)
        repo.delete(KEY)
        assertEquals(listOf("s2", "s1", "s0", KEY), deletedPaths())
        assertEquals(0, rowsOf(KEY))
        assertEquals(listOf(0), afterDeleteSaw)
    }

    @Test
    fun stopsAtFirstInexactAnswer() = runTest {
        seed(session(currentId = "s2", lineageIds = "s0,s1"))
        val before = rowsOf(KEY)
        deleted("s2")
        deleted("other") // s1 answers an object for another id
        try {
            repo.delete(KEY)
            fail("expected ApiError.Protocol")
        } catch (e: ApiError) {
            assertEquals(ApiError.Protocol, e)
        }
        assertEquals(listOf("s2", "s1"), deletedPaths()) // zero DELETE of s0 and the key
        assertEquals(4, before)
        assertEquals(before, rowsOf(KEY))
        assertNotNull(db.sessionDao().get(KEY))
        assertEquals(emptyList<Int>(), afterDeleteSaw)

        // A second Delete sends every target again; the id the server already deleted answers session_not_found.
        notFound("s2")
        listOf("s1", "s0", KEY).forEach(::deleted)
        repo.delete(KEY)
        assertEquals(listOf("s2", "s1", "s0", KEY), deletedPaths())
        assertEquals(0, rowsOf(KEY))
        assertEquals(listOf(0), afterDeleteSaw)
        assertEquals(0, answers.size)
    }

    @Test
    fun switchingServersMidwayStopsTheSequence() = runTest {
        seed(session(currentId = "s2", lineageIds = "s0,s1"))
        // The app switches servers once the first DELETE went out: no further request, no local change.
        val closing = ChatRepository(api(), db, active = { server.requestCount == 0 })
        deleted("s2")
        try {
            closing.delete(KEY)
            fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertEquals("closed", e.message)
        }
        assertEquals(listOf("s2"), deletedPaths())
        assertEquals(4, rowsOf(KEY))
    }

    @Test
    fun aChatWhoseCreateAnswerWasLostIsStillDeletedOnTheServer() = runTest {
        seed(session(currentId = KEY, lineageIds = "", existsOnServer = false, createStarted = true))
        notFound(KEY)
        repo.delete(KEY)
        assertEquals(listOf(KEY), deletedPaths())
        assertEquals(0, rowsOf(KEY))
    }

    /** The row of a chat that was never sent to the server: neither server flag set, nothing stored of it. */
    private suspend fun neverSent() {
        db.sessionDao().upsert(
            SessionEntity(
                key = KEY, currentId = KEY, lineageIds = "", title = null, pinned = false, archived = false,
                startedAt = 1.0, lastActiveAt = null, messageCount = 0, preview = null, stale = false, existsOnServer = false,
            ),
        )
    }

    @Test
    fun neverSentChatIsDeletedWithoutTheRepositoryLock() = runTest {
        neverSent()
        val held = CompletableDeferred<Unit>()
        val locked = CompletableDeferred<Unit>()
        val lock = launch(Dispatchers.IO) { withRepositoryLock { locked.complete(Unit); held.await() } }
        locked.await() // as a refresh holds it across its requests
        assertTrue(withContext(Dispatchers.Default) { withTimeout(10_000) { repo.deleteNeverSent(KEY) } })
        held.complete(Unit)
        lock.join()
        assertNull(db.sessionDao().get(KEY))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun aLocalDeleteRefusesWhatMayExistOnTheServerOrHoldsWork() = runTest {
        val work = listOf<Pair<String, suspend () -> Unit>>(
            "exists on the server" to { db.sessionDao().upsert(db.sessionDao().get(KEY)!!.copy(existsOnServer = true)) },
            "create started" to { db.sessionDao().upsert(db.sessionDao().get(KEY)!!.copy(createStarted = true)) },
            "a message" to { db.messageDao().insertAll(listOf(MessageEntity(KEY, 0, 1L, "user", null, "hi", null, null, null, null, 1.0, null))) },
            // A stored send may have reached the server, and its row is the message.
            "a pending send" to { db.pendingSendDao().upsert(PendingSendEntity("p1", KEY, "unsent", "{}", 5L, "failed", null, "error")) },
            "an active run" to { db.activeRunDao().upsert(ActiveRunEntity("run_1", KEY, null, "running", 1L)) },
        )
        for ((name, arrange) in work) {
            neverSent()
            arrange()
            val before = rowsOf(KEY)
            assertFalse(name, repo.deleteNeverSent(KEY))
            assertEquals(name, before, rowsOf(KEY))
            db.sessionDao().delete(KEY)
        }
        neverSent()
        repo.delete(KEY) // the other Delete asks the server nothing either
        assertEquals(0, rowsOf(KEY))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun aMessageBeingStoredIsNotLostToTheLocalDelete() = runTest {
        neverSent()
        val stored = CompletableDeferred<Unit>()
        val held = CompletableDeferred<Unit>()
        val send = launch(Dispatchers.IO) {
            db.withTransaction {
                db.pendingSendDao().upsert(PendingSendEntity("p1", KEY, "unsent", "{}", 5L, "queued", null, null))
                stored.complete(Unit)
                held.await()
            }
        }
        stored.await() // written, not yet committed
        val delete = async(Dispatchers.IO) { repo.deleteNeverSent(KEY) }
        held.complete(Unit)
        send.join()
        assertFalse(delete.await())
        assertEquals(1, db.pendingSendDao().rows(KEY).size)
    }

    private companion object {
        const val KEY = "apofis-r"
    }
}
