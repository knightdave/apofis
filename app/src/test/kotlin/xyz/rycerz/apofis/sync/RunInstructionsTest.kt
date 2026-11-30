package xyz.rycerz.apofis.sync

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.KeyGenerator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowSystemClock
import xyz.rycerz.apofis.AppContainer
import xyz.rycerz.apofis.api.HermesApi
import xyz.rycerz.apofis.api.HoldingQueue
import xyz.rycerz.apofis.api.RUN_INSTRUCTIONS
import xyz.rycerz.apofis.api.RUN_INSTRUCTIONS_READY
import xyz.rycerz.apofis.api.buildRunBody
import xyz.rycerz.apofis.db.ActiveRunEntity
import xyz.rycerz.apofis.db.AppDatabase
import xyz.rycerz.apofis.db.PendingSendEntity
import xyz.rycerz.apofis.db.SessionEntity
import xyz.rycerz.apofis.media.AddonStatus
import xyz.rycerz.apofis.settings.CredentialStore
import xyz.rycerz.apofis.settings.Credentials

@RunWith(RobolectricTestRunner::class)
class RunInstructionsTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
    private val server = MockWebServer()
    private val holding = HoldingQueue()
    private val supplier = Supplier(RUN_INSTRUCTIONS_READY, RUN_INSTRUCTIONS)
    private lateinit var api: HermesApi

    private class Supplier(private vararg val values: String?) {
        var calls = 0
            private set
        operator fun invoke(): String? = values.getOrElse(calls++) { values.last() }
    }

    @Before
    fun setUp() {
        holding.setFailFast(MockResponse.Builder().code(500).build())
        server.dispatcher = holding
        server.start()
        val client = HermesApi.defaultClient().newBuilder().retryOnConnectionFailure(false).build()
        api = HermesApi(server.url("/").toString(), "test-key", client)
        runBlocking { addSession(CHAT) }
    }

    @After
    fun tearDown() {
        try {
            holding.closeAndVerify(server)
        } finally {
            db.close()
        }
    }

    private fun queue(source: Supplier = supplier) = SendQueue(api, db, { _, _ -> }, { NOW }, instructions = source::invoke)

    private suspend fun addSession(chat: String) {
        db.sessionDao().upsert(SessionEntity(chat, chat, "", null, false, false, 1.0, null, 0, null, false, true))
    }

    private suspend fun running() {
        db.activeRunDao().upsert(ActiveRunEntity("run_old", CHAT, null, "running", NOW))
    }

    private suspend fun pending(id: String) = checkNotNull(db.pendingSendDao().get(id))
    private suspend fun onlyRow() = db.pendingSendDao().rows(CHAT).single()

    private fun instructionOf(body: String) = Json.parseToJsonElement(body).jsonObject["instructions"]?.jsonPrimitive?.content
    private fun json(body: String, code: Int = 200) =
        MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build()

    private fun started(id: String = "run_new") = json("""{"run_id":"$id","status":"started","replayed":false}""", 202)
    private fun dropped() = MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()

    private suspend fun take(): RecordedRequest = withContext(Dispatchers.IO) {
        checkNotNull(server.takeRequest(10, TimeUnit.SECONDS)) { "expected a request to the test server" }
    }

    private fun assertRun(request: RecordedRequest, key: String, body: String) {
        assertEquals("POST", request.method)
        assertEquals(RUNS, request.target)
        assertEquals(key, request.headers["Idempotency-Key"])
        assertEquals(body, request.body!!.utf8())
    }

    @Test
    fun textsAreTheSpecWords() {
        val plain = "The client for this run is Apofis. This paragraph replaces any earlier instruction about how this client renders replies. Its display supports Markdown. Use headings, bold, italic, labeled links, lists, tables and fenced code blocks where they help the reader. Plain prose is fine for a simple answer."
        val ready = "The client for this run is Apofis. This paragraph replaces any earlier instruction about how this client renders replies. Its display supports Markdown. Use headings, bold, italic, labeled links, lists, tables and fenced code blocks where they help the reader. Plain prose is fine for a simple answer. It also replaces any earlier instruction about MEDIA: tags. To show a picture, use the actual file returned by the image tool. For a new picture you create yourself, save it under cache/generated/images/ in this profile's Hermes home directory (the directory named by \$HERMES_HOME when that is set, usually .hermes in the home directory), and create that folder if it is missing. Use PNG, JPEG, GIF or WebP. On a separate line write MEDIA: immediately followed by the actual absolute file path. Keep that line plain: do not quote it, use a placeholder, put it in a code block, or wrap it in bold or italics."
        assertEquals(plain, RUN_INSTRUCTIONS)
        assertEquals(ready, RUN_INSTRUCTIONS_READY)
        assertTrue(RUN_INSTRUCTIONS_READY.startsWith(RUN_INSTRUCTIONS))
        assertTrue(RUN_INSTRUCTIONS_READY.contains("\$HERMES_HOME"))
        for (text in listOf(RUN_INSTRUCTIONS, RUN_INSTRUCTIONS_READY)) {
            assertFalse(text.contains('\u2013') || text.contains('\u2014'))
        }
    }

    @Test
    fun readyTextStoredWhenSupplierSaysReady() = runBlocking {
        val row = pending(queue(Supplier(RUN_INSTRUCTIONS_READY)).enqueue(CHAT, "ready"))
        assertEquals(RUN_INSTRUCTIONS_READY, instructionOf(row.requestBody))
    }

    @Test
    fun plainTextStoredOtherwise() = runBlocking {
        val row = pending(queue(Supplier(RUN_INSTRUCTIONS)).enqueue(CHAT, "plain"))
        assertEquals(RUN_INSTRUCTIONS, instructionOf(row.requestBody))
    }

    @Test
    fun supplierCalledOncePerStore() = runBlocking {
        val queue = queue()
        queue.enqueue(CHAT, "queued")
        assertEquals(1, supplier.calls)
        running()
        server.enqueue(MockResponse.Builder().code(204).build())
        queue.submit(CHAT, "steer")
        assertEquals(2, supplier.calls)
        assertEquals(STEER, take().target)
    }

    @Test
    fun flipAfterTheFirstReadDoesNotChangeTheStoredText() = runBlocking {
        val id = queue().enqueue(CHAT, "freeze this")
        assertEquals(RUN_INSTRUCTIONS_READY, instructionOf(pending(id).requestBody))
        assertEquals(1, supplier.calls)
    }

    @Test
    fun sizeCheckCountsTheInstructions() = runBlocking {
        // Every ASCII x adds one byte to the text column and one to input in the body. Use half the extra field
        // overhead as headroom so the old body fits, but the measured row with READY is still over the limit.
        val without = buildRunBody("", "").encodeToByteArray().size
        val with = buildRunBody("", "", instructions = RUN_INSTRUCTIONS_READY).encodeToByteArray().size
        val text = "x".repeat((MAX_ROW_BYTES - without - (with - without) / 2) / 2)
        val id = queue(Supplier(null)).enqueue(CHAT, text)
        assertNull(instructionOf(pending(id).requestBody))
        assertEquals(CancelResult.REMOVED, queue().cancel(id))

        val error = runCatching { queue().enqueue(CHAT, text) }.exceptionOrNull()
        assertTrue("expected SendTooLarge, got $error", error is SendTooLarge)
        assertTrue(db.pendingSendDao().rows(CHAT).isEmpty())
    }

    @Test
    fun resendPostsTheStoredBody() = runBlocking {
        val queue = queue()
        val id = queue.enqueue(CHAT, "resend this")
        val stored = pending(id).requestBody
        server.enqueue(dropped())
        assertFalse(queue.drain())
        assertEquals(PendingState.QUEUED, pending(id).state)
        assertTrue(pending(id).attempted)
        assertRun(take(), id, stored)

        server.enqueue(started())
        assertTrue(queue.drain())
        assertRun(take(), id, stored)
        assertEquals(RUN_INSTRUCTIONS_READY, instructionOf(stored))
        assertEquals(1, supplier.calls)
    }

    @Test
    fun protectedRetryPostsTheStoredBody() = runBlocking {
        val queue = queue()
        val id = queue.enqueue(CHAT, "retry this")
        val stored = pending(id)
        db.pendingSendDao().update(stored.copy(state = PendingState.FAILED, error = SendError.HTTP_ERROR, attempted = true))
        assertEquals(RetryResult.STARTED, queue.retry(id))
        server.enqueue(started())
        assertTrue(queue.drain())
        assertRun(take(), id, stored.requestBody)
        assertEquals(RUN_INSTRUCTIONS_READY, instructionOf(stored.requestBody))
        assertEquals(1, supplier.calls)
    }

    @Test
    fun rekeyedRetryPostsTheStoredBody() = runBlocking {
        val queue = queue()
        val id = queue.enqueue(CHAT, "retry with consent")
        val stored = pending(id)
        db.pendingSendDao().update(stored.copy(state = PendingState.FAILED, error = SendError.UNCONFIRMED, attempted = true))
        assertEquals(RetryResult.NEEDS_CONFIRMATION, queue.retry(id))
        assertEquals(RetryResult.STARTED, queue.retry(id, confirmedDuplicateRisk = true))
        val rekeyed = onlyRow()
        assertNotEquals(id, rekeyed.idempotencyKey)
        server.enqueue(started())
        assertTrue(queue.drain())
        assertRun(take(), rekeyed.idempotencyKey, stored.requestBody)
        assertEquals(RUN_INSTRUCTIONS_READY, instructionOf(stored.requestBody))
        assertEquals(1, supplier.calls)
    }

    @Test
    fun promotedSteerPostsTheStoredBody() = runBlocking {
        val queue = queue()
        running()
        val release = holding.hold(json("""{"error":{"code":"run_not_found"}}""", 404))
        val submit = async { queue.submit(CHAT, "go left") }
        val stored = try {
            assertEquals(STEER, take().target)
            onlyRow().also { assertEquals(PendingState.STEERING, it.state) }
        } finally {
            release.countDown()
        }
        withTimeout(10_000) { submit.await() }
        assertEquals(PendingState.QUEUED, onlyRow().state)
        db.activeRunDao().delete("run_old")
        server.enqueue(started())
        assertTrue(queue.drain())
        assertRun(take(), stored.idempotencyKey, stored.requestBody)
        assertEquals(RUN_INSTRUCTIONS_READY, instructionOf(stored.requestBody))
        assertEquals(1, supplier.calls)
    }

    @Test
    fun steerRequestIsExactlyItsText() = runBlocking {
        running()
        server.enqueue(MockResponse.Builder().code(204).build())
        queue().submit(CHAT, "go left")
        val steer = take()
        assertEquals(STEER, steer.target)
        assertEquals("""{"text":"go left"}""", steer.body!!.utf8())
    }

    @Test
    fun steerRowStoresTheInstructions() = runBlocking {
        running()
        server.enqueue(MockResponse.Builder().code(204).build())
        queue().submit(CHAT, "go left", steerOnly = true)
        val row = onlyRow()
        assertEquals(PendingState.STEERED, row.state)
        assertEquals(RUN_INSTRUCTIONS_READY, instructionOf(row.requestBody))
    }

    @Test
    fun oldPendingBodyIsUnchanged() = runBlocking {
        val body = buildRunBody(CHAT, "old send")
        val row = PendingSendEntity("old-send", CHAT, "old send", body, NOW, PendingState.QUEUED, null, null)
        db.pendingSendDao().upsert(row)
        server.enqueue(started())
        assertTrue(queue().drain())
        assertRun(take(), row.idempotencyKey, body)
        assertNull(instructionOf(body))
        assertEquals(0, supplier.calls)
    }

    @Test
    fun containerChoosesFromLiveStatus() = runBlocking {
        val failedKeys = AtomicReference(emptySet<String>())
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.target) {
                PING -> holding.dispatch(request)
                RUNS -> {
                    val key = checkNotNull(request.headers["Idempotency-Key"])
                    if (key in failedKeys.get()) dropped() else started("run_$key")
                }
                else -> MockResponse.Builder().code(500).build()
            }
        }
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        val aes = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val container = AppContainer(app, CredentialStore(app) { aes }) { db }
        try {
            container.connect(Credentials(server.url("/").toString(), "test-key"))
            val connected = checkNotNull(container.connected())
            val files = checkNotNull(connected.agentFiles)
            val queue = connected.sendQueue
            addSession(CHAT)
            addSession(OTHER_CHAT) // Each queued send can start independently.
            addSession(STALE_CHAT)

            holding.enqueue(json(READY_PING))
            files.check()
            withTimeout(10_000) { files.status.first { it == AddonStatus.READY } }
            val ready = pending(queue.enqueue(CHAT, "ready"))
            assertEquals(RUN_INSTRUCTIONS_READY, instructionOf(ready.requestBody))

            // A READY is fresh for ten minutes. Past that, with no recheck made, the status is still READY but a new
            // send gets the plain text, and storing it sends nothing to the server.
            val seen = server.requestCount
            ShadowSystemClock.advanceBy(Duration.ofMinutes(11))
            assertFalse("the READY is no longer fresh", files.readyNow())
            val stale = pending(queue.enqueue(STALE_CHAT, "stale"))
            assertEquals(RUN_INSTRUCTIONS, instructionOf(stale.requestBody))
            assertEquals(AddonStatus.READY, files.status.value)
            assertEquals("no ping and no run start for a stale READY", seen, server.requestCount)

            val release = holding.hold(json(READY_PING))
            val plain = try {
                files.check()
                withTimeout(10_000) { files.status.first { it == AddonStatus.CHECKING } }
                assertEquals(PING, take().target) // The first ping was already answered.
                assertEquals(PING, take().target) // The recheck has reached the server and is held there.
                withTimeout(10_000) { pending(queue.enqueue(OTHER_CHAT, "checking")) }.also {
                    assertEquals(1L, release.count)
                    assertEquals(AddonStatus.CHECKING, files.status.value)
                    assertEquals(RUN_INSTRUCTIONS, instructionOf(it.requestBody))
                }
            } finally {
                release.countDown()
            }
            withTimeout(10_000) { files.status.first { it == AddonStatus.READY } }
            val byKey = listOf(ready, stale, plain).associateBy { it.idempotencyKey }
            val pings = server.requestCount
            assertEquals(2, pings)
            failedKeys.set(byKey.keys)
            // A network error stops the drain. Drop all of OkHttp's attempts for that key until the next drain.
            repeat(byKey.size) {
                assertFalse(queue.drain())
                val (failed) = db.pendingSendDao().allQueued().filter { it.attempted }.also { assertEquals(1, it.size) }
                assertTrue(failed.idempotencyKey in failedKeys.get())
                failedKeys.set(failedKeys.get() - failed.idempotencyKey)
            }
            assertTrue(queue.drain())
            val requests = List(server.requestCount - pings) { take() }
            assertEquals(0, requests.count { it.target == PING })
            for ((key, row) in byKey) {
                val attempts = requests.filter { it.headers["Idempotency-Key"] == key }
                assertTrue("both a failed attempt and a resend must be recorded", attempts.size >= 2)
                attempts.forEach { assertRun(it, key, row.requestBody) }
                assertEquals(PendingState.SENDING, pending(key).state)
            }
            assertTrue(requests.all { it.headers["Idempotency-Key"] in byKey.keys })
        } finally {
            withTimeout(10_000) { container.scope.coroutineContext.job.cancelAndJoin() }
        }
    }

    private companion object {
        const val CHAT = "apofis-a"
        const val OTHER_CHAT = "apofis-b"
        const val STALE_CHAT = "apofis-c"
        const val NOW = 10_000_000L
        const val RUNS = "/v1/runs"
        const val STEER = "/v1/runs/run_old/steer"
        const val PING = "/apofis-media/v1/ping"
        const val READY_PING = """{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png","jpeg","gif","webp"]}"""
    }
}
