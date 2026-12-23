package pl.rycerz.apofis.media

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import pl.rycerz.apofis.api.HermesApi
import pl.rycerz.apofis.db.AgentFileEntity
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.images.ImageStore
import pl.rycerz.apofis.media.AttachmentState.Bound
import pl.rycerz.apofis.media.AttachmentState.Failed
import pl.rycerz.apofis.media.AttachmentState.Loading
import pl.rycerz.apofis.media.AttachmentState.NotPicture
import pl.rycerz.apofis.media.AttachmentState.Off
import pl.rycerz.apofis.media.AttachmentState.TooLarge
import pl.rycerz.apofis.media.AttachmentState.Unavailable

private const val CHAT = "apofis-a"
private const val P1 = "/srv/out/one.png"
private const val P2 = "/srv/out/two.png"
private const val P3 = "/srv/out/three.png"
private const val P4 = "/srv/out/four.png"

/** The bytes the server answers for [path]: a PNG signature and the path, so each path has its own digest. */
private fun png(path: String) = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + path.toByteArray()
private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

@RunWith(RobolectricTestRunner::class)
class AgentFilesTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
    private val dir = File(app.filesDir, "agent-files-${System.nanoTime()}")
    private val clock = AtomicLong(1_000)
    private val diskFull = AtomicBoolean(false)
    private val store = ImageStore(dir, clock::get, beforeRename = { if (diskFull.get()) throw IOException("full") })
    private val open = AtomicBoolean(true)
    private val refused = CompletableDeferred<Unit>() // completed when a closed connection was asked about
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val rows = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val requests = MutableStateFlow<List<String>>(emptyList())
    private val inFlight = AtomicInteger()
    private val maxInFlight = AtomicInteger()
    private val answers = CountDownLatch(1)
    @Volatile private var held = emptySet<String>() // the paths whose answer waits for [answers]
    @Volatile private var onPing: () -> MockResponse = { ready() }
    @Volatile private var onFile: (String) -> MockResponse = { picture(it) }
    private val server = MockWebServer()
    private lateinit var files: AgentFiles

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/apofis-media/v1/ping" -> {
                    requests.update { it + "ping" }
                    onPing()
                }
                else -> {
                    val path = Json.parseToJsonElement(request.body!!.utf8()).jsonObject["path"]!!.jsonPrimitive.content
                    requests.update { it + path }
                    maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf)
                    if (path in held) answers.await(10, TimeUnit.SECONDS)
                    inFlight.decrementAndGet()
                    onFile(path)
                }
            }
        }
        server.start()
        files = AgentFiles(
            HermesApi(server.url("/").toString(), "test-key"), db, store, scope,
            isOpen = { open.get().also { if (!it) refused.complete(Unit) } }, now = clock::get,
        )
    }

    @After
    fun tearDown() {
        answers.countDown()
        runBlocking {
            withTimeout(10_000) {
                rows.coroutineContext.job.cancelAndJoin()
                scope.coroutineContext.job.cancelAndJoin()
            }
        }
        server.close()
        db.close()
        dir.deleteRecursively()
    }

    private fun json(code: Int, body: String) = MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build()
    private fun status(code: Int) = MockResponse.Builder().code(code).build()
    private fun picture(path: String) = MockResponse.Builder().addHeader("Content-Type", "image/png").body(Buffer().write(png(path))).build()
    private fun ready(types: String = "\"png\",\"jpeg\"") =
        json(200, """{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":[$types]}""")

    private fun pings() = requests.value.count { it == "ping" }
    private fun asked(path: String) = requests.value.count { it == path }
    private suspend fun arrived(vararg paths: String) = withTimeout(10_000) { requests.first { it.containsAll(paths.toList()) } }
    private suspend fun binding(path: String, messageId: Long = 1) = db.agentFileDao().get(CHAT, messageId, path)?.digest

    /** Nothing that the test is not waiting for happens in this time. */
    private suspend fun settle() = delay(500)

    /** A picture row on screen: it collects its state until [leave]. */
    private inner class Row(path: String, replyKey: String = "r1") {
        private val chat = files.forChat(CHAT)
        private val seen = MutableStateFlow<AttachmentState?>(null)
        private val job = rows.launch { chat.state(replyKey, path).collect { seen.value = it } }
        val retry = { chat.retry(replyKey, path) }

        suspend fun await(state: AttachmentState) {
            withTimeoutOrNull(10_000) { seen.first { it == state } } ?: throw AssertionError("waited for $state, shows ${seen.value}")
        }

        val shows get() = seen.value
        suspend fun leave() = job.cancelAndJoin()
    }

    @Test
    fun aStoredPictureIsShownWithTheServerGone() = runBlocking {
        val digest = store.put(png(P1))!!
        db.agentFileDao().insert(AgentFileEntity(CHAT, 1, P1, digest))
        server.close()
        val row = Row(P1)
        row.await(Bound(digest))
        withTimeout(10_000) { files.status.first { it == AddonStatus.ERROR } }
        settle()
        assertEquals(Bound(digest), row.shows)
    }

    @Test
    fun aNewPictureIsFetchedOnceAndKeptForTheReply() = runBlocking {
        val first = Row(P1)
        first.await(Bound(sha(png(P1))))
        assertArrayEquals(png(P1), store.read(sha(png(P1))))
        assertEquals(sha(png(P1)), binding(P1))
        first.leave()
        Row(P1).await(Bound(sha(png(P1))))
        settle()
        assertEquals(listOf("ping", P1), requests.value)
        Row(P1, replyKey = "r2").await(Bound(sha(png(P1)))) // another reply naming the path is asked for on its own
        assertEquals(sha(png(P1)), binding(P1, messageId = 2))
        assertEquals(2, asked(P1))
    }

    @Test
    fun rowsShareOnePingAndTwoRequestsAtATime() = runBlocking {
        val paths = listOf(P1, P2, P3, P4)
        held = paths.toSet()
        val shown = paths.map { it to Row(it) }
        withTimeout(10_000) { requests.first { it.size == 3 } }
        settle()
        assertEquals(3, requests.value.size)
        answers.countDown()
        for ((path, row) in shown) row.await(Bound(sha(png(path))))
        assertEquals(2, maxInFlight.get())
        assertEquals(1, pings())
    }

    @Test
    fun withoutTheAddOnNothingIsFetchedUntilItIsThere() = runBlocking {
        onPing = { status(404) }
        val row = Row(P1)
        row.await(Off)
        assertEquals(AddonStatus.NEEDED, files.status.value)
        assertFalse(files.readyNow())
        assertEquals(listOf("ping"), requests.value)
        onPing = { ready() }
        files.check()
        row.await(Bound(sha(png(P1))))
    }

    @Test
    fun aRefusedPictureSaysWhy() = runBlocking {
        onFile = {
            when (it) {
                P1 -> json(404, """{"error":{"code":"file_unavailable"}}""")
                P2 -> json(413, """{"error":{"code":"too_large"}}""")
                P3 -> json(415, """{"error":{"code":"not_a_picture"}}""")
                else -> status(500)
            }
        }
        val shown = listOf(P1, P2, P3, P4).map { Row(it) }
        for ((row, state) in shown.zip(listOf(Unavailable, TooLarge, NotPicture, Failed))) row.await(state)
        settle()
        assertEquals(1, pings())
        assertEquals(5, requests.value.size)
    }

    @Test
    fun retryAsksAgain() = runBlocking {
        onFile = { status(500) }
        val row = Row(P1)
        row.await(Failed)
        onFile = { picture(it) }
        row.retry()
        row.await(Bound(sha(png(P1))))
        assertEquals(2, asked(P1))
    }

    @Test
    fun aFullDiskShowsFailedUntilRetry() = runBlocking {
        diskFull.set(true)
        val row = Row(P1)
        row.await(Failed)
        assertNull(binding(P1))
        diskFull.set(false)
        row.retry()
        row.await(Bound(sha(png(P1))))
    }

    @Test
    fun retryOnAStoredPictureFetchesItAgain() = runBlocking {
        val lost = "a".repeat(64)
        db.agentFileDao().insert(AgentFileEntity(CHAT, 1, P1, lost))
        val row = Row(P1)
        row.await(Bound(lost))
        row.retry()
        row.await(Bound(sha(png(P1))))
        assertEquals(sha(png(P1)), binding(P1))
        assertArrayEquals(png(P1), store.read(sha(png(P1))))
    }

    @Test
    fun aMissingRouteChecksTheAddOnAgain() = runBlocking {
        onFile = { status(404) }
        val first = Row(P1)
        first.await(Failed)
        withTimeout(10_000) { requests.first { it.count { r -> r == "ping" } == 2 } }
        settle()
        assertEquals(Failed, first.shows) // the add-on is still there: the picture alone failed
        assertEquals(1, asked(P1))
        onPing = { status(404) }
        val second = Row(P2)
        second.await(Off)
        first.await(Off)
    }

    @Test
    fun aFailedCheckShowsFailedAndRetryChecksAgain() = runBlocking {
        onPing = { status(500) }
        val row = Row(P1)
        row.await(Failed)
        assertEquals(listOf("ping"), requests.value)
        onPing = { ready() }
        row.retry()
        row.await(Bound(sha(png(P1))))
    }

    @Test
    fun aRowThatLeftAsksForNothingAndStoresNothing() = runBlocking {
        held = setOf(P1, P2)
        val first = Row(P1)
        val second = Row(P2)
        arrived(P1, P2)
        val waiting = Row(P3)
        waiting.await(Loading)
        settle()
        waiting.leave() // while it waited for one of the two places
        first.leave() // while its request was out
        answers.countDown()
        second.await(Bound(sha(png(P2))))
        settle()
        assertNull(binding(P1))
        assertNull(store.file(sha(png(P1))))
        assertEquals(0, asked(P3))
        held = emptySet()
        Row(P1).await(Bound(sha(png(P1))))
    }

    @Test
    fun anOldStatusIsCheckedAgain() = runBlocking {
        Row(P1).await(Bound(sha(png(P1))))
        assertTrue(files.readyNow())
        files.checkIfStale()
        clock.addAndGet(600_000)
        assertFalse(files.readyNow())
        assertEquals(1, pings())
        Row(P2).await(Bound(sha(png(P2))))
        assertEquals(2, pings())
        assertTrue(files.readyNow())
    }

    @Test
    fun aClosedConnectionStoresNothing() = runBlocking {
        held = setOf(P1)
        Row(P1)
        arrived(P1)
        open.set(false)
        answers.countDown()
        withTimeout(10_000) { refused.await() }
        settle()
        assertNull(binding(P1))
        assertNull(store.file(sha(png(P1))))
        assertFalse(files.readyNow())
        files.check()
        settle()
        assertEquals(1, pings())
    }

    @Test
    fun nothingIsAskedForWhatCannotBeShown() = runBlocking {
        onPing = { ready(types = "\"png\"") }
        Row(P1, replyKey = "live").await(Off)
        Row("/srv/out/report.pdf").await(Off)
        Row("/srv/out/moving.gif").await(Off) // the add-on does not offer it
        settle()
        assertEquals(listOf("ping"), requests.value)
    }
}
