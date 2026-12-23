package pl.rycerz.apofis.share

import android.app.Application
import android.content.ClipData
import android.content.Intent
import android.content.pm.ProviderInfo
import android.content.res.AssetFileDescriptor
import android.graphics.Bitmap
import android.net.Uri
import android.os.BadParcelableException
import android.os.ParcelFileDescriptor
import android.os.Parcelable
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Random
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.apofis.AppContainer
import pl.rycerz.apofis.chat.NoteKind
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.images.RouteProvider
import pl.rycerz.apofis.settings.CredentialStore

private const val OTHER = "com.other.files"
private const val OWN = "pl.rycerz.apofis.files"

/** What an incoming intent may be and what reading it does, and the container's one slot for it. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37])
class ShareIntakeTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    @Before
    fun setUp() {
        RouteProvider.routes.clear()
        RouteProvider.opens.clear()
        register(OTHER, "com.other")
        register(OWN, app.packageName)
    }

    private fun register(authority: String, pkg: String) {
        val info = ProviderInfo().apply {
            this.authority = authority
            packageName = pkg
            name = RouteProvider::class.java.name
            exported = true
        }
        Robolectric.buildContentProvider(RouteProvider::class.java).create(info)
        shadowOf(app.packageManager).addOrUpdateProvider(info)
    }

    private fun uri(path: String, authority: String = OTHER): Uri = Uri.parse("content://$authority/$path")
    private fun opens(path: String) = RouteProvider.opens[path]?.get() ?: 0

    /** Noise, so its JPEG size grows with its area. */
    private fun noise(side: Int, seed: Long = 1): ByteArray {
        val r = Random(seed)
        val bitmap = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(IntArray(side * side) { 0xFF000000.toInt() or r.nextInt(0x1000000) }, 0, side, 0, 0, side, side)
        return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    private fun serve(path: String, bytes: ByteArray) {
        RouteProvider.routes[path] = {
            val file = File.createTempFile("source", ".bin", app.filesDir).apply { writeBytes(bytes) }
            AssetFileDescriptor(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), 0, AssetFileDescriptor.UNKNOWN_LENGTH)
        }
    }

    private fun clip(uris: List<Uri>): ClipData? =
        uris.firstOrNull()?.let { first -> ClipData.newRawUri("", first).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } } }

    /** A SEND of one image, its stream also in the ClipData (as the platform puts it) and granted. */
    private fun sendImage(u: Uri, type: String = "image/png", grant: Boolean = true, clipped: List<Uri> = listOf(u)) =
        Intent(Intent.ACTION_SEND).setType(type).putExtra(Intent.EXTRA_STREAM, u).also { i ->
            i.clipData = clip(clipped)
            if (grant) i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

    private fun sendImages(us: List<Uri>, type: String = "image/*", grant: Boolean = true, clipped: List<Uri> = us) =
        Intent(Intent.ACTION_SEND_MULTIPLE).setType(type).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList<Parcelable>(us)).also { i ->
            i.clipData = clip(clipped)
            if (grant) i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

    private fun sendText(text: String) = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)

    private fun read(intent: Intent) = runBlocking { readShare(app, checkNotNull(validateShare(intent)) { "not accepted" }) }

    @Test
    fun onlyTextOrImagesSentToTheAppAreAShare() {
        for ((action, type) in listOf(
            Intent.ACTION_SEND to "*/*", Intent.ACTION_SEND to "video/mp4", Intent.ACTION_SEND to null,
            Intent.ACTION_SEND_MULTIPLE to "text/plain", Intent.ACTION_VIEW to "text/plain", Intent.ACTION_VIEW to "image/png",
        )) {
            val intent = Intent(action).setType(type).putExtra(Intent.EXTRA_TEXT, "caption").putExtra(Intent.EXTRA_STREAM, uri("a"))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            intent.clipData = clip(listOf(uri("a")))
            assertNull("$action $type", validateShare(intent))
        }
    }

    @Test
    fun nothingButTheTextAndTheStreamIsTaken() {
        val text = sendText("hello").putExtra(Intent.EXTRA_STREAM, uri("a")).putExtra(Intent.EXTRA_SUBJECT, "subject")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        text.clipData = clip(listOf(uri("a")))
        assertEquals(ShareIntent.Text("hello"), validateShare(text))
        val image = sendImage(uri("a"), clipped = listOf(uri("a"), uri("b"))).putExtra("android.intent.extra.REFERRER_STREAM", uri("b"))
        assertEquals(ShareIntent.Images(listOf(uri("a")), 0, ""), validateShare(image))
    }

    @Test
    fun onlyAnImageWithItsReadGrantIsOpened() {
        serve("a", noise(16))
        serve("b", noise(16, seed = 2))
        val share = read(sendImages(listOf(uri("a"), uri("b")), clipped = listOf(uri("a"))).putExtra(Intent.EXTRA_TEXT, "two"))
        assertEquals(1, share.images.size)
        assertEquals("two", share.text)
        assertEquals(setOf(NoteKind.SHARE_IMAGES_FAILED), share.notes)
        assertTrue(read(sendImage(uri("b"), grant = false)).images.isEmpty())
        assertEquals(0, opens("b"))
    }

    /** Another app cannot make this app attach one of its own files. */
    @Test
    fun ownAndPlainFilesAreRefused() {
        serve("mine", noise(16))
        val file = File(app.filesDir, "photo.png").apply { writeBytes(noise(16)) }
        for (u in listOf(uri("mine", OWN), Uri.fromFile(file))) {
            val share = read(sendImage(u))
            assertTrue("$u", share.images.isEmpty())
            assertEquals(setOf(NoteKind.SHARE_IMAGES_FAILED), share.notes)
        }
        assertEquals(0, opens("mine"))
    }

    @Test
    fun anUnreadableImageIsSaidAndTheOthersAreKept() {
        RouteProvider.routes["revoked"] = { throw SecurityException("grant revoked") }
        serve("ok", noise(16))
        val share = read(sendImages(listOf(uri("revoked"), uri("ok"))))
        assertEquals(1, share.images.size)
        assertEquals(setOf(NoteKind.SHARE_IMAGES_FAILED), share.notes)
    }

    @Test
    fun atMostTenImagesAreTaken() {
        val png = noise(8)
        val uris = (0 until 11).map { uri("u$it").also { u -> serve(u.lastPathSegment!!, png) } }
        val share = read(sendImages(uris))
        assertEquals(10, share.images.size)
        assertEquals(setOf(NoteKind.SHARE_TOO_MANY), share.notes)
        assertEquals(0, opens("u10"))
    }

    @Test
    fun longTextIsCutAtACharacterBoundary() {
        val cut = read(sendText("a".repeat(99_999) + "\uD83D\uDE00" + "tail"))
        assertEquals("a".repeat(99_999), cut.text)
        assertEquals(setOf(NoteKind.SHARE_TEXT_CUT), cut.notes)
        assertEquals(emptySet<NoteKind>(), read(sendText("b".repeat(100_000))).notes)
    }

    /** Extras of the wrong type, or that the platform cannot unpack, are no share and throw nothing. */
    @Test
    fun malformedExtrasAreIgnored() {
        val broken = object : Intent(ACTION_SEND) {
            override fun getCharSequenceExtra(name: String?): CharSequence? = throw BadParcelableException("bad")
        }
        assertNull(validateShare(broken.setType("text/plain")))
        assertNull(validateShare(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, 42)))
        val wrongStream = Intent(Intent.ACTION_SEND).setType("image/png").putExtra(Intent.EXTRA_STREAM, "content://$OTHER/a")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        wrongStream.clipData = clip(listOf(uri("a")))
        assertNull(validateShare(wrongStream))
    }

    @Test
    fun theNewestShareWins() = runBlocking<Unit> {
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val db = lazy { Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build() }
        val c = AppContainer(app, CredentialStore(app) { key }) { db.value }
        try {
            val read = CompletableDeferred<Unit>() // the second read ends only once the empty slot was seen
            c.readSharedItems = {
                val text = (it as ShareIntent.Text).text
                if (text == "second") read.await()
                Share(text, emptyList(), emptySet())
            }
            suspend fun shown() = withTimeout(10_000) { c.pendingShare.first { it != null } }!!
            c.offerShare(ShareIntent.Text("first"))
            val first = shown()
            c.offerShare(ShareIntent.Text("second"))
            assertNull(c.pendingShare.value) // the older sheet closes at once
            read.complete(Unit)
            val second = shown()
            assertEquals("second", second.text)
            c.cancelShare(first) // a Cancel of the older sheet drops nothing it did not show
            assertEquals(second, c.pendingShare.value)
            c.cancelShare(second)
            assertNull(c.pendingShare.value)
        } finally {
            c.scope.coroutineContext.job.cancelAndJoin()
            if (db.isInitialized()) db.value.close()
        }
    }
}
