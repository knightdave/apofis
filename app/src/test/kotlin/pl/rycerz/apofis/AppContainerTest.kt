package pl.rycerz.apofis

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteException
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.SupportSQLiteStatement
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import javax.crypto.KeyGenerator
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okio.Buffer
import pl.rycerz.apofis.chat.Composer
import pl.rycerz.apofis.api.HermesApi
import pl.rycerz.apofis.api.fixture
import pl.rycerz.apofis.db.ActiveRunEntity
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import pl.rycerz.apofis.db.AgentFileEntity
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.SessionEntity
import pl.rycerz.apofis.images.ImageStore
import pl.rycerz.apofis.media.AddonStatus
import pl.rycerz.apofis.media.AttachmentState
import pl.rycerz.apofis.media.Attachments
import pl.rycerz.apofis.push.Wake
import pl.rycerz.apofis.run.RunFollower
import pl.rycerz.apofis.settings.CredentialStore
import pl.rycerz.apofis.settings.Credentials
import pl.rycerz.apofis.sync.ChatRepository
import pl.rycerz.apofis.sync.RetryResult
import pl.rycerz.apofis.sync.RunStarter
import pl.rycerz.apofis.sync.SendQueue
import pl.rycerz.apofis.sync.SendWorker
import pl.rycerz.apofis.sync.withRepositoryLock

private val A = Credentials("https://a.example/", "key-a")
private val B = Credentials("https://b.example/", "key-b")

@RunWith(RobolectricTestRunner::class)
class AppContainerTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private var failNextKeyUse = false
    private val store = CredentialStore(app) {
        if (failNextKeyUse) {
            failNextKeyUse = false
            throw GeneralSecurityException("keystore unavailable")
        }
        key
    }
    private lateinit var container: AppContainer

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        container = AppContainer(app, store) { db }
    }

    @After
    fun tearDown() = db.close()

    private suspend fun addSession(key: String) = db.sessionDao().upsert(
        SessionEntity(
            key = key, currentId = key, lineageIds = "", title = null, pinned = false, archived = false,
            startedAt = 1.0, lastActiveAt = null, messageCount = 0, preview = null, stale = false,
            existsOnServer = true, hidden = false,
        ),
    )

    private fun assertClosed(block: () -> Unit) {
        try {
            block()
            fail("a closed instance must refuse use")
        } catch (e: IllegalStateException) {
            assertEquals("closed", e.message)
        }
    }

    private fun Composer.edit(key: String, text: String) = edit(key, text, current(key).revision)

    private suspend fun expectFailure(c: Credentials) {
        try {
            container.connect(c)
            fail("a failed switch must not report success")
        } catch (_: GeneralSecurityException) {
        }
    }

    @Test
    fun switchingServerClosesTheOldInstanceThenClearsTheCache() = runTest {
        container.connect(A)
        val old = container.connected()!!
        addSession("apofis-a")

        container.connect(B)

        val now = container.connected()!!
        assertFalse(old.isOpen)
        assertNotSame(old, now)
        assertEquals(B, now.credentials)
        assertEquals(now, container.connection.value)
        assertTrue(db.sessionDao().all().isEmpty())
        assertEquals(B, store.load())

        // A retained old instance can neither drain nor write, even into a session key the new server also has.
        addSession("apofis-b")
        val key = now.sendQueue.enqueue("apofis-b", "for server B")
        val rows = db.pendingSendDao().observe("apofis-b")
        val before = db.pendingSendDao().get(key)
        assertFalse(old.sendQueue.drain())
        try {
            old.sendQueue.enqueue("apofis-b", "from server A")
            fail("a closed queue must refuse writes")
        } catch (e: IllegalStateException) {
            assertEquals("closed", e.message)
        }
        assertEquals(listOf(before), rows.first())
        assertClosed { old.repo }
        assertClosed { old.follower }
        assertClosed { old.api }
    }

    @Test
    fun onlyAServerWithoutACacheStartsFresh() = runTest {
        container.connect(A)
        assertTrue("the first server", container.connected()!!.fresh)
        container.connect(A.copy(apiKey = "key-a2"))
        assertFalse("a new key keeps the cache", container.connected()!!.fresh)
        assertFalse("a restart keeps the cache", AppContainer(app, store) { db }.connected()!!.fresh)
        container.connect(B)
        assertTrue("another server", container.connected()!!.fresh)
    }

    @Test
    fun switchToAnotherServerLeavesNoAgentFile() = runTest {
        val requests = Collections.synchronizedList(mutableListOf<String>())
        val serverA = recordingServer(requests)
        val serverB = recordingServer(requests)
        try {
            container.connect(Credentials(serverA.url("/").toString(), "key-a"))
            addSession("apofis-a")
            val digest = container.imageStore.put(byteArrayOf(1, 2, 3))!!
            db.agentFileDao().insert(AgentFileEntity("apofis-a", 1, "/srv/out/chart.png", digest))
            withContext(Dispatchers.Default) { withTimeout(10_000) { container.startup.join() } }
            // The collection that ends every switch drops orphaned bindings too, so look before it does: the switch's
            // own delete must already have removed the row.
            val seen = mutableListOf<List<String>>()
            container.beforeImageRows = { seen += db.agentFileDao().digests() }

            container.connect(Credentials(serverB.url("/").toString(), "key-b"))

            assertEquals(emptyList<String>(), seen.firstOrNull())
            assertEquals(emptyList<String>(), db.agentFileDao().digests())
            assertNull(container.imageStore.file(digest))
        } finally {
            serverA.close()
            serverB.close()
        }
    }

    @Test
    fun anotherUrlThanTheSavedOneAlwaysAsks() = runTest {
        assertFalse(container.willClearCache(B.baseUrl)) // nothing saved yet
        container.connect(A)
        assertTrue(container.willClearCache(B.baseUrl)) // asked even with an empty cache
        assertFalse(container.willClearCache(A.baseUrl))
    }

    @Test
    fun newKeyForTheSameServerKeepsTheCacheAndReschedulesQueuedSends() = runTest {
        container.connect(A)
        val old = container.connected()!!
        addSession("apofis-a")
        old.sendQueue.enqueue("apofis-a", "waiting")
        val work = WorkManager.getInstance(app)
        work.cancelAllWork().result.get()

        container.connect(A.copy(apiKey = "key-a2"))

        assertFalse(old.isOpen)
        assertEquals("key-a2", container.connected()!!.credentials.apiKey)
        assertEquals(1, db.sessionDao().all().size)
        assertEquals(1, db.pendingSendDao().allQueued().size)
        val infos = work.getWorkInfosForUniqueWork(SendWorker.WORK_NAME).get()
        assertTrue(infos.any { it.state == WorkInfo.State.ENQUEUED })
    }

    @Test
    fun newKeyForTheSameServerQuarantinesSendsTheOldKeyMayHaveStarted() = runTest {
        container.connect(A)
        val old = container.connected()!!
        addSession("apofis-a")
        val tried = old.sendQueue.enqueue("apofis-a", "accepted under key A, response lost")
        db.pendingSendDao().update(db.pendingSendDao().get(tried)!!.copy(attempted = true))
        val fresh = old.sendQueue.enqueue("apofis-a", "never sent")

        container.connect(A.copy(apiKey = "key-a2"))

        // Hermes scopes idempotency keys by API key: the same key under the new one could start a second run.
        val quarantined = db.pendingSendDao().get(tried)!!
        assertEquals("failed", quarantined.state)
        assertEquals("unconfirmed", quarantined.error)
        assertEquals(RetryResult.NEEDS_CONFIRMATION, container.connected()!!.sendQueue.retry(tried))
        assertEquals("queued", db.pendingSendDao().get(fresh)!!.state)
    }

    @Test
    fun retryInFlightAcrossAKeyChangeEndsQuarantined() = runTest {
        container.connect(A)
        val old = container.connected()!!
        addSession("apofis-a")
        val tried = old.sendQueue.enqueue("apofis-a", "accepted under key A, then refused")
        db.pendingSendDao().update(db.pendingSendDao().get(tried)!!.copy(state = "failed", error = "unauthorized", attempted = true))
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        old.sendQueue.beforeRetryWrite = {
            reading.complete(Unit)
            release.await()
        }
        val retry = async(Dispatchers.IO) { old.sendQueue.retry(tried) } // no confirmation needed under key A
        reading.await() // read and decided, not yet written
        val switch = async(Dispatchers.IO) { container.connect(A.copy(apiKey = "key-a2")) }
        val prefs = app.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE)
        eventually("switch marked") { prefs.contains(SWITCH_MARKER) } // the quarantine step is next
        release.complete(Unit)
        retry.await()
        switch.await()

        // The old retry's write can never land after the quarantine: the new key never resends it unasked.
        val row = db.pendingSendDao().get(tried)!!
        assertEquals("failed", row.state)
        assertEquals("unconfirmed", row.error)
        assertEquals(RetryResult.NEEDS_CONFIRMATION, container.connected()!!.sendQueue.retry(tried))
    }

    @Test
    fun sameKeyAgainKeepsAttemptedSendsQueued() = runTest {
        container.connect(A)
        val old = container.connected()!!
        addSession("apofis-a")
        val tried = old.sendQueue.enqueue("apofis-a", "tried")
        db.pendingSendDao().update(db.pendingSendDao().get(tried)!!.copy(attempted = true))

        container.connect(A)

        assertEquals("queued", db.pendingSendDao().get(tried)!!.state)
    }

    @Test
    fun reconnectAfterAnInterruptedSwitchQuarantinesAttemptedSends() = runTest {
        container.connect(A)
        addSession("apofis-a")
        val tried = container.connected()!!.sendQueue.enqueue("apofis-a", "tried")
        db.pendingSendDao().update(db.pendingSendDao().get(tried)!!.copy(attempted = true))
        app.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE).edit().putBoolean(SWITCH_MARKER, true).commit()
        val restarted = AppContainer(app, store) { db } // the old key is gone: it cannot be shown to be unchanged
        assertNull(restarted.connected())

        restarted.connect(A)

        assertEquals("unconfirmed", db.pendingSendDao().get(tried)!!.error)
    }

    @Test
    fun returningToTheForegroundRefreshesTheChatList() = runTest {
        val requests = Collections.synchronizedList(mutableListOf<String>())
        val server = recordingServer(requests)
        try {
            container.connect(Credentials(server.url("/").toString(), "k1"))
            container.onStart()
            container.awaitLifecycle()
            // Another client may have added turns while the phone slept: the list (and with it stale flags) is read again.
            eventually("session refresh") { synchronized(requests) { "GET /api/sessions" in requests } }
        } finally {
            container.onStop()
            container.awaitLifecycle()
            server.close()
        }
    }

    /** The connection's pending refresh asks are all taken (read by reflection: the channel is private; a rename fails here). */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun asksTaken(c: Connected) = (Connected::class.java.getDeclaredField("asks").apply { isAccessible = true }.get(c) as Channel<*>).isEmpty

    @Test
    fun refreshesCoalesce() = runTest {
        val lists = AtomicInteger()
        val arrived = List(2) { CompletableDeferred<Unit>() }
        val gates = List(2) { CountDownLatch(1) }
        val expired = AtomicBoolean(false)
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.method != "GET" || request.url.encodedPath != "/api/sessions") return MockResponse.Builder().code(404).build()
                    val n = lists.getAndIncrement()
                    if (n < 2) {
                        arrived[n].complete(Unit)
                        if (!gates[n].await(10, TimeUnit.SECONDS)) expired.set(true)
                    }
                    return MockResponse.Builder().code(200).body("""{"object":"list","data":[],"has_more":false}""")
                        .addHeader("Content-Type", "application/json").build()
                }
            }
            start()
        }
        suspend fun arrival(n: Int) = withContext(Dispatchers.Default) { withTimeout(10_000) { arrived[n].await() } }
        try {
            container.connect(Credentials(server.url("/").toString(), "k")) // no onStart: its resume would ask once more
            val c = container.connected()!!
            c.refresh()
            arrival(0) // the first list read is held
            repeat(3) { c.refresh() } // a foreground return and two finished runs meanwhile
            gates[0].countDown()
            arrival(1) // the worker took the one pending ask and is reading again, held
            // Read while the second read is held: whatever was asked during the first read has been taken.
            assertTrue("asks left over", asksTaken(c))
            gates[1].countDown()
            withContext(Dispatchers.Default) { withTimeout(10_000) { c.repo.refreshed.first { it == 2L } } }
            assertEquals(2, lists.get())
            assertFalse("a held list read was released by its timeout", expired.get())
        } finally {
            gates.forEach { it.countDown() }
            server.close()
        }
    }

    @Test
    fun theVisibleAppKeepsLookingUntilTheKeyIsRefusedAndAgainWithANewOne() = runTest {
        val answers = listOf(503, 200, 200, 401)
        val asked = Channel<String>(Channel.UNLIMITED)
        val n = AtomicInteger()
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val key = request.headers["Authorization"]!!
                    asked.trySend(key)
                    return MockResponse.Builder().code(if (key == "Bearer k") answers.getOrElse(n.getAndIncrement()) { 401 } else 200)
                        .body("""{"object":"list","data":[],"has_more":false}""").addHeader("Content-Type", "application/json").build()
                }
            }
            start()
        }
        suspend fun next() = withContext(Dispatchers.Default) { withTimeout(10_000) { asked.receive() } }
        try {
            container.lookEveryMs = 1
            container.connect(Credentials(server.url("/").toString(), "k"))
            val looking = container.scope.launch { container.keepLooking() }
            repeat(4) { assertEquals("asked again after a failure", "Bearer k", next()) }
            container.connect(Credentials(server.url("/").toString(), "k2")) // entered in the same visit
            assertEquals("no more with the refused key, and again with the new one", "Bearer k2", next())
            looking.cancel()
        } finally {
            server.close()
        }
    }

    @Test
    fun newKeyForTheSameServerKeepsDraftsAndTheSendBeingStored() = runTest {
        val requests = Collections.synchronizedList(mutableListOf<String>())
        val server = recordingServer(requests)
        try {
            val first = Credentials(server.url("/").toString(), "k1")
            container.connect(first)
            val old = container.connected()!!
            addSession("apofis-a")
            addSession("apofis-b")
            old.composer.edit("apofis-b", "half a thought")
            old.composer.edit("apofis-a", "hello")
            val held = CompletableDeferred<Unit>()
            val locked = CompletableDeferred<Unit>()
            val lock = launch(Dispatchers.IO) { withRepositoryLock { locked.complete(Unit); held.await() } }
            locked.await()
            val repo = old.repo
            old.composer.sendWithImages("apofis-a") { t, _ -> repo.send("apofis-a", t) }!! // waits for the lock: not stored yet
            val switching = CompletableDeferred<Unit>()
            container.beforeSwitch = { switching.complete(Unit) }
            val connect = async(Dispatchers.IO) { container.connect(first.copy(apiKey = "k2")) }
            switching.await()
            held.complete(Unit)
            lock.join()
            connect.await()

            val now = container.connected()!!
            assertNotSame(old, now)
            assertEquals("half a thought", now.composer.current("apofis-b").draft)
            assertEquals("", now.composer.current("apofis-a").draft)
            assertEquals(listOf("hello"), db.pendingSendDao().rows("apofis-a").map { it.text })
            now.sendQueue.drain()
            assertEquals(1, synchronized(requests) { requests.count { it == "POST /v1/runs" } })
        } finally {
            server.close()
        }
    }

    @Test
    fun failureAfterTheSwitchBeganEndsDisconnected() = runTest {
        container.connect(A)
        addSession("apofis-a")
        failNextKeyUse = true

        expectFailure(A.copy(apiKey = "key-a2")) // even for the same server: nothing half-saved survives

        assertNull(container.connected())
        assertNull(container.connection.value)
        assertNull(store.load())
        assertFalse(app.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE).contains(SWITCH_MARKER))
    }

    @Test
    fun failedSameServerSaveThenRetryKeepsDraftsAndUnsentText() = runTest {
        container.connect(A)
        val first = container.connected()!!
        first.composer.edit("apofis-a", "half a thought")
        first.composer.edit("apofis-b", "not stored")
        first.composer.sendWithImages("apofis-b") { _, _ -> throw IllegalStateException("not stored") }!!.join()
        failNextKeyUse = true

        expectFailure(A.copy(apiKey = "key-a2"))
        assertNull(container.connected())
        container.connect(A.copy(apiKey = "key-a3")) // the user tries again

        val now = container.connected()!!
        assertEquals("half a thought", now.composer.current("apofis-a").draft)
        assertEquals("not stored", now.composer.current("apofis-b").unsent?.text)
    }

    /** A switch to B whose commit of [failPut] or removal of [failRemove] fails, after the tables were cleared. */
    private suspend fun failAfterTheClear(failPut: String? = null, failRemove: String? = null) {
        val flaky = FlakyCacheApp(app)
        container = AppContainer(flaky, store) { db }
        container.connect(A)
        val first = container.connected()!!
        addSession("apofis-a")
        first.composer.edit("apofis-a", "half a thought")
        first.composer.edit("apofis-b", "not stored")
        first.composer.sendWithImages("apofis-b") { _, _ -> throw IllegalStateException("not stored") }!!.join()
        val release = CompletableDeferred<Unit>()
        first.composer.edit("apofis-c", "being stored")
        first.composer.sendWithImages("apofis-c") { _, _ -> release.await() }!!
        container.beforeSwitch = { release.complete(Unit) }
        val before = container.scope.coroutineContext.job.children.filter { it.isActive }.toSet()
        flaky.failPutOf = failPut
        flaky.failRemoveOf = failRemove

        try {
            container.connect(B)
            fail("a failed switch must not report success")
        } catch (_: IllegalStateException) {
        }

        assertTrue(db.sessionDao().all().isEmpty())
        assertTrue(container.composer.keys.isEmpty()) // cleared with the tables, in the same step
        assertFalse(container.composer.job.children.any { it.isActive })
        val left = container.scope.coroutineContext.job.children.filter { it.isActive }.toSet()
        assertTrue("jobs left by the failed switch: ${left - before}", (left - before).isEmpty())
        flaky.failPutOf = null
        flaky.failRemoveOf = null
    }

    @Test
    fun ownerCommitFailingAfterTheClearLeavesAnEmptyComposer() = runTest {
        failAfterTheClear(failPut = "cache_base_url")
    }

    @Test
    fun markerCommitFailingAfterTheClearLeavesAnEmptyComposer() = runTest {
        failAfterTheClear(failRemove = SWITCH_MARKER)
    }

    @Test
    fun switchFailingBeforeTheClearKeepsTextUntilAConfirmedSwitch() = runTest {
        container.connect(A)
        val first = container.connected()!!
        addSession("apofis-a")
        first.composer.edit("apofis-a", "half a thought")
        first.composer.edit("apofis-b", "not stored")
        first.composer.sendWithImages("apofis-b") { _, _ -> throw IllegalStateException("not stored") }!!.join()
        container.beforeSwitch = { throw IllegalStateException("setup failed") }
        try {
            container.connect(B)
            fail("a failed switch must not report success")
        } catch (_: IllegalStateException) {
        }
        container.beforeSwitch = {}
        assertEquals("half a thought", container.composer.current("apofis-a").draft)
        assertEquals("not stored", container.composer.current("apofis-b").unsent?.text)

        val c = Credentials("https://c.example/", "key-c")
        assertTrue(container.willClearCache(c.baseUrl)) // the confirmation is shown for C
        assertEquals("half a thought", container.composer.current("apofis-a").draft) // and nothing changed before it
        container.connect(c) // confirmed

        assertTrue(container.composer.keys.isEmpty())
        assertTrue(db.sessionDao().all().isEmpty())
    }

    /** A container on a database that fails the statements [faults] is told to; A's text is in its composer. */
    private suspend fun withTextOfA(faults: FaultyStatements): AppDatabase {
        val faulty = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).openHelperFactory(faults).allowMainThreadQueries().build()
        container = AppContainer(app, store) { faulty }
        container.connect(A)
        val first = container.connected()!!
        faulty.sessionDao().upsert(SessionEntity(
            key = "apofis-a", currentId = "apofis-a", lineageIds = "", title = null, pinned = false, archived = false,
            startedAt = 1.0, lastActiveAt = null, messageCount = 0, preview = null, stale = false,
            existsOnServer = false, hidden = false, // a local-only chat: its row exists only here
        ))
        first.composer.edit("apofis-a", "half a thought")
        first.composer.edit("apofis-b", "not stored")
        first.composer.sendWithImages("apofis-b") { _, _ -> throw IllegalStateException("not stored") }!!.join()
        return faulty
    }

    @Test
    fun vacuumFailingAfterTheDeletesCommittedStillClearsTheComposer() = runTest {
        val faults = FaultyStatements()
        val faulty = withTextOfA(faults)
        faults.failVacuum = true

        container.connect(B) // VACUUM is best effort: the switch continues

        assertEquals(B, container.connected()!!.credentials)
        assertTrue(faulty.sessionDao().all().isEmpty())
        assertTrue(container.composer.keys.isEmpty())
        assertEquals("", container.composer.current("apofis-a").draft)
        assertNull(container.composer.current("apofis-b").unsent)

        val c = Credentials("https://c.example/", "key-c")
        assertTrue(container.willClearCache(c.baseUrl)) // C still asks, and there is nothing left to discard
        container.connect(c)
        assertEquals(c, container.connected()!!.credentials)
        assertTrue(container.composer.keys.isEmpty())
        faulty.close()
    }

    @Test
    fun deletesFailingLeaveTablesAndComposerIntact() = runTest {
        val faults = FaultyStatements()
        val faulty = withTextOfA(faults)
        faults.failDeletes = true

        try {
            container.connect(B)
            fail("a failed switch must not report success")
        } catch (_: SQLiteException) {
        }

        assertNull(container.connected()) // the marker rule: disconnected
        assertEquals(listOf("apofis-a"), faulty.sessionDao().all().map { it.key })
        assertEquals("half a thought", container.composer.current("apofis-a").draft)
        assertEquals("not stored", container.composer.current("apofis-b").unsent?.text)
        assertTrue(container.willClearCache(B.baseUrl)) // the next switch asks before anything is deleted
        faulty.close()
    }

    @Test
    fun failureWhileSwitchingServerEndsDisconnected() = runTest {
        container.connect(A)
        addSession("apofis-a")
        failNextKeyUse = true

        expectFailure(B)

        assertNull(container.connected())
        assertNull(store.load())
        assertTrue(db.sessionDao().all().isEmpty())
    }

    @Test
    fun interruptedSwitchForcesDisconnectedOnStart() = runTest {
        store.save(A)
        app.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE).edit().putBoolean(SWITCH_MARKER, true).commit()

        val restarted = AppContainer(app, store) { db }

        assertNull(restarted.connected())
        assertNull(store.load())
        assertTrue(restarted.consumeSwitchFailure())
        assertFalse(restarted.consumeSwitchFailure())
        assertFalse(app.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE).contains(SWITCH_MARKER))
    }

    private suspend fun eventually(what: String, check: suspend () -> Boolean) {
        repeat(200) {
            if (check()) return
            withContext(Dispatchers.IO) { Thread.sleep(10) }
        }
        fail("timed out waiting for $what")
    }

    private fun recordingServer(requests: MutableList<String>) = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += "${request.method} ${request.url.encodedPath}"
                return if (request.method == "POST" && request.url.encodedPath == "/v1/runs") {
                    MockResponse.Builder().code(202).body(fixture("run_start.json")).addHeader("Content-Type", "application/json").build()
                } else {
                    MockResponse.Builder().code(404).build()
                }
            }
        }
        start()
    }

    @Test
    fun stopReturnsWithTheGateClosedWhileAResumeIsInFlight() = runTest {
        val requests = Collections.synchronizedList(mutableListOf<String>())
        val server = recordingServer(requests)
        try {
            container.connect(Credentials(server.url("/").toString(), "k"))
            val c = container.connected()!!
            val inResume = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            container.afterResume = { // resumeAll has opened the gate; the resume has not returned yet
                inResume.complete(Unit)
                release.await()
            }
            container.onStart()
            inResume.await()
            addSession("apofis-a")
            db.activeRunDao().upsert(ActiveRunEntity("run_late", "apofis-a", null, "running", 1L))

            container.onStop()
            c.follower.onRunStarted("apofis-a", "run_late") // the first thing that can happen after ON_STOP returns

            assertTrue(c.follower.following.toString(), c.follower.following.isEmpty())
            release.complete(Unit)
            container.awaitLifecycle()
            withContext(Dispatchers.IO) { Thread.sleep(1_500) } // past the follower's 1 s first status read
            val seen = synchronized(requests) { requests.toList() }
            assertTrue(seen.toString(), seen.none { it.contains("run_late") })
        } finally {
            server.close()
        }
    }

    @Test
    fun aResumeThatOutlivesTheStopClosesTheGateAgain() = runTest {
        val requests = Collections.synchronizedList(mutableListOf<String>())
        val server = recordingServer(requests)
        try {
            container.connect(Credentials(server.url("/").toString(), "k"))
            val c = container.connected()!!
            addSession("apofis-a")
            db.activeRunDao().upsert(ActiveRunEntity("run_stored", "apofis-a", null, "running", 1L))
            val inResume = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            container.beforeResume = {
                inResume.complete(Unit)
                release.await()
            }

            container.onStart()
            inResume.await()
            container.onStop() // after the resume checked it is started, before it opens the gate
            release.complete(Unit)
            container.awaitLifecycle()
            assertTrue(c.follower.following.toString(), c.follower.following.isEmpty()) // closed again

            // A run the send queue starts after the stop is stored but gets no stream.
            addSession("apofis-b")
            c.sendQueue.enqueue("apofis-b", "sent in the background")
            c.sendQueue.drain()
            withContext(Dispatchers.IO) { Thread.sleep(1_500) } // past the follower's 1 s first status read

            val seen = synchronized(requests) { requests.toList() }
            assertTrue(seen.toString(), "POST /v1/runs" in seen)
            assertTrue(c.follower.following.toString(), c.follower.following.isEmpty())
            // The stored run may be read in the moment the late resume had the gate open; the started one never is.
            assertTrue(seen.toString(), seen.none { it.contains("/events") || it.contains("run_ef57074dc1694db39e37045230b1425c") })
        } finally {
            server.close()
        }
    }

    @Test
    fun startWithAConnectionReschedulesQueuedSends() = runTest {
        container.connect(A)
        addSession("apofis-a")
        container.connected()!!.sendQueue.enqueue("apofis-a", "waiting")
        val work = WorkManager.getInstance(app)
        work.cancelAllWork().result.get()

        val restarted = AppContainer(app, store) { db }
        restarted.connected()

        eventually("send work") {
            work.getWorkInfosForUniqueWork(SendWorker.WORK_NAME).get().any { it.state == WorkInfo.State.ENQUEUED }
        }
    }

    @Test
    fun rowsOfAnUnknownOwnerAlwaysAsk() = runTest {
        addSession("apofis-left-behind") // no saved connection and no cache owner, as after an interrupted switch
        assertTrue(container.willClearCache(A.baseUrl))
    }

    @Test
    fun failingSetupStepEndsDisconnectedAndNotStuck() = runTest {
        container.connect(A)
        addSession("apofis-a")
        container.beforeSwitch = { throw IllegalStateException("setup failed") }

        try {
            container.connect(B)
            fail("a failed switch must not report success")
        } catch (_: IllegalStateException) {
        }

        assertNull(container.connected())
        assertNull(container.connection.value)
        assertNull(store.load())
        container.beforeSwitch = {}
        container.connect(B) // not stuck switching
        assertEquals(B, container.connected()!!.credentials)
    }

    @Test
    fun throwingCleanupStillEndsDisconnected() = runTest {
        val flaky = FlakyCacheApp(app)
        container = AppContainer(flaky, store) { db }
        container.connect(A)
        flaky.failCommits = true // the marker write fails, and so does removing it during cleanup

        try {
            container.connect(B)
            fail("a failed switch must not report success")
        } catch (_: IOException) {
        } catch (_: IllegalStateException) {
        }

        assertNull(container.connection.value) // the Connect screen shows
        assertNull(container.connected())
        assertNull(store.load())
        flaky.failCommits = false
        container.connect(B)
        assertEquals(B, container.connected()!!.credentials)
    }

    // Issue 16 row 8: a stored steer not yet sent (deferred by a delete the process did not survive) re-arms the worker.
    @Test
    fun deferredSteerRearmedAfterRestart() = runTest {
        val work = WorkManager.getInstance(app)
        var restarted: AppContainer? = null
        suspend fun end(c: AppContainer) = c.scope.coroutineContext.job.let { it.cancel(); it.join() }
        try {
            container.connect(A)
            addSession("apofis-a")
            db.pendingSendDao().upsert(
                pl.rycerz.apofis.db.PendingSendEntity( // qualified: this test is the only change to the file
                    idempotencyKey = "k", sessionKey = "apofis-a", text = "also do this", requestBody = "{}", createdAt = 1L,
                    state = "steering", runId = "run_1", error = null, attempted = false,
                ),
            )
            end(container) // the first process ends: none of its jobs outlives it
            work.cancelAllWork().result.get()

            AppContainer(app, store) { db }.also { restarted = it }.connected()
            // WorkManager's own signal that the work is enqueued; the timeout is only a watchdog that fails.
            withContext(Dispatchers.Default) {
                kotlinx.coroutines.withTimeout(10_000) {
                    work.getWorkInfosForUniqueWorkFlow(SendWorker.WORK_NAME).first { infos -> infos.any { it.state == WorkInfo.State.ENQUEUED } }
                }
            }
        } finally {
            // On every path, before the database closes: both graphs stop, then the wake lane has read what they posted.
            withContext(kotlinx.coroutines.NonCancellable) {
                end(container)
                restarted?.let { end(it) }
                pl.rycerz.apofis.push.Wake.idle()
                work.cancelUniqueWork(SendWorker.WORK_NAME).result.get()
            }
        }
    }

    // ---- agent pictures: the coordinator of a connection through the real container graph (Milestone 5, T7b) ----

    /** A real-time wait of at most 10 s, off the test scheduler: the work runs on the app's own dispatchers. */
    private suspend fun <T> within(what: String, wait: suspend () -> T): T =
        withContext(Dispatchers.Default) { withTimeoutOrNull(10_000) { wait() } } ?: throw AssertionError("timed out waiting for $what")

    /** Polls [check] every 10 ms of real time until it holds. The whole poll is bounded at 10 s, a last read that runs past it included. */
    private suspend fun settles(what: String, check: suspend () -> Boolean) = withContext(Dispatchers.Default) {
        withTimeoutOrNull(10_000) { while (!check()) delay(10) } ?: throw AssertionError("timed out waiting for $what")
    }

    /** Half a second of real time before a negative assertion: what is forbidden would have reached the server in it. */
    private suspend fun negativeWait() = withContext(Dispatchers.Default) { delay(500) }

    /**
     * Cleanup only: waits for a job of the test to end, or does nothing when there is none; one still running after
     * 10 s fails the test. After a failure of the body, a failure of the cleanup is attached to that one (see
     * [cleanupAfter]), so the body's failure is what the test reports.
     */
    private suspend fun Job?.finish() = withContext(Dispatchers.Default) {
        val joined = this@finish ?: return@withContext
        withTimeoutOrNull(10_000) { joined.join() } ?: throw AssertionError("a job of the test did not end within 10 s")
    }

    /** Ends a scope of the test for good: its root is cancelled and joined as [finish] bounds a join, so nothing of it runs after it. */
    private suspend fun CoroutineScope.end() = coroutineContext.job.let { it.cancel(); it.finish() }

    /**
     * Ends the graph of a real container of the test, before its server and its database close: its root (see [end]).
     * Every picture test ends the container of its setup this way, the two that build their connection by hand
     * included. The wake lane is drained after it by [drainWake], a cleanup step of its own.
     */
    private suspend fun AppContainer.endGraph() = scope.end()

    /**
     * Returns once the wake lane has handled everything a graph of the test posted, so before the database closes. It
     * is a step of its own after [endGraph]: a root that did not end within its bound does not skip it, and the failure
     * of that end stays the first one (see [cleanupAfter]).
     */
    private suspend fun drainWake() = withContext(Dispatchers.Default) {
        try {
            Wake.idle()
        } catch (e: TimeoutException) {
            throw AssertionError("the wake lane did not come to rest within 10 s", e)
        }
    }

    /**
     * The cleanup of a test body that failed with [failed], or passed when it is null. Its steps are independent and
     * run in the order given, each one also after an earlier one failed: releases, joins, then the servers. The failure
     * of the body is what the test reports, and the first failure of a step when the body passed; every other failure
     * of a step is attached to that one as suppressed, so none is lost. Nothing here can be cancelled, so the cleanup
     * ends on every path.
     */
    private suspend fun cleanupAfter(failed: Throwable?, vararg steps: suspend () -> Unit) {
        val failures = ArrayList<Throwable>()
        withContext(NonCancellable) {
            for (step in steps) {
                try {
                    step()
                } catch (e: Throwable) {
                    failures += e
                }
            }
        }
        // Reported from the test body itself, outside the context of the steps: thrown from inside it, a failure
        // arrives in the test report as a copy of the deepest cause of its own class, and that copy has none of the
        // failures attached here.
        val reported = failed ?: failures.firstOrNull() ?: return
        for (e in failures) if (e !== reported) reported.addSuppressed(e)
        if (failed == null) throw reported
    }

    /** The connection's scope (a private field, read by reflection as asksTaken reads the channel; a rename fails here). */
    private fun scopeOf(c: Connected) = Connected::class.java.getDeclaredField("scope").apply { isAccessible = true }.get(c) as CoroutineScope

    /** True once a connection is closed for good: its flag is set, and the scope cancellation that follows it is done. */
    private fun closedForGood(c: Connected) = !c.isOpen && scopeOf(c).coroutineContext[Job]!!.isCancelled

    /** True once nothing of a connection runs any more: every job of its scope has ended, a shielded one included. */
    private fun nothingLeft(c: Connected) = scopeOf(c).coroutineContext[Job]!!.children.none()

    @Test
    fun resumeChecksPicturesWithoutWaiting() = runTest {
        val expired = AtomicBoolean(false) // a held answer's bound ran out: asserted false at the end
        val server = PictureServer()
        val arrivals = MutableStateFlow(0)
        val first = CountDownLatch(1) // the first ping is held on it until the callback opens it, or the watchdog does
        val second = CountDownLatch(1) // a later ping would be held on it: nothing opens it
        val openedBy = AtomicReference<String?>(null) // the one decision: which of the two opened the first answer
        val decided = CompletableDeferred<Unit>() // completed by the winner
        // The watchdog is the handler's hold on the first ping, bounded at 10 s from the request's arrival. Its second
        // arm is the test's wait for the decision, bounded alike from the moment it sees the arrival. Neither timer
        // starts before the request arrives, and either may be the one that runs out: an arm that does claims the one
        // decision for the watchdog. The first claim is the record, and it comes before the answer is returned. Only the
        // cleanup opens the answer without a claim.
        fun watchdog() {
            if (openedBy.compareAndSet(null, BY_WATCHDOG)) {
                expired.set(true)
                decided.complete(Unit)
                first.countDown()
            }
        }
        server.onPing = {
            arrivals.update { it + 1 }
            if (!first.await(10, TimeUnit.SECONDS)) watchdog()
            pingReady()
        }
        var failed: Throwable? = null
        try {
            container.connect(server.credentials())
            val c = container.connected()!!
            // Drained while stopped: the switch ended by asking for a refresh, an event that would resume once started.
            within("the stopped lifecycle") { container.awaitLifecycle() }
            container.afterResume = {
                // The callback wins the decision only while the watchdog has not claimed it: its winning is the record
                // that the resume returned while the answer was held. It opens the answer itself.
                if (openedBy.compareAndSet(null, BY_CALLBACK)) {
                    decided.complete(Unit)
                    first.countDown()
                }
            }
            container.onStart()
            within("the ping of the resume") { arrivals.first { it >= 1 } }
            // The other arm of the watchdog: the decision is due by the end of that bound at the latest. It is awaited
            // before the lifecycle's own wait, which then keeps its whole bound for the end of a resume that ran late.
            if (withContext(Dispatchers.Default) { withTimeoutOrNull(10_000) { decided.await() } } == null) watchdog()
            within("the lifecycle to finish") { container.awaitLifecycle() }
            assertTrue(
                "the watchdog opened the first ping's answer 10 s after it arrived: the after-resume callback had not opened it",
                openedBy.get() == BY_CALLBACK,
            )

            container.afterResume = {}
            within("READY") { c.agentFiles!!.status.first { it == AddonStatus.READY } }
            assertEquals("pings after one resume", 1, server.pings())

            server.onPing = { // a second ping would be held too: the status could not have settled again
                arrivals.update { it + 1 }
                if (!second.await(10, TimeUnit.SECONDS)) expired.set(true)
                pingReady()
            }
            container.onStop()
            container.onStart()
            within("the second lifecycle") { container.awaitLifecycle() } // the status is fresh now
            assertEquals(AddonStatus.READY, c.agentFiles!!.status.value)
            negativeWait() // "no second ping": one would have reached the server in it
            assertEquals("pings after two resumes", 1, server.pings())
            assertFalse("a held ping was released by its bound", expired.get())
        } catch (t: Throwable) {
            failed = t
            throw t
        } finally {
            cleanupAfter(
                failed,
                { server.onPing = { pingReady() } },
                { first.countDown() },
                { second.countDown() },
                { container.onStop() },
                { within("the stop") { container.awaitLifecycle() } },
                { container.endGraph() },
                { drainWake() },
                { server.close() },
            )
        }
    }

    /** A status that failed while the app was stopped is checked again by the next resume, not only when the connection is built. */
    @Test
    fun resumeChecksAgainAfterAFailedCheckWhileStopped() = runTest {
        val server = PictureServer()
        val arrivals = MutableStateFlow(0)
        server.onPing = { arrivals.update { it + 1 }; pingReady() }
        var failed: Throwable? = null
        try {
            container.connect(server.credentials())
            val files = container.connected()!!.agentFiles!!
            // Drained while stopped, so the start below is the one resume.
            within("the stopped lifecycle") { container.awaitLifecycle() }
            container.onStart()
            within("the first status") { files.status.first { it == AddonStatus.READY } }
            assertEquals("pings after the first start", 1, server.pings())

            container.onStop()
            within("the stopped lifecycle") { container.awaitLifecycle() }
            // While nothing is started, a check asked for meanwhile (as a Retry asks for one) is answered with a failure.
            server.onPing = { arrivals.update { it + 1 }; pingFailed() }
            files.check()
            within("the failed status") { files.status.first { it == AddonStatus.ERROR } }
            assertEquals("pings after the failed check", 2, server.pings())

            server.onPing = { arrivals.update { it + 1 }; pingReady() }
            container.onStart()
            within("the second lifecycle") { container.awaitLifecycle() }
            // The check that the resume starts shows at once: the status is checking again, or already answered.
            val status = files.status.value
            assertTrue("the resume left the failed status alone: $status", status == AddonStatus.CHECKING || status == AddonStatus.READY)
            within("the ping of the second resume") { arrivals.first { it >= 3 } }
            within("READY again") { files.status.first { it == AddonStatus.READY } }
            assertEquals("pings in total", 3, server.pings())
        } catch (t: Throwable) {
            failed = t
            throw t
        } finally {
            cleanupAfter(
                failed,
                { container.onStop() },
                { within("the stop") { container.awaitLifecycle() } },
                { container.endGraph() },
                { drainWake() },
                { server.close() },
            )
        }
    }

    @Test
    fun commitInsideLockCompletesThenSwitchClears() = runTest {
        val expired = AtomicBoolean(false)
        val server = PictureServer() // the ping says READY and the file route answers 200
        val second = recordingServer(Collections.synchronizedList(mutableListOf()))
        val inside = HookGate(expired, PICTURE_PATH)
        val inserted = AtomicBoolean(false)
        val attempt = CompletableDeferred<Job>() // the attempt's own job, recorded at afterAnswer, outside the write shield
        val marked = CompletableDeferred<Unit>() // completed by the switch's marker callback
        var switching: Deferred<Unit>? = null
        var watcher: Watcher? = null
        var failed: Throwable? = null
        try {
            container.connect(server.credentials())
            val old = container.connected()!!
            addSession(CHAT)
            val files = old.agentFiles!!
            files.afterAnswer = { p -> if (p == PICTURE_PATH) attempt.complete(currentCoroutineContext().job) }
            files.beforeInsert = inside.hook // the commit holds the repository lock, the picture already stored
            files.afterInsert = { p -> if (p == PICTURE_PATH) inserted.set(db.agentFileDao().get(CHAT, 1, PICTURE_PATH) != null) }
            watcher = Watcher(backgroundScope, files.forChat(CHAT), "r1", PICTURE_PATH)
            within("the commit inside the lock") { inside.arrival() }
            // The picture the coordinator stored is in the container's own store, the one the switch empties: wired to a
            // store in another directory, the commit would bind a picture that outlives the switch.
            assertArrayEquals("the stored picture is not in the container's image store", CHART, container.imageStore.read(sha(CHART)))

            container.afterSwitchMarker = { marked.complete(Unit) }
            switching = async(Dispatchers.IO) { container.connect(Credentials(second.url("/").toString(), "key-b")) }
            // The old connection's flag, and the cancellation of its scope, turn true when the cancellation starts, not
            // once it has reached the commit: a gate opened then can let a cancellable commit finish its insert first.
            // The marker callback runs after close() returned, so the cancellation is through; and before the switch takes
            // the repository lock, so the switch still waits behind the commit.
            within("the switch's marker") { marked.await() }
            assertTrue("the old connection was not closed when the switch's marker was set", closedForGood(old))
            inside.release()
            within("the attempt") { attempt.await().join() }
            within("the switch") { switching.await() }
            settles("the closed connection to have nothing left") { nothingLeft(old) }

            assertTrue("the insert did not run while the commit owned the lock", inserted.get())
            assertNull(db.agentFileDao().get(CHAT, 1, PICTURE_PATH))
            assertEquals(emptyList<String>(), db.agentFileDao().digests())
            assertNull(container.imageStore.file(sha(CHART)))
            within("one more collection") { withContext(Dispatchers.IO) { container.collectImages() } }
            assertNull(db.agentFileDao().get(CHAT, 1, PICTURE_PATH))
            assertEquals(emptyList<String>(), db.agentFileDao().digests())
            assertNull(container.imageStore.file(sha(CHART)))
            assertFalse("a barrier was released by its bound", expired.get())
        } catch (t: Throwable) {
            failed = t
            throw t
        } finally {
            cleanupAfter(
                failed,
                { inside.release() },
                { switching.finish() },
                { watcher?.leave() },
                { container.endGraph() },
                { drainWake() },
                { server.close() },
                { second.close() },
            )
        }
    }

    @Test
    fun switchHoldingLockBeforeAdmissionLeavesNothing() = runTest {
        val expired = AtomicBoolean(false)
        val server = PictureServer()
        val second = recordingServer(Collections.synchronizedList(mutableListOf()))
        // The held attempt goes on after the close cancelled it, so what ends it is the admission, not the hook.
        val answered = HookGate(expired, PICTURE_PATH, ignoreCancel = true)
        val inserted = AtomicBoolean(false)
        val storeHeld = CompletableDeferred<Unit>()
        val releaseStore = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>() // completed by the probe's body once it owns the repository lock
        var wrapper: AskingMutex? = null
        var holding: Job? = null
        var switching: Deferred<Unit>? = null
        var watcher: Watcher? = null
        var failed: Throwable? = null
        try {
            container.connect(server.credentials())
            val old = container.connected()!!
            // Start-up is joined before anything is held: its own collection is over before the store's mutex is wrapped
            // below, so it is not the call that is reported, and no start-up work spends the held answer's bound.
            within("the start-up") { container.startup.join() }
            addSession(CHAT)
            val files = old.agentFiles!!
            files.afterAnswer = answered.hook // the accepted 200, before the lock is requested
            files.afterInsert = { p -> if (p == PICTURE_PATH) inserted.set(true) }
            watcher = Watcher(backgroundScope, files.forChat(CHAT), "r1", PICTURE_PATH)
            within("the accepted answer") { answered.arrival() }

            // The switch asks for the store mutex inside its image collection, and that call is what orders the probe
            // below: the store's mutex is wrapped, so that the test sees the call.
            val real = container.imageStore.lock
            val asking = AskingMutex(container.imageStore, real).also { wrapper = it; it.install() }
            holding = launch(Dispatchers.IO) {
                real.withLock {
                    storeHeld.complete(Unit)
                    withTimeoutOrNull(10_000) { releaseStore.await() } ?: expired.set(true)
                }
            }
            within("the store mutex") { storeHeld.await() }
            asking.arm()
            switching = async(Dispatchers.IO) { container.connect(Credentials(second.url("/").toString(), "key-b")) }
            within("the switch to ask for the store mutex") { asking.awaitAsk() }
            // The switch waits for the store mutex in its image collection; the tables were cleared ahead of it, in the
            // same step the switch takes before that collection.
            assertNull("the switch had not cleared the tables before it asked for the store mutex", db.sessionDao().get(CHAT))
            // The switch asks for the store inside the repository lock, so it owns that lock here; a switch that collects
            // outside the lock has left it by the time it asks. The probe starts at once on this thread: with the lock
            // free it would be inside it before launch returns; behind the switch, it waits.
            val probe = backgroundScope.launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                withRepositoryLock { entered.complete(Unit) }
            }
            assertFalse("the switch did not own the repository lock when it asked for the store mutex", entered.isCompleted)
            assertFalse("the switch had ended before the store was released", switching.isCompleted)
            // Cancelled by the close, the attempt goes on to its admission, which refuses it before a write; which
            // check refuses it is not asserted. It must end here, while the switch still owns the repository lock (the
            // probe above has not entered it): the attempt's wait for that lock is cancellable. A wait that ignored the
            // cancellation would let the attempt end only once the store is released below and the switch lets go.
            answered.release()
            withContext(Dispatchers.Default) { withTimeoutOrNull(10_000) { answered.job!!.join() } }
            assertTrue("the cancelled attempt had not ended 10 s after its release", answered.job!!.isCompleted)
            assertFalse("the switch no longer owned the repository lock when the cancelled attempt ended", entered.isCompleted)
            releaseStore.complete(Unit)
            within("the probe to take the repository lock") { entered.await() }
            within("the probe to finish") { probe.join() }
            within("the switch") { switching.await() }
            within("the lock holder") { holding.join() }
            settles("the closed connection to have nothing left") { nothingLeft(old) }

            assertFalse("the insert ran", inserted.get())
            assertNull(db.agentFileDao().get(CHAT, 1, PICTURE_PATH))
            assertEquals(emptyList<String>(), db.agentFileDao().digests())
            assertNull(container.imageStore.file(sha(CHART)))
            within("one more collection") { withContext(Dispatchers.IO) { container.collectImages() } }
            assertNull(db.agentFileDao().get(CHAT, 1, PICTURE_PATH))
            assertEquals(emptyList<String>(), db.agentFileDao().digests())
            assertNull(container.imageStore.file(sha(CHART)))
            assertFalse("a hold was released by its bound", expired.get())
        } catch (t: Throwable) {
            failed = t
            throw t
        } finally {
            cleanupAfter(
                failed,
                { answered.release() },
                { releaseStore.complete(Unit) },
                { switching.finish() },
                { holding.finish() },
                { watcher?.leave() },
                { container.endGraph() },
                { drainWake() },
                { wrapper?.restore() },
                { server.close() },
                { second.close() },
            )
        }
    }

    @Test
    fun closeBeforeAdmissionBindsNothing() = runTest {
        val expired = AtomicBoolean(false)
        val server = PictureServer()
        val second = recordingServer(Collections.synchronizedList(mutableListOf()))
        // The held attempt goes on after the close cancelled it, so its admission meets the closed connection itself.
        val answered = HookGate(expired, PICTURE_PATH, ignoreCancel = true)
        val inserted = AtomicBoolean(false)
        var switching: Deferred<Unit>? = null
        var watcher: Watcher? = null
        var failed: Throwable? = null
        try {
            container.connect(server.credentials())
            val old = container.connected()!!
            addSession(CHAT)
            val files = old.agentFiles!!
            files.afterAnswer = answered.hook
            files.afterInsert = { p -> if (p == PICTURE_PATH) inserted.set(true) }
            watcher = Watcher(backgroundScope, files.forChat(CHAT), "r1", PICTURE_PATH)
            within("the accepted answer") { answered.arrival() }

            // A completed switch: the old connection is closed and its tables cleared while the answer is still held.
            switching = async(Dispatchers.IO) { container.connect(Credentials(second.url("/").toString(), "key-b")) }
            within("the switch") { switching.await() }
            assertTrue(closedForGood(old))
            answered.release()
            within("the attempt") { answered.job!!.join() }
            settles("the closed connection to have nothing left") { nothingLeft(old) }

            assertFalse("the insert ran", inserted.get())
            assertNull(db.agentFileDao().get(CHAT, 1, PICTURE_PATH))
            assertEquals(emptyList<String>(), db.agentFileDao().digests())
            assertNull(container.imageStore.file(sha(CHART)))
            assertFalse("a barrier was released by its bound", expired.get())
        } catch (t: Throwable) {
            failed = t
            throw t
        } finally {
            cleanupAfter(
                failed,
                { answered.release() },
                { switching.finish() },
                { watcher?.leave() },
                { container.endGraph() },
                { drainWake() },
                { server.close() },
                { second.close() },
            )
        }
    }

    @Test
    fun chatDeletedDuringFetchGetsNoBinding() = runTest {
        val expired = AtomicBoolean(false)
        val server = PictureServer()
        val answer = Hold(expired)
        server.onFile = { answer.block(); picture(CHART) } // the answer reaches a chat whose row is gone by then
        var watcher: Watcher? = null
        var failed: Throwable? = null
        try {
            container.connect(server.credentials())
            val c = container.connected()!!
            addSession(CHAT)
            val row = Watcher(backgroundScope, c.agentFiles!!.forChat(CHAT), "r1", PICTURE_PATH).also { watcher = it }
            within("the file request") { answer.arrival() }

            within("the delete") { withContext(Dispatchers.IO) { c.repo.delete(CHAT) } }
            assertNull(db.sessionDao().get(CHAT))
            answer.release()
            assertEquals(AttachmentState.Failed, row.await { it != AttachmentState.Loading })

            assertNull(db.agentFileDao().get(CHAT, 1, PICTURE_PATH))
            assertEquals(emptyList<String>(), db.agentFileDao().digests())
            assertNull(container.imageStore.file(sha(CHART)))
            assertEquals("file requests", 1, server.files(PICTURE_PATH))
            assertFalse("a held answer was released by its bound", expired.get())
        } catch (t: Throwable) {
            failed = t
            throw t
        } finally {
            cleanupAfter(
                failed,
                { answer.release() },
                { watcher?.leave() },
                { container.endGraph() },
                { drainWake() },
                { server.close() },
            )
        }
    }

    @Test
    fun noImageStoreNoAgentFiles() = runTest {
        val requests = Collections.synchronizedList(mutableListOf<String>())
        val server = recordingServer(requests)
        val open = AtomicBoolean(true)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var failed: Throwable? = null
        try {
            val api = HermesApi(server.url("/").toString(), "k")
            val queue = SendQueue(api, db, RunStarter { _, _ -> }, System::currentTimeMillis)
            val repo = ChatRepository(api, db, System::currentTimeMillis, queue)
            val c = Connected(Credentials(server.url("/").toString(), "k"), api, db, repo, queue, RunFollower(api, db, repo, scope), open, scope)

            assertNull(c.agentFiles)
            assertTrue("building a connection sends nothing: $requests", requests.isEmpty())
        } catch (t: Throwable) {
            failed = t
            throw t
        } finally {
            // The container of the setup is this test's as well: it is ended, and its wake lane drained, before the close.
            cleanupAfter(
                failed,
                { open.set(false) },
                { scope.cancel() },
                { container.endGraph() },
                { drainWake() },
                { server.close() },
            )
        }
    }

    /** A connection closed while its scope still runs is not ready: the coordinator reads the connection's own flag. */
    @Test
    fun closedConnectionIsNotReadyWhileItsScopeLives() = runTest {
        val server = PictureServer()
        val open = AtomicBoolean(true)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var failed: Throwable? = null
        try {
            val credentials = server.credentials()
            val api = HermesApi(credentials.baseUrl, credentials.apiKey)
            val queue = SendQueue(api, db, RunStarter { _, _ -> }, System::currentTimeMillis)
            val repo = ChatRepository(api, db, System::currentTimeMillis, queue)
            val images = ImageStore(File(app.cacheDir, "agent-pictures"), System::currentTimeMillis)
            val c = Connected(
                credentials, api, db, repo, queue, RunFollower(api, db, repo, scope), open, scope,
                imageStore = images,
            )
            val files = c.agentFiles!!
            files.check()
            within("READY") { files.status.first { it == AddonStatus.READY } }
            assertTrue("an open connection with a fresh READY did not count as ready", files.readyNow())

            // The flag alone, as close() sets it before it cancels the scope: the scope here is not cancelled.
            open.set(false)
            assertTrue("the scope was cancelled before the check", scope.coroutineContext[Job]!!.isActive)
            assertFalse("a closed connection counts as ready while its scope still runs", files.readyNow())
        } catch (t: Throwable) {
            failed = t
            throw t
        } finally {
            // The container of the setup is this test's as well: it is ended, and its wake lane drained, before the close.
            cleanupAfter(
                failed,
                { open.set(false) },
                { scope.end() },
                { container.endGraph() },
                { drainWake() },
                { server.close() },
            )
        }
    }
}

/** The real app, except that commits to the cache preferences throw while [failCommits] is set. */
private class FlakyCacheApp(base: Application) : Application() {
    @Volatile var failCommits = false
    @Volatile var failPutOf: String? = null // a commit that writes this key throws
    @Volatile var failRemoveOf: String? = null // a commit that removes this key throws

    init {
        attachBaseContext(base)
    }

    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
        val real = super.getSharedPreferences(name, mode)
        if (name != CACHE_PREFS) return real
        return object : SharedPreferences by real {
            override fun edit(): SharedPreferences.Editor {
                val e = real.edit()
                var put: String? = null
                var removed: String? = null
                return object : SharedPreferences.Editor by e {
                    override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = also { e.putBoolean(key, value) }
                    override fun putString(key: String, value: String?): SharedPreferences.Editor = also { put = key; e.putString(key, value) }
                    override fun remove(key: String): SharedPreferences.Editor = also { removed = key; e.remove(key) }
                    override fun commit(): Boolean =
                        if (failCommits || (put != null && put == failPutOf) || (removed != null && removed == failRemoveOf)) {
                            throw IllegalStateException("disk")
                        } else {
                            e.commit()
                        }
                }
            }
        }
    }
}

/** Fails VACUUM or the table deletes while asked to, the way a storage error would. */
private class FaultyStatements : SupportSQLiteOpenHelper.Factory {
    @Volatile var failVacuum = false
    @Volatile var failDeletes = false
    private val real = FrameworkSQLiteOpenHelperFactory()

    private fun check(sql: String) {
        val s = sql.trimStart().uppercase()
        if ((failVacuum && s.startsWith("VACUUM")) || (failDeletes && s.startsWith("DELETE FROM"))) throw SQLiteException("disk I/O error")
    }

    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
        val h = real.create(configuration)
        return object : SupportSQLiteOpenHelper by h {
            override val writableDatabase: SupportSQLiteDatabase get() = wrap(h.writableDatabase)
            override val readableDatabase: SupportSQLiteDatabase get() = wrap(h.readableDatabase)
        }
    }

    private fun wrap(d: SupportSQLiteDatabase) = object : SupportSQLiteDatabase by d {
        override fun execSQL(sql: String) = check(sql).also { d.execSQL(sql) }
        override fun execSQL(sql: String, bindArgs: Array<out Any?>) = check(sql).also { d.execSQL(sql, bindArgs) }
        override fun compileStatement(sql: String): SupportSQLiteStatement = check(sql).let { d.compileStatement(sql) }
    }
}

// ---- fixtures of the agent picture cases above ----

private const val CHAT = "apofis-a"
private const val PICTURE_PATH = "/srv/out/chart.png"
private val CHART = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + "chart".toByteArray() // a PNG signature
/** The two that can open the first ping of `resumeChecksPicturesWithoutWaiting`; the one that did is recorded. */
private const val BY_CALLBACK = "the after-resume callback"
private const val BY_WATCHDOG = "the watchdog"

private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

/** The READY answer of spec 5.1. */
private fun pingReady() = MockResponse.Builder().code(200).addHeader("Content-Type", "application/json")
    .body("""{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png","jpeg","gif","webp"]}""").build()

/** The add-on failing: a 500 to the ping is an ERROR status. */
private fun pingFailed() = MockResponse.Builder().code(500).build()

/** 200 with picture [bytes] and the content type their signature names. */
private fun picture(bytes: ByteArray) = MockResponse.Builder().code(200).addHeader("Content-Type", "image/png").body(Buffer().write(bytes)).build()

/**
 * The test's own server for the picture cases, on an ephemeral loopback port: the add-on's two routes answer from
 * [onPing] and [onFile], a chat DELETE answers as ImageGcTest's deleteAnswers does, and every other path gets 404. It
 * records the request line of each request and the path of each file request.
 */
private class PictureServer {
    private val requests = Collections.synchronizedList(mutableListOf<String>())
    private val paths = Collections.synchronizedList(mutableListOf<String>())

    @Volatile var onPing: () -> MockResponse = { pingReady() }
    @Volatile var onFile: (String) -> MockResponse = { picture(CHART) }
    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val method = request.method
                val path = request.url.encodedPath
                requests += "$method $path"
                return when {
                    method == "GET" && path == "/apofis-media/v1/ping" -> onPing()
                    method == "POST" && path == "/apofis-media/v1/file" -> {
                        val named = Json.parseToJsonElement(request.body!!.utf8()).jsonObject["path"]!!.jsonPrimitive.content
                        paths += named
                        onFile(named)
                    }
                    method == "DELETE" && path.startsWith("/api/sessions/") -> MockResponse.Builder().code(200)
                        .addHeader("Content-Type", "application/json")
                        .body("""{"object":"hermes.session.deleted","id":"${path.substringAfterLast('/')}","deleted":true}""").build()
                    else -> MockResponse.Builder().code(404).build()
                }
            }
        }
        start()
    }

    fun credentials() = Credentials(server.url("/").toString(), "k")
    fun pings() = synchronized(requests) { requests.count { it == "GET /apofis-media/v1/ping" } }
    fun files(path: String) = synchronized(paths) { paths.count { it == path } }
    fun close() = server.close()
}

/**
 * A held server answer, held in the dispatcher as refreshesCoalesce holds one: [block] signals the arrival and then
 * waits for [release] for at most 10 s; when that runs out [expired] is set, which the test asserts false.
 */
private class Hold(private val expired: AtomicBoolean) {
    private val arrived = CompletableDeferred<Unit>()
    private val gate = CountDownLatch(1)

    /** On the server's thread: returns once released, or when the bound ran out. */
    fun block() {
        arrived.complete(Unit)
        if (!gate.await(10, TimeUnit.SECONDS)) expired.set(true)
    }

    fun release() = gate.countDown()
    suspend fun arrival() = arrived.await()
}

/**
 * A hook barrier of one path, taken once: records the job of the coroutine at the hook, signals its arrival and waits
 * for [release] (at most 10 s, then [expired] is set). With [ignoreCancel] the wait outlasts that coroutine's
 * cancellation, so the released attempt goes on to the code the test wants to see.
 */
private class HookGate(private val expired: AtomicBoolean, private val path: String, private val ignoreCancel: Boolean = false) {
    private val taken = AtomicBoolean(false)
    private val arrived = CompletableDeferred<Unit>()
    private val gate = CompletableDeferred<Unit>()

    /** The coroutine at the hook; set once [arrival] returned. */
    @Volatile var job: Job? = null

    val hook: suspend (String) -> Unit = { p ->
        if (p == path && taken.compareAndSet(false, true)) {
            job = currentCoroutineContext().job
            arrived.complete(Unit)
            val wait = suspend { withTimeoutOrNull(10_000) { gate.await() } ?: expired.set(true) }
            if (ignoreCancel) withContext(NonCancellable) { wait() } else wait()
        }
    }

    fun release() = gate.complete(Unit)
    suspend fun arrival() = arrived.await()
}

/**
 * The mutex of the test's own [store], wrapped for one switch: from [arm] on, the first [lock] call completes
 * [asked] and then waits on the real mutex, as every later call does at once. So the test sees the store's mutex being
 * asked for as that happens. The store keeps its mutex in a private final field, read and written here through
 * reflection (as asksTaken and scopeOf read theirs): a rename, another type or a runtime that refuses the write fails.
 */
private class AskingMutex(private val store: ImageStore, private val real: Mutex) : Mutex by real {
    private val armed = AtomicBoolean(false)
    private val asked = CompletableDeferred<Unit>()
    private val field = ImageStore::class.java.getDeclaredField("lock").apply { isAccessible = true }

    /** Puts the wrapper where the store reads its mutex; whoever holds the real one already keeps it. */
    fun install() = field.set(store, this)

    /** From now on the first lock call is reported; one at most. */
    fun arm() = armed.set(true)

    /** Returns once a lock call was reported since [arm]; the caller bounds the wait. */
    suspend fun awaitAsk() = asked.await()

    /** Puts the store's own mutex back. */
    fun restore() = field.set(store, real)

    override suspend fun lock(owner: Any?) {
        if (armed.compareAndSet(true, false)) asked.complete(Unit)
        real.lock(owner)
    }
}

/** One collector of a picture's state on a real dispatcher, recording every state it sees until [leave]. */
private class Watcher(scope: CoroutineScope, files: Attachments, replyKey: String, path: String) {
    private val history = MutableStateFlow<List<AttachmentState>>(emptyList())
    private val job = scope.launch(Dispatchers.Default) { files.state(replyKey, path).collect { s -> history.update { it + s } } }

    /** The newest recorded state once [what] accepts it, after at most 10 s of real time. */
    suspend fun await(what: (AttachmentState) -> Boolean): AttachmentState = withContext(Dispatchers.Default) {
        withTimeoutOrNull(10_000) { history.first { h -> h.lastOrNull()?.let(what) == true } }
    }?.last() ?: throw AssertionError("no state accepted; saw ${history.value}")

    /** Cancels the collector and waits for it to end (10 s); one still running past that fails the test. */
    suspend fun leave() = withContext(Dispatchers.Default) {
        withTimeoutOrNull(10_000) { job.cancelAndJoin() } ?: throw AssertionError("the state collector did not end within 10 s")
    }
}
