package pl.rycerz.apofis.images

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import androidx.core.graphics.createBitmap
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

object ImageLimits {
    const val MAX_SOURCE_BYTES = 25L * 1024 * 1024
    const val MAX_PIXELS = 64_000_000L
    const val REPLY_PIXELS = 4_000_000L
    const val UPLOAD_SIDE = 1568
    const val VIEW_SIDE = 2560
    const val THUMB_SIDE = 320
    const val JPEG_QUALITY = 85
    const val MAX_IMAGES = 10
    const val MAX_SHARE_BYTES = 24L * 1024 * 1024
}

enum class ImageFailure { UNREADABLE, TOO_LARGE, NOT_AN_IMAGE }

sealed interface Decoded {
    data class Ok(val bitmap: Bitmap) : Decoded
    data class Failed(val reason: ImageFailure) : Decoded
}

sealed interface Encoded {
    data class Ok(val jpeg: ByteArray) : Encoded
    data class Failed(val reason: ImageFailure) : Encoded
}

/** A `Stored` file is a file of the app's private directories, trusted to be a regular file that does not change while it is read. */
sealed interface ImageInput {
    data class Content(val uri: Uri) : ImageInput
    data class Bytes(val bytes: ByteArray, val label: String? = null) : ImageInput
    data class Stored(val file: File) : ImageInput
}

enum class ImageFormat { JPEG, PNG, GIF, WEBP, HEIF, AVIF }

val UPLOAD_FORMATS: Set<ImageFormat> = ImageFormat.entries.toSet()
val REPLY_FORMATS: Set<ImageFormat> = setOf(ImageFormat.JPEG, ImageFormat.PNG, ImageFormat.GIF, ImageFormat.WEBP)

data class DecodeLimits(
    val maxSourceBytes: Long = ImageLimits.MAX_SOURCE_BYTES,
    val maxPixels: Long = ImageLimits.MAX_PIXELS,
    val formats: Set<ImageFormat> = UPLOAD_FORMATS,
    val sourceDeadlineMs: Long = 20_000,
)

private typealias Decoder = (ImageDecoder.Source, ImageDecoder.OnHeaderDecodedListener) -> Bitmap

private const val ALLOCATION_LIMIT = 64L * 1024 * 1024
private const val SNIFF_BYTES = 64

/** Process-wide: one decode (with an upload's encode) at a time. */
private val gate = Mutex()

/** Where a foreign source is read. Internal for the tests' observation only; never cancelled. */
internal val decodeWork = CoroutineScope(SupervisorJob() + Dispatchers.IO)

private class Fail(val reason: ImageFailure) : Exception(null, null, false, false)

/**
 * Decodes [input] within [limits], the longest side at most [longestSide]. Only cancellation of the calling job
 * propagates; every other failure is a [Decoded.Failed].
 */
suspend fun decodeBounded(
    context: Context,
    input: ImageInput,
    longestSide: Int,
    software: Boolean = false,
    limits: DecodeLimits = DecodeLimits(),
): Decoded = decodeBounded(context, input, longestSide, software, limits, ImageDecoder::decodeBitmap)

internal suspend fun decodeBounded(
    context: Context,
    input: ImageInput,
    longestSide: Int,
    software: Boolean,
    limits: DecodeLimits,
    decode: Decoder,
): Decoded = mapFailures(Decoded::Failed) {
    Decoded.Ok(decoded(context, input, longestSide, software, limits, decode) { it })
}

/** Software decode at [ImageLimits.UPLOAD_SIDE], flattened on white, JPEG at quality 85; pixels only, no EXIF. */
suspend fun toUploadJpeg(context: Context, input: ImageInput, limits: DecodeLimits = DecodeLimits()): Encoded = mapFailures(Encoded::Failed) {
    Encoded.Ok(
        decoded(context, input, ImageLimits.UPLOAD_SIDE, software = true, limits, ImageDecoder::decodeBitmap) { bitmap ->
            try {
                flatJpeg(bitmap)
            } finally {
                bitmap.recycle()
            }
        },
    )
}

private inline fun <R> mapFailures(failed: (ImageFailure) -> R, block: () -> R): R = try {
    block()
} catch (e: Fail) {
    failed(e.reason)
} catch (e: CancellationException) {
    throw e
} catch (e: Throwable) {
    failed(ImageFailure.UNREADABLE)
}

/** Decodes and [use]s inside the gate, so at most one decoded bitmap and one white copy exist at a time. */
private suspend fun <T> decoded(
    context: Context,
    input: ImageInput,
    longestSide: Int,
    software: Boolean,
    limits: DecodeLimits,
    decode: Decoder,
    use: (Bitmap) -> T,
): T {
    val temp = (input as? ImageInput.Content)?.let { File(context.cacheDir, "decode-${UUID.randomUUID()}.tmp") }
    try {
        if (input is ImageInput.Content) copyIn(context, input.uri, temp!!, limits)
        val local = temp?.let(ImageInput::Stored) ?: input
        return gate.withLock { withContext(Dispatchers.IO) { use(decodeGated(local, longestSide, software, limits, decode)) } }
    } finally {
        temp?.delete() // clearDecodeTemps removes a file whose delete failed, at the next start
    }
}

/**
 * Copies a foreign source into [file]. Opening and reading it is the one step that can hang without answering a cancel,
 * so it runs apart, and a caller that leaves, or waits longer than the source deadline, leaves it behind.
 */
private suspend fun copyIn(context: Context, uri: Uri, file: File, limits: DecodeLimits) {
    val signal = CancellationSignal()
    val work = decodeWork.async {
        if (!contentAllowed(context, uri)) throw Fail(ImageFailure.NOT_AN_IMAGE)
        // Opened before the provider is asked: a file the caller deleted meanwhile is not made again.
        file.outputStream().use { out ->
            val source = context.contentResolver.openAssetFileDescriptor(uri, "r", signal) ?: throw Fail(ImageFailure.UNREADABLE)
            source.use { it.createInputStream().use { bytes -> copyCapped(bytes, out, limits.maxSourceBytes) { ensureActive() } } }
        }
    }
    try {
        withTimeoutOrNull(limits.sourceDeadlineMs) { work.await() } ?: throw Fail(ImageFailure.UNREADABLE)
    } finally {
        if (work.isActive) {
            signal.cancel()
            work.cancel()
        }
    }
}

/** Scheme content only, a provider of another package, no user info in the authority. */
private fun contentAllowed(context: Context, uri: Uri): Boolean {
    if (uri.scheme != ContentResolver.SCHEME_CONTENT) return false
    val authority = uri.authority ?: return false
    if ('@' in authority) return false
    @Suppress("DEPRECATION") // the flags overload needs API 33; 0 means the same on every level
    val provider = context.packageManager.resolveContentProvider(authority, 0) ?: return false
    return provider.packageName != context.packageName
}

/** Bytes read are counted; past [max] the copy stops with TOO_LARGE. Only -1 ends the stream. */
private fun copyCapped(input: InputStream, out: OutputStream, max: Long, check: () -> Unit) {
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        check()
        val n = input.read(buffer)
        if (n == -1) break
        if (n <= 0) throw Fail(ImageFailure.UNREADABLE)
        total += n
        if (total > max) throw Fail(ImageFailure.TOO_LARGE)
        out.write(buffer, 0, n)
    }
}

/** Runs while the gate is held; [input] is bytes or a file. */
private fun decodeGated(input: ImageInput, longestSide: Int, software: Boolean, limits: DecodeLimits, decode: Decoder): Bitmap {
    val head = when (input) {
        is ImageInput.Bytes -> {
            if (input.bytes.size > limits.maxSourceBytes) throw Fail(ImageFailure.TOO_LARGE)
            input.bytes.copyOf(minOf(SNIFF_BYTES, input.bytes.size))
        }
        is ImageInput.Stored -> {
            if (input.file.length() > limits.maxSourceBytes) throw Fail(ImageFailure.TOO_LARGE)
            val buffer = ByteArray(SNIFF_BYTES)
            buffer.copyOf(maxOf(0, input.file.inputStream().use { it.read(buffer) }))
        }
        is ImageInput.Content -> error("copied before the gate")
    }
    val format = sniff(head)
    if (format == null || format !in limits.formats) throw Fail(ImageFailure.NOT_AN_IMAGE)
    val label = (input as? ImageInput.Bytes)?.label
    if (label != null && LABELS[label.lowercase()] != format) throw Fail(ImageFailure.NOT_AN_IMAGE)
    val source = when (input) {
        is ImageInput.Bytes -> ImageDecoder.createSource(input.bytes)
        else -> ImageDecoder.createSource((input as ImageInput.Stored).file)
    }
    return decode(source) { decoder, info, _ ->
        val width = info.size.width.toLong()
        val height = info.size.height.toLong()
        if (width <= 0 || height <= 0) throw Fail(ImageFailure.UNREADABLE)
        if (width * height > limits.maxPixels) throw Fail(ImageFailure.TOO_LARGE)
        val size = targetSize(width, height, longestSide) ?: throw Fail(ImageFailure.UNREADABLE)
        decoder.setTargetSize(size.first, size.second)
        if (software) decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        if (Build.VERSION.SDK_INT >= 36 && Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.CINNAMON_BUN_2) {
            decoder.setAllocationLimit(ALLOCATION_LIMIT)
        }
    }
}

/**
 * Longest side min(source, [side]), aspect kept, each side at least 1; Long arithmetic throughout. Null when a
 * side or [side] is 0 or less.
 */
internal fun targetSize(width: Long, height: Long, side: Int): Pair<Int, Int>? {
    if (width <= 0 || height <= 0 || side <= 0) return null
    val longest = maxOf(width, height)
    if (longest <= side) return width.toInt() to height.toInt()
    return maxOf(1L, width * side / longest).toInt() to maxOf(1L, height * side / longest).toInt()
}

/** White canvas, JPEG at quality 85. Borrows [bitmap]; recycles only its own white copy. */
internal fun flatJpeg(bitmap: Bitmap): ByteArray {
    val flat = createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
    try {
        Canvas(flat).apply {
            drawColor(Color.WHITE)
            drawBitmap(bitmap, 0f, 0f, null)
        }
        val out = ByteArrayOutputStream()
        if (!flat.compress(Bitmap.CompressFormat.JPEG, ImageLimits.JPEG_QUALITY, out)) throw Fail(ImageFailure.UNREADABLE)
        return out.toByteArray()
    } finally {
        flat.recycle()
    }
}

/** The name suffixes, and add-on type names, of the pictures the agent may send. */
internal val PICTURE_SUFFIXES = mapOf(
    "png" to ImageFormat.PNG, "jpg" to ImageFormat.JPEG, "jpeg" to ImageFormat.JPEG, "gif" to ImageFormat.GIF, "webp" to ImageFormat.WEBP,
)

/** The MIME types a picture may claim. */
internal val LABELS = mapOf(
    "image/jpeg" to ImageFormat.JPEG,
    "image/png" to ImageFormat.PNG,
    "image/gif" to ImageFormat.GIF,
    "image/webp" to ImageFormat.WEBP,
    "image/heif" to ImageFormat.HEIF,
    "image/heic" to ImageFormat.HEIF,
    "image/avif" to ImageFormat.AVIF,
)

private val HEIF_BRANDS = setOf("heic", "heix", "heim", "heis", "hevc", "hevx", "hevm", "hevs", "mif1", "msf1")

/**
 * The format named by the first bytes, or null. An `ftyp` box is read only when its 32-bit size is at least 16
 * and at least 16 bytes are present; its brands only within min(box size, the bytes given).
 */
internal fun sniff(head: ByteArray): ImageFormat? {
    fun at(offset: Int, vararg bytes: Int) =
        head.size >= offset + bytes.size && bytes.indices.all { head[offset + it] == bytes[it].toByte() }
    fun text(offset: Int, s: String) = at(offset, *s.map { it.code }.toIntArray())
    return when {
        at(0, 0xFF, 0xD8, 0xFF) -> ImageFormat.JPEG
        at(0, 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) -> ImageFormat.PNG
        text(0, "GIF87a") || text(0, "GIF89a") -> ImageFormat.GIF
        text(0, "RIFF") && text(8, "WEBP") -> ImageFormat.WEBP
        head.size >= 16 && text(4, "ftyp") -> {
            val box = (0..3).fold(0L) { acc, i -> (acc shl 8) or (head[i].toLong() and 0xFF) }
            if (box < 16) return null
            val end = minOf(box, head.size.toLong()).toInt()
            // The major brand at 8, the compatible brands from 16; the minor version at 12 is skipped.
            val brands = (listOf(8) + (16..end - 4 step 4)).map { String(head, it, 4, Charsets.US_ASCII) }
            when {
                brands.any { it == "avif" || it == "avis" } -> ImageFormat.AVIF
                brands.any { it in HEIF_BRANDS } -> ImageFormat.HEIF
                else -> null
            }
        }
        else -> null
    }
}

/** Deletes temp files a killed process left behind; called at container start. */
fun clearDecodeTemps(cacheDir: File) {
    cacheDir.listFiles { file -> file.name.startsWith("decode-") && file.name.endsWith(".tmp") }?.forEach { it.delete() }
}
