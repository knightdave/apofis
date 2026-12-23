package pl.rycerz.apofis.images

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32
import java.util.zip.Deflater
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import pl.rycerz.apofis.images.ImageFailure.NOT_AN_IMAGE
import pl.rycerz.apofis.images.ImageFailure.TOO_LARGE
import pl.rycerz.apofis.images.ImageFailure.UNREADABLE

private const val OTHER = "com.other.files"
private const val OWN_REGISTERED = "pl.rycerz.apofis.files"
private const val OWN_MERGED = "pl.rycerz.apofis.androidx-startup" // WorkManager's merged startup provider

/** A provider of another package; each URI path names a route set by the test. */
class RouteProvider : ContentProvider() {
    companion object {
        val routes = ConcurrentHashMap<String, () -> AssetFileDescriptor?>()
        val opens = ConcurrentHashMap<String, AtomicInteger>()
    }

    override fun openAssetFile(uri: Uri, mode: String, signal: CancellationSignal?): AssetFileDescriptor? {
        val path = uri.lastPathSegment!!
        opens.getOrPut(path) { AtomicInteger() }.incrementAndGet()
        return routes.getValue(path)()
    }

    override fun openAssetFile(uri: Uri, mode: String): AssetFileDescriptor? = openAssetFile(uri, mode, null)
    override fun onCreate() = true
    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37])
class DecodeTest {
    private val ctx: Application = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        RouteProvider.routes.clear()
        RouteProvider.opens.clear()
        register(OTHER, "com.other")
        register(OWN_REGISTERED, ctx.packageName)
    }

    @After
    fun tearDown() = assertEquals("no temp file is left", emptyList<String>(), temps())

    private fun register(authority: String, pkg: String) {
        val info = ProviderInfo().apply {
            this.authority = authority
            packageName = pkg
            name = RouteProvider::class.java.name
            exported = true
        }
        Robolectric.buildContentProvider(RouteProvider::class.java).create(info)
        shadowOf(ctx.packageManager).addOrUpdateProvider(info)
    }

    private fun temps() = ctx.cacheDir.list()!!.filter { it.startsWith("decode-") && it.endsWith(".tmp") }.sorted()
    private fun uri(path: String, authority: String = OTHER) = Uri.parse("content://$authority/$path")
    private fun opens(path: String) = RouteProvider.opens[path]?.get() ?: 0
    private fun route(path: String, open: () -> AssetFileDescriptor?) { RouteProvider.routes[path] = open }

    private fun fileAfd(bytes: ByteArray, declared: Long = AssetFileDescriptor.UNKNOWN_LENGTH): AssetFileDescriptor {
        val file = File.createTempFile("source", ".bin", ctx.filesDir).apply { writeBytes(bytes) }
        return AssetFileDescriptor(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), 0, declared)
    }

    private suspend fun decode(input: ImageInput, limits: DecodeLimits = DecodeLimits()) =
        decodeBounded(ctx, input, ImageLimits.VIEW_SIDE, true, limits, ImageDecoder::decodeBitmap)

    private suspend fun reason(input: ImageInput, limits: DecodeLimits = DecodeLimits()) = (decode(input, limits) as? Decoded.Failed)?.reason

    private suspend fun upload(input: ImageInput) = (toUploadJpeg(ctx, input) as Encoded.Ok).jpeg

    // Fixtures, all built here; each builder checks what it claims, once.

    private fun bounds(bytes: ByteArray) = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        .also { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, it) }.let { it.outWidth to it.outHeight }

    private fun png(w: Int, h: Int, color: Int = Color.RED, config: Bitmap.Config = Bitmap.Config.ARGB_8888): ByteArray {
        val bitmap = Bitmap.createBitmap(w, h, config).apply { eraseColor(color) }
        return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
            .also { assertEquals(w to h, bounds(it)) }
    }

    private fun jpeg(w: Int, h: Int, color: Int = Color.GREEN): ByteArray {
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
            .also { assertEquals(w to h, bounds(it)) }
    }

    /** A real PNG header with the given size and a few compressed bytes: what a decompression bomb looks like at first. */
    private fun pngHeader(w: Int, h: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        fun chunk(type: String, data: ByteArray) = DataOutputStream(out).run {
            val body = type.toByteArray() + data
            writeInt(data.size)
            write(body)
            writeInt(CRC32().apply { update(body) }.value.toInt())
        }
        chunk("IHDR", ByteBuffer.allocate(13).putInt(w).putInt(h).put(8).put(2).put(0).put(0).put(0).array())
        val deflater = Deflater().apply { setInput(ByteArray(4096)); finish() }
        val idat = ByteArray(1024).let { it.copyOf(deflater.deflate(it)) }
        chunk("IDAT", idat)
        chunk("IEND", ByteArray(0))
        return out.toByteArray().also {
            assertTrue(it.size < 1024)
            assertEquals(w to h, bounds(it))
        }
    }

    /** True when a marker segment before the scan data is APP1 "Exif". */
    private fun hasExif(jpeg: ByteArray): Boolean {
        var i = 2
        while (i + 8 <= jpeg.size && jpeg[i] == 0xff.toByte()) {
            val marker = jpeg[i + 1].toInt() and 0xff
            if (marker == 0xda) return false
            if (marker == 0xe1 && String(jpeg, i + 4, 4, Charsets.US_ASCII) == "Exif") return true
            i += 2 + (((jpeg[i + 2].toInt() and 0xff) shl 8) or (jpeg[i + 3].toInt() and 0xff))
        }
        return false
    }

    /** A JPEG with an EXIF APP1 segment holding only the orientation tag; BitmapFactory ignores the tag. */
    private fun exifJpeg(w: Int, h: Int, orientation: Int): ByteArray {
        val plain = jpeg(w, h)
        val tiff = byteArrayOf(0x4d, 0x4d, 0, 0x2a, 0, 0, 0, 8, 0, 1, 0x01, 0x12, 0, 3, 0, 0, 0, 1, 0, orientation.toByte(), 0, 0, 0, 0, 0, 0)
        val payload = "Exif".toByteArray() + byteArrayOf(0, 0) + tiff
        val len = payload.size + 2
        return (byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xe1.toByte(), (len shr 8).toByte(), len.toByte()) +
            payload + plain.copyOfRange(2, plain.size)).also {
            assertTrue(hasExif(it))
            assertEquals(w to h, bounds(it))
        }
    }

    @Test
    fun aPhotoIsSentTurnedTheRightWayAndWithoutExif() = runBlocking {
        val jpeg = upload(ImageInput.Bytes(exifJpeg(4, 2, orientation = 6)))
        assertFalse(hasExif(jpeg)) // the location goes with it
        assertEquals(2 to 4, bounds(jpeg)) // the rotation is in the pixels
    }

    @Test
    fun aBigPictureIsMadeSmallAndASmallOneIsNotUpscaled() = runBlocking {
        assertEquals(1568 to 1176, bounds(upload(ImageInput.Bytes(png(4000, 3000, Color.GRAY, Bitmap.Config.RGB_565)))))
        assertEquals(100 to 50, bounds(upload(ImageInput.Bytes(png(100, 50)))))
    }

    @Test
    fun transparencyBecomesWhite() = runBlocking {
        val jpeg = upload(ImageInput.Bytes(png(20, 10, Color.TRANSPARENT)))
        val pixel = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size).getPixel(10, 5)
        for (channel in listOf(Color.red(pixel), Color.green(pixel), Color.blue(pixel))) assertTrue("pixel ${Integer.toHexString(pixel)}", channel >= 250)
    }

    @Test
    fun ownAndPlainFilesAreNeverRead() = runBlocking {
        route("x") { fileAfd(png(4, 4)) }
        val file = File(ctx.filesDir, "photo.png").apply { writeBytes(png(4, 4)) }
        for (u in listOf(uri("x", OWN_MERGED), uri("x", OWN_REGISTERED), Uri.fromFile(file), Uri.parse("content://0%40$OTHER/x"))) {
            assertEquals("$u", NOT_AN_IMAGE, reason(ImageInput.Content(u)))
        }
        assertEquals(0, opens("x"))
    }

    @Test
    fun aSourceThatCannotBeReadIsUnreadable() = runBlocking {
        route("denied") { throw SecurityException("no grant") }
        route("gone") { null }
        route("cut") { fileAfd(png(64, 64).let { it.copyOf(it.size / 2) }) }
        for (path in listOf("denied", "gone", "cut")) assertEquals(path, UNREADABLE, reason(ImageInput.Content(uri(path))))
    }

    @Test
    fun anythingElseIsNotAnImage() = runBlocking {
        assertEquals(NOT_AN_IMAGE, reason(ImageInput.Bytes("<html>hello</html>".toByteArray())))
        route("empty") { fileAfd(ByteArray(0)) }
        assertEquals(NOT_AN_IMAGE, reason(ImageInput.Content(uri("empty"))))
    }

    @Test
    fun tooManyBytesOrPixelsAreRefused() = runBlocking {
        val bytes = png(100, 100)
        val cap = DecodeLimits(maxSourceBytes = bytes.size - 1L)
        assertEquals(TOO_LARGE, reason(ImageInput.Bytes(bytes), cap))
        route("big") { fileAfd(bytes) }
        assertEquals(TOO_LARGE, reason(ImageInput.Content(uri("big")), cap))
        assertEquals(TOO_LARGE, reason(ImageInput.Bytes(pngHeader(30_000, 30_000)))) // a bomb, refused from its header
        assertNull(reason(ImageInput.Bytes(bytes), DecodeLimits(maxSourceBytes = bytes.size.toLong(), maxPixels = 10_000)))
    }

    /** A camera or gallery may hand over any of these. */
    @Test
    fun heicAvifAndWebpAreRecognized() {
        fun ftyp(brand: String) = byteArrayOf(0, 0, 0, 0x18) + "ftyp$brand".toByteArray() + byteArrayOf(0, 0, 0, 0) + "mif1$brand".toByteArray()
        assertEquals(ImageFormat.HEIF, sniff(ftyp("heic")))
        assertEquals(ImageFormat.AVIF, sniff(ftyp("avif")))
        assertEquals(ImageFormat.WEBP, sniff("RIFF".toByteArray() + byteArrayOf(0x24, 0, 0, 0) + "WEBP".toByteArray() + ByteArray(8)))
        assertNull(sniff(ftyp("isom").copyOf(16))) // a video
    }

    @Test
    fun aCodecFailureLeavesTheNextPictureWorking() = runBlocking {
        val bytes = png(10, 10)
        for (failure in listOf(IllegalStateException("codec"), OutOfMemoryError("big"))) {
            val result = decodeBounded(ctx, ImageInput.Bytes(bytes), ImageLimits.VIEW_SIDE, true, DecodeLimits()) { _, _ -> throw failure }
            assertEquals(UNREADABLE, (result as Decoded.Failed).reason)
        }
        assertNull(reason(ImageInput.Bytes(bytes)))
    }

    /** A provider that never answers does not leave the picture loading for ever, nor hold up the next one. */
    @Test
    fun aStuckProviderTimesOut() = runBlocking {
        val clock = TestCoroutineScheduler()
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        route("slow") {
            entered.complete(Unit)
            release.await(10, TimeUnit.SECONDS)
            fileAfd(png(4, 4))
        }
        try {
            val result = async(UnconfinedTestDispatcher(clock)) { reason(ImageInput.Content(uri("slow"))) }
            withTimeout(10_000) { entered.await() }
            route("fine") { fileAfd(png(4, 4)) }
            assertNull(withTimeout(10_000) { reason(ImageInput.Content(uri("fine"))) })
            clock.advanceTimeBy(20_000)
            clock.runCurrent()
            assertEquals(UNREADABLE, withTimeout(10_000) { result.await() })
        } finally {
            release.countDown()
            withTimeout(10_000) { decodeWork.coroutineContext.job.children.toList().joinAll() }
        }
    }
}
