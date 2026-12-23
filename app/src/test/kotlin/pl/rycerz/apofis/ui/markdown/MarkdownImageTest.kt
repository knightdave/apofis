package pl.rycerz.apofis.ui.markdown

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.click
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.time.ZoneOffset
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.Deflater
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockWebServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.apofis.chat.AssistantReply
import pl.rycerz.apofis.images.Decoded
import pl.rycerz.apofis.images.ImageFailure
import pl.rycerz.apofis.images.ImageStore
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.ui.FIXED_NOW
import pl.rycerz.apofis.ui.chat.ChatRows
import pl.rycerz.apofis.ui.chat.TextBlock
import pl.rycerz.apofis.ui.chat.TextRow
import pl.rycerz.apofis.ui.image.ImageThumb
import pl.rycerz.apofis.ui.image.LocalImageOpen
import pl.rycerz.apofis.ui.image.LocalImageStore
import pl.rycerz.apofis.ui.image.LocalThumbCache
import pl.rycerz.apofis.ui.image.ThumbCache
import pl.rycerz.apofis.ui.image.ViewerImage
import pl.rycerz.apofis.ui.theme.ApofisTheme
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertNull
import pl.rycerz.apofis.ui.image.rememberDecoded

/** An encoded PNG of one color, made by the platform encoder. */
internal fun pngBytes(w: Int, h: Int, color: Int = Color.RED): ByteArray {
    val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
    return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray().also { bitmap.recycle() }
}

/** A JPEG of one color. */
internal fun jpegBytes(w: Int, h: Int): ByteArray {
    val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }
    return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray().also { bitmap.recycle() }
}

/**
 * A black (or [white]) 1-bit greyscale PNG written by hand, so a large image stays a few hundred bytes; [filler] adds a
 * text chunk of that many letters (ignored by decoders) to make the encoding longer.
 */
internal fun onebitPng(w: Int, h: Int, filler: Int = 0, seed: Int = 0, white: Boolean = false): ByteArray {
    val out = ByteArrayOutputStream()
    val data = DataOutputStream(out)
    data.write(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A, 0x1A, 0x0A))
    fun chunk(type: String, body: ByteArray) {
        val typed = type.toByteArray(Charsets.US_ASCII) + body
        data.writeInt(body.size)
        data.write(typed)
        data.writeInt(CRC32().apply { update(typed) }.value.toInt())
    }
    chunk("IHDR", ByteBuffer.allocate(13).putInt(w).putInt(h).put(1).put(0).put(0).put(0).put(0).array())
    if (filler > 0) chunk("tEXt", "Comment".toByteArray() + 0 + "$seed".padEnd(filler, 'x').toByteArray())
    val row = 1 + (w + 7) / 8
    val raw = ByteArray(row * h) { if (white && it % row != 0) -1 else 0 } // filter byte 0, then the pixels of each row
    val deflater = Deflater(9).apply { setInput(raw); finish() }
    val packed = ByteArrayOutputStream()
    val buffer = ByteArray(64 * 1024)
    while (!deflater.finished()) packed.write(buffer, 0, deflater.deflate(buffer))
    chunk("IDAT", packed.toByteArray())
    chunk("IEND", ByteArray(0))
    return out.toByteArray()
}

internal fun dataUrl(bytes: ByteArray, mime: String = "image/png") = "data:$mime;base64," + Base64.getEncoder().encodeToString(bytes)

/** A clipboard that only records what is written to it and counts the reads. */
internal class RecordingClipboard : Clipboard {
    val writes = ArrayList<String?>()
    var reads = 0
    override suspend fun getClipEntry(): ClipEntry? {
        reads++
        return null
    }
    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
        writes += clipEntry?.clipData?.getItemAt(0)?.text?.toString()
    }
    @Suppress("OVERRIDE_DEPRECATION")
    override val nativeClipboard get() = throw UnsupportedOperationException()
}

/** Taps the first character of [glyphs] where the node's own text layout puts it: a tap on the row's centre may miss it. */
internal fun SemanticsNodeInteraction.tapGlyph(glyphs: String) {
    val layouts = ArrayList<TextLayoutResult>()
    performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
    val layout = layouts.single()
    val box = layout.getBoundingBox(layout.layoutInput.text.text.indexOf(glyphs))
    performTouchInput { click(box.center) }
}

private const val SAFE_LINK = "https://example.org/a"
private const val COPY_SOURCE = "synthetic source"

/**
 * One mount for taps on reply rows, where the link handler, the viewer and the clipboard only record. [calibrate] shows
 * through this same mount that the link and clipboard recorders do record, so that their silence before it means something.
 */
internal class TapMount(private val rule: ComposeContentTestRule) {
    private val links = ArrayList<String>()
    private val opened = ArrayList<ViewerImage>()
    private val clipboard = RecordingClipboard()
    var shown by mutableStateOf(emptyList<TextRow>())

    /** Mounts [rows] under [above]. Once per test; later rows go to [shown]. */
    fun mount(rows: List<TextRow>, above: @Composable () -> Unit = {}) {
        shown = rows
        val cache = ThumbCache()
        rule.setContent {
            Themed {
                CompositionLocalProvider(LocalThumbCache provides cache, LocalImageOpen provides { image -> opened += image }, LocalClipboard provides clipboard) {
                    Column(Modifier.width(360.dp)) {
                        above()
                        for (row in shown) TextBlock(row, onLink = { links += it }, source = { COPY_SOURCE })
                    }
                }
            }
        }
    }

    private fun assertNoLinkOrClipboard(state: String) {
        assertEquals("$state: links", emptyList<String>(), links)
        assertEquals("$state: clipboard writes", emptyList<String?>(), clipboard.writes)
        assertEquals("$state: clipboard reads", 0, clipboard.reads)
    }

    /** No link, viewer or clipboard call so far, read or write. */
    fun assertNoCall(state: String) {
        assertNoLinkOrClipboard(state)
        assertEquals("$state: viewer calls", 0, opened.size)
    }

    /** Taps the decoded tile of [alt]: across the tap the viewer goes from no call to one `data:` image, and nothing else is called. */
    fun tapTile(alt: String) {
        val tile = hasContentDescription(alt) and hasClickAction()
        rule.waitUntil(10_000) { rule.onAllNodes(tile).fetchSemanticsNodes().isNotEmpty() }
        rule.waitForIdle()
        assertEquals("before the tap: viewer calls", 0, opened.size)
        rule.onNode(tile).performClick()
        rule.waitUntil(10_000) { opened.isNotEmpty() }
        rule.waitForIdle()
        assertEquals("after the tap: viewer calls", 1, opened.size)
        assertTrue("$opened", opened.single() is ViewerImage.Data)
        assertNoLinkOrClipboard("after the tap")
    }

    /** Replaces the rows by a Markdown link and a code block, and taps the link and the block's Copy. */
    fun calibrate() {
        shown = ChatRows(ZoneOffset.UTC)
            .rows(listOf(AssistantReply("calibration", emptyList(), "[docs]($SAFE_LINK)\n\n```\nx\n```", FIXED_NOW)))
            .filterIsInstance<TextRow>()
        rule.waitForIdle()
        rule.onNodeWithText("docs").tapGlyph("docs")
        rule.onNodeWithContentDescription("Copy code").performClick()
        rule.waitForIdle()
        assertEquals("calibration: links", listOf(SAFE_LINK), links)
        assertEquals("calibration: clipboard writes", listOf<String?>(COPY_SOURCE), clipboard.writes)
    }
}

@Composable
internal fun Themed(mode: ThemeMode = ThemeMode.LIGHT, content: @Composable () -> Unit) =
    ApofisTheme(mode, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false, content = content)

/**
 * Images in replies through the production row builder ([ChatRows] and [TextBlock]): a `data:` image of an accepted
 * type is decoded on the phone within the reply limits and never reaches the link handler; an http(s) image keeps its
 * tile and browser hand-off and is never fetched. The cache's accounted weight stays bounded.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class MarkdownImageTest {
    @get:Rule
    val rule = createComposeRule()

    @get:Rule
    val folder = TemporaryFolder()

    private val links = ArrayList<String>()
    private val opened = ArrayList<ViewerImage>()

    private fun rows(text: String) = ChatRows(ZoneOffset.UTC).rows(listOf(AssistantReply("r1", emptyList(), text, FIXED_NOW))).filterIsInstance<TextRow>()

    private fun blocks(text: String) = rows(text).flatMap { (it.chunk as? DisplayChunk.Blocks)?.blocks.orEmpty() }

    private fun show(vararg texts: String, cache: ThumbCache? = null, open: Boolean = true) {
        val rows = texts.flatMap { rows(it) }
        rule.setContent {
            Themed {
                CompositionLocalProvider(LocalThumbCache provides cache, LocalImageOpen provides if (open) { image -> opened += image } else null) {
                    Column(Modifier.width(360.dp)) { for (row in rows) TextBlock(row, onLink = { links += it }) }
                }
            }
        }
    }

    private val failed = hasText("Image could not be shown")

    private fun exists(m: SemanticsMatcher) =
        rule.onAllNodes(m).fetchSemanticsNodes().isNotEmpty() || rule.onAllNodes(m, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(m: SemanticsMatcher) = rule.waitUntil(10_000) { exists(m) }

    private val dot = dataUrl(pngBytes(4, 3))

    @Test
    fun onlyABase64RasterDataUrlBecomesAnImage() {
        for (mime in listOf("image/png", "image/jpeg", "image/gif", "image/webp")) {
            val url = "data:$mime;base64,iVBORw0KGgo="
            assertEquals(listOf(MdBlock.Image("dot", "", url)), blocks("![dot]($url)"))
        }
        for (url in listOf("data:image/svg+xml;base64,PHN2Zz4=", "data:text/html;base64,PGI+", "data:image/png,AAAA")) {
            assertEquals(url, listOf(MdBlock.Image("x", "", "")), blocks("![x]($url)"))
        }
        assertEquals(null, safeUrl(dot)) // the browser path never sees it
    }

    /** While a picture's data is still arriving it is text; a finished reply draws it, however long the last block is. */
    @Test
    fun aPictureIsDrawnWhenWholeAndShowsAsTextWhileItArrives() {
        val open = "![dot]($dot"
        assertEquals(listOf(MdBlock.Paragraph(MdText(open, emptyList()))), blocks(open))
        val long = "Here:\n\n![late](${dataUrl(onebitPng(4, 4, filler = 8_000))})"
        assertEquals(1, blocks(long).count { it is MdBlock.Image && it.data.isNotEmpty() })
    }

    @Test
    fun httpTileNeverFetches() {
        val server = MockWebServer()
        server.start()
        try {
            val url = server.url("/diagram.png").toString()
            show("![A diagram]($url)", cache = ThumbCache())
            rule.waitForIdle()
            rule.onNode(hasText("A diagram") and hasClickAction()).performClick()
            rule.waitForIdle()
            assertEquals(listOf(url), links)
            assertNull(server.takeRequest(500, TimeUnit.MILLISECONDS)) // nor later
            assertEquals(0, server.requestCount)
            assertTrue(opened.isEmpty())
        } finally {
            server.close()
        }
    }

    @Test
    fun dataTileNeverCallsOnLink() {
        show("![A dot]($dot)", cache = ThumbCache())
        waitFor(hasContentDescription("A dot") and hasClickAction())
        rule.onNode(hasContentDescription("A dot") and hasClickAction()).performClick()
        rule.waitUntil(10_000) { opened.isNotEmpty() }
        assertTrue("$links", links.isEmpty())
        val image = opened.single() as ViewerImage.Data
        assertArrayEquals(pngBytes(4, 3), image.bytes)
        assertEquals("image/png", image.label)
    }

    @Test
    fun aBrokenOrTooLargePictureSaysSo() {
        val urls = listOf("data:image/png;base64,AAAAAAAA", dataUrl(onebitPng(2001, 2000))) // over REPLY_PIXELS
        val cache = ThumbCache()
        show("![broken](${urls[0]})", "![huge](${urls[1]})", cache = cache)
        rule.waitUntil(10_000) { rule.onAllNodes(failed, useUnmergedTree = true).fetchSemanticsNodes().size == 2 }
        assertFalse(exists(hasClickAction()))
        assertEquals(Decoded.Failed(ImageFailure.TOO_LARGE), cache.get(urls[1]))
    }

    @Test
    fun thumbMissingIsPlaceholderAndNotClickable() {
        val store = ImageStore(folder.newFolder("images"), clock = { 0L })
        val present = runBlocking { store.put(jpegBytes(40, 30)) }!!
        val clicks = ArrayList<String>()
        rule.setContent {
            Themed {
                CompositionLocalProvider(LocalImageStore provides store, LocalThumbCache provides ThumbCache()) {
                    Column {
                        ImageThumb(null, 88.dp, "none") { clicks += "none" }
                        ImageThumb("ab".repeat(32), 88.dp, "missing") { clicks += "missing" }
                        ImageThumb(present, 88.dp, "present") { clicks += "present" }
                    }
                }
            }
        }
        waitFor(hasContentDescription("present") and hasClickAction())
        assertEquals(2, rule.onAllNodes(hasContentDescription("Image unavailable")).fetchSemanticsNodes().size)
        assertFalse(exists(hasContentDescription("Image unavailable") and hasClickAction()))
        rule.onAllNodes(hasContentDescription("Image unavailable")).fetchSemanticsNodes().forEach {
            rule.onNode(SemanticsMatcher("node ${it.id}") { n -> n.id == it.id }).performClick()
        }
        rule.onNode(hasContentDescription("present")).performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(listOf("present"), clicks)
    }

    // ---- fix round 1 ----

    /** BUSY is shown and not cached: composed anew, the image decodes again; any other failure stays cached. */
    @Test
    fun busyIsNotCached() {
        val cache = ThumbCache()
        val decodes = HashMap<String, Int>()
        val results = HashMap<String, Decoded?>()
        var shown by mutableStateOf(true)
        rule.setContent {
            CompositionLocalProvider(LocalThumbCache provides cache) {
                if (shown) {
                    for ((key, reason) in listOf("busy" to ImageFailure.BUSY, "bad" to ImageFailure.NOT_AN_IMAGE)) {
                        results[key] = rememberDecoded(key) { decodes.merge(key, 1, Int::plus); Decoded.Failed(reason) }
                    }
                }
            }
        }
        rule.waitForIdle()
        assertEquals(Decoded.Failed(ImageFailure.BUSY), results["busy"]) // shown as a failure
        shown = false
        rule.waitForIdle()
        shown = true
        rule.waitForIdle()
        assertEquals(mapOf("busy" to 2, "bad" to 1), decodes)
        assertNull(cache.get("busy"))
    }
}
