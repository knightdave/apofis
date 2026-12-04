package xyz.rycerz.apofis.sync

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
import xyz.rycerz.apofis.api.ApiError
import xyz.rycerz.apofis.api.ChatModel
import xyz.rycerz.apofis.api.HermesApi
import xyz.rycerz.apofis.db.ActiveRunEntity
import xyz.rycerz.apofis.db.AppDatabase
import xyz.rycerz.apofis.db.MessageEntity
import xyz.rycerz.apofis.db.PendingSendEntity
import xyz.rycerz.apofis.db.ReplyOutcomeEntity
import xyz.rycerz.apofis.db.SessionEntity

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
        buildRepository()
    }

    private fun buildRepository(queryContext: CoroutineContext? = null) {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .apply { if (queryContext != null) setQueryCoroutineContext(queryContext) }
            .build()
        repo = ChatRepository(
            HermesApi(server.url("/").toString(), "secret-key"), db, now = { 1_000L },
            afterDelete = { afterDeleteSaw += rowsOf(KEY) },
        )
    }

    @After
    fun tearDown() {
        db.close()
        server.close()
    }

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
        // Repeated non-root ids and a copy of the current id in the stored lineage still give one DELETE each.
        val row = session(currentId = "s2", lineageIds = "s0,s0,s1,s1,s2")
        seed(row)
        db.activeRunDao().upsert(ActiveRunEntity("run_1", KEY, null, "running", 1L))
        assertEquals(5, rowsOf(KEY))
        assertEquals(listOf("s2", "s1", "s0", KEY), deleteTargets(row))
        listOf("s2", "s1", "s0", KEY).forEach(::deleted)
        repo.delete(KEY)
        assertEquals(listOf("s2", "s1", "s0", KEY), deletedPaths())
        assertEquals(0, rowsOf(KEY))
        assertEquals(listOf(0), afterDeleteSaw)
    }

    @Test
    fun keyInTheLineageGoesLastOnce() {
        // A seeded or server-sent lineage often holds the key itself (root first): it still goes out once, last.
        assertEquals(listOf("s2", "s1", "s0", KEY), deleteTargets(session(currentId = "s2", lineageIds = "$KEY,s0,s1")))
    }

    @Test
    fun rootAsCurrentWithPriorSegments() = runTest {
        seed(session(currentId = KEY, lineageIds = "s0,s1"))
        listOf("s1", "s0", KEY).forEach(::deleted)
        repo.delete(KEY)
        assertEquals(listOf("s1", "s0", KEY), deletedPaths())
        assertEquals(0, rowsOf(KEY))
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
        val closing = ChatRepository(HermesApi(server.url("/").toString(), "secret-key"), db, active = { server.requestCount == 0 })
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
    fun unusableRecordedIdFailsTheDeleteAtThatId() = runTest {
        seed(session(currentId = "s2", lineageIds = "s0,.."))
        deleted("s2")
        try {
            repo.delete(KEY)
            fail("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // expected: the id check refuses ".." before its request
        }
        assertEquals(listOf("s2"), deletedPaths())
        assertEquals(4, rowsOf(KEY))
        assertEquals(emptyList<Int>(), afterDeleteSaw)
    }

    @Test
    fun idWithACommaIsNeverSplitIntoTargets() = runTest {
        val key = "apofis-a,b"
        db.sessionDao().upsert(session(currentId = key, lineageIds = "").copy(key = key))
        // A refresh lists the chat under a new tip t whose server lineage names the first id.
        respond(
            200,
            """{"object":"list","data":[{"id":"t","source":"api_server","title":"x","pinned":false,"archived":false,""" +
                """"hidden":false,"started_at":1.0,"last_active":2.0,"message_count":3,"preview":"p",""" +
                """"_lineage_root_id":"$key","_lineage_ids":["$key","t"]}],"has_more":false}""",
        )
        repo.refreshSessions()
        assertEquals(1, server.requestCount)
        assertEquals("GET", server.takeRequest().method) // the list
        taken = 1
        val stored = db.sessionDao().get(key)!!
        assertEquals("t", stored.currentId)
        assertEquals("", stored.lineageIds) // no fragment of the first id is stored
        deleted("t")
        deleted(key)
        repo.delete(key)
        assertEquals(listOf("t", "apofis-a,b"), deletedPaths()) // one request each, never "b" or "apofis-a"
        assertEquals(0, rowsOf(key))
    }

    @Test
    fun newChatFromTheListStoresNoIdWithAComma() = runTest {
        respond(
            200,
            """{"object":"list","data":[{"id":"t","source":"api_server","title":"x","pinned":false,"archived":false,""" +
                """"hidden":false,"started_at":1.0,"last_active":2.0,"message_count":3,"preview":"p",""" +
                """"_lineage_root_id":"$KEY","_lineage_ids":["$KEY","a,b","t"]}],"has_more":false}""",
        )
        repo.refreshSessions()
        assertEquals(KEY, db.sessionDao().get(KEY)!!.lineageIds)
    }

    @Test
    fun lostCreateAnswerOrdinaryChat() = runTest {
        seed(session(currentId = KEY, lineageIds = "", existsOnServer = false, createStarted = true))
        notFound(KEY)
        repo.delete(KEY)
        assertEquals(listOf(KEY), deletedPaths())
        assertEquals(0, rowsOf(KEY))
    }

    @Test
    fun neverCreatedChatIsLocalOnly() = runTest {
        seed(session(currentId = KEY, lineageIds = "", existsOnServer = false, createStarted = false))
        repo.delete(KEY)
        assertEquals(0, server.requestCount)
        assertNull(db.sessionDao().get(KEY))
        assertEquals(0, rowsOf(KEY))
    }

    @Test
    fun afterDeleteRunsOnlyAfterRemoval() = runTest {
        seed(session(currentId = KEY, lineageIds = ""))
        respond(409, """{"error":{"message":"busy","type":"invalid_request_error","param":null,"code":"session_active_turn"}}""")
        try {
            repo.delete(KEY)
            fail("expected ApiError.Conflict")
        } catch (e: ApiError) {
            assertEquals(ApiError.Conflict("session_active_turn"), e)
        }
        assertEquals(emptyList<Int>(), afterDeleteSaw)
        deleted(KEY)
        repo.delete(KEY)
        assertEquals(listOf(0), afterDeleteSaw)
    }

    // ---- #107: the Delete of a chat that was never sent waits for no request ----

    /** The row of a chat that was never sent to the server: neither server flag set, nothing stored of it. */
    private suspend fun neverSent(key: String = KEY, title: String? = null) {
        db.sessionDao().upsert(
            SessionEntity(
                key = key, currentId = key, lineageIds = "", title = title, pinned = false, archived = false,
                startedAt = 1.0, lastActiveAt = null, messageCount = 0, preview = null, stale = false, existsOnServer = false,
            ),
        )
    }

    /** Waits at most 10 s; a hold that reached its deadline fails the test instead of answering. */
    private fun CountDownLatch.hold() {
        if (!await(10, TimeUnit.SECONDS)) throw IllegalStateException("a held transaction was never released")
    }

    /**
     * Awaits the release [gate] on the dispatcher the caller runs on (a real one, never a test scheduler): a hold bounded to
     * 10 s of real time, so one whose release never comes ends by itself and fails the test by its own message.
     */
    private suspend fun awaitRelease(gate: CompletableDeferred<Unit>) {
        check(withTimeoutOrNull(10_000) { gate.await(); true } == true) { "a hold was never released" }
    }

    @Test
    fun neverSentChatIsDeletedWithoutTheRepositoryLock() = runTest {
        neverSent()
        val locked = CompletableDeferred<Unit>()
        val held = CompletableDeferred<Unit>()
        val lock = launch(Dispatchers.IO) { withRepositoryLock { locked.complete(Unit); awaitRelease(held) } }
        try {
            locked.await() // a refresh holds the repository across its requests: the local delete waits for none of them
            assertTrue("the never-sent chat is deleted although the repository lock is held elsewhere", repo.deleteNeverSent(KEY))
        } finally {
            held.complete(Unit)
        }
        withContext(Dispatchers.Default) { withTimeout(60_000) { lock.join() } }
        assertNull(db.sessionDao().get(KEY))
        assertEquals(0, server.requestCount)
        assertEquals(listOf(0), afterDeleteSaw)
    }

    @Test
    fun neverSentDeleteMakesAFreshReplacementInTheSameStep() = runTest {
        neverSent(title = "Named blank")
        // A title and a model choice do not put the chat on the server: it is still deleted with everything of it.
        db.sessionDao().upsert(db.sessionDao().get(KEY)!!.copy(model = "m", fast = true))
        assertTrue("the never-sent chat is deleted and its replacement made", repo.deleteNeverSent(KEY, replacement = "apofis-new"))
        assertNull(db.sessionDao().get(KEY))
        val fresh = requireNotNull(db.sessionDao().get("apofis-new"))
        assertEquals("apofis-new", fresh.currentId)
        assertEquals("", fresh.lineageIds)
        assertNull(fresh.title)
        assertNull(fresh.model)
        assertNull(fresh.fast)
        assertEquals(0, fresh.messageCount)
        assertFalse(fresh.existsOnServer)
        assertFalse(fresh.createStarted)
        assertFalse(fresh.archived || fresh.pinned || fresh.hidden || fresh.stale)
        assertEquals(1.0, fresh.startedAt, 0.0) // the clock's now, as any new chat's start
        assertEquals(listOf(0), afterDeleteSaw)
        assertEquals(0, server.requestCount)
    }

    /** [arrange] makes the chat one whose Delete needs the server-first path; the local delete then refuses it. */
    private suspend fun refused(name: String, arrange: suspend () -> Unit) {
        neverSent()
        arrange()
        val before = rowsOf(KEY)
        assertFalse("the local delete took $name", repo.deleteNeverSent(KEY))
        assertEquals("$name: nothing of it changed", before, rowsOf(KEY))
        assertNotNull(db.sessionDao().get(KEY))
    }

    @Test
    fun neverSentDeleteRefusesWhatMayExistOnTheServerOrHoldsWork() = runTest {
        refused("a chat that exists on the server") { db.sessionDao().upsert(db.sessionDao().get(KEY)!!.copy(existsOnServer = true)) }
        db.sessionDao().delete(KEY)
        refused("a chat whose create was started") { db.sessionDao().upsert(db.sessionDao().get(KEY)!!.copy(createStarted = true)) }
        db.sessionDao().delete(KEY)
        refused("a chat with a message") {
            db.messageDao().insertAll(listOf(MessageEntity(KEY, 0, 1L, "user", null, "hi", null, null, null, null, 1.0, null)))
        }
        db.sessionDao().delete(KEY)
        // Failed, queued, sending or steered: a stored send may have reached the server, and its row is the message.
        refused("a chat with a pending send") {
            db.pendingSendDao().upsert(PendingSendEntity("p1", KEY, "unsent", "{}", 5L, "failed", null, "error"))
        }
        db.sessionDao().delete(KEY)
        refused("a chat with an active run") { db.activeRunDao().upsert(ActiveRunEntity("run_1", KEY, null, "running", 1L)) }
        db.sessionDao().delete(KEY)
        assertFalse("no row, nothing deleted", repo.deleteNeverSent(KEY))
        assertEquals(emptyList<Int>(), afterDeleteSaw)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun neverSentDeleteOfAClosedRepositoryIsRefused() = runTest {
        neverSent()
        val closing = ChatRepository(HermesApi(server.url("/").toString(), "secret-key"), db, active = { false })
        try {
            closing.deleteNeverSent(KEY)
            fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertEquals("closed", e.message)
        }
        assertNotNull(db.sessionDao().get(KEY))
    }

    @Test
    fun aLocalDeleteWaitsForATransactionThatHoldsTheRow() = runTest {
        neverSent(title = "t")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val writer = launch(Dispatchers.IO) {
            db.withTransaction {
                assertNotNull(db.sessionDao().get(KEY)) // the row is read...
                entered.countDown()
                release.hold() // ...and the transaction stays open while its writer decides
                db.sessionDao().upsert(db.sessionDao().get(KEY)!!.copy(title = "renamed"))
            }
        }
        try {
            assertTrue("the writer's transaction began", entered.await(10, TimeUnit.SECONDS))
            val gone = async(Dispatchers.Default) { repo.deleteNeverSent(KEY) }
            withContext(Dispatchers.Default) { delay(300) } // a named negative wait
            assertFalse("the local delete ran while another transaction held the row", gone.isCompleted)
            release.countDown()
            assertTrue("the delete ran once the other transaction had committed", gone.await())
        } finally {
            release.countDown()
        }
        withContext(Dispatchers.Default) { withTimeout(60_000) { writer.join() } }
        assertNull("the renamed row was deleted, not written back", db.sessionDao().get(KEY))
        assertEquals(listOf(0), afterDeleteSaw)
    }

    /** A dispatcher that runs nothing until the test takes one queued task: a caller parks between two of its steps. */
    private class Steps : CoroutineDispatcher() {
        private val tasks = ArrayDeque<Runnable>()
        val queued: Int get() = tasks.size
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            tasks.addLast(block)
        }
        fun runOne() = tasks.removeFirst().run()
    }

    /**
     * [writer] runs on a dispatcher the test steps by task ([Steps]). It is run for [tasks] tasks and left with exactly
     * one more queued while the local delete runs; then the rest of [writer]. What that one queued task is depends on
     * the tree, and the last two assertions are what tell the trees apart.
     *
     * Where the writer reads its row and writes it as two calls of its own, with a resumption of the caller between
     * them, the queued task is the continuation that writes: the row was read before the delete and is written back
     * after it, so those trees are red at "wrote the deleted chat back" (the head before the fix: 2 tasks for a rename,
     * 1 for a choice change; a transaction that only reads, with the write after it: 2 tasks; a read before the
     * transaction with the write inside it: 1 task; which is why the rename runs at both counts).
     *
     * On the fixed tree the last task the test runs enters `db.withTransaction`, which Room 2.8.5 hands whole to the
     * database's transaction executor (`startTransactionCoroutine`: the block runs under `runBlocking` on a thread of
     * that executor, and the DAO calls inside it run there too). The transaction commits by itself, and the one queued
     * task is the caller's continuation after it, which writes nothing more. A rename with 2 tasks has then committed
     * and the delete removes the renamed row; with 1 task the delete lands between its eligibility read and its
     * transaction, whose own read finds no row and writes nothing; a choice change with 1 task commits before the
     * delete. Nothing is written back either way.
     *
     * A delete that meets a writer holding its row inside an open transaction is
     * [aLocalDeleteWaitsForATransactionThatHoldsTheRow].
     */
    private suspend fun TestScope.readBeforeTheDeleteIsNotWrittenBack(name: String, tasks: Int, writer: suspend () -> Unit) {
        neverSent(title = "t")
        val steps = Steps()
        val change = async(steps) { writer() }
        fun stepWriter() {
            assertEquals("$name: the writer waits with exactly one task queued", 1, steps.queued)
            steps.runOne()
            // Room uses this test's scheduler. A fast read cannot finish before runOne() yields and
            // collapse two writer steps into one. Drain Room, not the parked writer continuation.
            testScheduler.runCurrent()
        }
        try {
            repeat(tasks) { stepWriter() }
            assertEquals("$name: the writer is parked before deletion", 1, steps.queued)
            assertTrue("the local delete ran", repo.deleteNeverSent(KEY))
        } finally {
            while (steps.queued > 0) stepWriter()
        }
        assertTrue("$name: the writer finished", change.isCompleted)
        change.await()
        assertNull("$name wrote the deleted chat back", db.sessionDao().get(KEY))
        assertEquals(0, server.requestCount)
    }

    private fun TestScope.scheduleRoomBetweenWriterSteps() {
        db.close()
        buildRepository(StandardTestDispatcher(testScheduler))
    }

    /** The rename at both step counts: the delete lands before its transaction begins, and after one has committed. */
    @Test
    fun aRenameReadBeforeTheLocalDeleteIsNotWrittenBackAfterIt() = runTest {
        scheduleRoomBetweenWriterSteps()
        readBeforeTheDeleteIsNotWrittenBack("a rename whose transaction has not begun", 1) { repo.rename(KEY, "renamed") }
        readBeforeTheDeleteIsNotWrittenBack("a rename whose transaction has committed", 2) { repo.rename(KEY, "renamed") }
    }

    @Test
    fun aChoiceChangeReadBeforeTheLocalDeleteIsNotWrittenBackAfterIt() = runTest {
        scheduleRoomBetweenWriterSteps()
        readBeforeTheDeleteIsNotWrittenBack("a choice change", 1) { repo.setChoice(KEY, ChatModel(model = "m")) }
    }

    /**
     * Astra first review, finding 5, as the controller ruled it: a taken replacement key is not refused by a read made
     * before the change. The insert of the replacement aborts on the taken key and the transaction rolls back with it, so
     * the deletion of the old chat is undone too. The caller gets the exception, never `false`: false says the chat is
     * none such and sends the drawer down the server-first [ChatRepository.delete], which deletes the old chat all the
     * same. Both chats keep their rows and their rows: the other chat holds a message, a pending send, a run and an
     * outcome; the old one holds a reply outcome, the one child the eligibility does not read (so it is still a chat that
     * was never sent).
     */
    @Test
    fun neverSentDeleteRefusesAReplacementKeyThatIsTaken() = runTest {
        neverSent(title = "t")
        db.replyOutcomeDao().upsert(ReplyOutcomeEntity(KEY, 1L, "failed", null))
        // The proposed replacement key is a server-backed chat's, one that holds a message, a send, a run and an outcome.
        val other = session(currentId = "apofis-other", lineageIds = "").copy(key = "apofis-other")
        db.sessionDao().upsert(other)
        db.messageDao().insertAll(listOf(MessageEntity("apofis-other", 0, 1L, "user", null, "hi", null, null, null, null, 1.0, null)))
        db.pendingSendDao().upsert(PendingSendEntity("p2", "apofis-other", "unsent", "{}", 5L, "queued", null, null))
        db.activeRunDao().upsert(ActiveRunEntity("run_1", "apofis-other", null, "running", 1L))
        db.replyOutcomeDao().upsert(ReplyOutcomeEntity("apofis-other", 1L, "failed", null))
        val oldRows = rowsOf(KEY)
        assertEquals("the old chat holds its row and its outcome", 2, oldRows)
        val otherRows = rowsOf("apofis-other")
        assertEquals("the other chat holds its row and four rows of its own", 5, otherRows)
        try {
            val gone = repo.deleteNeverSent(KEY, replacement = "apofis-other")
            fail("a taken replacement key aborts the delete: it returned $gone")
        } catch (_: SQLiteConstraintException) {
            // expected: the insert of the replacement aborted on the taken key, and the transaction rolled back
        }
        assertEquals("the chat keeps its row and its rows", oldRows, rowsOf(KEY))
        assertEquals("the chat keeps its row as it was", "t", db.sessionDao().get(KEY)!!.title)
        assertEquals("the other chat keeps its row and its rows", otherRows, rowsOf("apofis-other"))
        assertEquals("the other chat keeps its flags and its title", other, db.sessionDao().get("apofis-other"))
        assertEquals("afterDelete did not run", emptyList<Int>(), afterDeleteSaw)
        assertEquals(0, server.requestCount)
    }

    /** Astra first review, finding 5: the deleted chat's own key is no replacement; nothing changes. */
    @Test
    fun neverSentDeleteRefusesItsOwnKeyAsTheReplacement() = runTest {
        neverSent(title = "t")
        val before = db.sessionDao().get(KEY)
        try {
            repo.deleteNeverSent(KEY, replacement = KEY)
            fail("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // expected: refused before anything changed
        }
        assertEquals("the chat keeps its row", before, db.sessionDao().get(KEY))
        assertEquals("afterDelete did not run", emptyList<Int>(), afterDeleteSaw)
        assertEquals(0, server.requestCount)
    }

    private companion object {
        const val KEY = "apofis-r"
    }
}
