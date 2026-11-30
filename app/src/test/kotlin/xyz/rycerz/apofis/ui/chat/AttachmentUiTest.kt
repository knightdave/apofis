package xyz.rycerz.apofis.ui.chat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.os.Looper
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32
import java.util.zip.Deflater
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import xyz.rycerz.apofis.Connected
import xyz.rycerz.apofis.api.HermesApi
import xyz.rycerz.apofis.chat.AssistantReply
import xyz.rycerz.apofis.chat.ChatItem
import xyz.rycerz.apofis.db.AppDatabase
import xyz.rycerz.apofis.images.DecodeLimits
import xyz.rycerz.apofis.images.Decoded
import xyz.rycerz.apofis.images.ImageFailure
import xyz.rycerz.apofis.images.ImageInput
import xyz.rycerz.apofis.images.ImageLimits
import xyz.rycerz.apofis.images.ImageStore
import xyz.rycerz.apofis.images.decodeBounded
import xyz.rycerz.apofis.images.decodeWork
import xyz.rycerz.apofis.media.AttachmentState
import xyz.rycerz.apofis.media.Attachments
import xyz.rycerz.apofis.run.RunFollower
import xyz.rycerz.apofis.settings.Credentials
import xyz.rycerz.apofis.settings.ThemeMode
import xyz.rycerz.apofis.sync.ChatRepository
import xyz.rycerz.apofis.sync.SendQueue
import xyz.rycerz.apofis.ui.FIXED_NOW
import xyz.rycerz.apofis.ui.FIXED_TODAY
import xyz.rycerz.apofis.ui.image.LocalImageOpen
import xyz.rycerz.apofis.ui.image.LocalImageStore
import xyz.rycerz.apofis.ui.image.LocalThumbCache
import xyz.rycerz.apofis.ui.image.ReplyLimits
import xyz.rycerz.apofis.ui.image.ThumbCache
import xyz.rycerz.apofis.ui.image.ViewerImage
import xyz.rycerz.apofis.ui.theme.ApofisTheme

/**
 * A bound agent picture in its row (spec 6.2, 6.3): the decode at the row's 24 megapixel cap, Shown and Large, the
 * row's own Retry and its repair, the viewer, and the chat screen's provider. Through the real list (or the real chat
 * screen) with a fake coordinator, a real image store in a temp folder and a real thumb cache. The v2 rule queues every
 * resumed coroutine on the test thread, as the app's main dispatcher does, so a decode that finishes on a worker thread
 * never applies the composition there.
 *
 * Every wait is bounded at 10 s, and the row's 20 s gate wait runs on the compose clock. What a test holds to shape a
 * moment (the decode gate, the row's file work) is let go by the test alone; a hold that outlives its bound by itself
 * fails the test with that reason. The row's file work runs on [FileWork], a dispatcher of the test's own: a test that
 * holds it occupies no thread, and once it is let go the real store call runs on a view of `Dispatchers.IO` that a
 * held decode gate cannot hold up.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class AttachmentUiTest {
    @get:Rule
    val rule = createComposeRule()

    @get:Rule
    val tmp = TemporaryFolder()

    private val chart = "/srv/out/chart.png"
    private val huge = "/srv/out/huge.png"
    private val pdf = "/srv/out/report.pdf"
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var store: ImageStore
    private val cache = ThumbCache()
    private val opened = ArrayList<ViewerImage>()

    /** Holds the process-wide decode gate while counted up; see [holdGate]. */
    private val held = CountDownLatch(1)
    private var holder: Deferred<Decoded>? = null

    /** The dispatcher of the row's file work, provided to every [Host]; a test holds it while the row must not read. */
    private val fileWork = FileWork()

    /** Set when the gate hold let go by itself: the test that held it fails with that reason. */
    private val expired = AtomicBoolean()

    @Before
    fun setUp() {
        store = ImageStore(tmp.newFolder("images"), System::currentTimeMillis)
    }

    /** Coordinator calls made off the main thread; the row makes every call there. */
    private val offMain = ArrayList<String>()

    @After
    fun tearDown() {
        held.countDown()
        fileWork.release()
        runBlocking { withTimeout(10_000) { holder?.await() } }
        assertHoldsKept()
        assertEquals(emptyList<String>(), offMain)
    }

    private companion object {
        /** Far above any wait of a test, so a loaded machine never reaches it: the bound of each hold. */
        const val HOLD_MINUTES = 5L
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

    /**
     * The PNG signature, an IHDR of [w] by [h] (8 bit RGBA) and one row of pixel data, each chunk with a valid CRC. The
     * decoder reads the header only once it meets IDAT, so a file of the IHDR alone never reaches the pixel check.
     */
    private fun header(w: Int, h: Int): ByteArray {
        val ihdr = ByteBuffer.allocate(13).putInt(w).putInt(h).put(8).put(6).put(0).put(0).put(0).array()
        val deflater = Deflater().apply { setInput(ByteArray(1 + 4 * w)); finish() }
        val row = ByteArray(1024).let { it.copyOf(deflater.deflate(it)) }
        return signature + chunk("IHDR", ihdr) + chunk("IDAT", row) + chunk("IEND", ByteArray(0))
    }

    /** Hashes to its name, sniffs as PNG, and does not decode. */
    private val broken get() = signature + "this is no png chunk, only words after the signature".toByteArray()

    private val text = "Just some words, not a picture at all.".toByteArray()

    private fun put(bytes: ByteArray): String = runBlocking { withTimeout(10_000) { store.put(bytes)!! } }

    private fun decode(bytes: ByteArray, limits: DecodeLimits): Decoded {
        val file = store.file(put(bytes))!!
        return runBlocking { withTimeout(10_000) { decodeBounded(context, ImageInput.Stored(file), 1024, limits = limits) } }
    }

    private fun Decoded.reason() = (this as? Decoded.Failed)?.reason

    private fun reply(key: String, text: String) = AssistantReply(key, emptyList(), text, FIXED_NOW)

    // ---- the fakes and the hosts ----

    private class FakeClipboard : Clipboard {
        val writes = ArrayList<String?>()
        override suspend fun getClipEntry(): ClipEntry? = null
        override suspend fun setClipEntry(clipEntry: ClipEntry?) {
            writes += clipEntry?.clipData?.getItemAt(0)?.text?.toString()
        }
        override val nativeClipboard get() = throw UnsupportedOperationException()
    }

    /** One state flow per (reply key, path); records every call, both repair forms apart; [gen] is the generation. */
    private inner class FakeAttachments : Attachments {
        val flows = HashMap<Pair<String, String>, MutableStateFlow<AttachmentState>>()
        val calls = ArrayList<String>()
        var gen = 0L
        val cachedAtRepair = ArrayList<Decoded?>()
        fun flow(replyKey: String, path: String) = flows.getOrPut(replyKey to path) { MutableStateFlow(AttachmentState.Loading) }
        override fun state(replyKey: String, path: String): Flow<AttachmentState> {
            record("state $replyKey $path")
            return flow(replyKey, path)
        }
        override fun retry(replyKey: String, path: String) {
            record("retry $replyKey $path")
        }
        override fun generation(replyKey: String, path: String): Long {
            record("generation $replyKey $path")
            return gen
        }
        override fun repair(replyKey: String, path: String, digest: String, generation: Long) {
            record("repair4 $replyKey $path $digest $generation")
            cachedAtRepair += cache.get("agent:$digest")
        }
        override fun repair(replyKey: String, path: String, digest: String) {
            record("repair3 $replyKey $path $digest")
        }
        private fun record(call: String) {
            calls += call
            if (Looper.myLooper() !== Looper.getMainLooper()) offMain += call
        }
        fun of(kind: String) = calls.filter { it.startsWith("$kind ") }
        fun asked() = of("repair4") + of("repair3") + of("retry")
        fun bind(path: String, digest: String) {
            flow("r1", path).value = AttachmentState.Bound(digest)
        }
    }

    @Composable
    private fun Themed(content: @Composable () -> Unit) =
        ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false, content = content)

    /** The real list with the store and the cache; [open] records into [opened] unless null. The row's file work runs on [fileWork]. */
    @Composable
    private fun Host(
        items: List<ChatItem>,
        attachments: Attachments?,
        clipboard: Clipboard = FakeClipboard(),
        open: ((ViewerImage) -> Unit)? = { opened += it },
    ) = Themed {
        CompositionLocalProvider(
            LocalClipboard provides clipboard,
            LocalImageStore provides store,
            LocalThumbCache provides cache,
            LocalImageOpen provides open,
            LocalAttachments provides attachments,
            LocalAttachmentIo provides fileWork,
        ) {
            MessageList(
                items, null, emptyMap(), answering = false, actions = object : ChatActions {}, onCancel = {}, onStep = {},
                listState = rememberLazyListState(), contentPadding = PaddingValues(), zone = ZoneOffset.UTC, today = FIXED_TODAY,
                modifier = Modifier.background(MaterialTheme.colorScheme.surface),
            )
        }
    }

    /** The real chat screen with the store and the cache; it provides `LocalAttachments` and the viewer itself. */
    @Composable
    private fun Screen(items: List<ChatItem>, actions: ChatActions, clipboard: Clipboard = FakeClipboard(), coveredNow: () -> Boolean = { false }) = Themed {
        CompositionLocalProvider(LocalClipboard provides clipboard, LocalImageStore provides store, LocalThumbCache provides cache) {
            val state = ChatUiState("s", "Chat", StatusLine.IDLE, withLive(items, null) { FIXED_NOW }, ComposerMode.SEND_DISABLED, "")
            ChatScreen(state, actions, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY, coveredNow = coveredNow)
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

    /**
     * Waits until [condition] holds or [fake] was asked for a repair or a fetch, at most 10 s, then lets the row draw. It
     * never fails itself: the assertions after it name the state that is wrong, also when the awaited event never came.
     */
    private fun await(fake: FakeAttachments? = null, condition: () -> Boolean) {
        try {
            rule.waitUntil(10_000) { condition() || fake?.asked()?.isNotEmpty() == true }
        } catch (_: ComposeTimeoutException) {
            // the assertions after it name what is wrong
        }
        rule.waitForIdle()
        assertHoldsKept()
    }

    /** Waits until [n] decodes have finished (each puts once) and checks that exactly [n] did. */
    private fun waitDecodes(n: Int, fake: FakeAttachments? = null) {
        await(fake) { cache.putCount() >= n }
        fake?.let { assertEquals(emptyList<String>(), it.asked()) }
        assertEquals("finished decodes", n, cache.putCount())
    }

    private fun workers() = decodeWork.coroutineContext.job.children.count()

    /** The tile of [key] shows exactly [status] and exactly [buttons]; no picture. */
    private fun assertTile(status: String?, buttons: List<String>, key: String = "r1/a0", name: String = "chart.png") {
        rule.waitForIdle()
        for (line in statusLines) assertEquals("$line for $status", if (line == status) 1 else 0, count(hasText(line) and inTile(key)))
        assertEquals(1, count(hasContentDescription("File: $name") and inTile(key)))
        assertEquals("buttons for $status", buttons.size, count(hasClickAction() and inTile(key)))
        for (b in buttons) assertEquals(b, 1, count(hasText(b) and inTile(key)))
        assertEquals(0, count(imageRole and inTile(key)))
    }

    /** The tile of [key] is the drawn picture: no status line, no button but the picture itself (when it opens). */
    private fun assertShown(key: String = "r1/a0", name: String = "chart.png", clickable: Boolean = true) {
        rule.waitForIdle()
        for (line in statusLines) assertEquals(line, 0, count(hasText(line) and inTile(key)))
        assertEquals(0, count(hasText(copy) and inTile(key)))
        assertEquals(1, count(imageRole and inTile(key)))
        assertEquals(1, count(imageRole and hasContentDescription("Image: $name") and inTile(key)))
        assertEquals(if (clickable) 1 else 0, count(hasClickAction() and inTile(key)))
    }

    private fun tap(label: String, key: String = "r1/a0") = rule.onNode(hasText(label) and inTile(key), useUnmergedTree = true).performClick()

    /** The Retry button's click action: invoked in one UI turn, it acts before any queued work runs. */
    private fun retryAction(key: String = "r1/a0"): () -> Boolean =
        rule.onNode(hasText(retry) and hasClickAction() and inTile(key)).fetchSemanticsNode().config[SemanticsActions.OnClick].action!!

    private fun assertHoldsKept() {
        assertFalse("the gate hold let go by itself after $HOLD_MINUTES minutes: no test releases it that late", expired.get())
        assertFalse("file work was held past its $HOLD_MINUTES minutes: no test holds it that long", fileWork.outlived)
    }

    /**
     * Takes the process-wide decode gate with a decode that blocks until [held] counts down, so every other decode waits
     * for the gate as under contention and gives up after [ImageLimits.GATE_WAIT_MS]. The bound is far above any wait of
     * a test, so a loaded machine never reaches it; a hold that runs into it is reported by [assertHoldsKept].
     */
    private fun holdGate() {
        rule.waitUntil(10_000) { workers() == 0 } // no decode of an earlier step is left, so the holder adds exactly one
        val entered = CountDownLatch(1)
        holder = CoroutineScope(Dispatchers.Default).async {
            decodeBounded(context, ImageInput.Bytes(png(4, 4)), 10, false, DecodeLimits()) { source, listener ->
                entered.countDown()
                if (!held.await(HOLD_MINUTES, TimeUnit.MINUTES)) expired.set(true)
                ImageDecoder.decodeBitmap(source, listener)
            }
        }
        assertTrue(entered.await(10, TimeUnit.SECONDS))
        assertEquals(1, workers())
    }

    private fun releaseGate() {
        assertHoldsKept()
        held.countDown()
        runBlocking { withTimeout(10_000) { holder!!.await() } }
        rule.waitUntil(10_000) { workers() == 0 }
    }

    // ---- the row's file work ----

    /**
     * The dispatcher of the row's file work for one test, given to every [Host] as `LocalAttachmentIo`: each
     * `withContext` the row does for its store is one entry, counted in [entered]. While it holds, the blocks are
     * queued and nothing runs them, so no thread is occupied. [release] lets the queued blocks go and returns once
     * they have run; until the next [hold] every block passes straight through. Both run on [lane], which no decode
     * gate holder occupies, so a test that holds the gate does not hold the row's file work back. Each entry also
     * keeps the job of the coroutine that dispatched it ([launchOf]). The work itself is the row's own, so what a
     * held Retry reads is the same file, only later.
     */
    private class FileWork : CoroutineDispatcher() {
        /**
         * Where a block runs once the barrier lets it go or passes it through: a view of `Dispatchers.IO` that counts
         * its own parallelism (one), so it takes no permit of the pool itself. A decode gate holder blocks a thread of
         * that pool for as long as the gate is held; the row's file work must not queue behind it.
         */
        private val lane = Dispatchers.IO.limitedParallelism(1)

        private val lock = Any()
        private val queued = ArrayList<Pair<Runnable, Long>>() // each held block and the moment it was held
        private val launches = ArrayList<Job?>() // per entry since the last hold: the job of the coroutine that dispatched it
        private var holding = false

        /** How much file work the row dispatched since the last [hold], held or passed. */
        @Volatile
        var entered = 0
            private set

        /** Set when a block ran after being held past [HOLD_MINUTES]; [assertHoldsKept] fails the test for it. */
        @Volatile
        var outlived = false
            private set

        /** From now on every block is queued until [release]; [entered] and [launchOf] count from here. */
        fun hold() = synchronized(lock) {
            holding = true
            entered = 0
            launches.clear()
        }

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            synchronized(lock) {
                entered++
                launches += context.job.parent // the withContext is a child of the coroutine that the row launched
                if (holding) queued += block to System.nanoTime() else lane.dispatch(context, block)
            }
        }

        /**
         * The job of the coroutine that dispatched entry [n] since the last [hold]: the parent of the job of that
         * `withContext`, so the launch, not the child that runs the block on the lane. The child ends when its block
         * has run; the launch ends when what follows the `withContext` in the body of the launch has run.
         */
        fun launchOf(n: Int): Job = synchronized(lock) {
            requireNotNull(launches.getOrNull(n - 1)) { "entry $n is not the withContext of a coroutine the row launched" }
        }

        /** Lets every held block go, and returns when each has run. */
        fun release() {
            val done = synchronized(lock) {
                holding = false
                CountDownLatch(queued.size).also { done ->
                    queued.forEach { (block, since) -> lane.dispatch(EmptyCoroutineContext) { run(block, since, done) } }
                    queued.clear()
                }
            }
            assertTrue("the held file work did not run in 10 s", done.await(10, TimeUnit.SECONDS))
        }

        private fun run(block: Runnable, since: Long, done: CountDownLatch) {
            try {
                if (System.nanoTime() - since > TimeUnit.MINUTES.toNanos(HOLD_MINUTES)) outlived = true
                block.run()
            } finally {
                done.countDown()
            }
        }
    }

    /**
     * Waits until [n] entries of the row's file work have reached [fileWork], 10 s at most, then checks that exactly
     * [n] did. A row that ran its file work on `Dispatchers.IO` itself never enters it, so the check fails by its count.
     */
    private fun awaitFileWork(n: Int) {
        try {
            rule.waitUntil(10_000) { fileWork.entered >= n }
        } catch (_: ComposeTimeoutException) {
            // the assertion after it names what is wrong
        }
        assertEquals("entries of the row's file work", n, fileWork.entered)
        assertHoldsKept()
    }

    /**
     * With the frame clock paused (`autoAdvance` false): runs what the main dispatcher has queued, no frame, until
     * the Retry's launch has ended, 10 s at most, and checks how it ended. The launch is the coroutine the tap
     * started; the read of the file is a child of it, and what follows that read runs on the main dispatcher. With a
     * valid file the last step of the launch admits the attempt; without one it repairs. That the launch completed,
     * was not cancelled and asked nothing says the read returned and the attempt is admitted. The end of the child,
     * or a dispatch back to the main dispatcher, says only that the read returned. The new attempt is not composed
     * yet: its recomposition waits for a frame, which does not pass.
     */
    private fun awaitAdmission(fake: FakeAttachments) {
        val launch = fileWork.launchOf(1) // the first entry after the hold is the Retry's read
        try {
            rule.waitUntil(10_000) { launch.isCompleted }
        } catch (_: ComposeTimeoutException) {
            // the assertion after it names what is wrong
        }
        assertTrue(
            "the Retry's launch completed normally without a frame: its read returned and the attempt is admitted",
            launch.isCompleted && !launch.isCancelled,
        )
        assertEquals("the launch asked nothing: it admitted an attempt and did not repair", emptyList<String>(), fake.asked())
        assertTrue("the admitted attempt is not composed yet: its recomposition waits for a frame", rule.hasPendingWork())
    }

    // ---- tests ----

    @Test
    fun fixturesClassifyAsIntended() {
        val photo = png(3000, 2000)
        assertTrue(decode(photo, AgentRowLimits) is Decoded.Ok)
        assertEquals(ImageFailure.TOO_LARGE, decode(photo, ReplyLimits).reason())
        assertEquals(ImageFailure.TOO_LARGE, decode(header(6000, 4001), AgentRowLimits).reason())
        assertNotEquals(ImageFailure.TOO_LARGE, decode(header(6000, 4001), DecodeLimits()).reason())
        assertEquals(ImageFailure.UNREADABLE, decode(broken, AgentRowLimits).reason())
        assertEquals(ImageFailure.NOT_AN_IMAGE, decode(text, AgentRowLimits).reason())
    }

    @Test
    fun tiles() {
        val fake = FakeAttachments()
        rule.setContent { Host(listOf(reply("r1", "MEDIA:$chart\nMEDIA:$pdf")), fake) }
        val coordinator = listOf(
            AttachmentState.Loading to loading,
            AttachmentState.Off to "On the server, not shown here",
            AttachmentState.Unavailable to "Cannot fetch from the picture folders",
            AttachmentState.Failed to failed,
            AttachmentState.TooLarge to "Too large to load",
            AttachmentState.NotPicture to "Not a supported picture",
        )
        for ((state, line) in coordinator) {
            fake.flow("r1", chart).value = state
            val retries = state == AttachmentState.Unavailable || state == AttachmentState.Failed
            assertTile(line, if (retries) listOf(copy, retry) else listOf(copy))
        }
        // Bound: the decode decides. Large, Failed (row-local), then Shown, which has no Copy file path.
        fake.bind(chart, put(header(6000, 4001)))
        waitDecodes(1)
        assertTile(large, listOf(copy, open))
        fake.bind(chart, put(broken))
        waitDecodes(2)
        assertTile(failed, listOf(copy, retry))
        fake.bind(chart, put(png(300, 200)))
        waitDecodes(3)
        assertShown()
        // The FILE tile: no status line, Copy file path only.
        assertTile(null, listOf(copy), key = "r1/a1", name = "report.pdf")
        assertEquals(listOf("state r1 $chart"), fake.calls)
    }

    @Test
    fun copyFilePath() {
        val path = "/srv/out/deep/folder/huge.png"
        val clipboard = FakeClipboard()
        val fake = FakeAttachments()
        fake.flow("r1", path).value = AttachmentState.Bound(put(header(6000, 4001)))
        rule.setContent { Host(listOf(reply("r1", "MEDIA:$path")), fake, clipboard) }
        waitDecodes(1)
        tap(copy)
        rule.waitForIdle()
        assertEquals(listOf<String?>(path), clipboard.writes)
    }

    @Test
    fun fileAttachmentSendsNoRequest() {
        val fake = FakeAttachments()
        rule.setContent { Host(listOf(reply("r1", "MEDIA:$pdf")), fake) }
        assertTile(null, listOf(copy), name = "report.pdf")
        assertEquals(emptyList<String>(), fake.calls)
    }

    @Test
    fun shownHasImageRoleAndLabel() {
        val fake = FakeAttachments()
        fake.bind(chart, put(png(300, 200)))
        rule.setContent { Host(listOf(reply("r1", "Here it is.\nMEDIA:$chart")), fake) }
        waitDecodes(1)
        val images = rule.onAllNodes(imageRole and inTile("r1/a0"), useUnmergedTree = true).fetchSemanticsNodes()
        assertEquals(1, images.size)
        assertEquals(listOf("Image: chart.png"), images[0].config[SemanticsProperties.ContentDescription])
        assertEquals(1, count(imageRole)) // the only one on the screen
        // The merged tree, which the harness reads: one clickable node, the box, with the picture's label and its own role.
        val merged = rule.onAllNodes(hasClickAction() and inTile("r1/a0")).fetchSemanticsNodes()
        assertEquals(1, merged.size)
        assertEquals(listOf("Image: chart.png"), merged[0].config[SemanticsProperties.ContentDescription])
        assertEquals(Role.Button, merged[0].config[SemanticsProperties.Role])
    }

    @Test
    fun chartIsShownAndHugePictureIsLarge() {
        val fake = FakeAttachments()
        fake.bind(chart, put(png(3000, 2000)))
        fake.bind(huge, put(header(6000, 4001)))
        rule.setContent { Host(listOf(reply("r1", "MEDIA:$chart\nMEDIA:$huge")), fake) }
        waitDecodes(2)
        assertShown("r1/a0")
        assertTile(large, listOf(copy, open), key = "r1/a1", name = "huge.png")
    }

    @Test
    fun largeOpensViewer() {
        val digest = put(header(6000, 4001))
        val fake = FakeAttachments()
        fake.bind(huge, digest)
        rule.setContent { Host(listOf(reply("r1", "MEDIA:$huge")), fake) }
        waitDecodes(1)
        tap(large)
        rule.onNode(hasContentDescription("File: huge.png"), useUnmergedTree = true).performClick()
        rule.waitForIdle()
        assertEquals(emptyList<ViewerImage>(), opened)
        tap(open)
        rule.waitForIdle()
        assertEquals(listOf<ViewerImage>(ViewerImage.Stored(digest)), opened)
    }

    /** With a recording `LocalImageOpen`; without one the picture is drawn but not clickable. */
    @Test
    fun tapOpensViewer() {
        val digest = put(png(300, 200))
        val fake = FakeAttachments()
        fake.bind(chart, digest)
        var withViewer by mutableStateOf(false)
        rule.setContent { Host(listOf(reply("r1", "MEDIA:$chart")), fake, open = if (withViewer) ({ opened += it }) else null) }
        waitDecodes(1)
        assertShown(clickable = false)
        withViewer = true
        rule.waitForIdle()
        assertShown()
        rule.onNode(imageRole and inTile("r1/a0"), useUnmergedTree = true).performClick()
        rule.waitForIdle()
        assertEquals(listOf<ViewerImage>(ViewerImage.Stored(digest)), opened)
    }

    @Test
    fun missingFileShowsFailed() {
        val digest = "a".repeat(64)
        val fake = FakeAttachments()
        fake.gen = 5
        fake.bind(chart, digest)
        rule.setContent { Host(listOf(reply("r1", "MEDIA:$chart")), fake) }
        waitDecodes(1)
        assertTile(failed, listOf(copy, retry))
        assertEquals(listOf("state r1 $chart"), fake.calls)
        val tapRetry = retryAction()
        rule.runOnUiThread {
            tapRetry()
            assertEquals("the generation is read inside the tap", listOf("generation r1 $chart"), fake.of("generation"))
            fake.gen = 6 // before any queued work runs
        }
        await(fake) { false }
        assertEquals(listOf("repair4 r1 $chart $digest 5"), fake.of("repair4"))
        assertTile(failed, listOf(copy, retry)) // the row, not the coordinator: no decode is pending
        assertEquals(1, cache.putCount()) // and none ran
        // That attempt ended, so a later Retry starts another one.
        tap(retry)
        await { fake.of("repair4").size == 2 }
        assertEquals(listOf("repair4 r1 $chart $digest 5", "repair4 r1 $chart $digest 6"), fake.of("repair4"))
    }

    @Test
    fun nullReadRetryEvictsAtTheTapAndAgainBeforeRepair() {
        val digest = "a".repeat(64)
        val key = "agent:$digest"
        val fake = FakeAttachments()
        fake.bind(chart, digest)
        rule.setContent { Host(listOf(reply("r1", "MEDIA:$chart")), fake) }
        waitDecodes(1) // the missing file's failure is cached
        val tapRetry = retryAction()
        rule.runOnUiThread {
            tapRetry()
            assertNull("evicted at the tap", cache.get(key))
            cache.put(key, Decoded.Failed(ImageFailure.UNREADABLE)) // another row's, back before the read returns
        }
        await(fake) { false }
        assertEquals(listOf<Decoded?>(null), fake.cachedAtRepair)
        assertEquals(2, cache.putCount()) // the first decode and the put above: the Retry decoded nothing
    }

    @Test
    fun twoActivationsInOneTurnStartOneRetry() {
        val digest = put(broken)
        val fake = FakeAttachments()
        fake.bind(chart, digest)
        rule.setContent { Host(listOf(reply("r1", "MEDIA:$chart")), fake) }
        waitDecodes(1)
        val tapRetry = retryAction()
        rule.runOnUiThread {
            tapRetry()
            tapRetry()
            assertEquals("one generation read", 1, fake.of("generation").size)
        }
        waitDecodes(2, fake) // one validation, one decode
        assertTile(failed, listOf(copy, retry))
        assertEquals(1, fake.of("generation").size)
        // A later Retry after that unreadable result works again.
        tap(retry)
        waitDecodes(3, fake)
        assertEquals(2, fake.of("generation").size)
    }

    @Test
    fun activationWhileTheRetryValidatesDoesNothing() {
        val digest = "a".repeat(64)
        val fake = FakeAttachments()
        fake.bind(chart, digest)
        rule.setContent { Host(listOf(reply("r1", "MEDIA:$chart")), fake) }
        waitDecodes(1)
        fileWork.hold()
        tap(retry)
        awaitFileWork(1) // the Retry's read of its file is queued: it has not run
        assertTile(failed, listOf(copy, retry)) // the read has not returned: the row still offers Retry
        tap(retry)
        assertEquals("one generation read", 1, fake.of("generation").size)
        assertEquals("one read dispatched", 1, fileWork.entered)
        fileWork.release()
        await { fake.of("repair4").isNotEmpty() }
        assertEquals(1, fake.of("repair4").size)
        assertEquals(1, fake.of("generation").size)
        assertEquals("the file was read once", 1, fileWork.entered)
    }

    /**
     * The Retry button stays on screen until the next frame composes the attempt that the read admitted. The frame
     * clock is paused: the read is let go, and its continuation runs on the main dispatcher without a frame. The
     * attempt is admitted then, and only the claim holds the button back until the frame replaces the tile. The test
     * waits until the launch of that Retry has completed normally ([awaitAdmission]), checks that the old tile is
     * still attached and that the admitted attempt has not looked its file up, taps that Retry once, and checks that
     * exactly one decode ran afterwards.
     */
    @Test
    fun activationWhileTheRetryIsAdmittedDoesNothing() {
        val digest = put(broken)
        val fake = FakeAttachments()
        fake.bind(chart, digest)
        rule.setContent { Host(listOf(reply("r1", "MEDIA:$chart")), fake) }
        waitDecodes(1)
        rule.mainClock.autoAdvance = false // no frame unless the test advances the clock
        try {
            fileWork.hold()
            val tapRetry = retryAction()
            rule.runOnUiThread { tapRetry() }
            awaitFileWork(1)
            assertFalse("nothing of the row waits for a frame while its read is held", rule.hasPendingWork())
            fileWork.release() // the read returns on the lane; its continuation is queued for the main dispatcher
            awaitAdmission(fake)
            assertTile(failed, listOf(copy, retry)) // the old tile, with its Retry, is still attached
            assertEquals("the admitted attempt has not looked its file up", 1, fileWork.entered)
            assertEquals(1, cache.putCount())
            rule.runOnUiThread { retryAction()() } // the still attached Retry, once
            assertEquals("one generation read", 1, fake.of("generation").size)
            assertEquals(1, fileWork.entered)
        } finally {
            rule.mainClock.autoAdvance = true
        }
        waitDecodes(2, fake) // one decode ran after the admission
        assertTile(failed, listOf(copy, retry))
        assertEquals("one read and one file lookup", 2, fileWork.entered)
        assertEquals(1, fake.of("generation").size)
        // That attempt ended, so a later Retry starts another one.
        tap(retry)
        waitDecodes(3, fake)
        assertEquals(2, fake.of("generation").size)
        assertEquals("two reads and two file lookups", 4, fileWork.entered)
    }

    /** A Retry that would repair (its file is missing) and one that would find no picture: another digest takes the row. */
    @Test
    fun retryOfAReplacedDigestAppliesNothing() {
        val old = "a".repeat(64)
        val new = put(broken)
        val fake = FakeAttachments()
        fake.bind(chart, old)
        rule.setContent { Host(listOf(reply("r1", "MEDIA:$chart")), fake) }
        waitDecodes(1)
        // Replaced while the old Retry validates.
        fileWork.hold()
        tap(retry)
        awaitFileWork(1)
        fake.bind(chart, new)
        awaitFileWork(2) // the new binding's own decode looks its file up: held too
        assertTile(loading, listOf(copy)) // the row shows the new binding, before the old read can return
        fileWork.release()
        waitDecodes(2, fake)
        assertTile(failed, listOf(copy, retry))
        tap(retry) // not claimed by the old attempt
        waitDecodes(3, fake)
        assertEquals(2, fake.of("generation").size)
        assertEquals("the old read, the new binding's lookups and its Retry's read", 4, fileWork.entered)
        // Replaced while the old Retry decodes: the old decode would find no picture and repair.
        fake.bind(chart, put(text))
        waitDecodes(4, fake)
        holdGate()
        tap(retry)
        await(fake) { workers() == 2 }
        assertEquals("the Retry's decode waits for the gate", 2, workers())
        fake.bind(chart, "b".repeat(64))
        waitDecodes(5, fake) // the missing file needs no gate
        releaseGate() // the old Retry's decode, abandoned with its digest, ends without a result
        assertEquals(emptyList<String>(), fake.asked())
        assertEquals(5, cache.putCount())
    }

    @Test
    fun retryOfAReplacedPathAppliesNothing() {
        val other = "/srv/out/other.png"
        val fake = FakeAttachments()
        fake.bind(chart, "a".repeat(64))
        fake.bind(other, put(broken))
        var items by mutableStateOf(listOf<ChatItem>(reply("r1", "MEDIA:$chart")))
        rule.setContent { Host(items, fake) }
        waitDecodes(1)
        fileWork.hold()
        tap(retry)
        awaitFileWork(1)
        items = listOf(reply("r1", "MEDIA:$other")) // the same slot, another path
        awaitFileWork(2) // the new path's own decode looks its file up: held too
        assertTile(loading, listOf(copy), name = "other.png")
        fileWork.release()
        waitDecodes(2, fake)
        tap(retry)
        waitDecodes(3, fake)
        assertEquals(listOf("generation r1 $chart", "generation r1 $other"), fake.of("generation"))
        assertEquals("the old read, the new path's lookups and its Retry's read", 4, fileWork.entered)
    }

    @Test
    fun retryOfARowThatLeftAppliesNothing() {
        val other = "/srv/out/other.png"
        val fake = FakeAttachments()
        fake.bind(chart, "a".repeat(64))
        fake.flow("r2", other).value = AttachmentState.Bound(put(broken))
        var items by mutableStateOf(listOf<ChatItem>(reply("r1", "MEDIA:$chart"), reply("r2", "MEDIA:$other")))
        rule.setContent { Host(items, fake) }
        waitDecodes(2)
        fileWork.hold()
        tap(retry, "r1/a0")
        awaitFileWork(1)
        items = items.drop(1) // the row leaves
        rule.waitForIdle()
        assertEquals(0, count(hasTestTag("attachment:r1/a0")))
        fileWork.release()
        tap(retry, "r2/a0") // a whole Retry of the row that stayed passes meanwhile
        waitDecodes(3, fake)
        assertEquals(listOf("generation r1 $chart", "generation r2 $other"), fake.of("generation"))
        assertEquals("both reads and the second row's lookup", 3, fileWork.entered)
    }

    /** A good picture whose first result is a [reason] that another row cached; another one is cached before the Retry's decode. */
    private fun retryOverACachedFailure(reason: ImageFailure) {
        val digest = put(png(300, 200))
        val key = "agent:$digest"
        cache.put(key, Decoded.Failed(reason))
        val fake = FakeAttachments()
        fake.bind(chart, digest)
        rule.setContent { Host(listOf(reply("r1", "MEDIA:$chart")), fake) }
        assertTile(failed, listOf(copy, retry))
        val tapRetry = retryAction()
        rule.runOnUiThread {
            tapRetry()
            cache.put(key, Decoded.Failed(reason)) // between the tap and the new attempt's decode
        }
        await(fake) { count(imageRole) == 1 }
        assertEquals("nothing is asked for another row's result", emptyList<String>(), fake.asked())
        assertShown()
        assertTrue("the fresh result is cached", cache.get(key) is Decoded.Ok)
        assertEquals(1, fake.of("generation").size)
    }

    @Test
    fun validatedRetryDecodesAfreshOverAnotherRowsTimeout() = retryOverACachedFailure(ImageFailure.UNREADABLE)

    @Test
    fun validatedRetryIgnoresAnotherRowsNotAPicture() = retryOverACachedFailure(ImageFailure.NOT_AN_IMAGE)

    /**
     * The other row's failure is put back after the Retry's read returned and its attempt was admitted, and before
     * that attempt's decode is composed: the frame clock is paused in between. An attempt that looked the cache up
     * then would find that failure; it must decode afresh. The launch of that Retry has completed normally
     * ([awaitAdmission]) when the failure is put back. The test checks that the old tile is still attached and that
     * the admitted attempt has not looked its file up, puts the failure back once, and checks what was drawn.
     */
    @Test
    fun validatedRetryMissesAFailurePutBackAfterItWasAdmitted() {
        val digest = put(png(300, 200))
        val key = "agent:$digest"
        cache.put(key, Decoded.Failed(ImageFailure.UNREADABLE))
        val fake = FakeAttachments()
        fake.bind(chart, digest)
        rule.setContent { Host(listOf(reply("r1", "MEDIA:$chart")), fake) }
        assertTile(failed, listOf(copy, retry))
        rule.mainClock.autoAdvance = false // no frame unless the test advances the clock
        try {
            fileWork.hold()
            val tapRetry = retryAction()
            rule.runOnUiThread { tapRetry() }
            awaitFileWork(1)
            assertFalse("nothing of the row waits for a frame while its read is held", rule.hasPendingWork())
            fileWork.release() // the read returns on the lane; its continuation is queued for the main dispatcher
            awaitAdmission(fake)
            assertTile(failed, listOf(copy, retry))
            assertEquals("the admitted attempt has not looked its file up", 1, fileWork.entered)
            cache.put(key, Decoded.Failed(ImageFailure.UNREADABLE)) // another row's, in that interval
        } finally {
            rule.mainClock.autoAdvance = true
        }
        await(fake) { count(imageRole) == 1 }
        assertShown()
        assertEquals(emptyList<String>(), fake.asked())
        assertEquals("one read and one file lookup", 2, fileWork.entered)
        assertEquals("the test's two puts and the attempt's own result", 3, cache.putCount())
        assertTrue("the fresh result is cached", cache.get(key) is Decoded.Ok)
        assertEquals(1, fake.of("generation").size)
    }

    @Test
    fun failedDecodeKeepsBindingOnEveryRetry() {
        val digest = put(broken)
        val key = "agent:$digest"
        val fake = FakeAttachments()
        fake.bind(chart, digest)
        rule.setContent { Host(listOf(reply("r1", "MEDIA:$chart")), fake) }
        waitDecodes(1)
        assertTile(failed, listOf(copy, retry))
        for (n in 2..3) {
            val tapRetry = retryAction()
            rule.runOnUiThread {
                tapRetry()
                // In the turn of the tap, before any queued work runs: the failure that the attempt before cached is gone.
                assertNull("the failure of the attempt before is evicted at the tap", cache.get(key))
            }
            waitDecodes(n, fake) // no repair, no fetch; the cache missed: a new decode ran
            assertTile(failed, listOf(copy, retry))
        }
        assertEquals(emptyList<String>(), fake.of("repair4") + fake.of("repair3") + fake.of("retry"))
        assertNotNull(store.file(digest))
    }

    /** The real gate: held by the test, the row's decodes time out on the compose clock; released, the next succeeds. */
    @Test
    fun timedOutDecodeKeepsBindingOnEveryRetry() {
        val digest = put(png(300, 200))
        val fake = FakeAttachments()
        fake.bind(chart, digest)
        holdGate()
        rule.setContent { Host(listOf(reply("r1", "MEDIA:$chart")), fake) }
        for (n in 1..2) {
            if (n > 1) tap(retry)
            await(fake) { workers() == 2 }
            assertEquals(emptyList<String>(), fake.asked())
            assertEquals("the row's decode waits for the gate", 2, workers())
            assertEquals(n - 1, cache.putCount())
            assertTile(loading, listOf(copy)) // while that decode is pending
            rule.mainClock.advanceTimeBy(ImageLimits.GATE_WAIT_MS)
            waitDecodes(n, fake)
            assertEquals(ImageFailure.UNREADABLE, cache.get("agent:$digest")?.reason())
            assertTile(failed, listOf(copy, retry))
            await { workers() == 1 }
            assertEquals("the abandoned worker is gone; the gate is still held", 1, workers())
        }
        releaseGate()
        tap(retry)
        waitDecodes(3, fake)
        assertShown()
        assertEquals(listOf("state r1 $chart"), fake.of("state"))
        assertEquals(emptyList<String>(), fake.of("repair4") + fake.of("repair3") + fake.of("retry"))
        assertNotNull(store.file(digest))
    }

    @Test
    fun notAnImageOnRetryRepairs() {
        val digest = put(text)
        val fake = FakeAttachments()
        fake.bind(chart, digest)
        rule.setContent { Host(listOf(reply("r1", "MEDIA:$chart")), fake) }
        waitDecodes(1)
        assertTile(failed, listOf(copy, retry))
        assertEquals(listOf("state r1 $chart"), fake.calls) // a first NOT_AN_IMAGE calls nothing
        fake.gen = 7
        tap(retry)
        waitDecodes(2)
        await(fake) { false }
        assertEquals(listOf("repair4 r1 $chart $digest 7"), fake.of("repair4"))
        assertEquals(listOf<Decoded?>(null), fake.cachedAtRepair)
        assertNull(cache.get("agent:$digest"))
        // The coordinator shows Failed, then a new fetch binds the same digest: decoded anew, not the cached failure.
        fake.flow("r1", chart).value = AttachmentState.Failed
        rule.waitForIdle()
        fake.bind(chart, digest)
        waitDecodes(3)
        assertEquals(1, fake.of("repair4").size)
        assertEquals(emptyList<String>(), fake.of("repair3") + fake.of("retry"))
    }

    @Test
    fun repairCarriesTheGenerationReadAtRetry() {
        val digest = put(text)
        val fake = FakeAttachments()
        fake.bind(chart, digest)
        rule.setContent { Host(listOf(reply("r1", "MEDIA:$chart")), fake) }
        waitDecodes(1)
        val tapRetry = retryAction()
        holdGate()
        fake.gen = 3
        rule.runOnUiThread {
            tapRetry()
            assertEquals("the generation is read inside the tap", 1, fake.of("generation").size)
            fake.gen = 4 // before any queued work runs
        }
        await(fake) { workers() == 2 }
        assertEquals("the Retry's decode waits for the gate", 2, workers())
        fake.gen = 5 // another collector repaired and a new fetch bound meanwhile
        releaseGate()
        await(fake) { false }
        assertEquals(listOf("repair4 r1 $chart $digest 3"), fake.of("repair4"))
        assertEquals(1, fake.of("generation").size)
        assertEquals(emptyList<String>(), fake.of("repair3") + fake.of("retry"))
        // The attempt that repaired ended too: a later Retry reads the generation anew.
        tap(retry)
        await { fake.of("repair4").size == 2 }
        assertEquals(listOf("repair4 r1 $chart $digest 3", "repair4 r1 $chart $digest 5"), fake.of("repair4"))
    }

    @Test
    fun unhashedFileRepairsAndWaitsForRetry() {
        val digest = put(png(300, 200))
        store.file(digest)!!.writeBytes(text) // no longer hashes to its name, and does not decode
        val fake = FakeAttachments()
        fake.gen = 2
        fake.bind(chart, digest)
        rule.setContent { Host(listOf(reply("r1", "MEDIA:$chart")), fake) }
        waitDecodes(1)
        assertTile(failed, listOf(copy, retry))
        fileWork.hold()
        tap(retry)
        awaitFileWork(1)
        // Still the row's Failed while its read is held: no attempt was started before the file is validated (an early
        // bump would draw Loading), so no decode is running either.
        assertTile(failed, listOf(copy, retry))
        assertEquals(1, cache.putCount())
        fileWork.release()
        await(fake) { false }
        assertEquals(listOf("repair4 r1 $chart $digest 2"), fake.of("repair4"))
        assertTile(failed, listOf(copy, retry))
        assertEquals(1, cache.putCount())
        assertEquals("the file was read once and no decode looked it up", 1, fileWork.entered)
        assertEquals(emptyList<String>(), fake.of("retry"))
        fake.flow("r1", chart).value = AttachmentState.Failed
        assertTile(failed, listOf(copy, retry))
        assertEquals(1, fake.of("repair4").size)
        assertEquals(emptyList<String>(), fake.of("retry"))
        tap(retry)
        rule.waitForIdle()
        assertEquals(listOf("retry r1 $chart"), fake.of("retry"))
        assertEquals(1, fake.of("repair4").size)
        assertEquals(1, cache.putCount())
    }

    @Test
    fun cacheHitDrawsWithoutTheFile() {
        val digest = "c".repeat(64)
        cache.put("agent:$digest", Decoded.Ok(Bitmap.createBitmap(30, 20, Bitmap.Config.ARGB_8888)))
        val fake = FakeAttachments()
        fake.bind(chart, digest)
        rule.setContent { Host(listOf(reply("r1", "MEDIA:$chart")), fake) }
        assertShown()
        assertNull(store.file(digest))
    }

    @Test
    fun coveredChatDropsRowActions() {
        val fake = FakeAttachments()
        fake.bind(chart, put(broken))
        fake.bind(huge, put(header(6000, 4001)))
        val clipboard = FakeClipboard()
        val actions = object : ChatActions {
            override val attachments: Attachments = fake
        }
        var covered by mutableStateOf(true)
        rule.setContent { Screen(listOf(reply("r1", "MEDIA:$chart\nMEDIA:$huge")), actions, clipboard, coveredNow = { covered }) }
        waitDecodes(2)
        assertTile(failed, listOf(copy, retry), key = "r1/a0")
        assertTile(large, listOf(copy, open), key = "r1/a1", name = "huge.png")
        tap(retry, "r1/a0")
        tap(copy, "r1/a0")
        tap(copy, "r1/a1")
        tap(open, "r1/a1")
        rule.waitForIdle()
        assertEquals(emptyList<String?>(), clipboard.writes)
        assertEquals(emptyList<String>(), fake.of("generation") + fake.of("repair4") + fake.of("repair3") + fake.of("retry"))
        assertEquals(2, cache.putCount())
        assertEquals(0, count(hasContentDescription("Close image")))
        // The dropped press claimed nothing: uncovered, the same Retry starts.
        covered = false
        tap(retry, "r1/a0")
        waitDecodes(3, fake)
        assertEquals(1, fake.of("generation").size)
    }

    @Test
    fun tagOnlyCopyAndSelectGiveRawTagLine() {
        val text = "MEDIA:$chart"
        val fake = FakeAttachments()
        fake.bind(chart, put(png(300, 200)))
        val clipboard = FakeClipboard()
        rule.setContent { Screen(listOf(reply("r1", text)), object : ChatActions { override val attachments: Attachments = fake }, clipboard) }
        waitDecodes(1)
        assertShown()
        assertEquals(0, count(hasText(text)))
        rule.onNodeWithContentDescription("Copy").performClick()
        rule.waitForIdle()
        assertEquals(listOf<String?>(text), clipboard.writes)
        rule.onNodeWithContentDescription("Select text").performClick()
        rule.waitForIdle()
        assertEquals(1, count(hasText(text) and hasAnyAncestor(isDialog())))
    }

    @Test
    fun perBlockCopyAfterTagLine() {
        val code = "val x = 1"
        val fake = FakeAttachments()
        fake.bind(chart, put(png(300, 200)))
        val clipboard = FakeClipboard()
        rule.setContent { Screen(listOf(reply("r1", "MEDIA:$chart\n```kotlin\n$code\n```")), object : ChatActions { override val attachments: Attachments = fake }, clipboard) }
        waitDecodes(1)
        rule.onNodeWithContentDescription("Copy code").performClick()
        rule.waitForIdle()
        assertEquals(listOf<String?>(code), clipboard.writes)
    }

    @Test
    fun chatScreenProvidesTheActionsAttachments() {
        val fake = FakeAttachments()
        fake.flow("r1", chart).value = AttachmentState.Unavailable
        rule.setContent { Screen(listOf(reply("r1", "MEDIA:$chart")), object : ChatActions { override val attachments: Attachments = fake }) }
        assertTile("Cannot fetch from the picture folders", listOf(copy, retry))
        assertEquals(listOf("state r1 $chart"), fake.of("state"))
    }

    @Test
    fun viewModelOffersOneAttachmentsPerChat() {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse.Builder().code(500).build()
        }
        server.start()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val stores = List(2) { ViewModelStore() }
        try {
            fun connected(imageStore: ImageStore?): Connected {
                val api = HermesApi(server.url("/").toString(), "secret-key")
                val queue = SendQueue(api, db, { _, _ -> }, System::currentTimeMillis)
                val repo = ChatRepository(api, db, System::currentTimeMillis, queue)
                return Connected(
                    Credentials(server.url("/").toString(), "secret-key"), api, db, repo, queue, RunFollower(api, db, repo, scope),
                    AtomicBoolean(true), scope, imageStore = imageStore,
                )
            }
            fun vm(store: ViewModelStore, c: Connected) =
                ViewModelProvider.create(store, viewModelFactory { initializer { ChatViewModel("apofis-a", c) } })[ChatViewModel::class]
            val withStore = vm(stores[0], connected(store))
            val first = withStore.attachments
            assertNotNull(first)
            assertSame(first, withStore.attachments)
            assertSame(first, withStore.attachments)
            assertNull(vm(stores[1], connected(null)).attachments)
        } finally {
            stores.forEach { it.clear() }
            shadowOf(Looper.getMainLooper()).idle()
            scope.cancel()
            db.close()
            server.close()
        }
    }
}
