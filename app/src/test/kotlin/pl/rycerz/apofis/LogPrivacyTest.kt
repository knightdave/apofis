package pl.rycerz.apofis

import android.app.Application
import android.content.pm.ProviderInfo
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLog
import pl.rycerz.apofis.api.HermesApi
import pl.rycerz.apofis.chat.NoteKind
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.SessionEntity
import pl.rycerz.apofis.images.Encoded
import pl.rycerz.apofis.images.ImageInput
import pl.rycerz.apofis.images.ImageStore
import pl.rycerz.apofis.images.RouteProvider
import pl.rycerz.apofis.images.toUploadJpeg
import pl.rycerz.apofis.media.AgentFiles
import pl.rycerz.apofis.media.AttachmentState
import pl.rycerz.apofis.run.RunFollower
import pl.rycerz.apofis.share.ShareIntent
import pl.rycerz.apofis.share.readShare
import pl.rycerz.apofis.sync.ChatRepository
import pl.rycerz.apofis.sync.SendQueue

// Every canary holds "cnry", so one search also catches a canary cut short or joined with other text.
private const val TEXT = "cnry-text-5d1"
private const val CAPTION = "cnry-caption-8a2"
private const val MODEL = "cnry-model-3c7"
private const val TITLE = "cnry-title-2f4"
private const val SID = "apofis-cnry-sid-4e9"
private const val AUTHORITY = "cnry.authority-7e3"
private const val PATH = "cnry-path-1a8"
private const val URI = "content://$AUTHORITY/$PATH"
private const val FILE = "cnry-file-9d5.jpg"
private const val SERVER_CODE = "cnry_server_0c3" // a code the client keeps ([a-z0-9_]{1,64})
private const val SERVER_TEXT = "cnry-server-msg-0c3" // free text in the server's error answers
private const val KEY = "cnry-key-7b1"
private const val PICTURE = "/srv/cnry-picture-2b6/chart.png" // a picture path the agent named, fetched from the add-on
private const val PING_READY = """{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png","jpeg","gif","webp"]}"""

/** What a user typed or a server sent, the key included, never reaches a log. The push endpoint: PushRegistrarTest. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37])
class LogPrivacyTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var server: MockWebServer
    private lateinit var db: AppDatabase
    private val uncaught = CopyOnWriteArrayList<Throwable>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> uncaught += e })
    private val routes = ConcurrentHashMap<String, (RecordedRequest) -> MockResponse>()
    private val requests = CopyOnWriteArrayList<RecordedRequest>()
    private val jpeg = "cnry-image-bytes".encodeToByteArray()
    private val digest = MessageDigest.getInstance("SHA-256").digest(jpeg).joinToString("") { "%02x".format(it) }

    @Before
    fun setUp() {
        ShadowLog.clear()
        // A content provider whose stream fails to open, with a canary in its exception.
        val info = ProviderInfo().apply {
            authority = AUTHORITY
            packageName = "com.other"
            name = RouteProvider::class.java.name
            exported = true
        }
        Robolectric.buildContentProvider(RouteProvider::class.java).create(info)
        shadowOf(app.packageManager).addOrUpdateProvider(info)
        RouteProvider.routes[PATH] = { throw FileNotFoundException("$PATH $TEXT") }
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                return routes["${request.method} ${request.target.substringBefore('?')}"]?.invoke(request) ?: serverError()
            }
        }
        server.start()
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        runBlocking { withTimeout(60_000) { scope.coroutineContext.job.cancelAndJoin() } }
        db.close()
        server.close()
        RouteProvider.routes.remove(PATH)
    }

    private fun serverError() = MockResponse.Builder().code(500)
        .body("""{"error":{"code":"$SERVER_CODE","message":"$SERVER_TEXT $TEXT"}}""").addHeader("Content-Type", "application/json").build()

    private suspend fun <T> await(what: suspend () -> T): T = withContext(Dispatchers.Default) { withTimeout(10_000) { what() } }

    @Test
    fun canariesNeverLogged() = runBlocking<Unit> {
        val api = HermesApi(server.url("/").toString(), KEY)
        lateinit var follower: RunFollower
        val image = { d: String -> jpeg.takeIf { d == digest } }
        val queue = SendQueue(api, db, { s, r -> follower.onRunStarted(s, r) }, System::currentTimeMillis, readImage = image, imageSize = { d -> image(d)?.size?.toLong() })
        val repo = ChatRepository(api, db, System::currentTimeMillis, queue)
        follower = RunFollower(api, db, repo, scope, delayMs = { delay(minOf(it, 20L)) })
        db.sessionDao().upsert(
            SessionEntity(
                key = SID, currentId = SID, lineageIds = "", title = TITLE, pinned = false, archived = false, startedAt = 1.0,
                lastActiveAt = 1.0, messageCount = 2, preview = TEXT, stale = false, existsOnServer = true, model = MODEL,
            ),
        )

        // A send answered 500, then one whose connection drops; both carry the text, the photo and the stored model.
        val runs = AtomicInteger()
        routes["POST /v1/runs"] = { if (runs.incrementAndGet() == 1) serverError() else MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build() }
        repo.send(SID, TEXT, listOf(digest))
        repo.send(SID, TEXT, listOf(digest))
        queue.drain()
        assertTrue(runs.get() >= 2)
        val body = requests.first { it.target == "/v1/runs" }.body!!.utf8()
        assertTrue(TEXT in body && MODEL in body && SID in body) // the canaries went out

        // Decoding a corrupt file and a URI whose stream fails.
        val corrupt = File(app.cacheDir, FILE).apply { writeText("not an image $TEXT") }
        assertTrue(toUploadJpeg(app, ImageInput.Stored(corrupt)) is Encoded.Failed)
        assertTrue(toUploadJpeg(app, ImageInput.Content(Uri.parse(URI))) is Encoded.Failed)

        // A share whose stream fails to open: its ApofisShare line is written, with the reason only.
        val share = readShare(app, ShareIntent.Images(listOf(Uri.parse(URI)), 0, CAPTION))
        assertTrue("the share text is not the caption", share.text == CAPTION)
        assertTrue(NoteKind.SHARE_IMAGES_FAILED in share.notes)

        // A picture the agent named: the ping says READY and the file route answers 500 with the path in the server's text.
        routes["GET /apofis-media/v1/ping"] = { MockResponse.Builder().code(200).body(PING_READY).addHeader("Content-Type", "application/json").build() }
        routes["POST /apofis-media/v1/file"] = {
            MockResponse.Builder().code(500).body("""{"error":{"code":"$SERVER_CODE","message":"$SERVER_TEXT $PICTURE"}}""").addHeader("Content-Type", "application/json").build()
        }
        val pictures = AgentFiles(api, db, ImageStore(File(app.cacheDir, "agent-pictures"), System::currentTimeMillis), scope)
        await { pictures.forChat(SID).state("r1", PICTURE).first { it == AttachmentState.Failed } }
        assertTrue(requests.any { it.target == "/apofis-media/v1/file" && PICTURE in it.body!!.utf8() }) // the canary went out
        await { while (scope.coroutineContext.job.children.any()) scope.coroutineContext.job.children.toList().joinAll() }

        val logs = ShadowLog.getLogs()
        val logged = logs.joinToString("\n") { "${it.tag} ${it.msg} ${it.throwable?.stackTraceToString()}" } +
            uncaught.joinToString("\n") { it.stackTraceToString() } // the fixture's scope collects what nothing caught
        // A failure names the field, never the value and never the captured text: both hold canaries.
        assertTrue("the capture control is missing: no share line was captured", logs.any { it.tag == "ApofisShare" && it.msg == "image UNREADABLE" })
        val canaries = listOf(
            TEXT to "typed text", CAPTION to "caption", MODEL to "model", TITLE to "title", SID to "chat key",
            URI to "content URI", FILE to "file name", SERVER_CODE to "server error code", SERVER_TEXT to "server text", KEY to "API key",
            PICTURE to "picture path", digest.take(16) to "digest prefix", "cnry" to "canary marker",
        )
        for ((canary, field) in canaries) assertFalse("the $field is in a captured line", canary in logged)
        follower.pauseAll()
    }
}
