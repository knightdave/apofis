package pl.rycerz.apofis

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import java.io.File
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import pl.rycerz.apofis.api.fixture
import pl.rycerz.apofis.chat.Composer
import pl.rycerz.apofis.db.ActiveRunEntity
import pl.rycerz.apofis.db.AgentFileEntity
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.PendingSendEntity
import pl.rycerz.apofis.db.SessionEntity
import pl.rycerz.apofis.settings.CredentialStore
import pl.rycerz.apofis.settings.Credentials
import pl.rycerz.apofis.speech.SpeechWay
import pl.rycerz.apofis.sync.RetryResult
import pl.rycerz.apofis.sync.SendWorker
import pl.rycerz.apofis.sync.withRepositoryLock

private val A = Credentials("https://a.example/", "key-a")
private val B = Credentials("https://b.example/", "key-b")
private const val CHAT = "apofis-a"
private const val PICTURE_PATH = "/srv/out/chart.png"
private val CHART = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + "chart".toByteArray() // a PNG signature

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
    private val prefs = app.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE)
    private val containers = mutableListOf<AppContainer>()
    private val servers = mutableListOf<MockWebServer>()
    private lateinit var container: AppContainer

    /** A process start over the same files. */
    private fun start() = AppContainer(app, store) { db }.also { containers += it }

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        container = start()
    }

    @After
    fun tearDown() {
        runBlocking { withTimeout(10_000) { containers.forEach { it.scope.coroutineContext.job.cancelAndJoin() } } }
        db.close()
        servers.forEach { it.close() }
    }

    private suspend fun addSession(key: String) = db.sessionDao().upsert(
        SessionEntity(
            key = key, currentId = key, lineageIds = "", title = null, pinned = false, archived = false,
            startedAt = 1.0, lastActiveAt = null, messageCount = 0, preview = null, stale = false,
            existsOnServer = true, hidden = false,
        ),
    )

    private fun server(answer: (RecordedRequest) -> MockResponse) = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = answer(request)
        }
        start()
    }.also { servers += it }

    private fun json(body: String, code: Int = 200) = MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json").build()

    private fun recordingServer(requests: MutableList<String> = Collections.synchronizedList(mutableListOf())) = server { request ->
        requests += "${request.method} ${request.url.encodedPath}"
        if (request.method == "POST" && request.url.encodedPath == "/v1/runs") json(fixture("run_start.json"), 202) else json("", 404)
    }

    private fun MockWebServer.credentials(apiKey: String = "k") = Credentials(url("/").toString(), apiKey)

    private fun Composer.edit(key: String, text: String) = edit(key, current(key).draft, text)

    private fun assertClosed(block: () -> Unit) {
        try {
            block()
            fail("a closed instance must refuse use")
        } catch (e: IllegalStateException) {
            assertEquals("closed", e.message)
        }
    }

    /** A real-time wait, off the test scheduler: the work runs on the app's own dispatchers. */
    private suspend fun <T> within(wait: suspend () -> T): T = withContext(Dispatchers.Default) { withTimeout(10_000) { wait() } }

    private suspend fun eventually(what: String, check: suspend () -> Boolean) {
        repeat(200) {
            if (check()) return
            withContext(Dispatchers.IO) { Thread.sleep(10) }
        }
        fail("timed out waiting for $what")
    }

    @Test
    fun switchingServerClosesTheOldInstanceThenClearsTheCache() = runTest {
        container.connect(A)
        val old = container.connected()!!
        addSession("apofis-a")

        container.connect(B)

        val now = container.connected()!!
        assertFalse(old.isOpen)
        assertEquals(B, now.credentials)
        assertEquals(now, container.connection.value)
        assertTrue(db.sessionDao().all().isEmpty())
        assertEquals(B, store.load())

        // A retained old instance can neither drain nor write, even into a chat key the new server also has.
        addSession("apofis-b")
        val sent = now.sendQueue.enqueue("apofis-b", "for server B")
        val before = db.pendingSendDao().get(sent)
        assertFalse(old.sendQueue.drain())
        assertTrue(runCatching { old.sendQueue.enqueue("apofis-b", "from server A") }.exceptionOrNull() is IllegalStateException)
        assertEquals(before, db.pendingSendDao().get(sent))
        assertEquals(1, db.pendingSendDao().rows("apofis-b").size)
        assertClosed { old.repo }
        assertClosed { old.follower }
        assertClosed { old.api }
    }

    @Test
    fun aSwitchLeavesNoPictureOfTheOldServer() = runTest {
        val asked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val first = server { request ->
            when (request.url.encodedPath) {
                "/apofis-media/v1/ping" -> json("""{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}""")
                "/apofis-media/v1/file" -> {
                    asked.countDown()
                    release.await(10, TimeUnit.SECONDS)
                    MockResponse.Builder().addHeader("Content-Type", "image/png").body(Buffer().write(CHART)).build()
                }
                else -> json("", 404)
            }
        }
        container.connect(first.credentials())
        val files = container.connected()!!.agentFiles!!
        addSession(CHAT)
        val stored = container.imageStore.put(byteArrayOf(1, 2, 3))!!
        db.agentFileDao().insert(AgentFileEntity(CHAT, 1, "/srv/out/old.png", stored))
        // A second picture is still being fetched: its answer is held past the switch.
        backgroundScope.launch(Dispatchers.Default) { files.forChat(CHAT).state("r1", PICTURE_PATH).collect {} }
        within { withContext(Dispatchers.IO) { asked.await() } }

        container.connect(recordingServer().credentials("key-b"))
        release.countDown()
        withContext(Dispatchers.Default) { delay(300) } // a picture that was still taken would be stored in this time

        assertEquals(emptyList<String>(), db.agentFileDao().digests())
        assertNull(container.imageStore.file(stored))
        assertNull(container.imageStore.file(MessageDigest.getInstance("SHA-256").digest(CHART).joinToString("") { "%02x".format(it) }))
    }

    /** Nobody watches the chat any more: the container itself asks the server for the words and sends them. */
    @Test
    fun aMessageSpokenInAChatThatWasLeftIsSent() = runTest {
        val server = server { request ->
            when (request.url.encodedPath) {
                "/apofis-media/v1/transcribe" -> json("""{"text":"Clean the disk."}""")
                "/v1/runs" -> json(fixture("run_start.json"), 202)
                else -> json("", 404)
            }
        }
        container.connect(server.credentials())
        addSession(CHAT)
        suspend fun speak(draft: String) {
            container.composer.edit(CHAT, draft)
            container.speech.start(CHAT, SpeechWay.HERMES)
            // The test's recorder writes no file.
            File(app.cacheDir, "speech/${container.composer.current(CHAT).speech?.id}.ogg").apply { parentFile?.mkdirs() }.writeText("OggS")
            container.speech.done(CHAT, send = true, run = null)
            eventually("the words") {
                shadowOf(Looper.getMainLooper()).idle()
                container.composer.current(CHAT).let { it.speech == null && !it.sending }
            }
        }
        speak("")
        assertEquals("Clean the disk.", db.pendingSendDao().rows(CHAT).single().text)
        speak("/title")
        assertEquals("a command waits for the user", "/title Clean the disk.", container.composer.current(CHAT).draft)
        assertEquals(1, db.pendingSendDao().rows(CHAT).size)
    }

    @Test
    fun onlyAServerWithoutACacheStartsFresh() = runTest {
        container.connect(A)
        assertTrue("the first server", container.connected()!!.fresh)
        container.connect(A.copy(apiKey = "key-a2"))
        assertFalse("a new key keeps the cache", container.connected()!!.fresh)
        assertFalse("a restart keeps the cache", start().connected()!!.fresh)
        container.connect(B)
        assertTrue("another server", container.connected()!!.fresh)
    }

    @Test
    fun aSwitchThatDeletesACacheAsksFirst() = runTest {
        assertFalse(container.willClearCache(B.baseUrl)) // nothing saved yet
        addSession("apofis-left-behind") // rows of an unknown owner, as after an interrupted switch
        assertTrue(container.willClearCache(A.baseUrl))
        container.connect(A)
        assertTrue(container.willClearCache(B.baseUrl))
        assertFalse(container.willClearCache(A.baseUrl))
    }

    @Test
    fun newKeyForTheSameServerKeepsTheCacheAndNeverResendsATriedMessageUnasked() = runTest {
        container.connect(A)
        val old = container.connected()!!
        addSession("apofis-a")
        val tried = old.sendQueue.enqueue("apofis-a", "accepted under key A, response lost")
        db.pendingSendDao().update(db.pendingSendDao().get(tried)!!.copy(attempted = true))
        val untried = old.sendQueue.enqueue("apofis-a", "never sent")
        container.connect(A) // the same key again changes nothing
        assertEquals("queued", db.pendingSendDao().get(tried)!!.state)
        val work = WorkManager.getInstance(app)
        work.cancelAllWork().result.get()

        container.connect(A.copy(apiKey = "key-a2"))

        assertFalse(old.isOpen)
        assertEquals(1, db.sessionDao().all().size)
        // Hermes scopes idempotency keys by API key: the same key under the new one could start a second run.
        val row = db.pendingSendDao().get(tried)!!
        assertEquals("failed", row.state)
        assertEquals("unconfirmed", row.error)
        assertEquals(RetryResult.NEEDS_CONFIRMATION, container.connected()!!.sendQueue.retry(tried))
        assertEquals("queued", db.pendingSendDao().get(untried)!!.state)
        assertTrue(work.getWorkInfosForUniqueWork(SendWorker.WORK_NAME).get().any { it.state == WorkInfo.State.ENQUEUED })
    }

    @Test
    fun newKeyForTheSameServerKeepsDraftsAndTheSendBeingStored() = runTest {
        val requests = Collections.synchronizedList(mutableListOf<String>())
        val first = recordingServer(requests).credentials("k1")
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
        old.composer.send("apofis-a") { t, _ -> repo.send("apofis-a", t) }!! // waits for the lock: not stored yet
        val connect = async(Dispatchers.IO) { container.connect(first.copy(apiKey = "k2")) }
        eventually("the switch has begun") { container.connected() == null }
        held.complete(Unit)
        lock.join()
        connect.await()

        val now = container.connected()!!
        assertEquals("half a thought", now.composer.current("apofis-b").draft)
        assertEquals("", now.composer.current("apofis-a").draft)
        assertEquals(listOf("hello"), db.pendingSendDao().rows("apofis-a").map { it.text })
        now.sendQueue.drain()
        assertEquals(1, synchronized(requests) { requests.count { it == "POST /v1/runs" } })
    }

    @Test
    fun aFailedSwitchEndsDisconnectedAndARetryKeepsDrafts() = runTest {
        container.connect(A)
        val first = container.connected()!!
        first.composer.edit("apofis-a", "half a thought")
        first.composer.edit("apofis-b", "not stored")
        first.composer.send("apofis-b") { _, _ -> throw IllegalStateException("not stored") }!!.join()
        failNextKeyUse = true

        assertTrue(runCatching { container.connect(A.copy(apiKey = "key-a2")) }.exceptionOrNull() is GeneralSecurityException)

        assertNull(container.connected())
        assertNull(container.connection.value)
        assertNull(store.load())
        assertFalse(prefs.contains(SWITCH_MARKER))
        container.connect(A.copy(apiKey = "key-a3")) // the user tries again
        val now = container.connected()!!
        assertEquals("half a thought", now.composer.current("apofis-a").draft)
        assertEquals("not stored", now.composer.current("apofis-b").unsent?.text)
    }

    @Test
    fun aSwitchCutByProcessDeathStartsDisconnected() = runTest {
        container.connect(A)
        addSession("apofis-a")
        val tried = container.connected()!!.sendQueue.enqueue("apofis-a", "tried")
        db.pendingSendDao().update(db.pendingSendDao().get(tried)!!.copy(attempted = true))
        prefs.edit().putBoolean(SWITCH_MARKER, true).commit()

        val restarted = start()

        assertNull(restarted.connected())
        assertNull(store.load())
        assertTrue(restarted.consumeSwitchFailure())
        assertFalse(restarted.consumeSwitchFailure())
        restarted.connect(A) // the old key is gone: it cannot be shown to be unchanged
        assertEquals("unconfirmed", db.pendingSendDao().get(tried)!!.error)
    }

    // A stored steer not yet sent re-arms the worker too, not only a queued message.
    @Test
    fun startWithAConnectionReschedulesAStoredSteer() = runTest {
        container.connect(A)
        addSession("apofis-a")
        db.pendingSendDao().upsert(PendingSendEntity("k", "apofis-a", "also do this", "{}", 1L, "steering", "run_1", null))
        val work = WorkManager.getInstance(app)
        work.cancelAllWork().result.get()

        start().connected()

        eventually("send work") {
            work.getWorkInfosForUniqueWork(SendWorker.WORK_NAME).get().any { it.state == WorkInfo.State.ENQUEUED }
        }
    }

    @Test
    fun theVisibleAppReadsTheChatListAndLeavingItStopsStreams() = runTest {
        val requests = Collections.synchronizedList(mutableListOf<String>())
        container.connect(recordingServer(requests).credentials())
        val c = container.connected()!!
        container.onStart().join()
        // Another client may have added turns while the phone slept: the list is read again.
        eventually("session refresh") { synchronized(requests) { "GET /api/sessions" in requests } }
        addSession("apofis-a")
        db.activeRunDao().upsert(ActiveRunEntity("run_late", "apofis-a", null, "running", 1L))

        container.onStop()
        c.follower.onRunStarted("apofis-a", "run_late")

        assertTrue(c.follower.following.isEmpty())
    }

    @Test
    fun aStopDuringASlowResumeEndsPausedAndTheLateStopOfAnOlderActivityPausesNothing() = runTest {
        container.connect(recordingServer(Collections.synchronizedList(mutableListOf())).credentials())
        val c = container.connected()!!
        addSession("apofis-a")
        db.activeRunDao().upsert(ActiveRunEntity("run_late", "apofis-a", null, "running", 1L))
        suspend fun streams() = !c.follower.also { it.onRunStarted("apofis-a", "run_late") }.following.isEmpty()

        container.onStart()
        container.onStart().join() // the system started the app again: the new activity is visible before the old one stops
        container.onStop()
        assertTrue("still visible", streams())

        val held = CountDownLatch(1)
        val locked = CountDownLatch(1)
        thread { synchronized(container) { locked.countDown(); held.await() } } // a resume waits here
        locked.await()
        val resume = container.onStart()
        Thread.sleep(200)
        container.onStop()
        container.onStop() // the last activity is gone while the resume is still on its way
        held.countDown()
        resume.join()
        assertTrue(!streams())
    }

    @Test
    fun theVisibleAppKeepsLookingUntilTheKeyIsRefusedAndAgainWithANewOne() = runTest {
        val answers = listOf(503, 200, 200, 401)
        val asked = Channel<String>(Channel.UNLIMITED)
        val n = AtomicInteger()
        val server = server { request ->
            val key = request.headers["Authorization"]!!
            asked.trySend(key)
            json("""{"object":"list","data":[],"has_more":false}""", if (key == "Bearer k") answers.getOrElse(n.getAndIncrement()) { 401 } else 200)
        }
        container.lookEveryMs = 1
        container.connect(server.credentials("k"))
        val looking = container.scope.launch { container.keepLooking() }
        repeat(4) { assertEquals("asked again after a failure", "Bearer k", within { asked.receive() }) }
        container.connect(server.credentials("k2")) // entered in the same visit
        assertEquals("no more with the refused key, and again with the new one", "Bearer k2", within { asked.receive() })
        looking.cancel()
    }
}
