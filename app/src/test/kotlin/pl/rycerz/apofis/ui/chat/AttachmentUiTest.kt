package pl.rycerz.apofis.ui.chat

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performClick
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.time.ZoneOffset
import java.util.zip.CRC32
import java.util.zip.Deflater
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.apofis.chat.AssistantReply
import pl.rycerz.apofis.chat.ChatItem
import pl.rycerz.apofis.images.Decoded
import pl.rycerz.apofis.images.ImageFailure
import pl.rycerz.apofis.images.ImageStore
import pl.rycerz.apofis.media.AttachmentState
import pl.rycerz.apofis.media.Attachments
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.ui.FIXED_NOW
import pl.rycerz.apofis.ui.FIXED_TODAY
import pl.rycerz.apofis.ui.image.LocalImageOpen
import pl.rycerz.apofis.ui.image.LocalImageStore
import pl.rycerz.apofis.ui.image.LocalThumbCache
import pl.rycerz.apofis.ui.image.ThumbCache
import pl.rycerz.apofis.ui.image.ViewerImage
import pl.rycerz.apofis.ui.theme.ApofisTheme

/** A picture from the agent in its row: the tile of each state, the drawn picture and its viewer, and Retry. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class AttachmentUiTest {
    @get:Rule
    val rule = createComposeRule()

    @get:Rule
    val tmp = TemporaryFolder()

    private val chart = "/srv/out/chart.png"
    private val pdf = "/srv/out/report.pdf"
    private lateinit var store: ImageStore
    private val cache = ThumbCache()
    private val opened = ArrayList<ViewerImage>()

    @Before
    fun setUp() {
        store = ImageStore(tmp.newFolder("images"), System::currentTimeMillis)
    }

    // ---- fixtures ----

    private fun png(w: Int, h: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF1E88E5.toInt()) }
        return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    private val signature = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

    private fun chunk(type: String, data: ByteArray): ByteArray {
        val name = type.toByteArray()
        val crc = CRC32().apply { update(name); update(data) }.value.toInt()
        return ByteBuffer.allocate(12 + data.size).putInt(data.size).put(name).put(data).putInt(crc).array()
    }

    /** A PNG that claims [w] by [h] with one row of pixel data: enough for the size check, cheap to make. */
    private fun header(w: Int, h: Int): ByteArray {
        val ihdr = ByteBuffer.allocate(13).putInt(w).putInt(h).put(8).put(6).put(0).put(0).put(0).array()
        val deflater = Deflater().apply { setInput(ByteArray(1 + 4 * w)); finish() }
        val row = ByteArray(1024).let { it.copyOf(deflater.deflate(it)) }
        return signature + chunk("IHDR", ihdr) + chunk("IDAT", row) + chunk("IEND", ByteArray(0))
    }

    /** Hashes to its name, sniffs as PNG, and does not decode. */
    private val broken get() = signature + "this is no png chunk, only words after the signature".toByteArray()

    private fun put(bytes: ByteArray): String = runBlocking { store.put(bytes)!! }

    private fun reply(key: String, text: String) = AssistantReply(key, emptyList(), text, FIXED_NOW)

    private class FakeAttachments : Attachments {
        val flows = HashMap<Pair<String, String>, MutableStateFlow<AttachmentState>>()
        val asked = ArrayList<String>()
        fun flow(replyKey: String, path: String) = flows.getOrPut(replyKey to path) { MutableStateFlow(AttachmentState.Loading) }
        override fun state(replyKey: String, path: String): Flow<AttachmentState> = flow(replyKey, path)
        override fun retry(replyKey: String, path: String) {
            asked += "retry $path"
        }
        override fun generation(replyKey: String, path: String) = 7L
        override fun repair(replyKey: String, path: String, digest: String, generation: Long) {
            asked += "repair $path $digest $generation"
        }
    }

    private val fake = FakeAttachments()

    private fun bind(path: String, digest: String) {
        fake.flow("r1", path).value = AttachmentState.Bound(digest)
    }

    // ---- the hosts ----

    @Composable
    private fun Themed(content: @Composable () -> Unit) =
        ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
            CompositionLocalProvider(LocalImageStore provides store, LocalThumbCache provides cache, content = content)
        }

    private fun list(items: List<ChatItem>) = rule.setContent {
        Themed {
            CompositionLocalProvider(LocalAttachments provides fake, LocalImageOpen provides { opened += it }) {
                MessageList(
                    items, null, emptyMap(), answering = false, actions = object : ChatActions {}, onCancel = {}, onStep = {},
                    listState = rememberLazyListState(), contentPadding = PaddingValues(), zone = ZoneOffset.UTC, today = FIXED_TODAY,
                    modifier = Modifier.background(MaterialTheme.colorScheme.surface),
                )
            }
        }
    }

    // ---- matchers ----

    private val loading = "Loading picture"
    private val failed = "Could not load"
    private val large = "Too large for a preview"
    private val statusLines = listOf(
        "On the server, not shown here", loading, "Cannot fetch from the picture folders", failed, "Too large to load", large,
        "Not a supported picture",
    )
    private val copy = "Copy file path"
    private val retry = "Retry"
    private val open = "Open picture"
    private val imageRole = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Image)

    private fun count(matcher: SemanticsMatcher) = rule.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().size

    private fun inTile(key: String) = hasAnyAncestor(hasTestTag("attachment:$key"))

    /** The tile of [key] shows exactly [status] and exactly [buttons]; no picture. Waits for the decode to get there. */
    private fun assertTile(status: String?, buttons: List<String>, key: String = "r1/a0", name: String = "chart.png") {
        rule.waitUntil(10_000) { status == null || count(hasText(status) and inTile(key)) == 1 }
        rule.waitForIdle()
        for (line in statusLines) assertEquals("$line for $status", if (line == status) 1 else 0, count(hasText(line) and inTile(key)))
        assertEquals(1, count(hasContentDescription("File: $name") and inTile(key)))
        assertEquals("buttons for $status", buttons.size, count(hasClickAction() and inTile(key)))
        for (b in buttons) assertEquals(b, 1, count(hasText(b) and inTile(key)))
        assertEquals(0, count(imageRole and inTile(key)))
    }

    private fun awaitPicture(key: String = "r1/a0") = rule.waitUntil(10_000) { count(imageRole and inTile(key)) == 1 }

    private fun tap(label: String, key: String = "r1/a0") = rule.onNode(hasText(label) and inTile(key), useUnmergedTree = true).performClick()

    // ---- tests ----

    @Test
    fun theTileOfEveryState() {
        list(listOf(reply("r1", "MEDIA:$chart\nMEDIA:$pdf")))
        for ((state, line) in listOf(
            AttachmentState.Loading to loading,
            AttachmentState.Off to "On the server, not shown here",
            AttachmentState.Unavailable to "Cannot fetch from the picture folders",
            AttachmentState.Failed to failed,
            AttachmentState.TooLarge to "Too large to load",
            AttachmentState.NotPicture to "Not a supported picture",
        )) {
            fake.flow("r1", chart).value = state
            val retries = state == AttachmentState.Unavailable || state == AttachmentState.Failed
            assertTile(line, if (retries) listOf(copy, retry) else listOf(copy))
        }
        assertTile(null, listOf(copy), key = "r1/a1", name = "report.pdf") // another file: its name and path only
        fake.flow("r1", chart).value = AttachmentState.Failed
        rule.waitForIdle()
        tap(retry)
        assertEquals(listOf("retry $chart"), fake.asked)
    }

    /** Through the real chat screen, which provides the coordinator of its actions and the viewer. */
    @Test
    fun aBoundPictureIsShownAndOpensLarge() {
        bind(chart, put(png(300, 200)))
        val actions = object : ChatActions {
            override val attachments: Attachments = fake
        }
        rule.setContent {
            Themed {
                val state = ChatUiState("s", "Chat", StatusLine.IDLE, listOf(reply("r1", "Here it is.\nMEDIA:$chart")), ComposerMode.SEND_DISABLED, "")
                ChatScreen(state, actions, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY)
            }
        }
        awaitPicture()
        rule.onNode(imageRole and hasContentDescription("Image: chart.png"), useUnmergedTree = true).performClick()
        rule.waitUntil(10_000) { count(hasContentDescription("Close image")) == 1 }
    }

    @Test
    fun aPictureTooLargeForTheRowStillOpens() {
        val digest = put(header(6000, 4001)) // one row over 24 megapixels
        bind(chart, digest)
        list(listOf(reply("r1", "MEDIA:$chart")))
        assertTile(large, listOf(copy, open))
        tap(open)
        rule.waitForIdle()
        assertEquals(listOf<ViewerImage>(ViewerImage.Stored(digest)), opened)
    }

    /** A Retry keeps a stored file that still matches its name, and has a lost or wrong one fetched again. */
    @Test
    fun retryRepairsOnlyAFileThatIsGoneOrNoPicture() {
        val gone = "a".repeat(64)
        val words = put("Just some words, not a picture at all.".toByteArray())
        bind("/srv/out/undecodable.png", put(broken))
        bind("/srv/out/gone.png", gone)
        bind("/srv/out/words.png", words)
        list(listOf(reply("r1", "MEDIA:/srv/out/undecodable.png\nMEDIA:/srv/out/gone.png\nMEDIA:/srv/out/words.png")))
        for ((index, name) in listOf("undecodable.png", "gone.png", "words.png").withIndex()) {
            assertTile(failed, listOf(copy, retry), "r1/a$index", name)
            tap(retry, "r1/a$index")
            rule.waitForIdle()
            rule.waitUntil(10_000) { fake.asked.size >= index }
        }
        assertEquals(listOf("repair /srv/out/gone.png $gone 7", "repair /srv/out/words.png $words 7"), fake.asked)
    }

    /** The decode cache is shared: another row's failure must not make a Retry of a good picture fail again. */
    @Test
    fun retryShowsAGoodPictureOverACachedFailure() {
        val digest = put(png(300, 200))
        cache.put("agent:$digest", Decoded.Failed(ImageFailure.UNREADABLE))
        bind(chart, digest)
        list(listOf(reply("r1", "MEDIA:$chart")))
        assertTile(failed, listOf(copy, retry))
        tap(retry)
        awaitPicture()
        assertEquals(emptyList<String>(), fake.asked)
    }
}
