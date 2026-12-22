package xyz.rycerz.apofis.sync

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.test.runTest
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import xyz.rycerz.apofis.api.HermesApi
import xyz.rycerz.apofis.chat.Composer
import xyz.rycerz.apofis.db.AppDatabase
import xyz.rycerz.apofis.db.BLANKS
import xyz.rycerz.apofis.db.PRISTINE
import xyz.rycerz.apofis.db.PendingSendEntity
import xyz.rycerz.apofis.db.ReplyOutcomeEntity
import xyz.rycerz.apofis.db.SessionDao
import xyz.rycerz.apofis.db.SessionEntity

@RunWith(RobolectricTestRunner::class)
class BlankChatsTest {
    private lateinit var db: AppDatabase
    private lateinit var api: HermesApi
    private lateinit var repo: ChatRepository
    private val server = MockWebServer()
    private val open = AtomicBoolean(true)
    private val clock = AtomicLong(1_800_000_000_000L)
    private val now get() = clock.get() / 1000.0
    private val t get() = now - 600
    private val callbacks = AtomicInteger()
    private val owner = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val composer = Composer(owner)
    private val requests = CopyOnWriteArrayList<String>()
    @Volatile private var query: (String, List<Any?>) -> Unit = { _, _ -> }
    @Volatile private var checkActive: () -> Boolean = open::get
    @Volatile private var answer: (RecordedRequest) -> MockResponse = { MockResponse.Builder().code(500).build() }

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += "${request.method} ${request.target.substringBefore('?')}"
                return answer(request)
            }
        }
        server.start()
        api = HermesApi(server.url("/").toString(), "secret-key")
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryCallback(java.util.concurrent.Executor { it.run() }.asCoroutineDispatcher(),
                RoomDatabase.QueryCallback { sql, args -> query(sql.trim(), args) })
            .build()
        repo = repository()
    }

    private fun repository() = ChatRepository(api, db, clock::get, active = { checkActive() },
        afterDelete = { callbacks.incrementAndGet() })

    @After
    fun tearDown() {
        runBlocking { withTimeout(10_000) { owner.coroutineContext.job.cancelAndJoin() } }
        db.close()
        server.close()
    }

    private suspend fun seed(start: Double = t, title: String? = null): String = newSessionId().also { key ->
        db.sessionDao().upsert(SessionEntity(key = key, currentId = key, lineageIds = "", title = title, pinned = false,
            archived = false, startedAt = start, lastActiveAt = null, messageCount = 0, preview = null,
            stale = false, existsOnServer = false))
    }

    private suspend fun victim(): String = seed(title = "Victim").also {
        db.replyOutcomeDao().upsert(ReplyOutcomeEntity(it, 1, "completed", null))
    }

    private suspend fun rows() = db.sessionDao().all().associateBy { it.key }
    private suspend fun state(v: String) = rows() to db.replyOutcomeDao().rows(v)
    private suspend fun order(vararg keys: String) = assertEquals(keys.toList(), db.sessionDao().pristineKeys())
    private fun sql(statement: String) = db.openHelper.writableDatabase.execSQL(statement)
    private suspend fun <T> triggered(trigger: String, block: suspend () -> T): T {
        sql("CREATE TRIGGER b2n $trigger")
        return try { block() } finally { sql("DROP TRIGGER b2n") }
    }

    private fun Throwable?.constraint(message: String? = null) =
        generateSequence(this) { it.cause }.any {
            it is SQLiteConstraintException && (message == null || it.message.orEmpty().contains(message))
        }

    private suspend fun <T> holdingRepo(block: suspend (release: () -> Unit) -> T): T = coroutineScope {
        val locked = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = launch(Dispatchers.IO) {
            withRepositoryLock { locked.complete(Unit); withTimeout(10_000) { release.await() } }
        }
        try {
            withContext(Dispatchers.Default) { withTimeout(5_000) { locked.await() } }
            block { release.complete(Unit) }
        } finally {
            release.complete(Unit)
            holder.joinBounded()
        }
    }

    private suspend fun Job.joinBounded() = withContext(Dispatchers.Default) { withTimeout(10_000) { join() } }

    private suspend fun reached(label: String, gate: CompletableDeferred<Unit>) {
        assertNotNull(label, withContext(Dispatchers.Default) { withTimeoutOrNull(4_000) { gate.await() } })
    }

    @Test
    fun aSuppliedKeyNeverOverwritesARow() = runTest {
        val key = seed(title = "Occupied")
        val before = rows()
        assertTrue(runCatching { repo.createLocalSession(key) }.isFailure)
        assertEquals(before, rows())
    }

    @Test
    fun aSuppliedKeyMustBeAnOrdinaryAppKey() = runTest {
        val suffix = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        for (id in listOf(newSessionId(temporary = true), "apofis-push-1", "20261201_101010_ab12", "apofis-a",
            "apofis-" + "z".repeat(36), "apofis-" + suffix.uppercase(), "apofis-" + suffix.replace("-4", "-5"),
            "apofis-" + suffix.replace("-8", "-7"))) {
            assertTrue("case $id", runCatching { repo.createLocalSession(id) }.exceptionOrNull() is IllegalArgumentException)
            assertTrue(rows().isEmpty())
        }
        val valid = newSessionId()
        assertEquals(valid, repo.createLocalSession(valid))
    }

    @Test
    fun reuseSkipsHeldDeletingAndProvisionalBlanks() = runTest {
        val s1 = seed(t - 60)
        val s2 = seed()
        val seeds = db.sessionDao().listing()
        assertTrue("both seeds are pristine", seeds.all { it.pristine })
        assertEquals(mapOf(s1 to t - 60, s2 to t), seeds.associate { it.session.key to it.session.startedAt })
        suspend fun choose(skip: (String) -> Boolean = { false }): String {
            clock.addAndGet(1000)
            return repo.reuseOrCreate(skip)
        }
        assertEquals("the newest first", s2, choose())
        assertTrue(tryHoldProvisional(s2))
        val minted = try {
            assertEquals("a held blank is skipped", s1, choose())
            repo.beginDelete(s1)
            try { choose().also { assertTrue("nothing eligible: a new chat", it !in setOf(s1, s2)) } }
            finally { repo.endDelete(s1) }
        } finally { settleProvisional(s2) }
        assertEquals("released: the newest again", minted, choose())
        assertEquals("skip passes to the next newest", s1, choose { it == minted })
        assertEquals("and to the oldest", s2, choose { it == minted || it == s1 })
        assertTrue(requests.isEmpty())
    }

    @Test
    fun aBlankThatStopsBeingPristineAtTheDecisionIsSkippedAndUntouched() = runTest {
        val older = seed(t - 60)
        val newer = seed()
        order(newer, older)
        val before = rows()
        val inserted = AtomicBoolean()
        val chosen = repo.reuseOrCreate { key ->
            if (key == newer && inserted.compareAndSet(false, true)) runBlocking {
                db.pendingSendDao().upsert(PendingSendEntity("p-late", newer, "t", "{}", clock.get(), "queued", null, null))
            }
            false
        }
        assertEquals("a blank that stopped being pristine at the decision is skipped", older, chosen)
        assertEquals(before + (older to before.getValue(older).copy(startedAt = now)), rows())
        assertTrue(requests.isEmpty())
    }

    @Test
    fun reuseOnAClosedRepositoryChangesNothing() = runTest {
        seed()
        val before = rows()
        open.set(false)
        val error = runCatching { repo.reuseOrCreate { false } }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertEquals("closed", error?.message)
        assertEquals(before, rows())
    }

    @Test
    fun aSecondHoldOfTheSameKeyIsRefused() = runTest {
        val s = seed()
        assertTrue(tryHoldProvisional(s))
        try {
            assertFalse("a second hold of the same key is refused", tryHoldProvisional(s))
            assertTrue(isProvisional(s))
            val other = repo.reuseOrCreate { false }
            assertNotEquals(s, other)
            settleProvisional(s)
            assertFalse(isProvisional(s))
            clock.addAndGet(1000)
            assertEquals("released: ordinarily eligible again", s, repo.reuseOrCreate { it == other })
        } finally { settleProvisional(s) }
    }

    @Test
    fun aClosedGraphReusesNothing() = runTest {
        val newer = seed()
        try {
            order(newer)
            val before = rows()
            holdingRepo { release ->
                val scan = CompletableDeferred<Unit>()
                val lookup = async(Dispatchers.IO) {
                    runCatching { repo.reuseOrCreate { key ->
                        composer.isProtected(key).also { if (key == newer) scan.complete(Unit) }
                    } }
                }
                try {
                    reached("setup: the reuse read its candidates", scan)
                    open.set(false)
                    release()
                    val result = lookup.await()
                    assertTrue("a closed graph's reuse ends the operation", result.exceptionOrNull() is IllegalStateException)
                    assertEquals(before, rows())
                } finally {
                    release()
                    lookup.joinBounded()
                }
            }
        } finally { open.set(true) }
        assertTrue(requests.isEmpty())
    }

    @Test
    fun aProtectionThatWinsTheGapExcludesTheKey() = runTest {
        val older = seed(t - 60)
        val newer = seed()
        order(newer, older)
        val before = rows()
        holdingRepo { release ->
            val scan = CompletableDeferred<Unit>()
            val lookup = async(Dispatchers.IO) {
                runCatching { repo.reuseOrCreate { key ->
                    composer.isProtected(key).also { if (key == newer) scan.complete(Unit) }
                } }
            }
            try {
                reached("setup: the reuse read its candidates", scan)
                composer.edit(newer, " ", composer.current(newer).revision)
                assertTrue(composer.isProtected(newer))
                release()
                val result = lookup.await()
                assertEquals("a protection that won the gap excludes the key: the older eligible blank is chosen", older, result.getOrThrow())
                assertEquals(before + (older to before.getValue(older).copy(startedAt = now)), rows())
                assertEquals(" ", composer.current(newer).draft)
            } finally {
                release()
                lookup.joinBounded()
            }
        }
        assertTrue(requests.isEmpty())
    }

    @Test
    fun aLookupParkedAcrossACompensationDecidesWithoutTheHeldKey() = runTest {
        val older = seed(t - 60)
        val newer = newSessionId()
        assertTrue(tryHoldProvisional(newer))
        try {
            repo.createLocalSession(newer)
            order(newer, older)
            val seen = CopyOnWriteArrayList<String>()
            holdingRepo { release ->
                val scan = CompletableDeferred<Unit>()
                val lookup = async(Dispatchers.IO) {
                    runCatching { repo.reuseOrCreate { key ->
                        seen += key
                        composer.isProtected(key).also { if (key == older) scan.complete(Unit) }
                    } }
                }
                try {
                    reached("setup: the lookup read its candidates", scan)
                    db.sessionDao().delete(newer)
                    settleProvisional(newer)
                    release()
                    val result = lookup.await()
                    assertEquals("the held key never reached the decision", listOf(older), seen.distinct())
                    assertEquals(older, result.getOrThrow())
                    assertEquals(setOf(older), rows().keys)
                } finally {
                    release()
                    lookup.joinBounded()
                }
            }
        } finally { settleProvisional(newer) }
        assertTrue(requests.isEmpty())
    }

    @Test
    fun aFixedCollisionDoesNotUseAnEligibleAlternative() = runTest {
        val v = victim()
        val fixed = seed(title = "Occupied")
        val eligible = seed()
        order(eligible)
        val before = state(v)
        val draft = composer.current(fixed)
        composer.edit(fixed, "occupied", draft.revision)
        val protected = composer.current(fixed)
        assertTrue(runCatching { repo.deleteNeverSent(v, fixed) }.exceptionOrNull().constraint())
        assertEquals(before, state(v))
        assertEquals(protected, composer.current(fixed))
        assertEquals(0, callbacks.get())
        assertTrue(requests.isEmpty())
    }

    @Test
    fun aRestampAbortRollsBackTheVictim() = runTest {
        val v = victim()
        val s = seed()
        order(s)
        val before = state(v)
        val tag = "b2n-restamp"
        val trigger = "BEFORE UPDATE OF startedAt ON SessionEntity WHEN OLD.key='$s' AND NOT EXISTS " +
            "(SELECT 1 FROM SessionEntity WHERE key='$v') BEGIN SELECT RAISE(ABORT, '$tag'); END"
        triggered(trigger) {
            val result = runCatching { repo.deleteNeverSentAndLand(v) { false } }
            assertTrue("the chosen restamp exposes its constraint failure", result.exceptionOrNull().constraint(tag))
            assertEquals("rollback keeps the victim and its outcome", before, state(v))
            assertEquals(0, callbacks.get())
            assertTrue(requests.isEmpty())
        }
    }

    @Test
    fun anAutomaticInsertAbortRollsBackTheVictim() = runTest {
        val v = victim()
        order()
        val before = state(v)
        val tag = "b2n-fallback"
        val trigger = "BEFORE INSERT ON SessionEntity WHEN NOT EXISTS " +
            "(SELECT 1 FROM SessionEntity WHERE key='$v') BEGIN SELECT RAISE(ABORT, '$tag'); END"
        triggered(trigger) {
            val result = runCatching { repo.deleteNeverSentAndLand(v) { false } }
            assertTrue("the attempted insert exposes its constraint failure", result.exceptionOrNull().constraint(tag))
            assertEquals("rollback keeps the victim and its outcome", before, state(v))
            assertEquals(0, callbacks.get())
            assertTrue(requests.isEmpty())
        }
    }

    @Test
    fun aGraphClosingAtTheFallbackInsertRollsBackTheCascade() = runTest {
        val v = victim()
        order()
        val before = state(v)
        val cascaded = AtomicBoolean()
        val closed = AtomicBoolean()
        query = { sql, args ->
            if (sql == "DELETE FROM MessageEntity WHERE sessionKey = ?" && args == listOf(v)) cascaded.set(true)
            if (cascaded.get() && sql.startsWith("INSERT OR ABORT INTO `SessionEntity`", ignoreCase = true)) {
                closed.set(true)
                open.set(false)
            }
        }
        val result = runCatching { repo.deleteNeverSentAndLand(v) { false } }
        assertTrue("the last transaction check rejects the closed graph",
            result.exceptionOrNull().let { it is IllegalStateException && it.message == "closed" })
        assertTrue(closed.get())
        assertEquals(before, state(v))
        assertEquals(0, callbacks.get())
        assertTrue(requests.isEmpty())
    }

    @Test
    fun aLocalDecisionExcludesAHoldReleasedDuringItsScan() = runTest {
        val v = victim()
        val s1 = seed(t - 60)
        val s2 = seed()
        order(s2, s1)
        val before = rows()
        assertTrue(tryHoldProvisional(s2))
        try {
            val scanned = AtomicBoolean()
            query = { sql, _ -> if (sql == BLANKS && scanned.compareAndSet(false, true)) settleProvisional(s2) }
            val chosen = repo.deleteNeverSentAndLand(v) { false }
            assertTrue("setup: the local candidate scan ran", scanned.get())
            assertEquals("the scan retains its initial hold exclusion", s1, chosen)
            assertEquals(before - v + (s1 to before.getValue(s1).copy(startedAt = now)), rows())
            assertEquals(1, callbacks.get())
            assertEquals(s2, repo.reuseOrCreate { it == s1 })
        } finally { settleProvisional(s2) }
        assertTrue(requests.isEmpty())
    }

    @Test
    fun lateProtectionRestoresTheRejectedStart() = runTest {
        lateProtection(ignoreRestore = false)
    }

    @Test
    fun aFailedStartRestorationRollsBackTheVictim() = runTest {
        lateProtection(ignoreRestore = true)
    }

    private suspend fun lateProtection(ignoreRestore: Boolean) {
        val v = victim()
        val older = seed(t - 60)
        val newer = seed(t + if (ignoreRestore) 0.125 else 0.123456)
        order(newer, older)
        val before = state(v)
        val prior = before.first.getValue(newer)
        val revision = composer.current(newer).revision
        val armed = ThreadLocal<Boolean>()
        val witnessed = AtomicBoolean()
        query = { sql, args ->
            if (sql == "UPDATE SessionEntity SET startedAt = ? WHERE `key` = ? AND $PRISTINE" && args == listOf(now, newer)) {
                armed.set(true)
            }
        }
        checkActive = {
            if (armed.get() == true) {
                armed.remove()
                composer.edit(newer, " ", revision)
                witnessed.set(true)
            }
            open.get()
        }
        suspend fun decide() = runCatching { repo.deleteNeverSentAndLand(v, composer::isProtected) }
        val result = if (ignoreRestore) triggered("BEFORE UPDATE OF startedAt ON SessionEntity " +
            "WHEN OLD.key='$newer' AND NEW.startedAt=${prior.startedAt} BEGIN SELECT RAISE(IGNORE); END") { decide() }
        else decide()
        assertTrue("setup: local restamp reached its post-write check", witnessed.get())
        if (ignoreRestore) {
            assertTrue("a zero-row restoration aborts the Delete", result.exceptionOrNull() is IllegalStateException)
            assertEquals(before, state(v))
            assertEquals(0, callbacks.get())
        } else {
            assertEquals("late protection selects the older seed", older, result.getOrThrow())
            assertEquals("the rejected start is restored exactly", prior, rows()[newer])
            assertEquals(before.first - v + (older to before.first.getValue(older).copy(startedAt = now)), rows())
            assertEquals(1, callbacks.get())
        }
        assertEquals(" ", composer.current(newer).draft)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun aLocalLandingSkipsAMarkedBlank() = runTest {
        val v = victim()
        val older = seed(t - 60)
        val newer = seed()
        order(newer, older)
        val before = rows()
        repo.beginDelete(newer)
        try {
            assertEquals("the marked blank is passed over for the older seed", older, repo.deleteNeverSentAndLand(v) { false })
            assertEquals(before - v + (older to before.getValue(older).copy(startedAt = now)), rows())
            assertTrue(isBeingDeleted(newer))
        } finally { repo.endDelete(newer) }
        assertEquals(newer, repo.reuseOrCreate { it == older })
        db.sessionDao().delete(older)
        db.sessionDao().delete(newer)
        markTransition(initiallyMarked = false)
        markTransition(initiallyMarked = true)
        assertEquals(3, callbacks.get())
        assertTrue(requests.isEmpty())
    }

    @Test
    fun aWaitingReuseRescansAfterLocalRestamp() = runTest {
        val v = victim()
        val s1 = seed(t - 60)
        val s2 = seed()
        order(s2, s1)
        val before = rows()
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        answer = {
            arrived.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            MockResponse.Builder().code(200).addHeader("Content-Type", "application/json")
                .body("""{"object":"list","data":[],"has_more":false}""").build()
        }
        val b = repository()
        var lookupJob: Job? = null
        var landingJob: Job? = null
        val refresh = launch(Dispatchers.IO) { repo.refreshSessions() }
        try {
            assertTrue(arrived.await(5, TimeUnit.SECONDS))
            val scan = CompletableDeferred<Unit>()
            val waiting = async(Dispatchers.IO) {
                b.reuseOrCreate { key -> false.also { if (key == s2) scan.complete(Unit) } }
            }
            lookupJob = waiting
            reached("setup: the waiting lookup passed the newer seed", scan)
            val landing = async(Dispatchers.IO) { repo.deleteNeverSentAndLand(v) { it == s2 } }
            landingJob = landing
            val first = withContext(Dispatchers.Default) { withTimeoutOrNull(3_000) { landing.await() } }
            assertNotNull("local restamp completed before list release", first)
            assertEquals(s1, first)
            assertFalse(waiting.isCompleted)
            assertEquals(before - v + (s1 to before.getValue(s1).copy(startedAt = now)), rows())
            clock.addAndGet(1000)
            release.countDown()
            assertEquals("the waiting lookup uses the new candidate order", s1, waiting.await())
            assertEquals(before - v + (s1 to before.getValue(s1).copy(startedAt = now)), rows())
            assertEquals(1, callbacks.get())
        } finally {
            release.countDown()
            refresh.joinBounded()
            lookupJob?.joinBounded()
            landingJob?.joinBounded()
        }
        assertEquals(listOf("GET /api/sessions"), requests.toList())
    }

    @Test
    fun aWaitingNewRescansAfterFixedReplacement() = runTest {
        fixedWhileWaiting(cancel = false)
        fixedWhileWaiting(cancel = true)
        assertTrue(requests.isEmpty())
    }

    /** Room resumes its caller before its own transaction coroutine ends; resuming in place makes that order certain. */
    @Test
    fun aCancelledExactDeleteStillRunsItsCallback() = runTest {
        val v = victim()
        val fixed = newSessionId()
        val priorCalls = callbacks.get()
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val thrown = AtomicBoolean()
        query = { sql, args ->
            if (sql == "DELETE FROM MessageEntity WHERE sessionKey = ?" && args == listOf(v)) {
                entered.countDown()
                check(proceed.await(10, TimeUnit.SECONDS))
            }
        }
        val exact = async(Dispatchers.Unconfined) {
            try {
                repo.deleteNeverSent(v, fixed)
            } catch (e: CancellationException) {
                thrown.set(true)
                throw e
            }
        }
        try {
            assertTrue("setup: the delete reached its transaction", entered.await(4, TimeUnit.SECONDS))
            exact.cancel()
        } finally {
            proceed.countDown()
            exact.joinBounded()
            query = { _, _ -> }
        }
        assertTrue("setup: the block returned to its cancelled caller only after Room's coroutine ended", thrown.get())
        assertEquals(setOf(fixed), rows().keys)
        assertEquals("the callback ran after the committed delete", priorCalls + 1, callbacks.get())
        assertTrue(requests.isEmpty())
    }

    @Test
    fun aSendBetweenAdmissionAndWriteCannotBeLost() = runTest {
        val v = victim()
        order()
        val queue = SendQueue(api, db, { _, _ -> error("enqueue started a run") }, clock::get)
        val armed = AtomicBoolean()
        val parked = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val markerRan = CountDownLatch(1)
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { caller ->
            query = { sql, args ->
                if (sql == "SELECT * FROM PendingSendEntity WHERE sessionKey = ? ORDER BY createdAt" && args == listOf(v)) {
                    // The marker can run only once the serial caller has suspended in this transaction.
                    caller.executor.execute {
                        armed.set(true)
                        markerRan.countDown()
                    }
                    check(markerRan.await(10, TimeUnit.SECONDS)) { "admission marker timed out" }
                }
            }
            val parking = object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) {
                    val stop = armed.compareAndSet(true, false)
                    caller.dispatch(context) {
                        if (stop) {
                            parked.countDown()
                            check(resume.await(10, TimeUnit.SECONDS))
                        }
                        block.run()
                    }
                }
            }
            val delete = async(parking) { repo.deleteNeverSentAndLand(v) { false } }
            try {
                assertTrue("Delete caller parked after the admission read", parked.await(4, TimeUnit.SECONDS))
                query = { _, _ -> }
                val send = withContext(Dispatchers.IO) { withTimeout(3_000) { runCatching { queue.enqueue(v, "late") } } }
                val stored = send.getOrNull()?.let { id ->
                    withContext(Dispatchers.IO) { withTimeout(3_000) { db.pendingSendDao().get(id) } }.also {
                        assertEquals(id, it?.idempotencyKey)
                        assertEquals("late", it?.text)
                    }
                }
                resume.countDown()
                val landed = withContext(Dispatchers.Default) { withTimeout(4_000) { delete.await() } }
                if (send.isSuccess) {
                    assertNull("a committed intervening send survives local admission", landed)
                    assertNotNull(db.sessionDao().get(v))
                    assertEquals(listOf(stored), db.pendingSendDao().rows(v))
                    assertEquals(0, callbacks.get())
                } else {
                    assertTrue(send.exceptionOrNull() is IllegalArgumentException)
                    assertEquals("unknown session", send.exceptionOrNull()?.message)
                    assertNotNull(landed)
                    assertEquals(setOf(landed), rows().keys)
                    assertTrue(db.pendingSendDao().rows(v).isEmpty())
                    assertEquals(1, callbacks.get())
                }
            } finally {
                query = { _, _ -> }
                markerRan.countDown()
                resume.countDown()
                delete.joinBounded()
            }
        }
        assertTrue(requests.isEmpty())
    }

    /**
     * The local Delete of a never-sent chat that is not the open one (`deleteNeverSent(key)`: no replacement, no landing) is the
     * cascade alone. Its last check is a landing's: a graph that closed while the cascade ran gets the closed exception, and the
     * rows the cascade had already deleted return with the rollback (intended).
     */
    @Test
    fun aGraphClosingDuringAnUnselectedDeleteRollsBackTheCascade() = runTest {
        val v = victim()
        val before = state(v)
        val cascaded = AtomicBoolean()
        val closed = AtomicBoolean()
        query = { sql, args ->
            if (sql == "DELETE FROM MessageEntity WHERE sessionKey = ?" && args == listOf(v)) cascaded.set(true)
            // The callback runs before its statement: by then the row is deleted and the outcome is the cascade's last table.
            if (cascaded.get() && sql == "DELETE FROM ReplyOutcomeEntity WHERE sessionKey = ?" && args == listOf(v)) {
                closed.set(true)
                open.set(false)
            }
        }
        try {
            val result = runCatching { repo.deleteNeverSent(v) }
            assertTrue("setup: the graph closed while the cascade ran", closed.get())
            val failure = result.exceptionOrNull()
            assertTrue("a closure during the cascade rolls the unselected delete back", failure is IllegalStateException && failure.message == "closed")
            assertEquals(before, state(v))
            assertEquals(0, callbacks.get())
        } finally {
            open.set(true)
        }
        assertTrue(requests.isEmpty())
    }

    private suspend fun markTransition(initiallyMarked: Boolean) = coroutineScope {
        val v = victim()
        val older = seed(t - 60)
        val newer = seed()
        order(newer, older)
        if (initiallyMarked) repo.beginDelete(newer)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        query = { sql, _ ->
            if (sql == BLANKS) {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }
        }
        try {
            val decision = async(Dispatchers.IO) { repo.deleteNeverSentAndLand(v) { false } }
            try {
                assertTrue(entered.await(4, TimeUnit.SECONDS))
                withContext(Dispatchers.Default) {
                    val contender = launch(start = CoroutineStart.UNDISPATCHED) {
                        if (initiallyMarked) repo.endDelete(newer) else repo.beginDelete(newer)
                    }
                    try {
                        delay(300)
                        assertTrue("mark transition waits for the local decision",
                            !contender.isCompleted && isBeingDeleted(newer) == initiallyMarked)
                    } finally { release.countDown() }
                    contender.join()
                }
                assertEquals(!initiallyMarked, isBeingDeleted(newer))
                assertEquals(if (initiallyMarked) older else newer, decision.await())
            } finally {
                release.countDown()
                decision.joinBounded()
            }
        } finally {
            query = { _, _ -> }
            if (isBeingDeleted(newer)) repo.endDelete(newer)
        }
        db.sessionDao().delete(older)
        db.sessionDao().delete(newer)
    }

    private suspend fun fixedWhileWaiting(cancel: Boolean) = coroutineScope {
        val v = victim()
        order()
        val fixed = newSessionId()
        val priorCalls = callbacks.get()
        val scans = AtomicInteger()
        val returns = AtomicInteger()
        val queued = CompletableDeferred<Unit>()
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val b = repository()
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { thread ->
            val real = db.sessionDao()
            val observed = object : SessionDao by real {
                override suspend fun pristineKeys(): List<String> {
                    val keys = real.pristineKeys()
                    if (returns.incrementAndGet() == 1) {
                        assertTrue("setup: ordinary New read an empty list (cancel=$cancel)", keys.isEmpty())
                        // This turn returns the list to New, filters it and suspends on the held lock.
                        // A marker on the same serial executor can run only after that turn yields.
                        thread.executor.execute { queued.complete(Unit) }
                    }
                    return keys
                }
            }
            ChatRepository::class.java.getDeclaredField("sessionDao").apply { isAccessible = true }.set(b, observed)
            holdingRepo { release ->
                query = { sql, args ->
                    if (sql == BLANKS) scans.incrementAndGet()
                    if (cancel && sql == "DELETE FROM MessageEntity WHERE sessionKey = ?" && args == listOf(v)) {
                        entered.countDown()
                        check(proceed.await(10, TimeUnit.SECONDS))
                    }
                }
                val waiting = async(thread) { b.reuseOrCreate { false } }
                try {
                    val ready = withContext(Dispatchers.Default) { withTimeoutOrNull(4_000) { queued.await() } }
                    assertNotNull("setup: ordinary New queued on the held lock (cancel=$cancel, " +
                        "SQL starts=${scans.get()}, DAO returns=${returns.get()}, active=${waiting.isActive})", ready)
                    assertEquals(1, scans.get())
                    assertFalse(waiting.isCompleted)
                    assertEquals(setOf(v), rows().keys)
                    val exact = async(Dispatchers.IO) { repo.deleteNeverSent(v, fixed) }
                    try {
                        if (cancel) {
                            assertTrue(entered.await(4, TimeUnit.SECONDS))
                            exact.cancel()
                        }
                    } finally { proceed.countDown() }
                    withContext(Dispatchers.Default) { withTimeout(4_000) { exact.join() } }
                    if (!cancel) assertTrue(exact.await())
                    assertEquals(setOf(fixed), rows().keys)
                    assertEquals(priorCalls + 1, callbacks.get())
                    release()
                    assertEquals("the waiting lookup adopts the fixed replacement (cancel=$cancel)", fixed, waiting.await())
                    assertEquals(setOf(fixed), rows().keys)
                } finally {
                    proceed.countDown()
                    release()
                    waiting.joinBounded()
                    query = { _, _ -> }
                }
            }
        }
        db.sessionDao().delete(fixed)
    }
}
