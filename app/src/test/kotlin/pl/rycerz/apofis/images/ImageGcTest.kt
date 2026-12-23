package pl.rycerz.apofis.images

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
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
import pl.rycerz.apofis.CACHE_PREFS
import pl.rycerz.apofis.SWITCH_MARKER
import pl.rycerz.apofis.db.AgentFileEntity
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.ImageBindingEntity
import pl.rycerz.apofis.db.PendingSendEntity
import pl.rycerz.apofis.db.SessionEntity
import pl.rycerz.apofis.settings.CredentialStore
import pl.rycerz.apofis.settings.Credentials

private const val MINUTE = 60_000L

private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

/** The one image collection, the purge of a server switch and what keeps a file. */
@RunWith(RobolectricTestRunner::class)
class ImageGcTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val server = MockWebServer()
    private val routes = ConcurrentHashMap<String, Pair<Int, String>>() // "METHOD /path" to code and body
    private val requests = CopyOnWriteArrayList<Pair<String, String>>() // "METHOD /path" and body, as served
    private lateinit var a: Credentials
    private lateinit var c: AppContainer

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val target = "${request.method} ${request.target.substringBefore('?')}"
                requests += target to (request.body?.utf8() ?: "")
                val (code, body) = routes[target] ?: (500 to "")
                return MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json").build()
            }
        }
        server.start()
        a = Credentials(server.url("/").toString(), "key-a")
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        c = container()
        wait { c.connect(a) }
    }

    @After
    fun tearDown() {
        db.close()
        server.close()
    }

    private fun <T> wait(block: suspend () -> T): T = runBlocking { withTimeout(10_000) { block() } }

    /** A container over the same database and files: a new process. */
    private fun container() = AppContainer(app, CredentialStore(app) { key }) { db }.also { wait { it.startup.join() } }

    private val dir get() = File(app.filesDir, "images")

    /** An image file [ageMs] old; returns its digest. */
    private fun file(seed: Int, ageMs: Long = 11 * MINUTE): String {
        val bytes = byteArrayOf(seed.toByte(), 7)
        val d = sha(bytes)
        dir.mkdirs()
        File(dir, "$d.jpg").apply { writeBytes(bytes) }.setLastModified(System.currentTimeMillis() - ageMs)
        return d
    }

    private fun exists(d: String) = c.imageStore.file(d) != null

    private fun session(key: String) = wait {
        db.sessionDao().upsert(
            SessionEntity(
                key = key, currentId = key, lineageIds = "", title = "t", pinned = false, archived = false, startedAt = 1.0,
                lastActiveAt = 2.0, messageCount = 0, preview = null, stale = false, existsOnServer = true,
            ),
        )
    }

    private fun bind(key: String, id: Long, vararg digests: String) =
        wait { db.imageBindingDao().upsert(ImageBindingEntity(key, id, digests.joinToString(","))) }

    private fun pending(key: String, idem: String, state: String, vararg images: String, runId: String? = null) = wait {
        db.pendingSendDao().upsert(PendingSendEntity(idem, key, "cap", "{}", 1_000L, state, runId, null, images = images.joinToString(",")))
    }

    private fun deleteAnswers(id: String) {
        routes["DELETE /api/sessions/$id"] = 200 to """{"object":"hermes.session.deleted","id":"$id","deleted":true}"""
    }

    /**
     * Deletes [key] and waits until the collection that Delete started has finished, without running one itself: the
     * pass signals from inside the store's lock, so taking the lock afterwards waits for that pass to end.
     */
    private fun deleteAndAwaitItsCollection(key: String) {
        val started = CompletableDeferred<Unit>()
        c.beforeImageRows = { c.beforeImageRows = {}; started.complete(Unit) }
        wait { c.connected()!!.repo.delete(key) }
        wait { started.await() } // fails on the watchdog when the Delete starts no collection
        wait { c.imageStore.lock.withLock { } }
    }

    private fun readyDraft(key: String, d: String) = c.composer.setImage(c.composer.addImages(key, 1).single(), d)

    @Test
    fun collectionKeepsWhatAChatNamesAndRemovesTheRest() {
        session("apofis-s")
        val queued = file(1)
        val bound = file(2)
        val agents = file(3)
        val loose = file(4)
        pending("apofis-s", "k", "queued", queued)
        bind("apofis-s", 1, bound)
        agentFile("apofis-s", 2, agents)
        wait { c.collectImages() }
        assertTrue(exists(queued) && exists(bound) && exists(agents))
        assertFalse(exists(loose))
    }

    @Test
    fun aDeletedChatsPicturesGoUnlessAnotherChatUsesThem() {
        session("apofis-x")
        session("apofis-y")
        val own = file(1)
        val agents = file(2)
        val shared = file(3)
        bind("apofis-x", 1, own, shared)
        agentFile("apofis-x", 2, agents)
        bind("apofis-y", 1, shared)
        deleteAnswers("apofis-x")
        deleteAndAwaitItsCollection("apofis-x")
        assertFalse(exists(own) || exists(agents))
        assertTrue(exists(shared))
    }

    @Test
    fun gcKeepsUnsentImages() {
        val d = file(1)
        c.composer.edit("apofis-s", "cap", c.composer.current("apofis-s").revision)
        readyDraft("apofis-s", d)
        wait { c.composer.sendWithImages("apofis-s") { _, _ -> throw IllegalStateException("not stored") }!!.join() }
        wait { c.collectImages() }
        assertTrue(exists(d))
        c.composer.discard("apofis-s", c.composer.current("apofis-s").unsent!!.id)
        wait { c.collectImages() }
        assertFalse(exists(d))
    }

    @Test
    fun gcDuringSendStoreKeepsImage() {
        session("apofis-s")
        val d = file(1) // an eleven minute old draft photo
        c.composer.edit("apofis-s", "look", c.composer.current("apofis-s").revision)
        readyDraft("apofis-s", d)
        val repo = c.connected()!!.repo
        c.beforeImageRows = {
            c.beforeImageRows = {}
            c.composer.sendWithImages("apofis-s") { t, i -> repo.send("apofis-s", t, i, onStored = { stored() }) }!!.join()
            assertEquals(emptyList<Any>(), c.composer.current("apofis-s").images) // the draft emptied after the row was stored
        }
        wait { c.collectImages() }
        assertEquals(listOf(d), wait { db.pendingSendDao().allImages() })
        assertTrue(exists(d))
    }

    @Test
    fun aReconnectToTheSameServerKeepsDraftPictures() {
        val drafted = file(1)
        val young = file(2, ageMs = MINUTE)
        val old = file(3)
        readyDraft("apofis-s", drafted)
        wait { c.connect(a.copy(apiKey = "key-2")) }
        assertTrue(exists(drafted))
        assertTrue(exists(young))
        assertFalse(exists(old)) // the collection after the switch ran
        assertEquals(listOf(drafted), c.composer.current("apofis-s").images.map { it.digest })
    }

    @Test
    fun interruptedSwitchPurgedAtNextConnect() {
        val d = file(1, ageMs = 0)
        // What a death right after the switch's first step leaves: the owner removed, the mark still set.
        assertTrue(app.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE).edit().remove("cache_base_url").putBoolean(SWITCH_MARKER, true).commit())
        c = container()
        assertNull(c.connected())
        assertTrue(exists(d)) // nothing is purged before a connect
        wait { c.connect(a) } // the same server again: the owner is unknown, so the cache goes
        assertFalse(exists(d))
    }

    @Test
    fun aServerSwitchRemovesEveryPicture() {
        val young = file(1, ageMs = 0)
        val future = file(2, ageMs = -60 * MINUTE) // dated an hour ahead
        wait { c.collectImages() }
        assertTrue(exists(young))
        assertTrue(exists(future))
        val drafted = file(3, ageMs = 0) // made after the ordinary collection: only the URL switch can remove it
        readyDraft("apofis-s", drafted)
        wait { c.connect(Credentials("https://b.example/", "key-b")) }
        assertFalse(exists(drafted)) // a URL switch purges even what a ready draft references
        assertEquals(emptySet<String>(), c.composer.keys)
        assertFalse(exists(young))
        assertFalse(exists(future))
        assertEquals(emptyList<String>(), dir.list().orEmpty().toList())
    }

    @Test
    fun picturesReachTheRunInPickOrder() {
        session("apofis-s")
        routes["POST /v1/runs"] = 202 to """{"run_id":"run_1","status":"started","replayed":false}"""
        val first = byteArrayOf(1, 2, 3)
        val second = byteArrayOf(4, 5, 6)
        c.convertImage = { Encoded.Ok(if (it.lastPathSegment == "1") first else second) }
        val conn = c.connected()!!
        wait { conn.attachImages("apofis-s", listOf(Uri.parse("content://picker/1"), Uri.parse("content://picker/2")))!!.join() }
        c.composer.edit("apofis-s", "two", c.composer.current("apofis-s").revision)
        wait { c.composer.sendWithImages("apofis-s") { t, i -> conn.repo.send("apofis-s", t, i, onStored = { stored() }) }!!.join() }
        val runs = requests.filter { it.first == "POST /v1/runs" }
        assertEquals(1, runs.size)
        val body = runs.single().second
        val a = body.indexOf(Base64.getEncoder().encodeToString(first))
        val b = body.indexOf(Base64.getEncoder().encodeToString(second))
        assertTrue("both pictures in the body", a >= 0 && b >= 0)
        assertTrue("in pick order", a < b)
    }

    @Test
    fun restartCollectsDraftOnlyFilesAndDecodeTemps() {
        session("apofis-s")
        val drafted = file(1)
        val queued = file(2)
        readyDraft("apofis-s", drafted)
        pending("apofis-s", "k", "failed", queued)
        val temp = File(app.cacheDir, "decode-x.tmp").apply { writeBytes(byteArrayOf(1)) }
        wait { c.collectImages() }
        assertTrue(exists(drafted)) // the draft still names it

        c = container() // a process death: the draft is lost, the pending row is not
        assertFalse(exists(drafted))
        assertTrue(exists(queued))
        assertFalse(temp.exists())
    }

    private fun agentFile(key: String, id: Long, digest: String) =
        wait { db.agentFileDao().insert(AgentFileEntity(key, id, "/srv/out/chart.png", digest)) }
}
