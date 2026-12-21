package xyz.rycerz.apofis.db

import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import xyz.rycerz.apofis.api.HermesApi
import xyz.rycerz.apofis.sync.ChatRepository
import xyz.rycerz.apofis.sync.ListRead
import xyz.rycerz.apofis.sync.newSessionId

/** PRISTINE in both of its uses (the list projection and the candidate read), and the list read of one subscription. */
@RunWith(RobolectricTestRunner::class)
class PristineListingTest {
    private lateinit var server: MockWebServer
    private lateinit var db: AppDatabase
    private lateinit var repo: ChatRepository
    private val requests = CopyOnWriteArrayList<RecordedRequest>()
    private val clock = AtomicLong(1_800_000_000_000L)

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                return MockResponse.Builder().code(500).build()
            }
        }
        server.start()
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = ChatRepository(HermesApi(server.url("/").toString(), "secret-key"), db, clock::get)
    }

    @After
    fun tearDown() {
        db.close()
        server.close()
    }

    /** The row createLocalSession writes under [key] (the mint), with [change] applied to it. */
    private fun row(key: String, change: SessionEntity.() -> SessionEntity = { this }) = SessionEntity(
        key = key, currentId = key, lineageIds = "", title = null, pinned = false, archived = false,
        startedAt = clock.get() / 1000.0, lastActiveAt = null, messageCount = 0, preview = null, stale = false,
        existsOnServer = false,
    ).let(change)

    /** A server-backed chat row as a refresh lists it: listed, and never pristine. */
    private fun serverRow(key: String, title: String) = SessionEntity(
        key = key, currentId = key, lineageIds = "", title = title, pinned = false, archived = false,
        startedAt = 1.0, lastActiveAt = 2.0, messageCount = 2, preview = "p", stale = false, existsOnServer = true,
    )

    private fun message(key: String) = MessageEntity(key, 0, 1, "user", null, "hi", null, null, null, null, 1.0, null)

    private fun pending(key: String, state: String) = PendingSendEntity("p-$state-$key", key, "t", "{}", clock.get(), state, null, null)

    private fun rowCase(name: String, change: SessionEntity.() -> SessionEntity): Pair<String, SessionEntity.() -> SessionEntity> = name to change

    private fun tableCase(name: String, write: suspend (String) -> Unit): Pair<String, suspend (String) -> Unit> = name to write

    /** One child row of each of the eight other tables under a key, and its removal. */
    private class Child(val table: String, val insert: suspend (String) -> Unit, val remove: suspend (String) -> Unit)

    /** The eight child tables in the order LISTING_TABLES names them after SessionEntity. */
    private val children = listOf(
        Child("MessageEntity", { k -> db.messageDao().insertAll(listOf(message(k))) }, { k -> db.messageDao().deleteSession(k) }),
        Child("PendingSendEntity", { k -> db.pendingSendDao().upsert(pending(k, "queued")) }, { k -> db.pendingSendDao().delete("p-queued-$k") }),
        Child("ActiveRunEntity", { k -> db.activeRunDao().upsert(ActiveRunEntity("r-$k", k, null, "running", 1L)) }, { k -> db.activeRunDao().delete("r-$k") }),
        Child("ReplyOutcomeEntity", { k -> db.replyOutcomeDao().upsert(ReplyOutcomeEntity(k, 1, "completed", null)) }, { k -> db.sessionDao().deleteReplyOutcomes(k) }),
        Child("ImageBindingEntity", { k -> db.imageBindingDao().upsert(ImageBindingEntity(k, 1, "d")) }, { k -> db.imageBindingDao().delete(k, 1) }),
        Child("AgentFileEntity", { k -> db.agentFileDao().insert(AgentFileEntity(k, 1, "a.png", "d")) }, { k -> db.agentFileDao().deleteIf(k, 1, "a.png", "d") }),
        Child("NoticeOutboxEntity", { k -> db.noticeOutboxDao().upsert(NoticeOutboxEntity("run:r-$k", k, "r-$k", 1, "FINISHED", 0, 1)) }, { k -> db.noticeOutboxDao().delete(0, "run:r-$k") }),
        Child("NoticeStateEntity", { k -> db.noticeStateDao().upsert(NoticeStateEntity(k, 0, 1, "r-$k", "FINISHED", "run:r-$k")) }, { _ -> db.noticeStateDao().clear() }), // one notice state row exists at a time
    )

    /** [key] as the list shows it (null: not listed) and whether the candidate read names it. */
    private suspend fun uses(key: String): Pair<Boolean?, Boolean> =
        db.sessionDao().listing().firstOrNull { it.session.key == key }?.pristine to (key in db.sessionDao().pristineKeys())

    @Test
    fun aGenuineLocalMintIsPristineInBothUses() = runTest {
        val k = repo.createLocalSession()
        assertEquals(row(k), db.sessionDao().get(k)) // the helper is the mint
        assertEquals(true to true, uses(k))
        assertTrue(requests.isEmpty())
    }

    /** Each row term alone, on a minted key, keeps the row out of both uses; a hidden or archived one is not listed at all. */
    @Test
    fun everyRowTermAloneKeepsAMintedRowOut() = runTest {
        val cases: List<Pair<String, SessionEntity.() -> SessionEntity>> = listOf(
            rowCase("existsOnServer true") { copy(existsOnServer = true) },
            rowCase("createStarted true") { copy(createStarted = true) },
            rowCase("messageCount 1") { copy(messageCount = 1) },
            rowCase("title \"Notes\"") { copy(title = "Notes") },
            rowCase("title \"\"") { copy(title = "") },
            rowCase("preview \"p\"") { copy(preview = "p") },
            rowCase("lastActiveAt 1.0") { copy(lastActiveAt = 1.0) },
            rowCase("model \"m\"") { copy(model = "m") },
            rowCase("provider \"p\"") { copy(provider = "p") },
            rowCase("reasoning \"low\"") { copy(reasoning = "low") },
            rowCase("fast false") { copy(fast = false) },
            rowCase("fast true") { copy(fast = true) },
            rowCase("pinned true") { copy(pinned = true) },
            rowCase("stale true") { copy(stale = true) },
            rowCase("currentId \"tip\"") { copy(currentId = "tip") },
            rowCase("lineageIds \"old\"") { copy(lineageIds = "old") },
        )
        for ((name, change) in cases) {
            val k = newSessionId()
            db.sessionDao().upsert(row(k, change))
            assertEquals(name, false to false, uses(k))
        }
        val unlisted: List<Pair<String, SessionEntity.() -> SessionEntity>> = listOf(
            rowCase("hidden true") { copy(hidden = true) },
            rowCase("archived true") { copy(archived = true) },
        )
        for ((name, change) in unlisted) {
            val k = newSessionId()
            db.sessionDao().upsert(row(k, change))
            assertEquals(name, null to false, uses(k)) // not in the list at all
        }
        assertTrue(requests.isEmpty())
    }

    /** Every key outside the mint grammar keeps a row out of both uses; genuine mints are pristine. */
    @Test
    fun everyKeyTermAloneKeepsARowOut() = runTest {
        val u = UUID.randomUUID().toString() // 36 characters, lower-case
        val cases = listOf(
            "reserved tmp" to "apofis-tmp-" + "0".repeat(32),
            "reserved push" to "apofis-push-" + "0".repeat(31),
            "reserved probe" to "apofis-probe-" + "0".repeat(30), // each 43 long; negatives, not single-term mutants of the prefix terms
            "upper-case prefix" to "APOFIS-" + u, // an upper-case prefix with an otherwise valid lower-case suffix
            "short" to "apofis-a",
            "cli shape" to "20261201_101010_ab12",
            "right length, wrong alphabet" to "apofis-" + "z".repeat(36),
            "upper-case suffix" to "apofis-" + u.uppercase(),
            "wrong separator" to "apofis-" + u.replaceRange(8, 9, "_"),
            "wrong version" to "apofis-" + u.replaceRange(14, 15, "1"),
            "wrong variant" to "apofis-" + u.replaceRange(19, 20, "c"),
            "suffix after a NUL" to "apofis-" + u + "\u0000x", // 45 bytes
        )
        for ((name, key) in cases) {
            db.sessionDao().upsert(row(key))
            assertEquals(name, false to false, uses(key))
        }
        repeat(50) {
            val k = newSessionId()
            db.sessionDao().upsert(row(k))
            assertEquals("genuine mint $k", true to true, uses(k))
        }
        assertTrue(requests.isEmpty())
    }

    /** A row of each of the eight tables alone keeps a minted row out of both uses; the same row under another key does not. */
    @Test
    fun everyTableAloneKeepsARowOutAndAnotherKeysRowDoesNot() = runTest {
        val other = "apofis-other"
        val cases: List<Pair<String, suspend (String) -> Unit>> = listOf(
            tableCase("message row") { key -> db.messageDao().insertAll(listOf(message(key))) },
            tableCase("pending queued") { key -> db.pendingSendDao().upsert(pending(key, "queued")) },
            tableCase("pending sending") { key -> db.pendingSendDao().upsert(pending(key, "sending")) },
            tableCase("pending failed") { key -> db.pendingSendDao().upsert(pending(key, "failed")) },
            tableCase("pending steering") { key -> db.pendingSendDao().upsert(pending(key, "steering")) },
            tableCase("pending steered") { key -> db.pendingSendDao().upsert(pending(key, "steered")) },
            tableCase("active run") { key -> db.activeRunDao().upsert(ActiveRunEntity("r-$key", key, null, "running", 1L)) },
            tableCase("reply outcome") { key -> db.replyOutcomeDao().upsert(ReplyOutcomeEntity(key, 1, "completed", null)) },
            tableCase("image binding alone") { key -> db.imageBindingDao().upsert(ImageBindingEntity(key, 1, "d")) },
            tableCase("agent file binding alone") { key -> db.agentFileDao().insert(AgentFileEntity(key, 1, "a.png", "d")) },
            tableCase("notice outbox alone") { key -> db.noticeOutboxDao().upsert(NoticeOutboxEntity("run:r-$key", key, "r-$key", 1, "FINISHED", 0, 1)) },
            tableCase("notice state alone") { key -> db.noticeStateDao().upsert(NoticeStateEntity(key, 0, 1, "r-$key", "FINISHED", "run:r-$key")) },
        )
        for ((name, write) in cases) {
            val k = newSessionId()
            db.sessionDao().upsert(row(k))
            write(other) // first the same row under another key
            assertEquals("$name: another key's row keeps it pristine", true to true, uses(k))
            write(k)
            assertEquals(name, false to false, uses(k))
        }
        assertTrue(requests.isEmpty())
    }

    /** One continuous subscription sees each child table's insert and removal for one blank, and the session-only changes. */
    @Test
    fun oneSubscriptionSeesEveryTableAddedAndRemoved() = runBlocking {
        val k = repo.createLocalSession()
        val j = repo.createLocalSession()
        val stamps = AtomicLong()
        val reads = Channel<ListRead>(Channel.UNLIMITED)
        val collector = CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            repo.listReads(emptyFlow(), stamps::incrementAndGet).collect { reads.send(it) }
        }
        var last = 0L
        fun flag(r: ListRead, key: String) = r.rows.firstOrNull { it.session.key == key }?.pristine

        /** Receives until one single read satisfies [want]; every received stamp is larger than the one before it. */
        suspend fun next(what: String, want: (ListRead) -> Boolean) {
            val read = withContext(Dispatchers.Default) {
                withTimeoutOrNull(10_000) {
                    var r: ListRead
                    do {
                        r = reads.receive()
                        assertTrue("$what: stamp ${r.stamp} is not larger than the previous stamp $last", r.stamp > last)
                        last = r.stamp
                    } while (!want(r))
                    r
                }
            }
            assertNotNull("$what: no list read showed it", read)
        }

        var ended = false
        try {
            next("start") { flag(it, k) == true && flag(it, j) == true }
            for (child in children) {
                val table = child.table
                child.insert(j)
                next("$table added for j") { flag(it, k) == true && flag(it, j) == false }
                child.remove(j)
                next("$table removed for j") { flag(it, k) == true && flag(it, j) == true }
                child.insert(k)
                next("$table added for k") { flag(it, k) == false && flag(it, j) == true }
                child.remove(k)
                next("$table removed for k") { flag(it, k) == true && flag(it, j) == true }
            }

            // The session-only changes: exactly the changed row each time.
            val other = "apofis-other"
            val keys = { r: ListRead -> r.rows.map { it.session.key }.toSet() }
            val listed = { r: ListRead -> r.rows.single { it.session.key == other } }
            db.sessionDao().upsert(serverRow(other, "Other"))
            next("session added") { keys(it) == setOf(k, j, other) && listed(it).session.title == "Other" && flag(it, k) == true && flag(it, j) == true }
            db.sessionDao().upsert(serverRow(other, "Other 2"))
            next("session updated") { keys(it) == setOf(k, j, other) && listed(it).session.title == "Other 2" && flag(it, k) == true && flag(it, j) == true }
            db.sessionDao().deleteRow(other)
            next("session removed") { keys(it) == setOf(k, j) } // removal means the row is absent, not pristine = false
        } finally {
            collector.cancel()
            ended = withContext(Dispatchers.Default) { withTimeoutOrNull(10_000) { collector.join(); true } } ?: false
        }
        assertTrue("the collector ended once cancelled", ended)
        assertTrue(requests.isEmpty())
    }

    /** On a realistic list the correlated reads of the five session-keyed tables search by index; the plan is printed. */
    @Test
    fun theListingPlanSearchesTheSessionKeyedTablesByIndex() = runTest {
        val blanks = List(10) { row(newSessionId()) }
        db.withTransaction {
            val sessions = ArrayList<SessionEntity>(2_000)
            val messages = ArrayList<MessageEntity>(4_000)
            repeat(2_000) { i ->
                val key = newSessionId()
                sessions += serverRow(key, "Chat $i")
                messages += MessageEntity(key, 0, 2L * i, "user", null, "q", null, null, null, null, 1.0, null)
                messages += MessageEntity(key, 1, 2L * i + 1, "assistant", null, "a", null, null, null, null, 2.0, null)
                if (i < 20) {
                    db.pendingSendDao().upsert(pending(key, "queued"))
                    db.replyOutcomeDao().upsert(ReplyOutcomeEntity(key, 1, "completed", null))
                    db.imageBindingDao().upsert(ImageBindingEntity(key, 1, "d"))
                    db.agentFileDao().insert(AgentFileEntity(key, 1, "a.png", "d"))
                }
                if (i < 5) db.activeRunDao().upsert(ActiveRunEntity("r-$key", key, null, "running", 1L))
                if (i < 10) {
                    db.noticeOutboxDao().upsert(NoticeOutboxEntity("run:r-$key", key, "r-$key", 1, "FINISHED", 0, 1))
                    db.noticeStateDao().upsert(NoticeStateEntity(key, 0, 1, "r-$key", "FINISHED", "run:r-$key"))
                }
            }
            db.sessionDao().upsertAll(sessions)
            db.messageDao().insertAll(messages)
            db.sessionDao().upsertAll(blanks)
        }

        val listed = db.sessionDao().listing()
        assertEquals(2_010, listed.size)
        val blankKeys = blanks.map { it.key }.toSet()
        assertEquals(blankKeys, listed.filter { it.pristine }.map { it.session.key }.toSet())
        assertEquals(blankKeys, db.sessionDao().pristineKeys().toSet())

        val plans = ArrayList<String>()
        for ((name, sql) in listOf("LISTING" to LISTING, "BLANKS" to BLANKS)) {
            val lines = ArrayList<String>()
            db.query("EXPLAIN QUERY PLAN $sql", null).use { c ->
                val detail = c.getColumnIndexOrThrow("detail")
                while (c.moveToNext()) lines += c.getString(detail)
            }
            println("query plan $name: ${lines.size} lines")
            lines.forEach { println("query plan $name: $it") }
            plans += lines
        }
        // The lines of PendingSendEntity, ActiveRunEntity and NoticeOutboxEntity (no session index) are recorded above, not asserted.
        for (table in listOf("MessageEntity", "ReplyOutcomeEntity", "ImageBindingEntity", "AgentFileEntity", "NoticeStateEntity")) {
            assertTrue("$table: no plan line searches it by session key. Plans: $plans", plans.any { it.contains(table) && it.contains("(sessionKey=?)") })
        }
        assertTrue(requests.isEmpty())
    }

    /** Blank candidates come newest start first, the key breaking ties. */
    @Test
    fun candidatesAreNewestFirstWithTheKeyBreakingTies() = runTest {
        val k1 = repo.createLocalSession()
        val k2 = repo.createLocalSession() // minted at the same clock
        clock.addAndGet(1_000)
        val k3 = repo.createLocalSession()
        assertEquals(listOf(k3, maxOf(k1, k2), minOf(k1, k2)), db.sessionDao().pristineKeys())
        assertTrue(requests.isEmpty())
    }
}
