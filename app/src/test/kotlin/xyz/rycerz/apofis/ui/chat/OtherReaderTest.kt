@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")

package xyz.rycerz.apofis.ui.chat

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.ResolveInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Bundle
import android.view.ActionMode
import android.view.KeyEvent
import android.view.View
import android.view.Window
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.textclassifier.TextClassification
import android.view.textclassifier.TextClassificationManager
import android.view.textclassifier.TextClassifier
import android.view.textclassifier.TextSelection
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.LocalTextClassifierCoroutineContext
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToKeyAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.junit4.v2.createComposeRule as createQueuedComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.TextLayoutResult
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso
import java.io.File
import java.io.IOException
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.time.Duration
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import xyz.rycerz.apofis.R
import xyz.rycerz.apofis.api.ApiError
import xyz.rycerz.apofis.api.MessageDto
import xyz.rycerz.apofis.chat.ChatItem
import xyz.rycerz.apofis.chat.Command
import xyz.rycerz.apofis.chat.buildTranscript
import xyz.rycerz.apofis.images.Decoded
import xyz.rycerz.apofis.images.ImageStore
import xyz.rycerz.apofis.media.AttachmentState
import xyz.rycerz.apofis.media.Attachments
import xyz.rycerz.apofis.media.scanAttachments
import xyz.rycerz.apofis.settings.ThemeMode
import xyz.rycerz.apofis.sync.OtherAdmission
import xyz.rycerz.apofis.sync.OtherEntry
import xyz.rycerz.apofis.sync.OtherLease
import xyz.rycerz.apofis.sync.OtherPublication
import xyz.rycerz.apofis.sync.OtherReadSource
import xyz.rycerz.apofis.sync.OtherRef
import xyz.rycerz.apofis.sync.ReadPage
import xyz.rycerz.apofis.sync.otherKey
import xyz.rycerz.apofis.ui.FIXED_NOW
import xyz.rycerz.apofis.ui.FIXED_TODAY
import xyz.rycerz.apofis.ui.image.LocalImageOpen
import xyz.rycerz.apofis.ui.image.LocalImageStore
import xyz.rycerz.apofis.ui.image.LocalThumbCache
import xyz.rycerz.apofis.ui.image.ThumbCache
import xyz.rycerz.apofis.ui.image.ViewerImage
import xyz.rycerz.apofis.ui.markdown.MAX_CLIP_CHARS
import xyz.rycerz.apofis.ui.markdown.dataUrl
import xyz.rycerz.apofis.ui.markdown.pngBytes
import xyz.rycerz.apofis.ui.theme.ApofisTheme

/**
 * What both classes of this file share: the parents with their capabilities, the admission with its fake source, the two
 * clipboards with their marks, and the probes of the selection, its toolbar and the accessibility routes.
 */
abstract class ReaderPageFixture {
    abstract val rule: ComposeContentTestRule

    internal val app: Application = ApplicationProvider.getApplicationContext()
    internal val ref = OtherRef("tip-f", OtherLease(Any()), otherKey("tip-f"))
    internal val publication = MutableStateFlow<OtherPublication?>(OtherPublication(1, listOf(OtherEntry(ref, "Backup notes", false, false, 1.0, 2.0))))
    internal val admission = OtherAdmission(publication)
    private val scope = CoroutineScope(SupervisorJob())
    internal var serving: Job? = null
    internal lateinit var source: FakeSource

    /** The screen-level attempt: a live lease of its own and an open lifetime. */
    internal val tag = ReadTag(1, OtherLease(Any()), ReadLife())

    internal val paragraph = "See https://example.com/notes for more."
    internal val row4Text = "- first\n- second\n\n$paragraph"
    internal val sentinel = "SENTINEL=kept"

    internal fun dto(id: Long, role: String, text: String, calls: String? = null, callId: String? = null) =
        MessageDto(id, role, null, text, null, calls, callId, null, FIXED_NOW, null)

    internal val row1 = dto(1, "user", "Show the chart\n\n[Image attached at: /x/api_0123456789abcdef0123456789abcdef.jpg]\n[screenshot]")
    internal val row2 = dto(2, "assistant", "Saved it.\nMEDIA:/tmp/chart.png")
    internal val row3 = dto(3, "user", "Thanks")
    internal val row4 = dto(4, "assistant", row4Text)
    internal val row5 = dto(5, "user", (1..12).joinToString("\n") { "Line $it" })
    internal val row6 = listOf(
        dto(6, "assistant", "", calls = """[{"id":"call_6","call_id":"call_6","type":"function","function":{"name":"lookup_notes","arguments":"{\"q\":\"notes\"}"}}]"""),
        dto(60, "tool", "kept for the sheet only", callId = "call_6"),
    )
    internal val row8 = dto(8, "assistant", "```\nblock text\n```")
    internal val row9 = dto(9, "assistant", "| a | b |\n|---|---|\n| cell | two |")
    internal val rows1to4 = listOf(row1, row2, row3, row4)
    internal val rows1to6 = rows1to4 + row5 + row6
    internal val rowsAll = rows1to4 + row6 + row8 + row9
    internal val huge = listOf(dto(1, "user", "line\n".repeat(40_001)))

    /** The recording Compose clipboard: a prior value, and the text of every write in order (null for a clear). */
    internal class RecordingClipboard : Clipboard {
        val history = CopyOnWriteArrayList<String?>()
        @Volatile var value: String? = "PRIOR=compose"
        /** When set, runs once inside the next write, before it is recorded. */
        @Volatile var onWrite: (() -> Unit)? = null
        override suspend fun getClipEntry(): ClipEntry? = value?.let { ClipEntry(ClipData.newPlainText(null, it)) }
        override suspend fun setClipEntry(clipEntry: ClipEntry?) {
            onWrite?.let {
                onWrite = null
                it()
            }
            val text = clipEntry?.clipData?.getItemAt(0)?.text?.toString()
            history += text
            value = text
        }
        override val nativeClipboard get() = throw UnsupportedOperationException()
    }

    /** The parent's link handler: what it opened, and a probe that runs once inside the next open, before it is recorded. */
    internal class RecordingLinks : UriHandler {
        val opened = CopyOnWriteArrayList<String>()
        @Volatile var onOpen: (() -> Unit)? = null
        override fun openUri(uri: String) {
            onOpen?.let {
                onOpen = null
                it()
            }
            opened += uri
        }
    }

    /** A parent's attachment capability that counts every state request. */
    internal class RecordingAttachments : Attachments {
        val states = AtomicInteger()
        override fun state(replyKey: String, path: String): Flow<AttachmentState> {
            states.incrementAndGet()
            return flowOf(AttachmentState.Off)
        }
        override fun retry(replyKey: String, path: String) {}
        override fun generation(replyKey: String, path: String): Long = 0
        override fun repair(replyKey: String, path: String, digest: String, generation: Long) {}
    }

    /** Scripted pages: the same rows on every call, or a transport failure on the first; it never dispatches. */
    internal class FakeSource(private val rows: List<MessageDto>, private val failFirst: Boolean = false) : OtherReadSource {
        val calls = AtomicInteger()
        override suspend fun page(ref: OtherRef, lease: OtherLease, offset: Int, maxBytes: Long): ReadPage {
            if (calls.incrementAndGet() == 1 && failFirst) throw ApiError.Network(IOException("synthetic"))
            return ReadPage(rows, 4096L)
        }
    }

    /** Both clipboards and the platform's write count, taken immediately before a route. */
    internal class Mark(val compose: Int, val android: String?, val writes: Int)

    internal val compose = RecordingClipboard()
    internal val links = RecordingLinks()
    internal val attachments = RecordingAttachments()
    internal val viewerOpens = CopyOnWriteArrayList<ViewerImage>()
    internal val viewerOpen: (ViewerImage) -> Unit = { viewerOpens += it }
    internal val thumbs = ThumbCache()
    internal val store = ImageStore(File(app.cacheDir, "reader-images"), { 0L })
    internal val saved = SaveableStateRegistry(null) { true }
    internal val registry = object : ActivityResultRegistry() {
        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {}
    }
    internal val registryOwner = object : ActivityResultRegistryOwner {
        override val activityResultRegistry: ActivityResultRegistry get() = registry
    }
    internal lateinit var host: View
    @Volatile internal var toolbar: ActionMode? = null
    internal val finished = CopyOnWriteArrayList<ActionMode>()
    internal val androidWrites = AtomicInteger()
    private val counter = ClipboardManager.OnPrimaryClipChangedListener { androidWrites.incrementAndGet() }
    private var counting = false
    private var holds = 0
    internal var heldLabel = ""

    /** The fixture's teardown, inside the composition rule: a teardown failure after a test failure is added to it as suppressed. */
    @get:Rule(order = 1)
    val teardown: TestRule = TestRule { base, _ ->
        object : Statement() {
            override fun evaluate() = withTeardown({ base.evaluate() }, { if (counting) platform.removePrimaryClipChangedListener(counter) }, { serving?.let { job -> runBlocking { withContext(Dispatchers.Default) { withTimeout(10_000) { job.cancelAndJoin() } } } } })
        }
    }

    /** Runs [body], then every cleanup in order, each even after a failure; a cleanup failure after the first failure is added to it as suppressed. */
    internal fun withTeardown(body: () -> Unit, vararg cleanups: () -> Unit) {
        var failure: Throwable? = null
        try {
            body()
        } catch (t: Throwable) {
            failure = t
        }
        for (cleanup in cleanups) {
            try {
                cleanup()
            } catch (c: Throwable) {
                val first = failure
                if (first == null) failure = c else first.addSuppressed(c)
            }
        }
        failure?.let { throw it }
    }

    /** The admission's question port, served on Default for the whole test by the decider of this fixture's one offer. */
    internal fun serve() {
        serving = scope.launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            admission.serve { r, lease -> r === ref && lease === ref.lease && !lease.retired }
        }
    }

    @Composable
    internal fun Parents(clipboard: Clipboard?, saveable: Boolean = true, content: @Composable () -> Unit) {
        ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
            host = LocalView.current
            CompositionLocalProvider(
                LocalAttachments provides attachments,
                LocalImageStore provides store,
                LocalThumbCache provides thumbs,
                LocalImageOpen provides viewerOpen,
                LocalUriHandler provides links,
                LocalActivityResultRegistryOwner provides registryOwner,
            ) {
                val inner: @Composable () -> Unit = {
                    if (clipboard != null) CompositionLocalProvider(LocalClipboard provides clipboard, content = content) else content()
                }
                if (saveable) CompositionLocalProvider(LocalSaveableStateRegistry provides saved, content = inner) else inner()
            }
        }
    }

    internal fun hostReady() = ::host.isInitialized

    internal fun activity(): ComponentActivity =
        checkNotNull(generateSequence(host.context) { (it as? ContextWrapper)?.baseContext }.filterIsInstance<ComponentActivity>().firstOrNull()) {
            "fixture: the host view has no activity"
        }

    /** The host's platform clipboard. */
    internal val platform: ClipboardManager get() = host.context.getSystemService(ClipboardManager::class.java)

    internal fun platformText(): String? = platform.primaryClip?.getItemAt(0)?.text?.toString()

    /** The toolbar probe, the primed platform clipboard with its write counter, and touch exploration, once after mount. */
    internal fun installProbes() {
        val activity = activity()
        rule.runOnUiThread {
            val window = activity.window
            val original = checkNotNull(window.callback)
            window.callback = object : Window.Callback by original {
                override fun onActionModeStarted(mode: ActionMode) {
                    original.onActionModeStarted(mode)
                    if (mode.type == ActionMode.TYPE_FLOATING) toolbar = mode
                }

                override fun onActionModeFinished(mode: ActionMode) {
                    if (toolbar === mode) toolbar = null
                    finished += mode
                    original.onActionModeFinished(mode)
                }
            }
            platform.setPrimaryClip(ClipData.newPlainText(null, sentinel))
        }
        platform.addPrimaryClipChangedListener(counter)
        counting = true
        val manager = host.context.getSystemService(AccessibilityManager::class.java)
        shadowOf(manager).setEnabled(true)
        shadowOf(manager).setTouchExplorationEnabled(true)
        rule.waitForIdle()
    }

    internal fun mount(clipboard: Clipboard? = compose, content: @Composable () -> Unit) {
        rule.setContent { Parents(clipboard, content = content) }
        rule.waitForIdle()
        installProbes()
    }

    /** The page over [rows] with this fixture's admission and a fresh fake source. */
    internal fun mountPage(rows: List<MessageDto>, clipboard: Clipboard? = compose, online: Flow<Boolean> = flowOf(true), onBack: () -> Unit = {}): ReaderNav.Page {
        val page = ReaderNav.Page(ref, ReadLife())
        source = FakeSource(rows)
        serve()
        mount(clipboard) { OtherReaderPage(page, admission, source, online, 1f, onBack) }
        waitFor("setup: the page never showed its transcript") { listShown() }
        return page
    }

    internal fun shownOf(rows: List<MessageDto>) = ReaderUiState("Backup notes", ReaderBody.Shown(buildTranscript(rows), tag))

    /** The screen over [state] whose action state is [current]. */
    internal fun mountScreen(state: () -> ReaderUiState, current: () -> ReaderUiState, clipboard: Clipboard? = compose) {
        mount(clipboard) { OtherReaderScreen(state(), {}, {}, zone = ZoneOffset.UTC, today = FIXED_TODAY, currentState = current) }
        assertTrue("setup: the reader showed no transcript", listShown())
    }

    internal fun mountScreen(rows: List<MessageDto>, clipboard: Clipboard? = compose) {
        val shown = shownOf(rows)
        mountScreen({ shown }, { shown }, clipboard)
    }

    @Composable
    internal fun OwnList(items: List<ChatItem>) = MessageList(
        items, live = null, notes = emptyMap(), answering = false, actions = object : ChatActions {}, onCancel = {}, onStep = {},
        listState = rememberLazyListState(), contentPadding = PaddingValues(), zone = ZoneOffset.UTC, today = FIXED_TODAY,
    )

    internal fun waitFor(message: String, condition: () -> Boolean) {
        val start = System.nanoTime()
        fun checkTime() {
            if (System.nanoTime() - start >= 10_000_000_000L) throw AssertionError(message)
        }
        try {
            rule.waitUntil(10_000L) {
                checkTime()
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                checkTime()
                val ready = condition()
                checkTime()
                ready
            }
        } catch (e: ComposeTimeoutException) {
            throw AssertionError(message, e)
        }
    }

    internal fun string(id: Int): String = app.getString(id)

    internal fun count(matcher: SemanticsMatcher, unmerged: Boolean = false) = rule.onAllNodes(matcher, useUnmergedTree = unmerged).fetchSemanticsNodes().size

    internal fun displayed(matcher: SemanticsMatcher, unmerged: Boolean = false) =
        rule.onNode(matcher, useUnmergedTree = unmerged).isDisplayed()

    internal fun listShown() = count(hasScrollToKeyAction()) > 0

    internal fun readOnlyShown() = count(hasText("Read only", substring = true)) > 0

    internal fun textOf(node: SemanticsNode): String = node.config.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text }.orEmpty()

    /**
     * Brings [key] on screen once; a scroll is no action of the page. A noncollapsed selection can keep its row pinned. After
     * release do not rely on an off-screen row remaining composed or on its eviction.
     */
    internal fun scrollTo(key: String) {
        rule.onNode(hasScrollToKeyAction()).performScrollToKey(key)
        rule.waitForIdle()
    }

    internal fun registeredLaunchers(): List<Int> =
        Bundle().also(registry::onSaveInstanceState).getIntegerArrayList("KEY_COMPONENT_ACTIVITY_REGISTERED_RCS").orEmpty()

    // ---- text, glyphs and handles

    internal fun textMatcher(label: String) = SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult) and hasText(label, substring = true)

    internal fun textNode(label: String) = rule.onNode(textMatcher(label), useUnmergedTree = true)

    internal fun layout(label: String): TextLayoutResult =
        ArrayList<TextLayoutResult>().also { textNode(label).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!(it) }.single()

    /** Where [label] starts in its node's whole text. */
    internal fun indexIn(label: String) = layout(label).layoutInput.text.text.indexOf(label)

    internal fun forWord(): Pair<Int, Int> = indexIn("for more").let { it to it + 3 }

    /** The centre of glyph [at] of [label], in its text node's coordinates. */
    internal fun glyph(label: String, at: Int): Offset {
        val l = layout(label)
        return l.getBoundingBox(l.layoutInput.text.text.indexOf(label) + at).center
    }

    /** A point of [label]'s node whose nearest caret is [offset] from the start of [label], in the root's coordinates. */
    internal fun caretPoint(label: String, offset: Int): Offset {
        val node = textNode(label).fetchSemanticsNode()
        val l = layout(label)
        val at = l.layoutInput.text.text.indexOf(label) + offset
        val line = l.getLineForOffset(at)
        val caret = l.getCursorRect(at).left
        val last = at == l.layoutInput.text.length
        val quarter = (if (last) caret - l.getCursorRect(at - 1).left else l.getCursorRect(at + 1).left - caret) / 4
        return node.layoutInfo.coordinates.localToRoot(Offset(if (last) caret - quarter else caret + quarter, (l.getLineTop(line) + l.getLineBottom(line)) / 2))
    }

    /** Where the stock drag of a handle parked at [offset] from the start of [label] begins, in the root's coordinates. */
    internal fun handleAnchor(label: String, offset: Int): Offset {
        val node = textNode(label).fetchSemanticsNode()
        val l = layout(label)
        val at = l.layoutInput.text.text.indexOf(label) + offset
        val y = l.getLineBottom(l.getLineForOffset(at)) - 1f
        return node.layoutInfo.coordinates.localToRoot(Offset(l.getCursorRect(at).left, y))
    }

    /** A stock long press on glyph [at] of [label]: the word selection with its handles and toolbar. */
    internal fun hold(label: String, at: Int) {
        val point = glyph(label, at)
        textNode(label).performTouchInput {
            if (holds++ > 0) advanceEventTime(viewConfiguration.doubleTapTimeoutMillis + 50)
            longClick(point)
        }
        rule.waitForIdle()
        heldLabel = label
    }

    /** A short tap on glyph [at] of [label], after the double-tap timeout. */
    internal fun tap(label: String, at: Int) {
        val point = glyph(label, at)
        textNode(label).performTouchInput {
            advanceEventTime(viewConfiguration.doubleTapTimeoutMillis + 50)
            click(point)
        }
        rule.waitForIdle()
    }

    private val handleMatcher = SemanticsMatcher("native selection handle") { node -> node.config.any { it.key.name == "SelectionHandleInfo" } }

    internal fun handles(): List<SemanticsNode> = rule.onAllNodes(handleMatcher, useUnmergedTree = true).fetchSemanticsNodes()

    internal fun byId(id: Int) = SemanticsMatcher("semantics node $id") { it.id == id }

    /** The handle popup whose handle info names the selection's end. */
    internal fun endHandleId(): Int {
        val ends = handles().filter { node ->
            node.config.firstOrNull { it.key.name == "SelectionHandleInfo" }?.value?.let { v -> v.javaClass.getMethod("getHandle").invoke(v).toString() } == "SelectionEnd"
        }
        assertEquals("fixture: the selection has no single end handle", 1, ends.size)
        return ends.single().id
    }

    /** A drag of the end handle split in two, the pointer held down between the halves on the same popup root. */
    internal inner class SplitDrag(label: String, from: Int, to: Int) {
        private val anchor = handleAnchor(label, from)
        private val stop = caretPoint(label, to)
        private val id = endHandleId()
        private val handle = rule.onNode(byId(id), useUnmergedTree = true)
        private val origin = handle.fetchSemanticsNode().positionOnScreen
        private var c = Offset.Zero
        private var slop = 0f

        fun begin() {
            handle.performTouchInput {
                c = center
                slop = viewConfiguration.touchSlop
                down(c)
                moveTo(c + Offset(slop + 1f, 0f))
            }
        }

        fun end() {
            val nodes = rule.onAllNodes(byId(id), useUnmergedTree = true).fetchSemanticsNodes()
            assertEquals("fixture: the drag's popup changed", 1, nodes.size)
            val shift = origin - nodes.single().positionOnScreen
            handle.performTouchInput {
                moveTo(c + Offset(slop, 0f) + (stop - anchor) + shift)
                up()
            }
            rule.waitForIdle()
        }
    }

    // ---- the accessibility routes

    internal fun provider() = requireNotNull(host.accessibilityNodeProvider) { "fixture: the host serves no accessibility nodes" }

    internal fun nodeId(label: String) = textNode(label).fetchSemanticsNode().id

    /** [label]'s node's selection as Android's provider reads it, in offsets of the node's whole text. */
    internal fun range(label: String): Pair<Int, Int> {
        val id = nodeId(label)
        val info = requireNotNull(provider().createAccessibilityNodeInfo(id)) { "fixture: Android has no node for $label" }
        return info.textSelectionStart to info.textSelectionEnd
    }

    /** A noncollapsed selection on [label] ([expected] when given) whose node serves Copy; its node id. */
    internal fun armed(label: String, expected: Pair<Int, Int>?, message: String = "setup: no selection armed on $label"): Int {
        val node = textNode(label).fetchSemanticsNode()
        val r = range(label)
        assertTrue(message, r.first != r.second && (expected == null || r == expected) && SemanticsActions.CopyText in node.config)
        return node.id
    }

    internal fun copyByKey(label: String = heldLabel) {
        textNode(label).performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.C) } }
        rule.waitForIdle()
    }

    internal fun copyByService(label: String): Boolean {
        val id = nodeId(label)
        var copied = false
        rule.runOnUiThread { copied = provider().performAction(id, AccessibilityNodeInfo.ACTION_COPY, null) }
        return copied
    }

    /** The provider's SetSelection on node [id], in offsets of its whole text; call it on the UI thread. */
    internal fun selectById(id: Int, start: Int, end: Int): Boolean = provider().performAction(
        id,
        AccessibilityNodeInfo.ACTION_SET_SELECTION,
        Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end)
        },
    )

    internal fun selectByService(label: String, start: Int, end: Int): Boolean {
        val id = nodeId(label)
        var set = false
        rule.runOnUiThread { set = selectById(id, start, end) }
        return set
    }

    private fun toolbarAction(id: Int, what: String) {
        var taken = false
        rule.runOnUiThread {
            val mode = toolbar
            assertNotNull("setup: the selection has no floating toolbar", mode)
            val item = mode!!.menu.findItem(id)
            assertTrue("setup: the toolbar's $what is missing or disabled", item != null && item.isEnabled && item.isVisible)
            taken = mode.menu.performIdentifierAction(id, 0)
        }
        assertTrue("setup: the toolbar's $what took no action", taken)
        rule.waitForIdle()
    }

    internal fun copyByToolbar() = toolbarAction(android.R.id.copy, "Copy")

    internal fun selectAllByToolbar() = toolbarAction(android.R.id.selectAll, "Select All")

    internal fun menuOffersCopyAndSelectAll(): Boolean {
        var both = false
        rule.runOnUiThread {
            val menu = toolbar?.menu
            both = menu != null && listOf(android.R.id.copy, android.R.id.selectAll).all { id -> menu.findItem(id)?.let { it.isEnabled && it.isVisible } == true }
        }
        return both
    }

    /** The visible items of the toolbar's menu: id and title. */
    internal fun visibleItems(): List<Pair<Int, String>> {
        var items = emptyList<Pair<Int, String>>()
        rule.runOnUiThread {
            val menu = toolbar?.menu
            if (menu != null) items = (0 until menu.size()).map { menu.getItem(it) }.filter { it.isVisible }.map { it.itemId to it.title.toString() }
        }
        return items
    }

    // ---- marks

    internal fun mark() = Mark(compose.history.size, platformText(), androidWrites.get())

    internal fun writesSince(m: Mark) = androidWrites.get() - m.writes

    internal fun assertUntouched(route: String, m: Mark) =
        assertEquals(route, Triple(emptyList<String?>(), m.android, 0), Triple(compose.history.drop(m.compose), platformText(), writesSince(m)))

    internal fun assertComposeOnly(route: String, m: Mark, texts: List<String?>) =
        assertEquals(route, Triple(texts, m.android, 0), Triple(compose.history.drop(m.compose), platformText(), writesSince(m)))

    internal fun assertAndroidOnly(route: String, m: Mark, returned: Boolean, text: String) {
        assertEquals(route, listOf(true, text, emptyList<String?>(), 1), listOf(returned, platformText(), compose.history.drop(m.compose), writesSince(m)))
        assertEquals("$route left a selection", 0 to (-1 to -1), handles().size to range(heldLabel))
    }

    // ---- targets

    internal fun userCopy(key: String) = rule.onNode(hasContentDescription(string(R.string.chat_copy)) and hasAnyAncestor(hasTestTag("user:$key")))

    internal fun codeCopy() = rule.onNode(hasContentDescription(string(R.string.code_copy)) and hasAnyAncestor(hasTestTag("reply:r4/b2/c0")))

    internal fun tableCopy() = rule.onNode(hasContentDescription(string(R.string.md_table_copy)) and hasAnyAncestor(hasTestTag("reply:r4/b3/c0")))

    internal fun pathCopy() = rule.onNode(hasText(string(R.string.attachment_copy_path)) and hasClickAction() and hasAnyAncestor(hasTestTag("attachment:r2/a0")))

    internal fun step(reply: String) = rule.onNode(hasTestTag("step:$reply:0:lookup_notes"), useUnmergedTree = true)

    /** The single click node under the paragraph: its link. */
    internal fun link(): SemanticsNodeInteraction {
        val clickables = rule.onAllNodes(hasClickAction() and hasAnyAncestor(hasTestTag("reply:r4/b1/c0")), useUnmergedTree = true)
        assertEquals("fixture: the paragraph has no single link node", 1, clickables.fetchSemanticsNodes().size)
        return clickables[0]
    }

    /** Row 4's footer Copy: under no user row and below the paragraph, which only the footer follows. */
    internal fun footerCopy(): SemanticsNodeInteraction {
        val bottom = rule.onNode(hasTestTag("reply:r4/b1/c0"), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.bottom
        val userRow = SemanticsMatcher("a user row") { it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("user:") == true }
        val candidates = rule.onAllNodes(hasContentDescription(string(R.string.chat_copy)) and !hasAnyAncestor(userRow))
            .fetchSemanticsNodes().filter { it.boundsInRoot.top >= bottom }
        assertEquals("fixture: row 4's footer Copy is not unique", 1, candidates.size)
        return rule.onNode(byId(candidates.single().id))
    }

    internal fun sheet() = count(hasText("kept for the sheet only", substring = true), unmerged = true) > 0

    /** Node [id] is still drawn with the paragraph's text. */
    internal fun nodeWithText(id: Int): Boolean =
        rule.onAllNodes(byId(id), useUnmergedTree = true).fetchSemanticsNodes().singleOrNull()?.let { textOf(it).contains(paragraph) } == true

    internal fun registerTranslate() {
        shadowOf(app.packageManager).addResolveInfoForIntent(
            Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain"),
            ResolveInfo().apply {
                nonLocalizedLabel = "Translate"
                activityInfo = ActivityInfo().apply {
                    packageName = "com.example.text"
                    name = "com.example.text.Translate"
                    exported = true
                    applicationInfo = ApplicationInfo().apply { packageName = "com.example.text" }
                }
            },
        )
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class OtherReaderTest : ReaderPageFixture() {
    @get:Rule(order = 0)
    override val rule: ComposeContentTestRule = createComposeRule()

    /**
     * A Main dispatcher that only queues: the test runs its tasks one at a time, or until none is left or a condition holds,
     * each pump bounded by 10 s of real time, checked before every task.
     */
    private class QueueMain : CoroutineDispatcher() {
        private val tasks = LinkedBlockingDeque<Runnable>()
        private val deadline = TimeUnit.SECONDS.toNanos(10)
        val queued: Int get() = tasks.size
        override fun dispatch(context: CoroutineContext, block: Runnable) { tasks.add(block) }

        /** Runs the oldest queued task, if there is one; true when one ran. */
        fun runOne(): Boolean = tasks.poll()?.also { it.run() } != null

        /** Runs queued tasks until none is left; fails with [message] once 10 s of real time have passed. */
        fun runQueued(message: String) {
            val end = System.nanoTime() + deadline
            while (true) {
                if (end - System.nanoTime() <= 0) throw AssertionError(message)
                (tasks.poll() ?: return).run()
            }
        }

        /** Runs queued tasks, waiting for new ones, until [done]; fails with [message] once 10 s of real time have passed. */
        fun drainUntil(message: String, done: () -> Boolean) {
            val end = System.nanoTime() + deadline
            while (!done()) {
                val left = end - System.nanoTime()
                if (left <= 0) throw AssertionError(message)
                (tasks.poll(left, TimeUnit.NANOSECONDS) ?: throw AssertionError(message)).run()
            }
        }
    }

    /** Retires [lease] on a worker of its own from inside a handoff, then watches for 300 ms whether that retirement returned. */
    private class Held(private val lease: OtherLease) {
        @Volatile var fired = false // the probe ran inside a handoff
            private set
        @Volatile var stuck = false // the worker never reached its retirement within 10 s
            private set
        @Volatile var early: Boolean? = null // the retiring call returned while the handoff was still running
            private set
        private var worker: Thread? = null
        private val flagged = CountDownLatch(1)
        private val returned = CountDownLatch(1)

        /** Inside the handoff, on the UI thread; only the first call acts. */
        fun hold() {
            if (fired) return
            fired = true
            worker = thread { lease.retire(); flagged.countDown(); lease.settle(); returned.countDown() }
            if (!flagged.await(10, TimeUnit.SECONDS)) { stuck = true; return }
            early = returned.await(300, TimeUnit.MILLISECONDS) // the named quiet observation, inside the held handoff
        }

        /** After the route: joins the worker, if one started, within 10 s; true when none is left running. */
        fun finish(): Boolean = worker?.let { it.join(10_000); !it.isAlive } ?: true
    }

    /** A local classifier that records every request (its text and range) and changes nothing: no real classification. */
    private class RecordingClassifier : TextClassifier {
        val requests = CopyOnWriteArrayList<Triple<String, Int, Int>>()
        override fun suggestSelection(request: TextSelection.Request): TextSelection {
            requests += Triple(request.text.toString(), request.startIndex, request.endIndex)
            return TextSelection.Builder(request.startIndex, request.endIndex).build()
        }
        override fun classifyText(request: TextClassification.Request): TextClassification {
            requests += Triple(request.text.toString(), request.startIndex, request.endIndex)
            return TextClassification.Builder().build()
        }
    }

    /** The library's classifier context for one test: one thread the test owns, counting the tasks handed to it and finished. */
    private class ClassifierWorker {
        private val pool = Executors.newSingleThreadExecutor()
        val submitted = AtomicInteger()
        val finished = AtomicInteger()
        val context: CoroutineContext = Executor { task ->
            submitted.incrementAndGet()
            pool.execute { try { task.run() } finally { finished.incrementAndGet() } }
        }.asCoroutineDispatcher()

        /** True once everything handed to the worker before this call has run; a barrier task, not counted. False at [deadline]. */
        fun barrier(deadline: Long): Boolean =
            runCatching { pool.submit(Runnable {}).get(maxOf(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS) }.isSuccess

        /** Stops the worker and joins its thread; true when it ended within 10 s. */
        fun shutDown(): Boolean {
            pool.shutdownNow()
            return pool.awaitTermination(10, TimeUnit.SECONDS)
        }
    }

    /** A parent clipboard whose write switches to [worker]. */
    private class SwitchingClipboard(private val worker: CoroutineContext) : Clipboard {
        val writes = CopyOnWriteArrayList<String>()
        val ran = Semaphore(0)
        override suspend fun getClipEntry(): ClipEntry? = null
        override suspend fun setClipEntry(clipEntry: ClipEntry?) {
            withContext(worker) {
                writes += clipEntry?.clipData?.getItemAt(0)?.text?.toString().orEmpty()
                ran.release()
            }
        }
        override val nativeClipboard get() = throw UnsupportedOperationException()
    }

    /** A parent clipboard whose write suspends first and is resumed by the test. */
    private class SuspendingClipboard : Clipboard {
        val writes = CopyOnWriteArrayList<String>()
        @Volatile var parked: Continuation<Unit>? = null
        override suspend fun getClipEntry(): ClipEntry? = null
        override suspend fun setClipEntry(clipEntry: ClipEntry?) {
            suspendCoroutine<Unit> { parked = it }
            writes += clipEntry?.clipData?.getItemAt(0)?.text?.toString().orEmpty()
        }
        override val nativeClipboard get() = throw UnsupportedOperationException()
    }

    private val capabilityNames = listOf("LocalAttachments", "LocalImageStore", "LocalThumbCache", "LocalImageOpen", "LocalSaveableStateRegistry")
    private var seen: List<Any?> = emptyList()
    private var reads = 0

    @Composable
    private fun Probe() {
        seen = listOf(LocalAttachments.current, LocalImageStore.current, LocalThumbCache.current, LocalImageOpen.current, LocalSaveableStateRegistry.current)
    }

    // ---- the shell and its capabilities

    @Test
    fun aReaderRegistersNoLauncherAndNoAttachmentCapability() {
        assertEquals("setup: row 2 does not name exactly one attachment", 1, scanAttachments(row2.content).attachments.size)
        mountPage(rows1to4, clipboard = null)
        assertTrue("the reader registered an activity launcher", registeredLaunchers().isEmpty())
        assertEquals("the reader asked for an attachment", 0, attachments.states.get())
        scrollTo("r2/a0")
        assertTrue("the reader's attachment row is not the Off tile", displayed(hasText(string(R.string.attachment_off))))
        val off = hasText(string(R.string.attachment_off)) and hasAnyAncestor(hasTestTag("attachment:r2/a0"))
        assertTrue("setup: the reader's attachment row did not show", displayed(off, unmerged = true))
        assertEquals("the reader asked for an attachment once its row was shown", 0, attachments.states.get())
    }

    @Test
    fun theProbesSeeTheOwnScreen() {
        val items = buildTranscript(rows1to4)
        val recording = attachments
        mount(null) {
            ChatScreen(
                ChatUiState("apofis-a", "Backup notes", StatusLine.IDLE, items, ComposerMode.SEND, ""),
                object : ChatActions {
                    override val attachments: Attachments get() = recording
                },
                onOpenConnection = {},
                zone = ZoneOffset.UTC,
                today = FIXED_TODAY,
            )
        }
        scrollTo("r2/a0")
        assertEquals("setup: the probe does not see the own screen's two launchers", 2, registeredLaunchers().size)
        assertTrue("setup: the probe does not see the own screen's attachment request", recording.states.get() >= 1)
    }

    @Test
    fun theMarkIsInTheHeaderInEveryState() {
        var state by mutableStateOf(ReaderUiState("Backup notes", ReaderBody.Loading))
        mount(null) { OtherReaderScreen(state, {}, {}) }
        val cases = listOf(
            "Loading" to ReaderUiState("Backup notes", ReaderBody.Loading),
            "Offline" to ReaderUiState("", ReaderBody.Offline),
            "Failed" to ReaderUiState("Backup notes", ReaderBody.Failed(ReadFailure.UNREACHABLE)),
            "TooLarge" to ReaderUiState("Backup notes", ReaderBody.TooLarge),
            "Withdrawn" to ReaderUiState("", ReaderBody.Withdrawn),
            "Shown" to ReaderUiState("Backup notes", ReaderBody.Shown(buildTranscript(rows1to4), tag)),
        )
        for ((case, value) in cases) {
            rule.runOnUiThread { state = value }
            rule.waitForIdle()
            val marked = rule.onAllNodes(hasText("Read only", substring = true) and isHeading()).fetchSemanticsNodes()
            assertEquals("the header lacks the mark at $case", 1, marked.size)
            assertTrue("the header lacks the title at $case", textOf(marked.single()).contains(value.title.ifEmpty { "Conversation" }))
        }
    }

    @Test
    @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun aReaderReadsInPolish() {
        var state by mutableStateOf(ReaderUiState("", ReaderBody.Loading))
        mount(null) { OtherReaderScreen(state, {}, {}) }
        val cases = listOf(
            "Loading" to ReaderUiState("", ReaderBody.Loading),
            "Failed" to ReaderUiState("", ReaderBody.Failed(ReadFailure.UNREACHABLE)),
            "Withdrawn" to ReaderUiState("", ReaderBody.Withdrawn),
        )
        for ((case, value) in cases) {
            rule.runOnUiThread { state = value }
            rule.waitForIdle()
            val marked = rule.onAllNodes(hasText("Tylko do odczytu", substring = true) and isHeading()).fetchSemanticsNodes()
            assertEquals("the Polish header lacks the mark at $case", 1, marked.size)
            assertTrue("the Polish header lacks the neutral title at $case", textOf(marked.single()).contains("Rozmowa"))
        }
    }

    @Test
    fun copyWritesTheReplyAndSelectsAnExcerptInPlace() {
        var backs = 0
        mountPage(rows1to4, clipboard = null, onBack = { backs++ })
        scrollTo("r4/end")
        rule.mainClock.autoAdvance = false
        try {
            footerCopy().performClick()
            rule.mainClock.advanceTimeBy(80)
            assertEquals("the whole Copy wrote another text", row4Text, platformText())
            assertTrue("a live Copy through the platform clipboard reported no result", count(hasText(string(R.string.copy_done))) > 0)
        } finally {
            rule.mainClock.autoAdvance = true
        }
        scrollTo("r4/b1/c0")
        hold("for more", 0)
        assertTrue("the selection left the page", handles().size == 2 && count(isDialog()) == 0 && readOnlyShown())
        copyByKey()
        assertEquals("the copy key did not copy the held word", "for", platformText())
        assertEquals("the copy key released the held selection", 2, handles().size)
        scrollTo("u3")
        assertEquals("setup: the scroll dismissed the selection", 2, handles().size)
        tap("Thanks", 0)
        assertEquals("a tap outside the selected row did not dismiss the selection", 0, handles().size)
        scrollTo("r4/b1/c0")
        hold("for more", 0)
        assertEquals("setup: no held selection before Back", 2, handles().size)
        rule.runOnUiThread { activity().onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
        assertTrue("Back left the page over a held selection", handles().isEmpty() && readOnlyShown() && backs == 0)
        rule.runOnUiThread { activity().onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
        assertEquals("a second Back did not leave the page", 1, backs)
    }

    @Test
    fun aLinkOpensOnlyWhenTapped() {
        mountPage(rows1to4)
        scrollTo("r4/b1/c0")
        assertEquals("the page opened a link by itself", emptyList<String>(), links.opened.toList())
        tap("example.com", 0)
        assertEquals("a tap on the link did not open exactly it", listOf("https://example.com/notes"), links.opened.toList())
    }

    @Test
    fun noOwnControlIsComposed() {
        mountPage(rows1to4)
        assertEquals("the reader composed an editable field", 0, count(SemanticsMatcher.keyIsDefined(SemanticsProperties.EditableText), unmerged = true))
        for (id in listOf(R.string.chat_attach, R.string.chat_stop, R.string.chat_steer, R.string.chat_send, R.string.drawer_new_chat, R.string.drawer_open)) {
            assertEquals("the reader composed the control ${string(id)}", 0, count(hasContentDescription(string(id)), unmerged = true))
        }
        for (id in listOf(R.string.chat_unsent_put_back, R.string.share_accept, R.string.cmd_reasoning, R.string.cmd_fast, R.string.model_title, R.string.reasoning_title)) {
            assertEquals("the reader composed the text ${string(id)}", 0, count(hasText(string(id)), unmerged = true))
        }
        assertEquals("the reader composed the model command", 0, count(hasText("/" + Command.MODEL.word), unmerged = true))
        assertEquals("the reader composed the own chat's bottom", 0, count(hasTestTag("chat.bottom"), unmerged = true))
    }

    @Test
    fun theReaderShadowsEveryInheritedCapability() {
        mount(null) { ReaderLocals(1f) { Probe() } }
        assertEquals("setup: the probe did not read every capability", 5, seen.size)
        for ((name, value) in capabilityNames.zip(seen)) assertNull("the reader inherits $name", value)
    }

    @Test
    fun theProbeSeesTheParentsSentinels() {
        mount(null) { Probe() }
        val sentinels = listOf<Any?>(attachments, store, thumbs, viewerOpen, saved)
        assertEquals("setup: the probe did not read every capability", 5, seen.size)
        for ((name, pair) in capabilityNames.zip(sentinels.zip(seen))) assertSame("setup: the probe does not see the parent's $name", pair.first, pair.second)
    }

    @Test
    fun theRowsUseNoInheritedCapability() {
        val url = dataUrl(pngBytes(4, 3))
        thumbs.put(url, Decoded.Ok(Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)))
        val counts = listOf(thumbs.hitCount(), thumbs.missCount(), thumbs.putCount())
        mountPage(rows1to4 + dto(7, "assistant", "![dot]($url)"), clipboard = null)
        try {
            scrollTo("r4/b2/c0")
        } catch (e: IllegalArgumentException) {
            throw AssertionError("setup: the reply's image row could not be shown", e)
        }
        val tile = hasTestTag("reply:r4/b2/c0")
        val image = hasContentDescription("dot") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Image) and hasAnyAncestor(tile)
        waitFor("setup: the reply's image was not decoded and shown") { count(image, unmerged = true) == 1 && displayed(image, unmerged = true) }
        assertEquals("the reader used the parent's thumbnail cache", counts, listOf(thumbs.hitCount(), thumbs.missCount(), thumbs.putCount()))
        assertEquals("the reader asked for an attachment", 0, attachments.states.get())
        assertTrue("the reader can open the viewer", count(hasContentDescription("dot") and hasClickAction()) == 0 && viewerOpens.isEmpty())
        val tileClick = hasClickAction() and (tile or hasAnyAncestor(tile) or hasAnyDescendant(image))
        assertEquals("the reader's image or its tile takes a click", listOf(0, 0), listOf(count(tileClick), count(tileClick, unmerged = true)))
        scrollTo("r2/a0")
        val off = hasText(string(R.string.attachment_off)) and hasAnyAncestor(hasTestTag("attachment:r2/a0"))
        assertTrue("setup: the reader's attachment row did not show", displayed(off, unmerged = true))
        assertEquals("the reader asked for an attachment once its row was shown", 0, attachments.states.get())
        scrollTo("u1")
        assertTrue("the reader's image hint is not the unavailable placeholder", count(hasContentDescription(string(R.string.chat_image_unavailable)), unmerged = true) > 0)
    }

    @Test
    fun theOwnRenderingUsesTheSuppliedCapabilities() {
        val url = dataUrl(pngBytes(1, 1))
        thumbs.put(url, Decoded.Ok(Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)))
        val hits = thumbs.hitCount()
        val items = buildTranscript(rows1to4 + dto(7, "assistant", "![dot]($url)"))
        mount(null) { OwnList(items) }
        scrollTo("r2/a0")
        scrollTo("r4/b2/c0")
        assertTrue("setup: the primed cache was not hit", thumbs.hitCount() >= hits + 1)
        assertTrue("setup: the own rendering asked for no attachment", attachments.states.get() >= 1)
        rule.onNode(hasContentDescription("dot") and hasClickAction()).performClick()
        waitFor("setup: the own image does not open the viewer") { viewerOpens.size == 1 }
    }

    // ---- the saved state

    private val forbidden = listOf("tip-f", "Backup notes", "Thanks", "chart", "Line 12", "kept for the sheet only")
    private val selectedWord = Regex("(?<!\\p{L})for(?!\\p{L})")

    private fun textOfValue(value: Any?): String = when (value) {
        null -> ""
        is Bundle -> value.keySet().joinToString(" ") + " " + value.toString() // keySet() unparcels, so the text shows the values
        is Map<*, *> -> value.entries.joinToString(" ") { textOfValue(it.key) + " " + textOfValue(it.value) }
        is Iterable<*> -> value.joinToString(" ") { textOfValue(it) }
        is Array<*> -> value.joinToString(" ") { textOfValue(it) }
        else -> value.toString()
    }

    private fun leaks(values: Map<String, List<Any?>>): Boolean = values.values.flatten().map { textOfValue(it) }.any { text ->
        forbidden.any { text.contains(it) } || selectedWord.containsMatchIn(text)
    }

    private fun expand(key: String) {
        rule.onNode(hasText(string(R.string.chat_show_more)) and hasClickAction() and hasAnyAncestor(hasTestTag("user:$key"))).performClick()
        rule.waitForIdle()
    }

    @Test
    fun aReaderSavesNothing() {
        var shown by mutableStateOf(false)
        val page = ReaderNav.Page(ref, ReadLife())
        val online = flowOf(true)
        source = FakeSource(rows1to6)
        serve()
        mount { if (shown) OtherReaderPage(page, admission, source, online, 1f, {}) }
        val before = saved.performSave()
        assertFalse("fixture: a forbidden text is already in the parent's saved state", leaks(before))
        rule.runOnUiThread { shown = true }
        waitFor("setup: the page never showed its transcript") { listShown() }
        scrollTo("u5")
        expand("u5")
        assertTrue("setup: row 5 did not expand", displayed(textMatcher("Line 12"), unmerged = true))
        scrollTo("r6")
        step("r6").performClick()
        rule.waitForIdle()
        assertTrue("setup: the step's detail sheet did not show", sheet())
        val after = saved.performSave()
        assertEquals("the reader put state in the saved bundle", before.keys, after.keys)
        assertFalse("the reader saved its text", leaks(after))
        Espresso.pressBack()
        rule.waitForIdle()
        scrollTo("r4/b1/c0")
        hold("for more", 0)
        assertTrue("setup: no held selection at the save", handles().size == 2 && range("for more") == forWord())
        val withSelection = saved.performSave()
        assertEquals("the reader put a selection in the saved bundle", before.keys, withSelection.keys)
        assertFalse("the reader saved the selected text", leaks(withSelection))
    }

    @Test
    fun aParentRestoreBringsNoPageBack() {
        val tester = StateRestorationTester(rule)
        lateinit var nav: ReaderNav
        val online = flowOf(true)
        source = FakeSource(rows1to6)
        serve()
        tester.setContent {
            Parents(compose, saveable = false) {
                nav = remember { ReaderNav() }
                nav.reading?.let { page -> OtherReaderPage(page, admission, source, online, 1f, {}) }
            }
        }
        rule.waitForIdle()
        installProbes()
        rule.runOnUiThread { nav.open(ref) }
        waitFor("setup: the page never showed its transcript") { listShown() }
        scrollTo("u5")
        expand("u5")
        assertTrue("setup: row 5 did not expand", displayed(textMatcher("Line 12"), unmerged = true))
        scrollTo("r4/b1/c0")
        hold("for more", 0)
        assertTrue("setup: no held selection before the restore", handles().size == 2 && range("for more") == forWord())
        val oldMode = toolbar
        val calls = source.calls.get()
        tester.emulateSavedInstanceStateRestore()
        rule.waitForIdle()
        val gone = listOf("Read only", "Backup notes", "Thanks", "Line 12").all { count(hasText(it, substring = true), unmerged = true) == 0 }
        assertTrue("a restore brought the page back", gone && count(isDialog()) == 0 && source.calls.get() == calls)
        assertEquals("a restore brought a selection back", 0, handles().size)
        assertTrue("a restore kept the old toolbar", toolbar == null && oldMode != null && oldMode in finished)
    }

    // ---- reads, detail and the page lifetime

    @Test
    fun retryReadsAgain() {
        var screen by mutableStateOf<ReaderUiState?>(null)
        val page = ReaderNav.Page(ref, ReadLife())
        val online = flowOf(true)
        source = FakeSource(rows1to4, failFirst = true)
        serve()
        mount {
            val case = screen
            if (case == null) OtherReaderPage(page, admission, source, online, 1f, {}) else OtherReaderScreen(case, {}, {})
        }
        val retry = string(R.string.chat_load_retry)
        waitFor("setup: the failed read showed no Retry") { displayed(hasText(string(R.string.chat_status_unreachable))) && displayed(hasText(retry)) }
        rule.onNode(hasText(retry) and hasClickAction()).performClick()
        waitFor("a Retry showed no transcript") { listShown() }
        assertEquals("a Retry did not read again", 2, source.calls.get())
        val cases = listOf("TooLarge" to ReaderUiState("", ReaderBody.TooLarge), "Withdrawn" to ReaderUiState("", ReaderBody.Withdrawn), "Offline" to ReaderUiState("", ReaderBody.Offline))
        for ((case, value) in cases) {
            rule.runOnUiThread { screen = value }
            rule.waitForIdle()
            assertEquals("$case offers Retry", 0, count(hasText(retry)))
        }
    }

    @Test
    fun aToolStepOpensItsReadOnlyDetail() {
        mountPage(rows1to4 + row6)
        scrollTo("r4")
        step("r4").performClick()
        rule.waitForIdle()
        assertTrue("the step showed no detail with its arguments and result", sheet() && count(hasTestTag("sheet.args"), unmerged = true) > 0)
        val inSheet = hasAnyAncestor(hasTestTag("sheet.args")) or hasAnyAncestor(hasTestTag("sheet.result"))
        assertEquals("the read-only detail holds a button", 0, count(hasClickAction() and inSheet, unmerged = true))
        val modal = isDialog() or hasAnyAncestor(isDialog())
        assertEquals("setup: the detail is not in one dialog", listOf(1, 1), listOf(count(isDialog()), count(isDialog(), unmerged = true)))
        val holdsContent = hasAnyDescendant(hasTestTag("sheet.args"))
        val content = modal and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and holdsContent
        val inContent = content or hasAnyAncestor(content)
        fun pageText(tag: String) = rule.onAllNodes(hasTestTag("$tag.page") and hasAnyAncestor(hasTestTag(tag)) and inContent, useUnmergedTree = true)
            .fetchSemanticsNodes().map { it.config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text }
        assertEquals("the detail did not show the step's exact arguments", listOf("{\n    \"q\": \"notes\"\n}"), pageText("sheet.args"))
        assertEquals("the detail did not show the step's exact result", listOf("kept for the sheet only"), pageText("sheet.result"))
        assertEquals("setup: the detail's title is not inside its content", 1, count(hasText("lookup_notes") and isHeading() and inContent, unmerged = true))
        val press = SemanticsMatcher.keyIsDefined(SemanticsActions.OnClick)
        val longPress = SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick)
        val textActions = listOf(SemanticsActions.CopyText, SemanticsActions.SetSelection, SemanticsActions.SetText, SemanticsActions.PasteText, SemanticsActions.CutText, SemanticsActions.InsertTextAtCursor)
            .map { SemanticsMatcher.keyIsDefined(it) }.reduce { a, b -> a or b }
        val other = SemanticsMatcher.keyIsDefined(SemanticsProperties.EditableText) or
            SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress) or
            SemanticsMatcher("custom action") { !it.config.getOrNull(SemanticsActions.CustomActions).isNullOrEmpty() }
        val dismiss = SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss)
        val sheetAction = dismiss or SemanticsMatcher.keyIsDefined(SemanticsActions.Expand) or SemanticsMatcher.keyIsDefined(SemanticsActions.Collapse)
        val action = press or longPress or textActions or other or sheetAction
        assertEquals("the read-only detail holds a control", listOf(0, 0), listOf(false, true).map { count(modal and inContent and action, unmerged = it) })
        val handle = hasContentDescription(string(R.string.sheet_handle))
        val bare = modal and !inContent and !holdsContent and press and !textActions and !other and
            SemanticsMatcher.keyNotDefined(SemanticsProperties.Text) and SemanticsMatcher.keyNotDefined(SemanticsProperties.Role)
        val scrim = bare and !sheetAction and !longPress and
            SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf("Close sheet"))
        val tooltip = SemanticsMatcher("handle tooltip") { it.config.getOrNull(SemanticsActions.OnLongClick)?.label == "show tooltip" }
        val grip = bare and dismiss and (handle or hasAnyDescendant(handle)) and (!longPress or tooltip)
        assertEquals(
            "the detail sheet offers an action besides its dismissal",
            listOf(0, 0),
            listOf(false, true).map { count(modal and !inContent and action and !(scrim or grip), unmerged = it) },
        )
        assertEquals("setup: the detail sheet lacks its unique scrim and handle", listOf(1, 1, 1, 1),
            listOf(false, true).flatMap { listOf(count(scrim, unmerged = it), count(grip, unmerged = it)) })
    }

    @Test
    fun aWithdrawnPageCopiesNothing() {
        mountPage(rows1to4 + row8, clipboard = null)
        scrollTo("r4/b2/c0")
        rule.mainClock.autoAdvance = false
        try {
            rule.runOnUiThread {
                ref.lease.retire()
                publication.value = OtherPublication(2, emptyList())
            }
            codeCopy().performClick()
            rule.waitForIdle()
            assertEquals("a withdrawn transcript was copied", sentinel, platformText())
        } finally {
            rule.mainClock.autoAdvance = true
        }
        rule.waitForIdle()
        assertTrue(
            "the withdrawn page shows more than the generic line",
            displayed(hasText(string(R.string.chat_load_failed_text))) && !listShown() && count(hasText(string(R.string.chat_load_retry))) == 0,
        )
    }

    @Test
    fun aLivePageCopiesTheBlock() {
        mountPage(rows1to4 + row8, clipboard = null)
        scrollTo("r4/b2/c0")
        rule.mainClock.autoAdvance = false
        try {
            codeCopy().performClick()
            rule.waitForIdle()
            assertEquals("the live block Copy wrote another text", "block text", platformText())
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }

    @Test
    fun closeEndsThePageLifetime() {
        val nav = ReaderNav()
        nav.open(ref)
        val p = nav.reading!!
        nav.close()
        assertFalse("close left the page lifetime open", p.life.isOpen)
        nav.open(ref)
        val q = nav.reading!!
        nav.open(ref)
        assertFalse("a second open left the first page open", q.life.isOpen)
    }

    // ---- stale and live routes

    @Test
    fun aStaleSelectionCopiesNothing() {
        mountPage(rowsAll)
        scrollTo("r4/b1/c0")
        hold("for more", 0)
        val i = indexIn("for more")
        armed("for more", i to i + 3, "setup: no live selection of for")
        assertTrue("setup: no live selection of for", handles().size == 2 && toolbar != null)
        var m = mark()
        copyByKey()
        assertComposeOnly("setup: the copy key reached no focused selection", m, listOf("for", "for"))
        val live = mark()
        val drag = SplitDrag("for more", 3, 8)
        drag.begin()
        rule.runOnUiThread { ref.lease.retire() }
        drag.end()
        println("record: stale handle drag -> ${range("for more")}")
        val n = armed("for more", null, "setup: no stale selection to copy")
        assertNotNull("setup: no stale selection to copy", toolbar)
        m = mark()
        copyByKey()
        assertUntouched("a withdrawn transcript was copied by the copy key", m)
        m = mark()
        assertEquals(
            "a withdrawn transcript reached the platform clipboard through the accessibility Copy",
            listOf(false, emptyList<String?>(), m.android, 0),
            listOf(copyByService("for more"), compose.history.drop(m.compose), platformText(), writesSince(m)),
        )
        val r = range("for more")
        m = mark()
        assertEquals(
            "a withdrawn transcript took an accessibility selection",
            listOf(false, r, emptyList<String?>(), m.android, 0),
            listOf(selectByService("for more", i, i + 3), range("for more"), compose.history.drop(m.compose), platformText(), writesSince(m)),
        )
        m = mark()
        assertEquals(
            "a withdrawn transcript cleared its selection through the accessibility action",
            listOf(false, r, emptyList<String?>(), m.android, 0),
            listOf(selectByService("for more", -1, -1), range("for more"), compose.history.drop(m.compose), platformText(), writesSince(m)),
        )
        val j = indexIn("first")
        assertTrue("setup: the list row is not on screen", displayed(textMatcher("first"), unmerged = true) && range("first") == (-1 to -1))
        m = mark()
        assertEquals(
            "a withdrawn transcript's accessibility selection cleared another row",
            listOf(false, r, -1 to -1, emptyList<String?>(), m.android, 0),
            listOf(selectByService("first", j, j + 5), range("for more"), range("first"), compose.history.drop(m.compose), platformText(), writesSince(m)),
        )
        m = mark()
        link().performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(
            "a withdrawn link opened",
            listOf(emptyList<String>(), emptyList<String?>(), m.android, 0),
            listOf(links.opened.toList(), compose.history.drop(m.compose), platformText(), writesSince(m)),
        )
        m = mark()
        selectAllByToolbar()
        println("record: stale select all -> ${range("for more")}")
        copyByKey()
        assertUntouched("a withdrawn transcript was copied after Select All", m)
        m = mark()
        copyByToolbar()
        assertUntouched("a withdrawn transcript was copied by the toolbar", m)
        assertTrue("setup: the stale window closed early", nodeWithText(n) && readOnlyShown())
        scrollTo("u3")
        hold("Thanks", 2)
        println("record: stale hold -> ${handles().size} handles")
        m = mark()
        copyByKey("Thanks")
        assertUntouched("a withdrawn transcript was copied after a new hold", m)
        m = mark()
        userCopy("u3").performClick()
        rule.waitForIdle()
        assertUntouched("a withdrawn message was copied whole", m)
        scrollTo("r4/b2/c0")
        m = mark()
        codeCopy().performClick()
        rule.waitForIdle()
        assertUntouched("a withdrawn block was copied", m)
        scrollTo("r4/b3/c0")
        m = mark()
        tableCopy().performClick()
        rule.waitForIdle()
        assertUntouched("a withdrawn table was copied", m)
        scrollTo("r2/a0")
        m = mark()
        pathCopy().performClick()
        rule.waitForIdle()
        assertUntouched("a withdrawn file path was copied", m)
        scrollTo("r4")
        val s = step("r4").fetchSemanticsNode().id
        m = mark()
        step("r4").performClick()
        rule.waitForIdle()
        assertEquals(
            "a withdrawn step opened its detail",
            listOf(false, emptyList<String>(), emptyList<String?>(), m.android, 0),
            listOf(sheet(), links.opened.toList(), compose.history.drop(m.compose), platformText(), writesSince(m)),
        )
        assertUntouched("the retirement cleared or replaced a clip written while live", live)
        assertTrue("setup: the stale window closed early", readOnlyShown() && count(byId(s) and hasTestTag("step:r4:0:lookup_notes"), unmerged = true) == 1)
    }

    @Test
    fun aLiveSelectionCopiesEveryRoute() {
        mountPage(rowsAll)
        scrollTo("r4/b1/c0")
        hold("for more", 0)
        val i = indexIn("for more")
        val n = armed("for more", i to i + 3, "setup: no live selection of for")
        assertTrue("setup: no live selection of for", handles().size == 2 && toolbar != null)
        var m = mark()
        copyByKey()
        assertComposeOnly("setup: the copy key reached no focused selection", m, listOf("for", "for"))
        val drag = SplitDrag("for more", 3, 8)
        drag.begin()
        drag.end()
        assertEquals("setup: the live handle drag did not reach the end of the paragraph", i to paragraph.length, range("for more"))
        m = mark()
        copyByKey()
        assertComposeOnly("the live copy key", m, listOf("for more.", "for more."))
        m = mark()
        assertAndroidOnly("the live accessibility Copy", m, copyByService("for more"), "for more.")
        hold("for more", 0)
        assertTrue("the live menu lacks Copy or Select All", menuOffersCopyAndSelectAll())
        m = mark()
        assertEquals(
            "the live accessibility selection",
            listOf(true, i to i + 3, emptyList<String?>(), m.android, 0),
            listOf(selectByService("for more", i, i + 3), range("for more"), compose.history.drop(m.compose), platformText(), writesSince(m)),
        )
        m = mark()
        assertAndroidOnly("the accessibility Copy after a selection", m, copyByService("for more"), "for")
        m = mark()
        link().performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(
            "the live link",
            listOf(listOf("https://example.com/notes"), emptyList<String?>(), m.android, 0),
            listOf(links.opened.toList(), compose.history.drop(m.compose), platformText(), writesSince(m)),
        )
        hold("for more", 0)
        selectAllByToolbar()
        assertEquals("setup: Select All did not select the paragraph", 0 to paragraph.length, range("for more"))
        m = mark()
        copyByKey()
        assertComposeOnly("the live Select All", m, listOf(paragraph, paragraph))
        hold("for more", 0)
        m = mark()
        copyByToolbar()
        assertComposeOnly("the live toolbar", m, listOf("for"))
        assertTrue("setup: the stale window closed early", nodeWithText(n) && readOnlyShown())
        scrollTo("u3")
        hold("Thanks", 2)
        assertEquals("setup: no live hold on Thanks", 2, handles().size)
        m = mark()
        copyByKey()
        assertComposeOnly("the live new hold", m, listOf("Thanks", "Thanks"))
        m = mark()
        userCopy("u3").performClick()
        rule.waitForIdle()
        assertComposeOnly("the live user Copy", m, listOf("Thanks"))
        scrollTo("r4/b2/c0")
        m = mark()
        codeCopy().performClick()
        rule.waitForIdle()
        assertComposeOnly("the live block Copy", m, listOf("block text"))
        scrollTo("r4/b3/c0")
        m = mark()
        tableCopy().performClick()
        rule.waitForIdle()
        assertComposeOnly("the live table Copy", m, listOf("| a | b |\n|---|---|\n| cell | two |"))
        scrollTo("r2/a0")
        m = mark()
        pathCopy().performClick()
        rule.waitForIdle()
        assertComposeOnly("the live file path Copy", m, listOf("/tmp/chart.png"))
        scrollTo("r4")
        step("r4").performClick()
        rule.waitForIdle()
        assertTrue("the live step showed no detail", sheet())
        Espresso.pressBack()
        rule.waitForIdle()
        scrollTo("r4/b1/c0")
        hold("for more", 0)
        armed("for more", null)
        m = mark()
        assertEquals(
            "the live accessibility clear",
            listOf(true, -1 to -1, emptyList<String?>(), m.android, 0),
            listOf(selectByService("for more", -1, -1), range("for more"), compose.history.drop(m.compose), platformText(), writesSince(m)),
        )
        hold("for more", 0)
        armed("for more", null)
        val j = indexIn("first")
        assertTrue("setup: the list row is not on screen", displayed(textMatcher("first"), unmerged = true) && range("first") == (-1 to -1))
        m = mark()
        assertEquals(
            "the live accessibility selection of another row",
            listOf(true, -1 to -1, j to j + 5, emptyList<String?>(), m.android, 0),
            listOf(selectByService("first", j, j + 5), range("for more"), range("first"), compose.history.drop(m.compose), platformText(), writesSince(m)),
        )
    }

    /** Both of [first] and [second] draw the same items; the composition shows [first] throughout. */
    private fun secondAttempt(first: ReaderUiState) =
        ReaderUiState("Backup notes", ReaderBody.Shown((first.body as ReaderBody.Shown).items, ReadTag(2, tag.lease, tag.life)))

    @Test
    fun aNewAttemptRefusesTheOldSelectionBeforeRepaint() {
        val first = shownOf(rows1to4)
        val second = secondAttempt(first)
        var now = first
        mountScreen({ first }, { now })
        scrollTo("r4/b1/c0")
        hold("for more", 0)
        val i = indexIn("for more")
        val n = armed("for more", i to i + 3)
        var m = mark()
        copyByKey()
        assertComposeOnly("setup: the live copy key did not write", m, listOf("for", "for"))
        val live = mark()
        now = second
        m = mark()
        copyByKey()
        assertUntouched("the old attempt was copied by the copy key after a new attempt", m)
        m = mark()
        assertEquals(
            "the old attempt reached the platform clipboard after a new attempt",
            listOf(false, emptyList<String?>(), m.android, 0),
            listOf(copyByService("for more"), compose.history.drop(m.compose), platformText(), writesSince(m)),
        )
        val r = range("for more")
        m = mark()
        assertEquals(
            "the old attempt took an accessibility selection after a new attempt",
            listOf(false, r, emptyList<String?>(), m.android, 0),
            listOf(selectByService("for more", i, i + 3), range("for more"), compose.history.drop(m.compose), platformText(), writesSince(m)),
        )
        m = mark()
        link().performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(
            "the old attempt opened a link after a new attempt",
            listOf(emptyList<String>(), emptyList<String?>(), m.android, 0),
            listOf(links.opened.toList(), compose.history.drop(m.compose), platformText(), writesSince(m)),
        )
        m = mark()
        copyByToolbar()
        assertUntouched("the old attempt was copied by the toolbar after a new attempt", m)
        assertTrue("setup: the old attempt left before the routes ran", nodeWithText(n) && readOnlyShown())
        assertUntouched("the new attempt cleared or replaced a clip written while live", live)
    }

    /** The three callbacks an old attempt or page kept, each invoked on Main by its captured lambda, against a new selection of the word for. */
    private fun retainedCallbacks(page: String, i: Int, oldCopy: () -> Boolean, oldSelect: (Int, Int, Boolean) -> Boolean, oldLink: () -> Boolean) {
        var m = mark()
        var copied = true
        rule.runOnUiThread { copied = oldCopy() }
        assertEquals(
            "an old attempt's retained Copy acted on $page",
            listOf(false, i to i + 3, emptyList<String?>(), m.android, 0),
            listOf(copied, range("for more"), compose.history.drop(m.compose), platformText(), writesSince(m)),
        )
        m = mark()
        var set = true
        rule.runOnUiThread { set = oldSelect(i + 4, i + 8, false) }
        assertEquals(
            "an old attempt's retained selection acted on $page",
            listOf(false, i to i + 3, emptyList<String?>(), m.android, 0),
            listOf(set, range("for more"), compose.history.drop(m.compose), platformText(), writesSince(m)),
        )
        m = mark()
        rule.runOnUiThread { oldLink() }
        assertEquals(
            "an old attempt's retained link opened",
            listOf(emptyList<String>(), i to i + 3, emptyList<String?>(), m.android, 0),
            listOf(links.opened.toList(), range("for more"), compose.history.drop(m.compose), platformText(), writesSince(m)),
        )
    }

    @Test
    fun aNewAttemptForgetsTheOldSelection() {
        val first = shownOf(rows1to4)
        val second = secondAttempt(first)
        var composed by mutableStateOf(first)
        var now = first
        mountScreen({ composed }, { now })
        scrollTo("r4/b1/c0")
        hold("for more", 0)
        val i = indexIn("for more")
        val node = textNode("for more").fetchSemanticsNode()
        assertTrue("setup: no live selection of for", range("for more") == (i to i + 3) && handles().size == 2 && toolbar != null)
        val oldCopy = node.config[SemanticsActions.CopyText].action!!
        val oldSelect = node.config[SemanticsActions.SetSelection].action!!
        val oldLink = link().fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        val oldMode = toolbar
        val d = mark()
        rule.runOnUiThread {
            composed = second
            now = second
        }
        rule.waitForIdle()
        assertTrue("setup: the new attempt drew no transcript", displayed(textMatcher("for more"), unmerged = true))
        assertUntouched("the replacement wrote a clipboard while disposing the old attempt", d)
        assertEquals("the new attempt kept the old attempt's selection", 0, handles().size)
        assertEquals("the new attempt kept the old range", -1 to -1, range("for more"))
        assertTrue("the new attempt kept the old toolbar", toolbar == null && oldMode != null && oldMode in finished)
        var m = mark()
        copyByKey()
        assertUntouched("the new attempt copied the old selection", m)
        hold("for more", 0)
        armed("for more", i to i + 3, "setup: the new attempt cannot select")
        retainedCallbacks("the new page", i, oldCopy, oldSelect, oldLink)
        m = mark()
        copyByKey()
        assertComposeOnly("the new attempt cannot copy its own selection", m, listOf("for", "for"))
    }

    /** The screen whose action state turns to [state] while the old leaf with its live selection stays drawn. */
    private fun refusedWhile(state: ReaderUiState, what: String) {
        val first = shownOf(rows1to4 + row8)
        var now = first
        mountScreen({ first }, { now })
        scrollTo("r4/b1/c0")
        hold("for more", 0)
        val i = indexIn("for more")
        val n = armed("for more", i to i + 3)
        var m = mark()
        copyByKey()
        assertComposeOnly("setup: the live copy key did not write", m, listOf("for", "for"))
        val live = mark()
        now = state
        m = mark()
        copyByKey()
        assertUntouched("$what was copied by the copy key", m)
        m = mark()
        assertEquals(
            "$what reached the platform clipboard through the accessibility Copy",
            listOf(false, emptyList<String?>(), m.android, 0),
            listOf(copyByService("for more"), compose.history.drop(m.compose), platformText(), writesSince(m)),
        )
        val r = range("for more")
        m = mark()
        assertEquals(
            "$what took an accessibility selection",
            listOf(false, r, emptyList<String?>(), m.android, 0),
            listOf(selectByService("for more", i, i + 3), range("for more"), compose.history.drop(m.compose), platformText(), writesSince(m)),
        )
        m = mark()
        link().performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(
            "$what opened a link",
            listOf(emptyList<String>(), emptyList<String?>(), m.android, 0),
            listOf(links.opened.toList(), compose.history.drop(m.compose), platformText(), writesSince(m)),
        )
        m = mark()
        copyByToolbar()
        assertUntouched("$what was copied by the toolbar", m)
        assertTrue("setup: the page left before the routes ran", nodeWithText(n) && readOnlyShown())
        scrollTo("r4/b2/c0")
        val blockId = codeCopy().fetchSemanticsNode().id
        m = mark()
        codeCopy().performClick()
        rule.waitForIdle()
        assertUntouched("a block of $what was copied", m)
        assertUntouched("the change of state cleared or replaced a clip written while live", live)
        assertTrue(
            "setup: the page left before the routes ran",
            readOnlyShown() && count(byId(blockId) and hasContentDescription(string(R.string.code_copy)) and hasAnyAncestor(hasTestTag("reply:r4/b2/c0"))) == 1,
        )
    }

    @Test
    fun anOfflinePageCopiesNothing() = refusedWhile(ReaderUiState("", ReaderBody.Offline), "an offline transcript")

    @Test
    fun aWithdrawnBodyCopiesNothing() = refusedWhile(ReaderUiState("", ReaderBody.Withdrawn), "a withdrawn body")

    @Test
    fun aLoadingBodyCopiesNothing() = refusedWhile(ReaderUiState("", ReaderBody.Loading), "a loading body")

    @Test
    fun aShownScreenCopiesAtActionTime() {
        val first = shownOf(rows1to4 + row8)
        mountScreen({ first }, { first })
        scrollTo("r4/b1/c0")
        hold("for more", 0)
        val i = indexIn("for more")
        armed("for more", i to i + 3)
        var m = mark()
        copyByKey()
        assertComposeOnly("the shown screen's copy key", m, listOf("for", "for"))
        m = mark()
        assertAndroidOnly("the shown screen's accessibility Copy", m, copyByService("for more"), "for")
        hold("for more", 0)
        m = mark()
        assertEquals(
            "the shown screen's accessibility selection",
            listOf(true, i to i + 3, emptyList<String?>(), m.android, 0),
            listOf(selectByService("for more", i, i + 3), range("for more"), compose.history.drop(m.compose), platformText(), writesSince(m)),
        )
        m = mark()
        link().performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(
            "the shown screen's link",
            listOf(listOf("https://example.com/notes"), emptyList<String?>(), m.android, 0),
            listOf(links.opened.toList(), compose.history.drop(m.compose), platformText(), writesSince(m)),
        )
        hold("for more", 0)
        m = mark()
        copyByToolbar()
        assertComposeOnly("the shown screen's toolbar", m, listOf("for"))
        scrollTo("r4/b2/c0")
        m = mark()
        codeCopy().performClick()
        rule.waitForIdle()
        assertComposeOnly("the shown screen's block Copy", m, listOf("block text"))
    }

    @Test
    fun aClosedPageCopiesNothing() {
        val page = mountPage(rows1to4 + row8)
        scrollTo("r4/b1/c0")
        hold("for more", 0)
        val i = indexIn("for more")
        armed("for more", i to i + 3)
        var m = mark()
        assertAndroidOnly("setup: the live accessibility Copy did not write", m, copyByService("for more"), "for")
        hold("for more", 0)
        val n = armed("for more", i to i + 3)
        m = mark()
        copyByKey()
        assertComposeOnly("setup: the live copy key did not write", m, listOf("for", "for"))
        val live = mark()
        rule.runOnUiThread { page.life.end() }
        m = mark()
        copyByKey()
        assertUntouched("a closed page was copied by the copy key", m)
        m = mark()
        assertEquals(
            "a closed page reached the platform clipboard through the accessibility Copy",
            listOf(false, emptyList<String?>(), m.android, 0),
            listOf(copyByService("for more"), compose.history.drop(m.compose), platformText(), writesSince(m)),
        )
        val r = range("for more")
        m = mark()
        assertEquals(
            "a closed page took an accessibility selection",
            listOf(false, r, emptyList<String?>(), m.android, 0),
            listOf(selectByService("for more", i, i + 3), range("for more"), compose.history.drop(m.compose), platformText(), writesSince(m)),
        )
        m = mark()
        link().performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(
            "a closed page opened a link",
            listOf(emptyList<String>(), emptyList<String?>(), m.android, 0),
            listOf(links.opened.toList(), compose.history.drop(m.compose), platformText(), writesSince(m)),
        )
        m = mark()
        copyByToolbar()
        assertUntouched("a closed page was copied by the toolbar", m)
        assertTrue("setup: the closed page left before the routes ran", nodeWithText(n) && readOnlyShown())
        scrollTo("r4/b2/c0")
        val blockId = codeCopy().fetchSemanticsNode().id
        m = mark()
        codeCopy().performClick()
        rule.waitForIdle()
        assertUntouched("a closed page's block was copied", m)
        assertUntouched("the close cleared or replaced a clip written while live", live)
        assertTrue(
            "setup: the closed page left before the routes ran",
            readOnlyShown() && count(byId(blockId) and hasContentDescription(string(R.string.code_copy)) and hasAnyAncestor(hasTestTag("reply:r4/b2/c0"))) == 1,
        )
    }

    @Test
    fun theReaderToolbarOffersOnlyCopyAndSelectAll() {
        registerTranslate()
        mountScreen(rows1to4)
        scrollTo("r4/b1/c0")
        hold("for more", 0)
        assertNotNull("setup: the reader's hold showed no toolbar", toolbar)
        assertTrue("the reader's toolbar lacks Copy or Select All", menuOffersCopyAndSelectAll())
        assertTrue("the reader's toolbar offers another app's action", visibleItems().all { it.first == android.R.id.copy || it.first == android.R.id.selectAll })
    }

    @Test
    fun theOwnToolbarOffersAnotherApp() {
        registerTranslate()
        val items = buildTranscript(rows1to4)
        mount { OwnList(items) }
        scrollTo("r4/b1/c0")
        hold("for more", 0)
        assertTrue("setup: the probe adds no app action", visibleItems().any { it.second == "Translate" })
    }

    /** What the reopen tests keep from page one, armed on the word for. */
    private class Reopen(
        val nav: ReaderNav, val oldPage: ReaderNav.Page?, val oldId: Int, val oldMode: ActionMode?, val i: Int,
        val oldCopy: () -> Boolean, val oldSelect: (Int, Int, Boolean) -> Boolean, val oldLink: () -> Boolean,
    )

    private fun reopenSetup(): Reopen {
        lateinit var nav: ReaderNav
        val online = flowOf(true)
        source = FakeSource(rows1to4 + row8)
        serve()
        mount {
            nav = remember { ReaderNav() }
            nav.reading?.let { page -> key(page) { OtherReaderPage(page, admission, source, online, 1f, {}) } }
        }
        rule.runOnUiThread { nav.open(ref) }
        waitFor("setup: the page did not read its first attempt") { listShown() && source.calls.get() == 1 }
        scrollTo("r4/b1/c0")
        hold("for more", 0)
        val i = indexIn("for more")
        armed("for more", i to i + 3)
        val m = mark()
        copyByKey()
        assertComposeOnly("setup: the live copy key did not write", m, listOf("for", "for"))
        val node = textNode("for more").fetchSemanticsNode()
        assertTrue("setup: no live selection on page one", handles().size == 2 && toolbar != null)
        val kept = Reopen(
            nav, nav.reading, node.id, toolbar, i,
            node.config[SemanticsActions.CopyText].action!!,
            node.config[SemanticsActions.SetSelection].action!!,
            link().fetchSemanticsNode().config[SemanticsActions.OnClick].action!!,
        )
        assertTrue("fixture: the old host has no Android focus", host.isFocused)
        return kept
    }

    private fun ctrlC(action: Int) = KeyEvent(0, 0, action, KeyEvent.KEYCODE_C, 0, KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON)

    @Test
    fun aReopenedTipForgetsTheOldSelection() {
        val old = reopenSetup()
        val provider = provider()
        var copied = true
        rule.mainClock.autoAdvance = false
        var m = mark()
        try {
            rule.runOnUiThread {
                old.nav.close()
                old.nav.open(ref)
                host.dispatchKeyEvent(ctrlC(KeyEvent.ACTION_DOWN))
                host.dispatchKeyEvent(ctrlC(KeyEvent.ACTION_UP))
                copied = provider.performAction(old.oldId, AccessibilityNodeInfo.ACTION_COPY, null)
            }
            assertEquals("the old page was copied by the copy key after a reopen", emptyList<String?>(), compose.history.drop(m.compose))
            assertEquals("the old page reached the platform clipboard after a reopen", Triple(false, m.android, 0), Triple(copied, platformText(), writesSince(m)))
            assertTrue("setup: the old page left before the routes ran", nodeWithText(old.oldId) && readOnlyShown())
        } finally {
            rule.mainClock.autoAdvance = true
        }
        waitFor("setup: the reopened page did not read its own attempt") {
            val page = old.nav.reading
            source.calls.get() == 2 && page != null && page !== old.oldPage &&
                page.ref === ref && page.life.isOpen &&
                rule.onAllNodes(textMatcher("for more"), useUnmergedTree = true)
                    .fetchSemanticsNodes().singleOrNull()?.let { it.id != old.oldId } == true
        }
        assertUntouched("the reopen wrote a clipboard before the new page was used", m)
        assertEquals("the reopened tip kept the old selection", 0, handles().size)
        assertEquals("the reopened tip kept the old range", -1 to -1, range("for more"))
        assertTrue("the reopened tip kept the old toolbar", toolbar == null && old.oldMode != null && old.oldMode in finished)
        m = mark()
        copyByKey()
        assertUntouched("the reopened tip copied the old selection", m)
        scrollTo("r4/b1/c0")
        hold("for more", 0)
        armed("for more", old.i to old.i + 3, "setup: the reopened tip cannot select")
        retainedCallbacks("the reopened page", old.i, old.oldCopy, old.oldSelect, old.oldLink)
        m = mark()
        copyByKey()
        assertComposeOnly("the reopened tip cannot copy its own selection", m, listOf("for", "for"))
    }

    @Test
    fun anOpenPageCopiesInOneTurn() {
        val old = reopenSetup()
        val provider = provider()
        var copied = false
        rule.mainClock.autoAdvance = false
        try {
            val m = mark()
            rule.runOnUiThread {
                host.dispatchKeyEvent(ctrlC(KeyEvent.ACTION_DOWN))
                host.dispatchKeyEvent(ctrlC(KeyEvent.ACTION_UP))
                copied = provider.performAction(old.oldId, AccessibilityNodeInfo.ACTION_COPY, null)
            }
            assertEquals(
                "the one-turn key and service input wrote nothing on a live page",
                listOf(listOf("for", "for"), true, "for", 1),
                listOf(compose.history.drop(m.compose), copied, platformText(), writesSince(m)),
            )
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }

    // ---- classification

    private fun classifierParents(): List<TextClassificationManager> =
        listOf<Context>(activity(), app).map { it.getSystemService(TextClassificationManager::class.java) }

    /** Joins the worker and drains the UI until [ready] holds and no worker task is pending or new across a drain; 10 s of real time. */
    private fun settle(worker: ClassifierWorker, what: String, ready: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (true) {
            if (System.nanoTime() - deadline >= 0) throw AssertionError("setup: $what did not settle within 10 s")
            assertTrue("setup: the classifier worker did not drain", worker.barrier(deadline))
            rule.waitForIdle()
            val before = worker.submitted.get() to worker.finished.get()
            assertTrue("setup: the classifier worker did not drain", worker.barrier(deadline))
            rule.waitForIdle()
            val after = worker.submitted.get() to worker.finished.get()
            if (ready() && before == after && after.first == after.second) return
        }
    }

    @Test
    fun theReaderSendsNoTextForClassification() {
        val worker = ClassifierWorker()
        val recorder = RecordingClassifier()
        var parents: List<TextClassificationManager> = emptyList()
        val shown = shownOf(rows1to4)
        withTeardown({
            mount {
                CompositionLocalProvider(LocalTextClassifierCoroutineContext provides worker.context) {
                    OtherReaderScreen(shown, {}, {}, zone = ZoneOffset.UTC, today = FIXED_TODAY, currentState = { shown })
                }
            }
            parents = classifierParents()
            for (p in parents) {
                p.setTextClassificationSessionFactory { recorder }
                p.setTextClassifier(recorder)
            }
            assertTrue("setup: the reader showed no transcript", listShown())
            scrollTo("r4/b1/c0")
            assertEquals("setup: the reader showed no transcript", 1, count(textMatcher("for more"), unmerged = true))
            val n0 = worker.finished.get()
            hold("for more", 0)
            settle(worker, "the reader's hold") { handles().size == 2 && toolbar != null }
            assertTrue(
                "setup: the reader's hold or menu did not complete",
                range("for more") == forWord() && handles().size == 2 && toolbar != null && menuOffersCopyAndSelectAll(),
            )
            assertTrue("setup: no classification work ran for the reader's selection", worker.finished.get() > n0)
            var m = mark()
            copyByKey()
            assertComposeOnly("setup: the reader's Compose Copy did not work", m, listOf("for", "for"))
            m = mark()
            assertAndroidOnly("setup: the reader's platform Copy did not work", m, copyByService("for more"), "for")
            assertEquals("reader text reached the parent classifier", emptyList<Triple<String, Int, Int>>(), recorder.requests.toList())
            hold("for more", 0)
            settle(worker, "the second hold") { handles().size == 2 && toolbar != null }
            val n1 = worker.finished.get()
            val drag = SplitDrag("for more", 3, 8)
            drag.begin()
            rule.runOnUiThread { tag.lease.retire() }
            drag.end()
            settle(worker, "the stale menu") { toolbar != null }
            println("record: stale menu range -> ${range("for more")}")
            assertNotNull("setup: the stale menu did not show", toolbar)
            assertTrue("setup: no classification work ran for the stale menu", worker.finished.get() > n1)
            assertEquals("reader text reached the parent classifier after the offer ended", emptyList<Triple<String, Int, Int>>(), recorder.requests.toList())
        }, {
            for (p in parents) {
                p.setTextClassificationSessionFactory(null)
                p.setTextClassifier(null)
            }
        }, {
            assertTrue("teardown: the classifier worker did not end", worker.shutDown())
        })
    }

    @Test
    fun theOwnListSendsTheSelectionForClassification() {
        val worker = ClassifierWorker()
        val recorder = RecordingClassifier()
        var parents: List<TextClassificationManager> = emptyList()
        val items = buildTranscript(rows1to4)
        withTeardown({
            mount { CompositionLocalProvider(LocalTextClassifierCoroutineContext provides worker.context) { OwnList(items) } }
            parents = classifierParents()
            for (p in parents) {
                p.setTextClassificationSessionFactory { recorder }
                p.setTextClassifier(recorder)
            }
            scrollTo("r4/b1/c0")
            val n = worker.finished.get()
            hold("for more", 0)
            settle(worker, "the own hold") { handles().size == 2 && toolbar != null }
            assertTrue("setup: no classification work ran for the own selection", worker.finished.get() > n)
            val t = layout("for more").layoutInput.text.text
            val i = t.indexOf("for more")
            assertTrue("setup: the own list sent no classification request for the held word", Triple(t, i, i + 3) in recorder.requests)
        }, {
            for (p in parents) {
                p.setTextClassificationSessionFactory(null)
                p.setTextClassifier(null)
            }
        }, {
            assertTrue("teardown: the classifier worker did not end", worker.shutDown())
        })
    }

    @Test
    fun aReaderThatCannotIsolateClassificationShowsNoText() {
        val shown = shownOf(rows1to4)
        withTeardown({
            mount {
                val activity = activity()
                val aliasing = remember(activity) {
                    object : ContextWrapper(activity) {
                        override fun createConfigurationContext(overrideConfiguration: Configuration): Context = this
                    }
                }
                CompositionLocalProvider(LocalContext provides aliasing) {
                    OtherReaderScreen(shown, {}, {}, zone = ZoneOffset.UTC, today = FIXED_TODAY, currentState = { shown })
                }
            }
            assertEquals(
                "a reader that could not isolate classification showed its text",
                0,
                count(hasText("example.com/notes", substring = true) or hasText("Thanks", substring = true), unmerged = true),
            )
            assertEquals("a reader that could not isolate classification offered Retry", 0, count(hasText(string(R.string.chat_load_retry)), unmerged = true))
            assertTrue("setup: the fail-closed page lost its header", displayed(hasText(string(R.string.chat_load_failed_text))) && readOnlyShown())
        }, {
            if (hostReady()) {
                val manager = activity().getSystemService(TextClassificationManager::class.java)
                manager.setTextClassificationSessionFactory(null)
                manager.setTextClassifier(null)
            }
        })
    }

    // ---- no false feedback and the isolated gates

    @Test
    fun aRefusedCopySaysNothing() {
        val shown = shownOf(rows1to4 + row8)
        var now = shown
        mountScreen({ shown }, { now })
        scrollTo("r4/b2/c0")
        val done = string(R.string.copy_done)
        val failed = string(R.string.copy_failed)
        assertTrue("fixture: the code Copy shows a result before any tap", listOf(done, failed, string(R.string.copy_too_large)).all { count(hasText(it)) == 0 })
        rule.mainClock.autoAdvance = false
        try {
            now = ReaderUiState("", ReaderBody.Withdrawn)
            var m = mark()
            codeCopy().performClick()
            rule.mainClock.advanceTimeByFrame()
            assertEquals("a refused Copy reported success", 0, count(hasText(done)))
            assertEquals("a refused Copy reported a failure", 0, count(hasText(failed)))
            assertUntouched("a refused Copy wrote", m)
            now = shown
            m = mark()
            codeCopy().performClick()
            rule.mainClock.advanceTimeByFrame()
            assertTrue("setup: a live Copy after a refused one reported nothing", displayed(hasText(done)))
            assertComposeOnly("setup: a live Copy after a refused one did not write", m, listOf("block text"))
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }

    private fun wholeTap(stale: Boolean) {
        assertTrue("fixture: the message is not over twice the clip limit", huge.single().content.length > 2 * MAX_CLIP_CHARS)
        val shown = shownOf(huge)
        var now = shown
        mountScreen({ shown }, { now })
        val tooLarge = string(R.string.copy_too_large)
        rule.mainClock.autoAdvance = false
        try {
            if (stale) now = ReaderUiState("", ReaderBody.Withdrawn)
            val m = mark()
            userCopy("u1").performClick()
            rule.mainClock.advanceTimeByFrame()
            if (stale) {
                assertEquals("a stale whole-message tap reported Too large", 0, count(hasText(tooLarge)))
                assertUntouched("a stale whole-message tap wrote", m)
            } else {
                assertTrue("setup: a live whole-message tap over the limit did not report Too large", displayed(hasText(tooLarge)))
                assertUntouched("setup: a too-large whole Copy wrote", m)
            }
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }

    @Test
    fun aStaleWholeTapReportsNothing() = wholeTap(stale = true)

    @Test
    fun aLiveWholeTapReportsTooLarge() = wholeTap(stale = false)

    @Test
    fun aStaleStepSchedulesNoDetail() {
        val shown = shownOf(rowsAll)
        var now = shown
        mountScreen({ shown }, {
            reads++
            now
        })
        scrollTo("r4")
        assertFalse("fixture: the detail sheet is open before the step", sheet())
        val click = step("r4").fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        rule.mainClock.autoAdvance = false
        try {
            now = ReaderUiState("", ReaderBody.Withdrawn)
            rule.runOnUiThread {
                click()
                Snapshot.sendApplyNotifications()
                reads = 0
            }
            rule.mainClock.advanceTimeByFrame()
            assertEquals("a stale step scheduled detail presentation", 0, reads)
        } finally {
            rule.mainClock.autoAdvance = true
        }
        rule.waitForIdle()
        assertEquals("a stale step opened its detail", false to emptyList<String>(), sheet() to links.opened.toList())
    }

    @Test
    fun aLiveStepShowsItsDetail() {
        val shown = shownOf(rowsAll)
        mountScreen({ shown }, {
            reads++
            shown
        })
        scrollTo("r4")
        assertFalse("fixture: the detail sheet is open before the step", sheet())
        val click = step("r4").fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        rule.mainClock.autoAdvance = false
        try {
            rule.runOnUiThread {
                click()
                Snapshot.sendApplyNotifications()
                reads = 0
            }
            rule.mainClock.advanceTimeByFrame()
            assertTrue("setup: one frame after a live step composed no detail branch", reads > 0)
        } finally {
            rule.mainClock.autoAdvance = true
        }
        rule.waitForIdle()
        assertTrue("setup: a live step showed no detail", sheet())
    }

    @Test
    fun aStepAcceptedBeforeRetirementRevealsNothing() {
        val shown = shownOf(rowsAll)
        mountScreen({ shown }, {
            reads++
            shown
        })
        scrollTo("r4")
        assertFalse("fixture: the detail sheet is open before the step", sheet())
        val click = step("r4").fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        rule.mainClock.autoAdvance = false
        try {
            rule.runOnUiThread {
                click()
                tag.lease.retire()
            }
        } finally {
            rule.mainClock.autoAdvance = true
        }
        rule.waitForIdle()
        assertFalse("a step accepted before retirement revealed its detail", sheet())
    }

    // ---- the page reads the view model's action state

    private fun observedLoss(loss: Boolean) {
        val queue = QueueMain()
        val online = MutableStateFlow(true)
        var mounted by mutableStateOf(true)
        val page = ReaderNav.Page(ref, ReadLife())
        source = FakeSource(rows1to4)
        Dispatchers.setMain(queue)
        try {
            withTeardown({
                serve()
                mount { if (mounted) OtherReaderPage(page, admission, source, online, 1f, {}) }
                queue.drainUntil("setup: the page never showed") {
                    rule.waitForIdle()
                    displayed(textMatcher("for more"), unmerged = true)
                }
                scrollTo("r4/b1/c0")
                queue.runQueued("setup: the shown page's work did not drain")
                hold("for more", 0)
                armed("for more", forWord())
                val m0 = mark()
                copyByKey()
                assertComposeOnly("setup: the live page did not copy", m0, listOf("for", "for"))
                val m = mark()
                if (loss) {
                    online.value = false
                    assertEquals("setup: the loss woke more than the view model's collector", 1, queue.queued)
                    assertTrue("setup: the view model's collector did not run", queue.runOne())
                    assertTrue("setup: the page repainted before the check", count(textMatcher(paragraph), unmerged = true) == 1 && readOnlyShown())
                    assertFalse("setup: the lease ended, so the page's action state was not what refused", ref.lease.retired)
                    copyByKey()
                    assertUntouched("the page left an offline transcript actionable before it repainted", m)
                    queue.drainUntil("setup: the page never showed Offline") {
                        rule.waitForIdle()
                        displayed(hasText(string(R.string.chat_status_offline)))
                    }
                } else {
                    assertEquals("setup: a view model task was queued with no loss", 0, queue.queued)
                    copyByKey()
                    assertComposeOnly("the page refused an action while its view model kept the body", m, listOf("for", "for"))
                }
            }, {
                rule.runOnUiThread { mounted = false }
                rule.waitForIdle()
            }, {
                serving?.let { job -> runBlocking { withContext(Dispatchers.Default) { withTimeout(10_000) { job.cancelAndJoin() } } } }
            }, {
                queue.runQueued("teardown: the cleared view model's work did not drain")
            })
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun aPageDeniesActionsOnTheFirstObservedLoss() = observedLoss(loss = true)

    @Test
    fun aPageActsWhileItsViewModelKeepsTheBody() = observedLoss(loss = false)

    // ---- commit boundaries

    /** The fixed order after each witness's route, then its effect; the worker is joined even after a failure. */
    private fun witness(named: String, held: Held, route: () -> Unit, effect: () -> Unit, cleanup: () -> Unit) {
        withTeardown({
            route()
            assertFalse("setup: the retiring worker never ran", held.stuck)
            assertEquals(named, true to false, held.fired to held.early)
            assertTrue("setup: the retiring worker never returned", held.finish())
            assertTrue("setup: the lease was not retired", tag.lease.retired)
            effect()
        }, cleanup, {
            assertTrue("teardown: the retiring worker did not end", held.finish())
        })
    }

    @Test
    fun aBlockCopyEndsBeforeItsRetirementReturns() {
        val held = Held(tag.lease)
        mountScreen(rows1to4 + row8)
        scrollTo("r4/b2/c0")
        var m = mark()
        witness("a retirement returned while the block Copy was handing off", held, route = {
            compose.onWrite = { held.hold() }
            m = mark()
            codeCopy().performClick()
            rule.waitForIdle()
        }, effect = {
            assertComposeOnly("the admitted block Copy did not complete", m, listOf("block text"))
            m = mark()
            codeCopy().performClick()
            rule.waitForIdle()
            assertUntouched("a block Copy entered after the retirement", m)
        }, cleanup = { compose.onWrite = null })
    }

    @Test
    fun anAccessibilityCopyEndsBeforeItsRetirementReturns() {
        val held = Held(tag.lease)
        mountScreen(rows1to4 + row8)
        scrollTo("r4/b1/c0")
        hold("for more", 0)
        armed("for more", forWord())
        val probe = ClipboardManager.OnPrimaryClipChangedListener { held.hold() }
        var m = mark()
        var copied = false
        witness("a retirement returned while the accessibility Copy was handing off", held, route = {
            platform.addPrimaryClipChangedListener(probe)
            m = mark()
            copied = copyByService("for more")
        }, effect = {
            assertAndroidOnly("the admitted accessibility Copy did not complete", m, copied, "for")
        }, cleanup = { platform.removePrimaryClipChangedListener(probe) })
    }

    @Test
    fun anAccessibilitySelectionEndsBeforeItsRetirementReturns() {
        val held = Held(tag.lease)
        mountScreen(rows1to4 + row8)
        scrollTo("r4/b1/c0")
        hold("for more", 0)
        val i = indexIn("for more")
        armed("for more", i to i + 3)
        val section = OtherLease::class.java.getDeclaredField("section").apply { isAccessible = true }.get(tag.lease)
        var watching = false
        val handle = Snapshot.registerGlobalWriteObserver { if (watching && Thread.holdsLock(section)) held.hold() }
        var m = mark()
        var set = false
        witness("a retirement returned while the accessibility selection was applying", held, route = {
            val id = nodeId("for more")
            m = mark()
            rule.runOnUiThread {
                watching = true
                set = selectById(id, i + 4, i + 8)
                watching = false
            }
        }, effect = {
            assertEquals(
                "the admitted accessibility selection did not apply",
                listOf(true, i + 4 to i + 8, emptyList<String?>(), m.android, 0),
                listOf(set, range("for more"), compose.history.drop(m.compose), platformText(), writesSince(m)),
            )
            assertEquals("an accessibility selection entered after the retirement", false to (i + 4 to i + 8), selectByService("for more", i, i + 3) to range("for more"))
        }, cleanup = { handle.dispose() })
    }

    @Test
    fun aLinkEndsBeforeItsRetirementReturns() {
        val held = Held(tag.lease)
        mountScreen(rows1to4 + row8)
        scrollTo("r4/b1/c0")
        var m = mark()
        witness("a retirement returned while the link was handing off", held, route = {
            links.onOpen = { held.hold() }
            m = mark()
            link().performSemanticsAction(SemanticsActions.OnClick)
        }, effect = {
            assertEquals("the admitted link did not open", listOf("https://example.com/notes"), links.opened.toList())
            m = mark()
            link().performSemanticsAction(SemanticsActions.OnClick)
            assertEquals(
                "a link opened after the retirement",
                listOf(listOf("https://example.com/notes"), emptyList<String?>(), m.android, 0),
                listOf(links.opened.toList(), compose.history.drop(m.compose), platformText(), writesSince(m)),
            )
        }, cleanup = { links.onOpen = null })
    }

    @Test
    fun aSwitchingClipboardWritesNothing() {
        val clipWorker = Executors.newSingleThreadExecutor()
        val parent = SwitchingClipboard(clipWorker.asCoroutineDispatcher())
        withTeardown({
            runBlocking { parent.setClipEntry(ClipEntry(ClipData.newPlainText(null, "calibration"))) }
            assertTrue(
                "setup: the test clipboard did not deliver through its worker",
                parent.ran.tryAcquire(10, TimeUnit.SECONDS) && parent.writes.toList() == listOf("calibration"),
            )
            parent.writes.clear()
            mountScreen(rows1to4 + row8, clipboard = parent)
            scrollTo("r4/b2/c0")
            rule.mainClock.autoAdvance = false
            codeCopy().performClick()
            rule.mainClock.advanceTimeByFrame()
            val early = parent.ran.tryAcquire(300, TimeUnit.MILLISECONDS)
            assertTrue("setup: the clipboard worker did not drain", runCatching { clipWorker.submit(Runnable {}).get(10, TimeUnit.SECONDS) }.isSuccess)
            assertEquals("a clipboard that switched dispatchers wrote outside the commit", false to emptyList<String>(), early to parent.writes.toList())
            assertTrue("a refused in-place write reported a result", listOf(R.string.copy_done, R.string.copy_failed).all { count(hasText(string(it))) == 0 })
        }, {
            rule.mainClock.autoAdvance = true
        }, {
            clipWorker.shutdownNow()
            assertTrue("teardown: the clipboard worker did not end", clipWorker.awaitTermination(10, TimeUnit.SECONDS))
        })
    }

    @Test
    fun aSuspendedClipboardWriteIsNeverResumed() {
        val parent = SuspendingClipboard()
        var resumer: Thread? = null
        withTeardown({
            mountScreen(rows1to4 + row8, clipboard = parent)
            scrollTo("r4/b2/c0")
            rule.mainClock.autoAdvance = false
            codeCopy().performClick()
            rule.mainClock.advanceTimeByFrame()
            val parked = parent.parked
            assertNotNull("setup: the write never suspended", parked)
            val resumed = AtomicBoolean(false)
            val resumeError = AtomicReference<Throwable?>(null)
            val t = thread {
                try {
                    parked!!.resume(Unit)
                    resumed.set(true)
                } catch (e: Throwable) {
                    resumeError.set(e)
                }
            }
            resumer = t
            t.join(10_000)
            assertFalse("setup: the resume thread did not end", t.isAlive)
            assertNull("setup: the resume thread failed", resumeError.get())
            assertTrue("setup: the resume did not complete", resumed.get())
            assertEquals("a suspended clipboard write resumed outside the commit", emptyList<String>(), parent.writes.toList())
            assertTrue("a refused in-place write reported a result", listOf(R.string.copy_done, R.string.copy_failed).all { count(hasText(string(it))) == 0 })
        }, {
            rule.mainClock.autoAdvance = true
        }, {
            resumer?.join(10_000)
        })
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class OtherReaderQueuedTest : ReaderPageFixture() {
    private val scheduler = TestCoroutineScheduler()
    private val dispatcher = StandardTestDispatcher(scheduler)

    @get:Rule(order = 0)
    override val rule: ComposeContentTestRule = createQueuedComposeRule(ComposeUiTestConfig(dispatcher, testTimeout = Duration.INFINITE))

    private var reads = 0

    /** A whole-message Copy admitted while live and queued, then the bounded drain of the rule's own dispatcher. */
    private fun queuedCopy(retire: Boolean) {
        val shown = shownOf(rows1to4 + row8)
        mountScreen({ shown }, {
            reads++
            shown
        })
        scrollTo("u3")
        val click = userCopy("u3").fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        val m = mark()
        var admitted = -1
        rule.runOnUiThread {
            reads = 0
            check(click())
            admitted = reads
            if (retire) tag.lease.retire()
        }
        assertEquals("setup: the tap was not admitted while live", 1, admitted)
        assertUntouched("setup: the queued write ran before the queue was drained", m)
        val barrier = CoroutineScope(dispatcher).launch {}
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!barrier.isCompleted) {
            if (System.nanoTime() - deadline >= 0) throw AssertionError("setup: the queued work did not drain within 10 s")
            scheduler.runCurrent()
        }
        if (retire) assertUntouched("a Copy queued before the retirement was written", m) else assertComposeOnly("the queued live Copy", m, listOf("Thanks"))
    }

    @Test
    fun aCopyQueuedBeforeRetirementWritesNothing() = queuedCopy(retire = true)

    @Test
    fun aCopyQueuedWhileLiveIsWritten() = queuedCopy(retire = false)
}
