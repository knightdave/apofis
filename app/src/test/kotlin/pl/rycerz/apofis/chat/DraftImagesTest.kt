package pl.rycerz.apofis.chat

import android.app.Application
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import java.io.File
import java.security.MessageDigest
import java.util.Collections
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import pl.rycerz.apofis.AppContainer
import pl.rycerz.apofis.api.HermesApi
import pl.rycerz.apofis.db.ActiveRunEntity
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.SessionEntity
import pl.rycerz.apofis.images.Encoded
import pl.rycerz.apofis.images.ImageFailure
import pl.rycerz.apofis.settings.CredentialStore
import pl.rycerz.apofis.settings.Credentials
import pl.rycerz.apofis.sync.ChatRepository
import pl.rycerz.apofis.sync.RunStarter
import pl.rycerz.apofis.sync.SendQueue

private const val K = "apofis-a"
private val A = Credentials("https://a.example/", "key-a")

private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

private val D1 = sha(byteArrayOf(1))

/** Draft photos in the composer, their send through the repository and their conversion on the connection. */
@RunWith(RobolectricTestRunner::class)
class DraftImagesTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val composer = Composer(scope)
    private val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
    private val server = MockWebServer()
    private val routes = HashMap<String, String>()

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = routes[request.target.substringBefore('?')]
                ?.let { MockResponse.Builder().body(it).addHeader("Content-Type", "application/json").build() }
                ?: MockResponse.Builder().code(500).build()
        }
        server.start()
    }

    @After
    fun tearDown() {
        scope.cancel()
        db.close()
        server.close()
    }

    private fun <T> wait(block: suspend () -> T): T = runBlocking { withTimeout(10_000) { block() } }

    private fun type(key: String, text: String) = composer.edit(key, text, composer.current(key).revision)

    /** Photos added and set ready with [digests], in order. */
    private fun ready(key: String, vararg digests: String) =
        composer.addImages(key, digests.size).also { ids -> ids.zip(digests).forEach { (id, d) -> composer.setImage(id, d) } }

    private fun repo(imageSize: (String) -> Long? = { 100L }): ChatRepository {
        val api = HermesApi(server.url("/").toString(), "secret-key")
        val queue = SendQueue(api, db, RunStarter { _, _ -> }, { 1_000L }, imageSize = imageSize)
        return ChatRepository(api, db, { 1_000L }, queue)
    }

    private fun addSession(key: String = K) = wait {
        db.sessionDao().upsert(
            SessionEntity(
                key = key, currentId = key, lineageIds = "", title = null, pinned = false, archived = false, startedAt = 1.0,
                lastActiveAt = null, messageCount = 0, preview = null, stale = false, existsOnServer = true,
            ),
        )
    }

    /** Sends through [repo] the way the view model will; returns null when nothing started. */
    private fun sendVia(repo: ChatRepository) = composer.sendWithImages(K) { text, images -> repo.send(K, text, images, onStored = { stored() }) }

    private fun container(): AppContainer {
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        return AppContainer(app, CredentialStore(app) { key }) { db }.also { wait { it.startup.join() } }
    }

    private fun uri(i: Int) = Uri.parse("content://picker/$i")

    private fun bytesOf(uri: Uri) = byteArrayOf(uri.lastPathSegment!!.toInt().toByte())

    private fun imagesDir() = File(app.filesDir, "images")

    @Test
    fun aPickIsCutToTen() {
        val c = container()
        wait { c.connect(A) }
        val converted = Collections.synchronizedList(mutableListOf<Uri>())
        c.convertImage = { converted += it; Encoded.Ok(bytesOf(it)) }
        wait { c.connected()!!.attachImages(K, (1..12).map(::uri))!!.join() }
        assertEquals((1..10).map(::uri), converted)
        assertEquals((1..10).map { sha(byteArrayOf(it.toByte())) }, c.composer.current(K).images.map { it.digest })
        assertEquals(ComposerNote(NoteKind.IMAGES_LIMIT), c.composer.current(K).note)
    }

    @Test
    fun oversizedSendRefusedDraftKept() {
        addSession()
        val repo = repo(imageSize = { 9_500_000L }) // expanded, over the wire budget
        type(K, "cap")
        ready(K, D1)
        wait { sendVia(repo)!!.join() }
        val s = composer.current(K)
        assertEquals("cap", s.draft)
        assertEquals(listOf(D1), s.images.map { it.digest })
        assertFalse(s.sending)
        assertNull(s.unsent)
        assertEquals(ComposerNote(NoteKind.IMAGES_TOO_LARGE), s.note)
        assertTrue(wait { db.pendingSendDao().allImages() }.isEmpty())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun imageSendQueuesDuringRun() {
        addSession()
        wait { db.activeRunDao().upsert(ActiveRunEntity("run_1", K, null, "running", 1L)) }
        type(K, "look")
        ready(K, D1)
        wait { sendVia(repo())!!.join() }
        val row = wait { db.pendingSendDao().rows(K) }.single()
        assertEquals("queued", row.state) // never a steer of the running reply
        assertEquals(D1, row.images)
        assertEquals(0, server.requestCount)
        assertEquals(emptyList<DraftImage>(), composer.current(K).images)
    }

    @Test
    fun hintTitleStoredAsUntitled() {
        fun session(id: String, title: String) = // the preview is the head of the first message, so it starts like the title
            """{"id":"$id","source":"api_server","title":"$title","pinned":false,"archived":false,"hidden":false,""" +
                """"started_at":1.0,"last_active":2.0,"message_count":1,"preview":"$title","_lineage_ids":[]}"""
        routes["/api/sessions"] = """{"object":"list","data":[""" +
            session("apofis-img", "[Image attached at: /home/h/.hermes/cache/native-inputs/api_${D1.take(32)}.jpg]") + "," +
            session("apofis-txt", "Hello [Image attached") + """],"has_more":false}"""
        wait { repo().refreshSessions() }
        assertNull(wait { db.sessionDao().get("apofis-img") }!!.title)
        assertEquals("Hello [Image attached", wait { db.sessionDao().get("apofis-txt") }!!.title)
    }

    @Test
    fun keyChangeAtSameServerFailsProcessingImage() {
        val c = container()
        wait { c.connect(A) }
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        c.convertImage = { entered.complete(Unit); gate.await(); Encoded.Ok(bytesOf(it)) }
        c.composer.edit(K, "caption", c.composer.current(K).revision)
        val job = c.connected()!!.attachImages(K, listOf(uri(1)))!!
        wait { entered.await() }
        assertNull(c.composer.sendWithImages(K) { _, _ -> error("processing") })

        wait { c.connect(A.copy(apiKey = "key-2")) }
        wait { job.join() }
        val s = c.composer.current(K)
        assertEquals("caption", s.draft) // the draft is kept at the same server
        assertTrue(s.images.single().failed)
        assertEquals(ComposerNote(NoteKind.IMAGE_FAILED), s.note)
        gate.complete(Unit)
        val stores = mutableListOf<List<String>>()
        wait { c.composer.sendWithImages(K) { _, i -> stores += i }!!.join() } // Send works again
        assertEquals(listOf(emptyList<String>()), stores)
        assertEquals(emptyList<String>(), imagesDir().list().orEmpty().toList())
    }

    @Test
    fun nothingOfTheOldServerReachesTheNewOne() {
        val c = container()
        wait { c.connect(A) }
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        // A decoder that does not return on cancellation until its gate opens.
        c.convertImage = { entered.complete(Unit); withContext(NonCancellable) { gate.await() }; Encoded.Ok(bytesOf(it)) }
        c.composer.edit(K, "draft", c.composer.current(K).revision)
        val old = c.connected()!!
        val job = old.attachImages(K, listOf(uri(1)))!!
        wait { entered.await() }

        wait { c.connect(Credentials("https://b.example/", "key-b")) } // completes with the decoder still held
        gate.complete(Unit)
        wait { job.join() }
        assertNull(old.attachImages(K, listOf(uri(2))))
        assertEquals("", c.composer.current(K).draft)
        assertEquals(emptyList<DraftImage>(), c.composer.current(K).images)
        assertEquals(emptyList<String>(), imagesDir().list().orEmpty().toList())
    }

    @Test
    fun pickOfThreeFailuresContinue() {
        val c = container()
        wait { c.connect(A) }
        val calls = Collections.synchronizedList(mutableListOf<Uri>())
        c.convertImage = {
            calls += it
            when (it) {
                uri(1) -> Encoded.Failed(ImageFailure.UNREADABLE)
                uri(2) -> throw IllegalStateException("decoder fault")
                else -> Encoded.Ok(bytesOf(it))
            }
        }
        wait { c.connected()!!.attachImages(K, listOf(uri(1), uri(2), uri(3)))!!.join() }
        val s = c.composer.current(K)
        assertEquals(listOf(true, true, false), s.images.map { it.failed })
        assertEquals(sha(byteArrayOf(3)), s.images[2].digest)
        assertEquals(ComposerNote(NoteKind.IMAGE_FAILED), s.note)
        assertEquals(listOf(uri(1), uri(2), uri(3)), calls)
    }
}
