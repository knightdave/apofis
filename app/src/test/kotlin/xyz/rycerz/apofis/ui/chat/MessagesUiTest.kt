package xyz.rycerz.apofis.ui.chat

import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ContextWrapper
import android.os.Bundle
import android.text.Spanned
import android.text.style.ClickableSpan
import android.view.ActionMode
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.platform.LocalView
import android.os.Looper
import android.view.ViewConfiguration
import android.view.Window
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.longClick
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.swipe
import org.junit.Assert.assertFalse
import xyz.rycerz.apofis.ui.drawer.PushDrawer
import xyz.rycerz.apofis.ui.drawer.PushDrawerState
import xyz.rycerz.apofis.ui.drawer.rememberPushDrawerState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.LayoutInfo
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import xyz.rycerz.apofis.ui.markdown.BlockKind
import xyz.rycerz.apofis.ui.markdown.DisplayChunk
import xyz.rycerz.apofis.ui.markdown.MdBlock
import xyz.rycerz.apofis.ui.theme.Haptics
import xyz.rycerz.apofis.ui.theme.LocalHaptics
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import java.time.Duration
import java.time.ZoneOffset
import java.util.IdentityHashMap
import org.robolectric.Shadows.shadowOf
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import xyz.rycerz.apofis.chat.AssistantReply
import xyz.rycerz.apofis.chat.ChatItem
import xyz.rycerz.apofis.chat.ReplyOutcome
import xyz.rycerz.apofis.chat.SendState
import xyz.rycerz.apofis.chat.UserMessage
import xyz.rycerz.apofis.run.Connection
import xyz.rycerz.apofis.run.LiveReply
import xyz.rycerz.apofis.settings.ThemeMode
import xyz.rycerz.apofis.sync.SendError
import xyz.rycerz.apofis.ui.FIXED_NOW
import xyz.rycerz.apofis.ui.FIXED_TODAY
import xyz.rycerz.apofis.ui.markdown.COPY_NOTE_MS
import xyz.rycerz.apofis.ui.markdown.MAX_CLIP_CHARS
import xyz.rycerz.apofis.ui.theme.ApofisTheme
import xyz.rycerz.apofis.ui.text.graphemeCut

/** Action rows, bounded text, the paged readers and conversation gestures. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class MessagesUiTest {
    @get:Rule
    val rule = createComposeRule()

    private val frame = 16L

    private class FakeClipboard : Clipboard {
        val writes = ArrayList<String?>()
        override suspend fun getClipEntry(): ClipEntry? = null
        override suspend fun setClipEntry(clipEntry: ClipEntry?) {
            writes += clipEntry?.clipData?.getItemAt(0)?.text?.toString()
        }
        override val nativeClipboard get() = throw UnsupportedOperationException()
    }

    @Composable
    private fun Themed(reduceMotion: Boolean = true, clipboard: Clipboard = FakeClipboard(), content: @Composable () -> Unit) =
        ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = reduceMotion, blur = false) {
            CompositionLocalProvider(LocalClipboard provides clipboard, content = content)
        }

    @Composable
    private fun List(
        items: List<ChatItem>,
        current: (() -> List<ChatItem>)? = null,
        live: LiveReply? = null,
        onLink: (String) -> Unit = {},
        listState: LazyListState = rememberLazyListState(),
        actions: ChatActions = object : ChatActions {},
        onCancel: (UserMessage) -> Unit = {},
    ) = MessageList(
        items, live, emptyMap(), answering = false, actions = actions, onCancel = onCancel, onStep = {},
        listState = listState, contentPadding = PaddingValues(), zone = ZoneOffset.UTC, today = FIXED_TODAY,
        current = current, onLink = onLink,
    )

    private fun state(items: List<ChatItem>, live: LiveReply? = null) =
        ChatUiState("s", "Chat", StatusLine.IDLE, withLive(items, live) { FIXED_NOW }, ComposerMode.SEND_DISABLED, "", live = live)

    private fun count(description: String) = rule.onAllNodes(hasContentDescription(description)).fetchSemanticsNodes().size

    private fun reply(key: String, text: String) = AssistantReply(key, emptyList(), text, FIXED_NOW)

    @Test
    fun actionRowOnlyWhenNotLive() {
        var items by mutableStateOf<List<ChatItem>>(Joined(emptyList(), listOf(AssistantReply("r1", emptyList(), "Hello there", FIXED_NOW, live = true))))
        rule.setContent { Themed { List(items) } }
        assertEquals(0, count("Copy"))
        assertEquals(0, count("Select text"))
        items = listOf(reply("r1", "Hello there"))
        rule.waitForIdle()
        assertEquals(1, count("Copy"))
        assertEquals("selection belongs to the text, not a footer action", 0, count("Select text"))
        items = listOf(reply("r1", " \n\t "))
        rule.waitForIdle()
        assertEquals("a blank reply has nothing to copy", 0, count("Copy"))
    }

    /** The action row of each reply on screen (start aligned, unlike a user bubble's): clipped height and full height. */
    private fun replyRows(): List<Pair<Int, Int>> = rule.onAllNodes(hasContentDescription("Copy")).fetchSemanticsNodes()
        .filter { it.boundsInRoot.left < 100f }
        .sortedBy { it.positionInRoot.y }
        .map { it.boundsInRoot.height.toInt() to it.size.height }

    @Test
    fun storedBubbleWithoutKeyHasActions() {
        val clipboard = FakeClipboard()
        val message = UserMessage("u1", "first\r\nsecond", false, FIXED_NOW, SendState.SENT, idempotencyKey = null)
        rule.setContent { Themed(clipboard = clipboard) { List(listOf(message)) } }
        rule.onNodeWithContentDescription("Copy").performClick()
        rule.waitForIdle()
        assertEquals(listOf<String?>("first\nsecond"), clipboard.writes)
        assertEquals(0, count("Select text"))
    }

    @Test
    fun unsentBubblesKeepTheirControlsAndHaveNoActions() {
        val items = listOf(
            UserMessage("p1", "queued", false, FIXED_NOW, SendState.QUEUED, idempotencyKey = "k1"),
            UserMessage("p2", "sending", false, FIXED_NOW, SendState.SENDING, idempotencyKey = "k2"),
            UserMessage("p3", "failed", false, FIXED_NOW, SendState.FAILED, idempotencyKey = "k3"),
        )
        rule.setContent { Themed { List(items) } }
        assertEquals(0, count("Copy"))
        rule.onNodeWithText("Retry").assertExists()
    }

    @Test
    fun serverSizeRefusalReadsAsTooLarge() {
        val items = listOf(
            UserMessage("p1", "big", false, FIXED_NOW, SendState.FAILED, idempotencyKey = "k1", error = SendError.TOO_LARGE),
            UserMessage("p2", "old", false, FIXED_NOW, SendState.FAILED, idempotencyKey = "k2", error = SendError.HTTP_ERROR),
        )
        rule.setContent { Themed { List(items) } }
        assertEquals(1, rule.onAllNodes(hasText("Message too large for the server")).fetchSemanticsNodes().size)
        assertEquals("an older row keeps the generic text", 1, rule.onAllNodes(hasText("The server reported an error")).fetchSemanticsNodes().size)
        assertEquals(2, rule.onAllNodes(hasText("Retry")).fetchSemanticsNodes().size)
        assertEquals(2, count("Remove message"))
    }

    /** Past the double-tap timeout on the uptime clock the action rows read. */
    private fun later() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ViewConfiguration.getDoubleTapTimeout() + 1L))

    @Test
    fun actionsRunOnceAndReadTheTranscriptWhenTapped() {
        rule.mainClock.autoAdvance = false
        val clipboard = FakeClipboard()
        var items by mutableStateOf<List<ChatItem>>(listOf(reply("r1", "Hello")))
        rule.setContent { Themed(clipboard = clipboard) { List(items) } }
        rule.mainClock.advanceTimeByFrame()
        val copy = rule.onNodeWithContentDescription("Copy")
        copy.performClick()
        copy.performClick()
        rule.mainClock.advanceTimeBy(5 * frame)
        assertEquals("a double tap copies once", listOf<String?>("Hello"), clipboard.writes)
        rule.onNodeWithText("Copied").assertExists()
        later()
        copy.performClick()
        rule.mainClock.advanceTimeBy(5 * frame)
        assertEquals(2, clipboard.writes.size)
        rule.mainClock.advanceTimeBy(COPY_NOTE_MS + 5 * frame)

        // The row reads the transcript when tapped, by key: the same row showing a refreshed text copies that text.
        items = listOf(reply("r1", "Hello, edited"))
        rule.waitForIdle()
        rule.mainClock.advanceTimeByFrame()
        later()
        copy.performClick()
        rule.mainClock.advanceTimeBy(5 * frame)
        assertEquals("Hello, edited", clipboard.writes.last())
        assertEquals("no separate Select action", 0, count("Select text"))
    }

    @Test
    fun copyRefusesTooLargeTextVisibly() {
        val clipboard = FakeClipboard()
        rule.setContent { Themed(clipboard = clipboard) { List(listOf(reply("r1", "x".repeat(MAX_CLIP_CHARS + 1)))) } }
        rule.onNodeWithContentDescription("Copy").performClick()
        rule.waitForIdle()
        assertTrue(clipboard.writes.isEmpty())
        rule.onNodeWithText("Too large to copy").assertExists()
    }

    private fun pageText(): String = text(rule.onNodeWithTag("user:u1/text.page", useUnmergedTree = true).fetchSemanticsNode())

    private fun collapsedText(content: String): String = text(rule.onNode(
        hasAnyAncestor(hasTestTag("user:u1")) and hasText(content.take(5), substring = true),
        useUnmergedTree = true,
    ).fetchSemanticsNode())

    private fun text(node: SemanticsNode) = node.config[SemanticsProperties.Text].joinToString("", transform = AnnotatedString::text)

    private fun nextPart() {
        rule.onNodeWithContentDescription("Next part").performScrollTo().performClick()
        rule.waitForIdle()
    }

    @Test
    fun longUserMessageCollapses() {
        val text = (1..30).joinToString("\n") { "line $it" }
        rule.setContent { Themed { List(listOf(UserMessage("u1", text, false, FIXED_NOW))) } }
        rule.onNodeWithText("Show more").performClick()
        rule.onNodeWithText("Show less").assertExists()
        assertEquals(text, pageText())
        rule.onNodeWithText("Show less").performScrollTo().performClick()
        rule.onNodeWithText("Show more").assertExists()
    }

    @Test
    fun shortUserMessageHasNoToggle() {
        val nine = (1..USER_COLLAPSED_LINES).joinToString("\n") { "line $it" }
        rule.setContent { Themed { List(listOf(UserMessage("u1", nine, false, FIXED_NOW))) } }
        rule.waitForIdle()
        assertEquals(0, rule.onAllNodes(hasText("Show more")).fetchSemanticsNodes().size)
        assertEquals(nine, collapsedText(nine))
    }

    @Test
    fun hugeUserMessageIsNotLaidOutWholeWhenCollapsedOrExpanded() {
        var message by mutableStateOf(UserMessage("u1", "", false, FIXED_NOW))
        rule.setContent { Themed { List(listOf(message)) } }
        val cluster = "x".repeat(PAGE_CHARS - 1) + "👩‍💻"
        val inputs = listOf(
            "w".repeat(100_000), "line\n".repeat(10_000), "😀".repeat(50_000), "start" + "\n".repeat(50_000) + "end",
            "title\n" + "w".repeat(10_000), // expanding must not rewind to the early line break
            cluster + "tail",
        )
        for ((n, text) in inputs.withIndex()) {
            // Unsent too: the full message is reachable from any bubble.
            message = UserMessage("u1", text, false, FIXED_NOW, if (n % 2 == 0) SendState.SENT else SendState.FAILED, idempotencyKey = "k")
            rule.waitForIdle()
            val shown = collapsedText(text)
            assertTrue("collapsed shows a bounded prefix: ${shown.length}", shown.length <= COLLAPSED_MAX_CHARS + GRAPHEME_SLACK)
            assertTrue(text.startsWith(shown))
            rule.onNodeWithText("Show more").performClick()
            rule.waitForIdle()
            val page = pageText()
            assertTrue("expanded shows one bounded piece: ${page.length}", page.length <= PAGE_CHARS + GRAPHEME_SLACK)
            assertTrue("expanding never shows less than before", page.startsWith(shown))
            assertTrue(text.startsWith(page) && page.length < text.length)
            if (n == inputs.lastIndex) assertEquals(cluster, page)
            assertEquals("paging stays inside the bubble", 0, rule.onAllNodes(isDialog()).fetchSemanticsNodes().size)
            rule.onNodeWithContentDescription("Next part").performScrollTo().assertIsDisplayed()
            rule.onNodeWithText("Show less").performScrollTo().performClick()
            rule.waitForIdle()
        }
    }

    @Test
    @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun thePagerControlsHavePolishLabels() {
        val message = UserMessage("u1", "w".repeat(20_000), false, FIXED_NOW)
        rule.setContent { Themed { List(listOf(message)) } }
        rule.onNodeWithText("Pokaż więcej").performClick()
        rule.onNodeWithContentDescription("Następna część").assertIsDisplayed()
        rule.onNodeWithContentDescription("Poprzednia część").assertIsDisplayed()
        rule.onNodeWithText("Pokaż mniej").assertIsDisplayed()
    }

    @Test
    fun oddTextNeverThrowsAndCopiesAsStored() {
        val odd = listOf("", " ", "\uD800", "a\uDC00b", "‮evil‬", "a\r\nb\rc", "‏\n\n\n")
        for (text in odd) {
            assertTrue(text.startsWith(collapsedPrefix(text)))
            assertEquals(text.takeIf { it.isNotBlank() }, actionable(listOf(reply("r1", text)), "r1"))
            assertEquals(text, actionable(listOf(UserMessage("u1", text, false, FIXED_NOW)), "u1"))
            assertEquals(CopyPlan.Write(lf(text)), copyPlan(text, text))
            assertEquals(text, pieces(text).joinToString(""))
        }
        assertNull(actionable(listOf(AssistantReply("r1", emptyList(), "x", FIXED_NOW, live = true)), "r1"))
        assertNull(actionable(listOf(reply("r1", "x")), "r2"))
        assertEquals("pressed on another text", CopyPlan.Skip, copyPlan("new", "old"))
        assertEquals(CopyPlan.Skip, copyPlan(null, "old"))
    }

    @Test
    fun copyGivesTheStoredTextWithLfEndings() {
        val clipboard = FakeClipboard()
        val items = listOf(UserMessage("u1", "a\r\nb\rc\u202E\uD800", false, FIXED_NOW))
        rule.setContent { Themed(clipboard = clipboard) { List(items) } }
        rule.onNodeWithContentDescription("Copy").performClick()
        rule.waitForIdle()
        assertEquals(listOf<String?>("a\nb\nc\u202E\uD800"), clipboard.writes)
    }

    // ---- fix round 1

    /** The pieces as the one cutting function makes them. */
    private fun pieces(text: CharSequence): List<String> {
        val out = ArrayList<String>()
        var start = 0
        do {
            val end = graphemeCut(text, start, start + PAGE_CHARS, up = true)
            out += text.substring(start, end)
            start = end
        } while (start < text.length)
        return out
    }

    @Test
    fun piecesCutOnlyAtGraphemeBoundariesAndConcatenateExactly() {
        val atoms = listOf(
            "a", "w", " ", "\n", "\r", "\r\n", "🇵🇱", "👨‍👩‍👧",
            "é", "́̂", "\uD800", "\uDC00", "😀",
        )
        val random = java.util.Random(5)
        val inputs = ArrayList<String>()
        repeat(40) { inputs += buildString { val n = 20_000 + random.nextInt(9000); while (length < n) append(atoms[random.nextInt(atoms.size)]) } }
        // The review's counterexamples: a flag pair shifted against the cap, combining marks across it, CRLF at it.
        for (shift in 0..3) inputs += "x".repeat(shift) + "🇵🇱".repeat(3000)
        inputs += "x".repeat(PAGE_CHARS - 50) + "e" + "́".repeat(200) + "tail"
        inputs += "x".repeat(PAGE_CHARS - 1) + "\r\n" + "y"
        inputs += "\n".repeat(50_000)
        inputs += "w".repeat(100_000)
        // A cluster longer than the slack whose last code point is a surrogate pair at the window's edge (the review's
        // case), swept across that edge, and long clusters starting well before the cap.
        for (marks in GRAPHEME_SLACK - 8..GRAPHEME_SLACK + 8) inputs += "x".repeat(PAGE_CHARS - 1) + "a" + "\u0301".repeat(marks) + "\uDB40\uDD00" + "tail"
        for (marks in listOf(100, 1500, 3000)) inputs += "x".repeat(PAGE_CHARS - 900) + "a" + "\u0301".repeat(marks) + "tail"
        for (shift in 0..2) inputs += "x".repeat(PAGE_CHARS + GRAPHEME_SLACK - shift - 1) + "\uD83D\uDE00".repeat(4) + "y"
        for (text in inputs) {
            val parts = pieces(text)
            assertEquals(text, parts.joinToString(""))
            val bi = java.text.BreakIterator.getCharacterInstance().apply { setText(text) }
            var end = 0
            for ((i, part) in parts.withIndex()) {
                val start = end
                end += part.length
                assertTrue("piece $i has ${part.length} chars", part.isNotEmpty() && part.length <= PAGE_CHARS + GRAPHEME_SLACK)
                if (end < text.length) {
                    assertTrue("cut $end splits a surrogate pair", !(text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()))
                    val fallback = part.length in PAGE_CHARS..PAGE_CHARS + 1 && bi.following(start + PAGE_CHARS - 1) - start > PAGE_CHARS + GRAPHEME_SLACK - 2
                    assertTrue("cut $end is a grapheme boundary of the whole text (or the documented fallback)", bi.isBoundary(end) || fallback)
                    // At most the cap plus the one grapheme that straddles it.
                    assertTrue("piece $i overshoots", fallback || part.length == PAGE_CHARS || bi.preceding(end) < start + PAGE_CHARS)
                }
            }
        }
        assertEquals(listOf(""), pieces(""))
    }

    /** Counts every character read. */
    private class Counting(val s: String) : CharSequence {
        var reads = 0
        override val length get() = s.length
        override fun get(index: Int): Char = s[index].also { reads++ }
        override fun subSequence(startIndex: Int, endIndex: Int) = s.subSequence(startIndex, endIndex).also { reads += it.length }
        override fun toString() = s.also { reads += it.length }
        // As a String does: hashing or comparing by content reads it all.
        override fun hashCode() = s.hashCode().also { reads += s.length }
        override fun equals(other: Any?) = (other is Counting && other.s == s).also { reads += s.length }
    }

    @Test
    fun copyChecksTheSizeFirstAndNeverNormalizesPastTheLimit() {
        val body = " ".repeat(1_000_000) + "x"
        val huge = Counting(body)
        val pressed = Counting(body) // an equal text in another instance (a refresh)
        assertEquals(CopyPlan.TooLarge, copyPlan(huge, pressed))
        assertEquals("refused by length, unread", 0, huge.reads + pressed.reads)
        val limit = 10
        assertNull(lfWithin(Counting("\r\n".repeat(limit) + "x"), limit))
        assertEquals("\n".repeat(limit), lfWithin(Counting("\r\n".repeat(limit)), limit))
        val over = Counting("a\r\n".repeat(limit))
        assertNull(lfWithin(over, limit))
        assertTrue("reads ${over.reads}", over.reads <= 2 * limit)
        assertEquals(CopyPlan.Write("\n".repeat(MAX_CLIP_CHARS)), "\r\n".repeat(MAX_CLIP_CHARS).let { copyPlan(it, it) })
        assertEquals(CopyPlan.TooLarge, ("\r\n".repeat(MAX_CLIP_CHARS) + "\n").let { copyPlan(it, it) })
        // A huge blank-looking reply is found by its length, not by scanning it for text.
        val spaces = " ".repeat(1_000_000) + "x"
        assertEquals(spaces, actionable(listOf(reply("r1", spaces)), "r1"))
    }

    @Test
    fun anActionDoesNothingUnlessTheTranscriptStillHoldsExactlyThatMessage() {
        rule.mainClock.autoAdvance = false
        val clipboard = FakeClipboard()
        val drawn = listOf<ChatItem>(reply("r1", "old"))
        var now: List<ChatItem> = drawn // the owner's state, changed without a new frame
        rule.setContent { Themed(clipboard = clipboard) { List(drawn, current = { now }) } }
        rule.mainClock.advanceTimeByFrame()
        val copy = rule.onNodeWithContentDescription("Copy")
        for (changed in listOf(emptyList(), listOf(reply("r1", "new")), listOf(AssistantReply("r1", emptyList(), "old", FIXED_NOW, live = true)))) {
            now = changed
            copy.performClick()
            rule.mainClock.advanceTimeBy(5 * frame)
            later()
        }
        assertTrue("removed, edited or live again: nothing copied ${clipboard.writes}", clipboard.writes.isEmpty())
        now = listOf(reply("r1", "old"))
        copy.performClick()
        rule.mainClock.advanceTimeBy(5 * frame)
        assertEquals(listOf<String?>("old"), clipboard.writes)
    }

    @Test
    fun aPressIsBoundToTheMessageItBeganOn() {
        rule.mainClock.autoAdvance = false
        val clipboard = FakeClipboard()
        var items by mutableStateOf<List<ChatItem>>(listOf(reply("r1", "first")))
        rule.setContent { Themed(clipboard = clipboard) { List(items) } }
        rule.mainClock.advanceTimeByFrame()
        val copy = rule.onNodeWithContentDescription("Copy")
        copy.performTouchInput { down(center) }
        items = listOf(reply("r1", "edited under the finger"))
        rule.waitForIdle()
        rule.mainClock.advanceTimeByFrame()
        copy.performTouchInput { up() }
        rule.mainClock.advanceTimeBy(5 * frame)
        assertTrue("the press began on 'first', which is gone: ${clipboard.writes}", clipboard.writes.isEmpty())
        later()
        copy.performClick()
        rule.mainClock.advanceTimeBy(5 * frame)
        assertEquals(listOf<String?>("edited under the finger"), clipboard.writes)
    }

    @Test
    fun theDoubleTapGuardIsPerMessageAndAction() {
        rule.mainClock.autoAdvance = false
        val clipboard = FakeClipboard()
        val items = listOf<ChatItem>(reply("a", "A"), UserMessage("u", "B?", false, FIXED_NOW), reply("b", "B"))
        rule.setContent { Themed(clipboard = clipboard) { List(items) } }
        rule.mainClock.advanceTimeByFrame()
        val copies = rule.onAllNodes(hasContentDescription("Copy"))
        val replies = copies.fetchSemanticsNodes().withIndex().filter { it.value.boundsInRoot.left < 100f }.map { it.index }
        copies[replies[0]].performClick()
        copies[replies[0]].performClick()
        copies[replies[1]].performClick() // another row at another place, within the interval
        rule.mainClock.advanceTimeBy(5 * frame)
        assertEquals(2, clipboard.writes.size)
        assertEquals(setOf<String?>("A", "B"), clipboard.writes.toSet())
    }

    @Test
    fun aRefusedTapStartsNoTimeout() {
        var t = 0L
        val guard = TapGuard(now = { t }, timeout = 300)
        assertTrue(guard.allows("copy:a"))
        t = 10 // refused for another reason: it never ran
        assertTrue(guard.allows("copy:a"))
        guard.ran("copy:a")
        t = 309
        assertTrue("just before the timeout", !guard.allows("copy:a"))
        assertTrue(guard.allows("copy:b"))
        assertTrue(guard.allows("select:a"))
        t = 310
        assertTrue("at the timeout", guard.allows("copy:a"))
    }

    @Test
    fun selectShowsAnyLengthInLazyBoundedPiecesThatConcatenateExactly() {
        var text by mutableStateOf("x".repeat(300_000))
        rule.setContent { Themed { SelectTextScreen(text) {} } }
        for (t in listOf("x".repeat(300_000), "a\n".repeat(30_000) + "tail", "line\r\n".repeat(20_000) + "end")) {
            text = t
            rule.waitForIdle()
            val list = rule.onNode(hasScrollToIndexAction())
            val known = list.fetchSemanticsNode().config[SemanticsProperties.CollectionInfo].rowCount
            assertTrue("opening finds one or two pieces, not all: $known", known in 1..2)
            val seen = ArrayList<String>()
            while (true) {
                if (runCatching { list.performScrollToIndex(seen.size) }.isFailure) break // past the last piece
                rule.waitForIdle()
                val piece = rule.onAllNodes(hasTestTag("select.piece:${seen.size}")).fetchSemanticsNodes().singleOrNull() ?: break
                seen += text(piece)
            }
            assertTrue(seen.size > 1 && seen.all { it.length <= PAGE_CHARS + GRAPHEME_SLACK })
            assertEquals("the selectable pieces are the stored text, separators included", lf(t), seen.joinToString(""))
        }
    }

    @Test
    fun aRecreatedSelectViewStartsAtTheTop() {
        val tester = StateRestorationTester(rule)
        val text = (0 until 12).joinToString("") { "piece$it ".padEnd(PAGE_CHARS, '.') }
        tester.setContent { Themed { SelectTextScreen(text) {} } }
        val list = rule.onNode(hasScrollToIndexAction())
        for (i in 0..7) {
            list.performScrollToIndex(i)
            rule.waitForIdle()
        }
        rule.onNode(hasText("piece7", substring = true)).assertIsDisplayed()
        tester.emulateSavedInstanceStateRestore()
        rule.waitForIdle()
        rule.onNode(hasText("piece0", substring = true)).assertIsDisplayed()
        val found = rule.onNode(hasScrollToIndexAction()).fetchSemanticsNode().config[SemanticsProperties.CollectionInfo].rowCount
        assertTrue("nothing restored: only the pieces at the top found ($found)", found in 1..2)
    }

    private fun assertShortenedUserRow(expected: String, previousPagePrefix: String) {
        val inRow = hasAnyAncestor(hasTestTag("user:u1"))
        val body = rule.onNode(inRow and hasText(expected), useUnmergedTree = true)
        body.assertIsDisplayed()
        assertEquals(expected, text(body.fetchSemanticsNode()))
        rule.onNode(inRow and hasText(previousPagePrefix, substring = true), useUnmergedTree = true).assertDoesNotExist()
        rule.onNode(inRow and hasText("Part ", substring = true), useUnmergedTree = true).assertDoesNotExist()
        for (button in listOf("Previous part", "Next part")) {
            rule.onNode(inRow and hasContentDescription(button), useUnmergedTree = true).assertDoesNotExist()
        }
        rule.onNode(isDialog()).assertDoesNotExist()
        rule.onNodeWithTag("chat.key:s").assertIsDisplayed()
        rule.onNodeWithTag(FIELD_TAG).performClick().assertIsFocused()
    }

    @Test
    fun aRestoredUserPageOnAShortenedBodyShowsItWhole() {
        val tester = StateRestorationTester(rule)
        val long = (0 until 12).joinToString("") { "piece$it ".padEnd(PAGE_CHARS, '.') }
        var state by mutableStateOf(state(listOf(UserMessage("u1", long, false, FIXED_NOW))))
        tester.setContent { Themed { ChatScreen(state, object : ChatActions {}, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY) } }
        rule.onNodeWithText("Show more").performClick()
        repeat(7) { nextPart() }
        rule.onNodeWithText("Part 8").assertIsDisplayed()
        val deepText = pageText().take(24)
        state = ChatUiState("s", "Chat", StatusLine.IDLE, emptyList(), ComposerMode.SEND_DISABLED, "", loaded = false)
        tester.emulateSavedInstanceStateRestore()
        rule.waitForIdle()
        state = state(listOf(UserMessage("u1", "word", false, FIXED_NOW)))
        rule.waitForIdle()
        assertShortenedUserRow("word", deepText)
    }

    @Test
    fun aUserPageSavedDeepAndRestoredOntoAShortenedBodyWithoutLoadingShowsItWhole() {
        val tester = StateRestorationTester(rule)
        val long = (0 until 12).joinToString("") { "piece$it ".padEnd(PAGE_CHARS, '.') }
        var state by mutableStateOf(state(listOf(UserMessage("u1", long, false, FIXED_NOW))))
        tester.setContent { Themed { ChatScreen(state, object : ChatActions {}, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY) } }
        rule.onNodeWithText("Show more").performClick()
        repeat(7) { nextPart() }
        rule.onNodeWithText("Part 8").assertIsDisplayed()
        val deepText = pageText().take(24)
        // Saved while the deep page is still mounted; the retained owner already holds the shorter body on restore.
        state = state(listOf(UserMessage("u1", "word", false, FIXED_NOW)))
        tester.emulateSavedInstanceStateRestore()
        rule.waitForIdle()
        assertShortenedUserRow("word", deepText)
    }

    @Test
    fun theReaderSavedDeepAndRecreatedOntoAShorterBodyShowsItWhole() {
        // The screen itself, outside a dialog window (whose content state is not restored), so saved state would reach it.
        val tester = StateRestorationTester(rule)
        var text by mutableStateOf((0 until 12).joinToString("") { "piece$it ".padEnd(PAGE_CHARS, '.') })
        tester.setContent { Themed { SelectTextScreen(text) {} } }
        val list = rule.onNode(hasScrollToIndexAction())
        for (i in 0..7) {
            list.performScrollToIndex(i)
            rule.waitForIdle()
        }
        text = "word" // saved while deep; the shorter body is there at the restored composition
        tester.emulateSavedInstanceStateRestore()
        rule.waitForIdle()
        rule.onNode(hasText("word")).assertIsDisplayed()
        assertEquals(1, rule.onNode(hasScrollToIndexAction()).fetchSemanticsNode().config[SemanticsProperties.CollectionInfo].rowCount)
    }

    @Test
    fun openingSelectReadsOnePieceOfAFreshBody() {
        val body = Counting("y".repeat(1_000_000))
        rule.setContent { Themed { SelectTextScreen(body) {} } }
        rule.waitForIdle()
        rule.onNodeWithTag("select.piece:0").assertIsDisplayed()
        assertTrue("read ${body.reads} characters before the first piece", body.reads <= 2 * (PAGE_CHARS + GRAPHEME_SLACK + 1))
    }

    @Test
    fun aWordSelectedAtAPieceEdgeCopiesExactly() {
        val clipboard = FakeClipboard()
        val text = "x".repeat(PAGE_CHARS) + "\nomega tail"
        rule.setContent { Themed(clipboard = clipboard) { SelectTextScreen(text) {} } }
        rule.onNode(hasScrollToIndexAction()).performScrollToIndex(1)
        rule.waitForIdle()
        val piece = rule.onNodeWithTag("select.piece:1")
        assertEquals("the piece keeps its leading line break", "\nomega tail", text(piece.fetchSemanticsNode()))
        piece.performTouchInput { longClick(Offset(30f, bottom - 20f)) } // selects the word under the finger
        piece.performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.C) } }
        rule.waitForIdle()
        assertTrue(clipboard.writes.isNotEmpty())
        assertEquals("omega", clipboard.writes.last())
    }

    @Test
    fun aRestoredUserPageWaitsForTheTranscript() {
        val tester = StateRestorationTester(rule)
        var state by mutableStateOf(state(listOf(UserMessage("u1", "w".repeat(20_000), false, FIXED_NOW))))
        tester.setContent { Themed { ChatScreen(state, object : ChatActions {}, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY) } }
        rule.onNodeWithText("Show more").performClick()
        nextPart()
        rule.onNodeWithText("Part 2").assertIsDisplayed()
        val deepText = pageText().take(24)
        state = ChatUiState("s", "Chat", StatusLine.IDLE, emptyList(), ComposerMode.SEND_DISABLED, "", loaded = false)
        tester.emulateSavedInstanceStateRestore()
        rule.waitForIdle()
        assertEquals("loading: no user row is shown yet", 0, rule.onAllNodes(hasTestTag("user:u1")).fetchSemanticsNodes().size)
        state = state(listOf(UserMessage("u1", "Edited words", false, FIXED_NOW)))
        rule.waitForIdle()
        assertShortenedUserRow("Edited words", deepText)
    }

    @Test
    fun noReplyHasActionsWhileARunIsLiveOrUnsettled() {
        val r1 = reply("r1", "Earlier answer")
        val asked = UserMessage("u2", "Next?", false, FIXED_NOW, runId = "A") // its pending send is not settled yet
        val partial = reply("r3", "Half of the")
        val polling = LiveReply("A", "running", "", emptyList(), null, Connection.POLLING)
        var state by mutableStateOf(state(listOf(r1, asked, partial), polling))
        rule.setContent { Themed { ChatScreen(state, object : ChatActions {}, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY) } }
        rule.waitForIdle()
        assertEquals("live: no reply row", 0, replyRows().size)
        // The run's end reaches the screen before the transcript that settled it: still unsettled.
        state = state(listOf(r1, asked, partial))
        rule.waitForIdle()
        assertEquals(0, replyRows().size)
        // The final transcript: the send settled (no run id) and the final body stored.
        state = state(listOf(r1, asked.copy(runId = null), reply("r3", "Half of the answer, now whole.")))
        rule.waitForIdle()
        assertEquals(2, replyRows().size)
    }

    @Test
    fun theRuleCannotMisattributeAReplyToARun() {
        // Clock skew: the phone's send did not match its server row, so the marked bubble comes after the partial reply.
        val skew = listOf<ChatItem>(UserMessage("u1", "ask", false, FIXED_NOW - 70), reply("r2", "partial"), UserMessage("p123", "ask", false, FIXED_NOW, SendState.SENT, "k", runId = "A"))
        assertNull(actionable(skew, "r2"))
        assertNull(actionable(Joined(skew, listOf<ChatItem>(AssistantReply("live", emptyList(), "", FIXED_NOW, live = true))), "r2"))
        // A marker on an earlier turn: everything waits until that run settles, then nothing waits.
        val misplaced = listOf<ChatItem>(UserMessage("uA", "a", false, FIXED_NOW, runId = "A"), reply("rA", "A"), UserMessage("uB", "b", false, FIXED_NOW), reply("rB", "B"))
        assertNull(actionable(misplaced, "rB"))
        val settledA = misplaced.map { if (it is UserMessage) it.copy(runId = null) else it }
        assertEquals("B", actionable(settledA, "rB"))
        assertEquals("A", actionable(settledA, "rA"))
        // A steer inside the running turn carries no run id; the turn's first message does.
        val steered = listOf<ChatItem>(UserMessage("u1", "go", false, FIXED_NOW, runId = "A"), reply("r1", "part one"), UserMessage("s2", "also", true, FIXED_NOW), reply("r2", "part two"))
        assertNull(actionable(steered, "r1"))
        assertNull(actionable(steered, "r2"))
        // Stopped or failed runs settle like any other: their transcript has outcomes and no run id.
        val stopped = listOf<ChatItem>(UserMessage("u1", "go", false, FIXED_NOW), AssistantReply("r1", emptyList(), "half", FIXED_NOW, outcome = ReplyOutcome.STOPPED))
        assertEquals("half", actionable(stopped, "r1"))
        val failed = listOf<ChatItem>(UserMessage("u1", "go", false, FIXED_NOW), AssistantReply("r1", emptyList(), "err", FIXED_NOW, outcome = ReplyOutcome.FAILED))
        assertEquals("err", actionable(failed, "r1"))
        // A transcript loaded with no local runs: every stored reply is actionable.
        val history = listOf<ChatItem>(reply("r0", "leading"), UserMessage("u1", "q", false, FIXED_NOW), reply("r1", "a"), UserMessage("u2", "q2", false, FIXED_NOW), reply("r2", "b"))
        for (key in listOf("r0", "r1", "r2")) assertTrue(actionable(history, key) != null)
        assertNull("a live run blocks it too", actionable(history, "r2", running = true))
    }

    /** Counts every item read. */
    private class CountingList(private val items: List<ChatItem>) : AbstractList<ChatItem>() {
        var visits = 0
        override val size get() = items.size
        override fun get(index: Int): ChatItem = items[index].also { visits++ }
    }

    @Test
    fun aTapVisitsEachItemAtMostOnce() {
        val n = 1000
        val history = CountingList((0 until n).map { if (it % 2 == 0) reply("r$it", "answer $it") else UserMessage("u$it", "q $it", false, FIXED_NOW) })
        assertEquals("answer 0", actionable(history, "r0"))
        assertTrue("visited ${history.visits} of $n items", history.visits <= n)
        history.visits = 0
        assertNull(actionable(history, "missing"))
        assertTrue(history.visits <= n)
    }

    @Test
    fun aMismatchedSendKeepsTheFooterCopyOff() {
        rule.mainClock.autoAdvance = false
        val clipboard = FakeClipboard()
        val shown = listOf<ChatItem>(UserMessage("u1", "ask", false, FIXED_NOW - 70), reply("r2", "partial"))
        val skew = shown + UserMessage("p123", "ask", false, FIXED_NOW, SendState.SENT, "k", runId = "A")
        var now = shown
        rule.setContent { Themed(clipboard = clipboard) { List(shown, current = { now }) } }
        rule.mainClock.advanceTimeByFrame()
        now = skew // the marked bubble arrives before the next frame
        val replyCopy = rule.onAllNodes(hasContentDescription("Copy")).let { all -> all[all.fetchSemanticsNodes().withIndex().first { it.value.boundsInRoot.left < 100f }.index] }
        replyCopy.performClick()
        rule.mainClock.advanceTimeBy(5 * frame)
        assertTrue(clipboard.writes.isEmpty())
        assertNull(actionable(skew, "r2"))
    }

    /** The action button of the last message on screen. */
    private fun bottomMost(description: String) = rule.onAllNodes(hasContentDescription(description)).let { all ->
        all[all.fetchSemanticsNodes().withIndex().maxBy { it.value.positionInRoot.y }.index]
    }

    @Test
    fun eligibilityIsCheckedAgainAtActionTime() {
        rule.mainClock.autoAdvance = false
        val clipboard = FakeClipboard()
        val r1 = reply("r1", "Earlier answer")
        val asked = UserMessage("u2", "Next?", false, FIXED_NOW)
        val r3 = reply("r3", "Stored so far")
        val drawn = listOf<ChatItem>(r1, asked, r3)
        var now = drawn
        rule.setContent { Themed(clipboard = clipboard) { List(drawn, current = { now }) } }
        rule.mainClock.advanceTimeByFrame()
        now = listOf(r1, asked.copy(runId = "A"), r3) // a run for that turn is pending again before the next frame
        bottomMost("Copy").performClick()
        rule.mainClock.advanceTimeBy(5 * frame)
        assertTrue(clipboard.writes.isEmpty())
        assertNull("while a run is unsettled no reply qualifies", actionable(now, "r1"))
    }

    @Test
    fun aSentMessageThatFailedBeforeTheRedrawHasNoActions() {
        rule.mainClock.autoAdvance = false
        val clipboard = FakeClipboard()
        val sent = UserMessage("p1", "Remember the milk", false, FIXED_NOW, SendState.SENT, idempotencyKey = "k")
        var now = listOf<ChatItem>(sent)
        rule.setContent { Themed(clipboard = clipboard) { List(listOf(sent), current = { now }) } }
        rule.mainClock.advanceTimeByFrame()
        now = listOf(sent.copy(state = SendState.FAILED)) // same key and body, an unconfirmed finish
        rule.onNodeWithContentDescription("Copy").performClick()
        rule.mainClock.advanceTimeBy(5 * frame)
        assertTrue(clipboard.writes.isEmpty())
        assertNull("a failed send has no whole-message Copy action", actionable(now, "p1"))
    }

    @Test
    fun aFailedMessagePagesInline() {
        val failed = UserMessage("p1", "w".repeat(20_000), false, FIXED_NOW, SendState.FAILED, idempotencyKey = "k")
        rule.setContent { Themed { ChatScreen(state(listOf(failed)), object : ChatActions {}, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY) } }
        rule.onNodeWithText("Show more").performClick()
        rule.onNodeWithContentDescription("Next part").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Part 1").assertIsDisplayed()
        assertEquals("the failed message stays in the conversation", 0, rule.onAllNodes(isDialog()).fetchSemanticsNodes().size)
    }

    @Test
    @Config(qualifiers = "pl-w320dp-h760dp-xhdpi")
    fun theCopyNoteNeverSqueezesTheActions() {
        val message = UserMessage("u1", "z".repeat(MAX_CLIP_CHARS + 1), false, FIXED_NOW)
        rule.setContent {
            Themed {
                val d = androidx.compose.ui.platform.LocalDensity.current
                CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(d.density, 2f)) { List(listOf(message)) }
            }
        }
        fun check() {
            val copy = rule.onNodeWithContentDescription("Kopiuj").fetchSemanticsNode().boundsInRoot
            val min = 48 * 2f // 48 dp at xhdpi
            assertTrue("Copy keeps its target: $copy", copy.width >= min && copy.height >= min)
            assertEquals(0, rule.onAllNodes(hasContentDescription("Zaznacz tekst")).fetchSemanticsNodes().size)
        }
        check()
        rule.onNodeWithContentDescription("Kopiuj").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Za duże, by skopiować").assertIsDisplayed()
        check()
    }

    @Test
    fun showMoreFollowsTheLayoutBothWays() {
        var width by mutableStateOf(100.dp)
        val message = UserMessage("u1", "word ".repeat(30).trim(), false, FIXED_NOW)
        rule.setContent {
            Themed {
                Box(Modifier.width(width)) { UserBubble(message, onRetry = {}, onCancel = {}, actions = RowActions({ listOf(message) })) }
            }
        }
        rule.onNodeWithText("Show more").assertExists()
        width = 1500.dp
        rule.waitForIdle()
        assertEquals(0, rule.onAllNodes(hasText("Show more")).fetchSemanticsNodes().size)
    }

    /**
     * The footer draws Copy by the tap check's own bounded rule: a long whitespace prefix with a text tail has
     * the row (without walking the prefix), and a body over the page cap counts as text unread, exactly as [actionable].
     */
    @Test
    fun theFooterDrawsActionsByTheTapChecksBoundedRule() {
        var reply by mutableStateOf(AssistantReply("r1", emptyList(), " ".repeat(1_000_000) + "x", 0.0))
        rule.setContent { Themed { ReplyFooter(reply, null, emptyMap(), answering = false, object : ChatActions {}, RowActions({ listOf(reply) })) } }
        for (text in listOf(" ".repeat(1_000_000) + "x", " ".repeat(PAGE_CHARS + 1), "  ", "ok")) {
            reply = reply.copy(text = text)
            rule.waitForIdle()
            val drawn = rule.onAllNodes(hasContentDescription("Copy")).fetchSemanticsNodes().isNotEmpty()
            assertEquals("${text.length} characters", actionable(listOf(reply), "r1") != null, drawn)
        }
    }

    // ---- links, scrolling and drawer gestures in the real list and screen.
    //
    // Every gesture is a real pointer injected at the root, at the centre of a character that is measured in the text's own
    // layout and carried to that root, and that lies on visible text clear of the top bar, the bottom area and the floating
    // scroll button (where the surface has them); a finger comes up on the window it went down on. Every long-press wait is
    // a step of the test clock. A negative result counts only with its arrival witnessed (a receiver above the list saw the
    // down and the up) or with a same-kind control that does select.

    /** App feedback, counted separately from Compose's native text-selection feedback. */
    private class Pulses : Haptics {
        var light = 0
        var selection = 0
        var longPress = 0
        override fun light() {
            light++
        }
        override fun selection() {
            selection++
        }
        override fun longPress() {
            longPress++
        }
        fun counts() = listOf(light, selection, longPress)
    }

    /** One change as the Main pass of the receiver saw it. */
    private class Seen(val id: PointerId, val pressed: Boolean)

    private class Recording : UriHandler {
        val opened = ArrayList<String>()
        override fun openUri(uri: String) {
            opened += uri
        }
    }

    private val pulses = Pulses()
    private val links = ArrayList<String>() // the addresses the list asked to open
    private val seen = ArrayList<Seen>()
    private var timeout = 0L

    private val anchorText = "> see [site](https://example.org) and https://example.org/x now\n>\n> ![tile](https://example.org/a.png)"
    private val anchorRow = "reply:r1/b0/c0"
    private val named = "https://example.org"
    private val bare = "https://example.org/x"

    /** [Themed] with the app's [Haptics] counted. */
    @Composable
    private fun Pressed(clipboard: Clipboard = FakeClipboard(), content: @Composable () -> Unit) = Themed(clipboard = clipboard) {
        timeout = LocalViewConfiguration.current.longPressTimeoutMillis
        CompositionLocalProvider(LocalHaptics provides pulses, content = content)
    }

    /** Records every change that reaches this node, whatever the content did with it. */
    private fun Modifier.receiver(): Modifier = pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                for (change in awaitPointerEvent().changes) seen += Seen(change.id, change.pressed)
            }
        }
    }

    private fun frames() = repeat(3) { rule.mainClock.advanceTimeByFrame() }

    /**
     * Lets what a gesture or a state change caused show. A state written from the test is applied by the idle wait (on the
     * stepped clock too, which the wait does not advance); the stepped clock then needs frames to recompose and lay out.
     */
    private fun settle() {
        rule.waitForIdle()
        if (!rule.mainClock.autoAdvance) frames()
    }

    /** The content under a receiver, on the test clock stepped by hand. */
    private fun mount(clipboard: Clipboard = FakeClipboard(), content: @Composable () -> Unit) {
        rule.mainClock.autoAdvance = false
        rule.setContent { Pressed(clipboard) { Box(Modifier.fillMaxSize().receiver()) { content() } } }
        frames()
    }

    private fun touch(block: TouchInjectionScope.() -> Unit) = rule.onRoot().performTouchInput(block)

    private fun tap(p: Offset) {
        seen.clear()
        touch { click(p) }
        settle()
    }

    /** The finger comes up on the window it went down on. */
    private fun lift() {
        val chat = if (rule.onAllNodes(isRoot()).fetchSemanticsNodes().size == 1) rule.onRoot() else rule.onNodeWithTag("chat.bottom", useUnmergedTree = true)
        chat.performTouchInput { up() }
    }

    /** The last gesture reached the list, its down first and its up last: only then is a negative result evidence. */
    private fun arrived(what: String) {
        assertTrue("$what: nothing reached the list", seen.isNotEmpty())
        assertTrue("$what: the down did not arrive first", seen.first().pressed)
        assertTrue("$what: the up did not arrive last", !seen.last().pressed)
    }

    private fun textsOf(tag: String): List<Pair<SemanticsNode, TextLayoutResult>> =
        rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult) and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true)
            .fetchSemanticsNodes()
            .map { node -> node to ArrayList<TextLayoutResult>().also { node.config[SemanticsActions.GetTextLayoutResult].action!!(it) }.single() }

    private fun scrollTo(tag: String) {
        rule.onNode(hasScrollToIndexAction()).performScrollToKey(tag.substringAfter(":"))
        settle()
    }

    private fun boundsOf(tag: String): Rect? = rule.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()?.boundsInRoot

    /** Not under the top bar, the bottom area or the floating scroll button, where the surface has them. */
    private fun unobstructed(point: Offset): Boolean {
        val top = boundsOf("chat.topbar.row")?.bottom ?: Float.NEGATIVE_INFINITY
        val bottom = boundsOf("chat.bottom")?.top ?: Float.POSITIVE_INFINITY
        val button = rule.onAllNodes(hasContentDescription("Scroll to the latest message"), useUnmergedTree = true).fetchSemanticsNodes().map { it.boundsInRoot }
        return point.y > top && point.y < bottom && button.none { it.contains(point) }
    }

    /** The point lies on the visible part of its text and is unobstructed. */
    private fun assertUnobstructed(point: Offset, visible: Rect) = assertTrue("$point is not on the visible text $visible, or is under the chrome", visible.contains(point) && unobstructed(point))

    /**
     * The centre of the character [at] characters into [label], in the text under [tag] that holds [label], in the root
     * that gets the gesture: the row is scrolled in, the character's box comes from the text's own layout and is carried
     * to the root by the text's coordinates.
     */
    private fun glyph(tag: String, label: String, at: Int = label.length / 2): Offset {
        scrollTo(tag)
        val (node, layout) = textsOf(tag).single { label in it.second.layoutInput.text.text }
        val text = node.layoutInfo.coordinates
        val point = text.localToRoot(layout.getBoundingBox(layout.layoutInput.text.text.indexOf(label) + at).center)
        assertUnobstructed(point, text.boundsInRoot())
        return point
    }

    /**
     * A letter of the word [label] near the middle of the visible part of the text under [tag] that holds it (a row can be
     * taller than the screen): a visible, non-blank character of an occurrence of the word, never a space between words or a
     * letter of another word.
     */
    private fun visibleGlyph(tag: String, label: String): Offset {
        scrollTo(tag)
        val (node, layout) = textsOf(tag).single { label in it.second.layoutInput.text.text }
        val text = node.layoutInfo.coordinates
        val visible = text.boundsInRoot()
        val shown = layout.layoutInput.text.text
        val inWord = shown.indices.filter { i -> !shown[i].isWhitespace() && (maxOf(0, i - label.length + 1)..i).any { shown.startsWith(label, it) } }
        val onScreen = inWord.map { text.localToRoot(layout.getBoundingBox(it).center) }.filter { visible.contains(it) && unobstructed(it) }
        assertTrue("no letter of an occurrence of \"$label\" in the text under $tag lies on its visible part $visible", onScreen.isNotEmpty())
        return onScreen.minBy { (it - visible.center).getDistance() }
    }

    /** What the list received in the last gesture, as down and up (the trace of a negative result). */
    private fun trace() = seen.joinToString(",") { if (it.pressed) "down" else "up" }

    /**
     * A drag that can end in a press: down at [from], six moves of [step] a frame apart, then the finger held still for two
     * long-press timeouts (a swipe that ends before the timeout could never be a press), then the lift.
     */
    private fun drag(from: Offset, step: Offset) {
        touch { down(from) }
        repeat(6) {
            touch { moveBy(step) }
            advance(frame)
        }
        advance(2 * timeout)
        lift()
    }

    /**
     * A glyph of some reply text that is on screen now, with the tag of its row: nothing is scrolled, so a list that is
     * moving stays moving. The point is on a visible, unobstructed, non-blank character, the one nearest the screen's centre.
     */
    private fun replyGlyphNow(): Pair<String, Offset> {
        val root = rule.onRoot().fetchSemanticsNode().boundsInRoot
        val points = textsUnder("reply:").flatMap { (row, node) ->
            val layout = ArrayList<TextLayoutResult>().also { node.config[SemanticsActions.GetTextLayoutResult].action!!(it) }.single()
            val text = node.layoutInfo.coordinates
            val visible = text.boundsInRoot()
            val shown = layout.layoutInput.text.text
            shown.indices.filter { !shown[it].isWhitespace() }
                .map { text.localToRoot(layout.getBoundingBox(it).center) }
                .filter { visible.contains(it) && unobstructed(it) }
                .map { row to it }
        }
        assertTrue("no reply text is on screen", points.isNotEmpty())
        return points.minBy { (it.second - root.center).getDistance() }
    }

    /** Every text node under a row whose tag starts with [prefix] (`reply:` or `user:`) that is on screen now, with the tag of its row. */
    private fun textsUnder(prefix: String): List<Pair<String, SemanticsNode>> {
        val rows = SemanticsMatcher("a row tagged $prefix") { it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith(prefix) == true }
        return rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult) and hasAnyAncestor(rows), useUnmergedTree = true).fetchSemanticsNodes()
            .map { node -> generateSequence(node) { it.parent }.mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }.first { it.startsWith(prefix) } to node }
    }

    /**
     * The first short tap on [label] in the row [tag] opens [url] exactly once, with no dialog and no pulse. The point is a
     * freshly measured glyph and nothing touched the surface before. A miss comes with the input trace: what the list
     * received, where the finger went, what the opener got.
     */
    private fun assertFirstTapOpens(tag: String, label: String, url: String, what: String) {
        val point = glyph(tag, label)
        val before = handler.opened.size
        val pulsed = pulses.counts()
        tap(point)
        val trace = "the list saw ${trace()}, the point was $point, the opener got ${handler.opened.drop(before)}, ${dialogs()} dialogs"
        assertTrue("$what: the tap arrived at the list, its down first and its up last ($trace)", seen.isNotEmpty() && seen.first().pressed && !seen.last().pressed)
        assertEquals("$what: the first tap opens $url exactly once ($trace)", listOf(url), handler.opened.drop(before))
        assertEquals("$what: no dialog", 0, dialogs())
        assertEquals("$what: no pulse", pulsed, pulses.counts())
    }

    private fun dialogs() = rule.onAllNodes(isDialog()).fetchSemanticsNodes().size

    /** The text rows of [items] as the list builds them. */
    private fun textRows(items: List<ChatItem>) = ChatRows(ZoneOffset.UTC).rows(items).filterIsInstance<TextRow>()

    /** The anchor row stays on path S1: one block, one chunk, a quote of a paragraph with two links and an image tile. */
    private fun assertAnchor(items: List<ChatItem>) {
        val row = textRows(items).single()
        assertEquals("r1/b0/c0", row.key)
        val chunk = row.chunk as DisplayChunk.Blocks
        assertEquals(listOf("Quote"), chunk.blocks.map { it.javaClass.simpleName })
        assertEquals(listOf("Paragraph", "Image"), (chunk.blocks.single() as MdBlock.Quote).blocks.map { it.javaClass.simpleName })
    }

    // ---- the real screen

    private val handler = Recording()
    private val screenActions = object : ChatActions {} // stable, as the view model is in the app
    // Referential: the default policy would drop a new state equal to the old one, and the screen would keep the old items.
    private var screenState by mutableStateOf(state(emptyList()), referentialEqualityPolicy())
    private var generation by mutableIntStateOf(0) // a new value remounts the screen: a surface no finger has touched
    private var covered = false
    private var mounts = 0 // how many screens were composed so far: a remount is a fact the test asserts, not assumes
    private var disposals = 0

    /** [ChatScreen] under a receiver and a recording link opener; [auto] picks the clock (the rule's own, or stepped by hand). */
    private fun mountScreen(first: ChatUiState, auto: Boolean = true, clipboard: Clipboard = FakeClipboard()) {
        screenState = first
        rule.mainClock.autoAdvance = auto
        rule.setContent {
            Pressed(clipboard) {
                CompositionLocalProvider(LocalUriHandler provides handler) {
                    key(generation) {
                        DisposableEffect(Unit) {
                            mounts++
                            onDispose { disposals++ }
                        }
                        ChatScreen(
                            screenState, screenActions, onOpenConnection = {}, modifier = Modifier.receiver(), zone = ZoneOffset.UTC, today = FIXED_TODAY,
                            coveredNow = { covered },
                        )
                    }
                }
            }
        }
        settle()
    }

    /** A new screen on the current state, as reopening the chat does: no finger has touched it. Asserted, not assumed. */
    private fun remount() {
        val before = mounts
        generation++
        settle()
        assertEquals("the screen was composed anew", before + 1, mounts)
        assertEquals("and the old one is gone", mounts - 1, disposals)
    }

    // ---- the first gesture on a surface: no warm-up, no retry
    //
    // Changes of a mounted text that happen with no finger down, as found so far, each with its first gesture proved in
    // this section: a stored reply gains a bare link when the chat settles; a short paragraph gains an inline code span;
    // a lazy slot is reused by another row. These are
    // the ones found, not a proof that there are no others.

    @Test
    fun theFirstTapOnAFreshSurfaceOpensTheLinkOnce() {
        val items = listOf(reply("r1", anchorText))
        assertAnchor(items)
        mountScreen(state(items), auto = true)
        // Each first gesture is on a fresh screen (a new composition no finger has touched), on the rule's own clock and on
        // the clock stepped by hand, so that a failure of one clock mode alone would show which it is.
        for (auto in listOf(true, false)) {
            for ((url, label) in listOf(named to "site", bare to "example.org/x")) {
                rule.mainClock.autoAdvance = auto
                remount()
                assertEquals("the screen is fresh and laid out: both links and the tile exist", 3, clickNodes(anchorRow).size)
                val p = glyph(anchorRow, label)
                val before = handler.opened.size
                tap(p)
                arrived("the first tap on $label, auto=$auto")
                assertEquals("the first tap on $label opens $url exactly once, auto=$auto", listOf(url), handler.opened.drop(before))
                assertEquals("a tap selects nothing, auto=$auto", 0, dialogs())
                assertEquals(listOf(0, 0, 0), pulses.counts())
            }
        }
    }

    @Test
    fun theFirstTapAfterTheChatSettlesOpensTheNewBareLinkOnce() {
        // A change of a mounted text's links that the screen makes with no finger down: a stored reply built while a run was
        // open has no bare link, and gains it when the chat settles.
        val text = "see [site](https://example.org) and https://example.org/x now"
        val sent = UserMessage("u1", "go", false, FIXED_NOW)
        val run = LiveReply("run", "running", "streamed", emptyList(), null, Connection.LIVE)
        val transcript = listOf<ChatItem>(sent, reply("r1", text)) // the send settled; the live item may still show
        val row = "reply:r1/b0/c0"
        mountScreen(state(listOf(sent.copy(runId = "run")), run))
        // On the rule's own clock and on the clock stepped by hand, each time on a fresh screen.
        for (auto in listOf(true, false)) {
            rule.mainClock.autoAdvance = auto
            screenState = state(listOf(sent.copy(runId = "run")), run)
            remount()
            screenState = state(transcript, run) // settling: the settled transcript under the live item
            settle()
            assertEquals("open: the address is no link, only the explicit one, auto=$auto", 1, clickNodes(row).size)
            screenState = state(transcript) // the live item is gone: the chat is idle, and no finger has touched anything
            settle()
            assertEquals("idle: the explicit link and the bare one, auto=$auto", 2, clickNodes(row).size)
            val before = handler.opened.size
            tap(glyph(row, "example.org/x"))
            arrived("the first tap after the change, auto=$auto")
            assertEquals("the first tap after the change opens the new link exactly once, auto=$auto", listOf(bare), handler.opened.drop(before))
            assertEquals(0, dialogs())
        }
        assertEquals("the first taps on both clock modes", listOf(bare, bare), handler.opened)
    }

    /** A mounted paragraph as the test can see it: the layout objects of its row and text (identity), and what its text holds. */
    private class Paragraph(val rowNode: LayoutInfo, val textNode: LayoutInfo, val shown: String, val code: List<String>, val links: List<String>, val clicks: Int) {
        /** What the text holds, not which nodes carry it. */
        fun content() = listOf(shown, code, links, clicks)
    }

    @Test
    fun theFirstTapAfterAnInlineCodeSpanCompletesOpensTheLinkOnce() {
        // A short paragraph with an explicit link gains a space and a complete `x`, with no finger down. The row, the chunk
        // class and the press stay; the same text gains a drawing modifier (the code box) after the press modifier. Two
        // drives of that change: the streamed reply (the live item), and a stored reply refolded under the same key.
        val short = "[site](https://example.org) plain"
        val grown = "$short `x`"
        val sent = UserMessage("u1", "go", false, FIXED_NOW, runId = "run")
        val drives = listOf<Triple<String, String, (String) -> ChatUiState>>(
            Triple("streamed", "reply:live/b0/c0") { text -> state(listOf(sent), LiveReply("run", "running", text, emptyList(), null, Connection.LIVE)) },
            Triple("stored", "reply:r1/b0/c0") { text -> state(listOf(reply("r1", text))) },
        )
        fun paragraph(row: String): Paragraph {
            val (node, layout) = textsOf(row).single { "site" in it.second.layoutInput.text.text }
            val text = layout.layoutInput.text
            return Paragraph(
                rowNode = rule.onAllNodes(hasTestTag(row), useUnmergedTree = true).fetchSemanticsNodes().single().layoutInfo,
                textNode = node.layoutInfo,
                shown = text.text,
                code = text.spanStyles.filter { it.item.fontFamily == FontFamily.Monospace }.map { text.text.substring(it.start, it.end) },
                links = node.config[SemanticsProperties.Text].single().let { accessible ->
                    accessible.getLinkAnnotations(0, accessible.length).map { (it.item as LinkAnnotation.Clickable).tag }
                },
                clicks = clickNodes(row).size,
            )
        }
        mountScreen(drives.first().third(short))
        for ((drive, row, shape) in drives) {
            // The premise: the row key and the chunk class are the same before and after (the press follows the row key).
            fun rowsOf(text: String) = shape(text).let { s -> ChatRows(ZoneOffset.UTC).rows(s.items, s.live?.text).filterIsInstance<TextRow>().map { it.key to it.chunk.javaClass.simpleName } }
            assertEquals("one row before and after: the same key, the same chunk class ($drive)", listOf(row.removePrefix("reply:") to "Blocks"), rowsOf(short))
            assertEquals("the change keeps the row key and the chunk class ($drive)", rowsOf(short), rowsOf(grown))
            for (auto in listOf(true, false)) {
                val which = "$drive, auto=$auto"
                rule.mainClock.autoAdvance = auto
                // The changed surface: a fresh screen showing the short paragraph, then the change, no finger anywhere.
                screenState = shape(short)
                remount()
                val before = paragraph(row)
                assertEquals("before: the short paragraph, its link, no code span ($which)", listOf("site plain", emptyList<String>(), listOf(named), 1), before.content())
                screenState = shape(grown)
                settle()
                val after = paragraph(row)
                assertSame("after: the same row (the very same layout node) ($which)", before.rowNode, after.rowNode)
                assertSame("after: the same paragraph in it (the very same layout node) ($which)", before.textNode, after.textNode)
                assertEquals("after: the new inline code span and the surviving link ($which)", listOf("site plain x", listOf("x"), listOf(named), 1), after.content())
                assertFirstTapOpens(row, "site", named, "after the inline code span completed ($which)")
                // The control: a fresh surface of the same final shape that never changed.
                screenState = shape(grown)
                remount()
                assertEquals("the fresh surface has the final shape ($which)", after.content(), paragraph(row).content())
                assertFirstTapOpens(row, "site", named, "a fresh surface of the same final shape ($which)")
            }
        }
    }

    // The list reuses a composition by the content type of its row, and every text row has the same type (as every bubble
    // has one): a row that scrolls in can be drawn by the very text node that drew another reply a moment before.

    /**
     * The rows each text node under rows tagged [prefix] has shown so far, in the order it showed them: the witness that a
     * row is drawn by a composition that drew another row before. The node is told apart by its layout object, not by its
     * semantics id: the id is made anew when a slot is reused (measured), the layout object is the same.
     */
    private fun hostedBy(prefix: String, hosted: MutableMap<LayoutInfo, MutableList<String>>) =
        textsUnder(prefix).forEach { (row, node) -> hosted.getOrPut(node.layoutInfo) { ArrayList() }.let { if (row !in it) it += row } }

    private fun scrollToReusedReply(target: Int) {
        val tag = "reply:r$target/b0/c0"
        // Towards the oldest reply, one reply at a time, by the semantics scroll action: no finger on anything.
        val hosted = IdentityHashMap<LayoutInfo, MutableList<String>>()
        hostedBy("reply:", hosted)
        for (k in 13 downTo target) {
            scrollTo("reply:r$k/b0/c0")
            hostedBy("reply:", hosted)
        }
        val text = textsOf(tag).single()
        val shown = hosted.getValue(text.first.layoutInfo)
        assertTrue("the text node of reply $target showed ${shown.first()} first: a reused slot (it showed $shown)", shown.size > 1 && shown.first() != tag)
        assertEquals("the row shows its own link and no other", 1, clickNodes(tag).size)
    }

    @Test
    fun firstHoldOnAReusedLinkCopiesItsCurrentLabel() {
        val clipboard = FakeClipboard()
        val replies = (1..14).map { reply("r$it", "Read [label$it](https://example.org/$it) here") }
        mountScreen(state(replies), clipboard = clipboard)
        scrollToReusedReply(2)
        val tag = "reply:r2/b0/c0"
        val point = glyph(tag, "label2")
        touch { longClick(point) }
        settle()
        rule.onNodeWithTag(tag, useUnmergedTree = true).performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.C) } }
        settle()
        assertEquals("label2", clipboard.writes.last())
        assertTrue(handler.opened.isEmpty())
        assertEquals(0, dialogs())
    }

    @Test
    fun theFirstTapOnALinkInAReusedListSlotOpensItsOwnAddress() {
        val replies = (1..14).map { reply("r$it", "Reply $it: see [site $it](https://example.org/$it) for the details") }
        fun row(k: Int) = "reply:r$k/b0/c0"
        val target = 2
        mountScreen(state(replies))
        for (auto in listOf(true, false)) {
            rule.mainClock.autoAdvance = auto
            remount()
            scrollToReusedReply(target)
            assertFirstTapOpens(row(target), "site $target", "https://example.org/$target", "a reused slot, auto=$auto")
            // The control: the first tap on the newest reply of a fresh surface that was never scrolled.
            remount()
            assertFirstTapOpens(row(14), "site 14", "https://example.org/14", "a fresh surface, auto=$auto")
        }
    }

    // ---- scrolling, drawer gestures and block actions

    private fun advance(ms: Long) = rule.mainClock.advanceTimeBy(ms, ignoreFrameDuration = true)

    private fun clickNodes(tag: String) = rule.onAllNodes(hasClickAction() and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true).fetchSemanticsNodes()

    private fun SemanticsNode.below(): List<SemanticsNode> = children.flatMap { listOf(it) + it.below() }

    @Test
    fun aTouchThatStopsAFlingKeepsTheListStill() {
        // The owner flings the list and touches it to stop it, then keeps the finger still: that touch means "stop".
        val items = (1..30).map { reply("r$it", "Reply $it has a few words to fill a line or two of the chat") }
        val clipboard = FakeClipboard()
        lateinit var listState: LazyListState
        mount(clipboard) {
            listState = rememberLazyListState()
            List(items, listState = listState)
        }
        fun position() = listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
        val screen = rule.onRoot().fetchSemanticsNode().boundsInRoot
        val from = Offset(screen.center.x, screen.top + screen.height / 4)
        touch { swipe(from, from + Offset(0f, 400f), durationMillis = 100) } // fast, towards the older replies
        repeat(3) { rule.mainClock.advanceTimeByFrame() }
        val moving = position()
        rule.mainClock.advanceTimeByFrame()
        assertTrue("a fling is in progress and the list moves: $moving -> ${position()}", listState.isScrollInProgress && position() != moving)
        val (row, p) = replyGlyphNow()
        seen.clear()
        touch { down(p) } // the touch that stops it
        rule.mainClock.advanceTimeByFrame()
        val stopped = position()
        rule.mainClock.advanceTimeBy(timeout + 50, ignoreFrameDuration = true)
        lift()
        settle()
        arrived("the touch that stops the fling")
        assertEquals("the touch stopped the fling: the list stood still while the finger held it", stopped, position())
        rule.onNodeWithTag(row, useUnmergedTree = true).performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.C) } }
        settle()
        assertTrue("stopping the fling selected nothing", clipboard.writes.isEmpty())
    }

    @Test
    fun aDragOnReplyTextScrolls() {
        // A vertical drag on reply text belongs to the list, also when the finger later rests.
        val items = listOf(reply("r1", anchorText)) + (2..12).map { reply("r$it", "Reply $it has a few words to fill a line or two of the chat") }
        assertAnchor(items.take(1))
        lateinit var listState: LazyListState
        mount {
            listState = rememberLazyListState()
            List(items, listState = listState, onLink = { links += it })
        }
        for (word in listOf("see", "site")) {
            val p = glyph(anchorRow, word, 1) // the oldest reply, scrolled in
            val before = listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
            seen.clear()
            drag(p, Offset(0f, -50f)) // 300 px up in six steps, then the finger stays still for two timeouts: a press could fire in that time
            settle()
            arrived("the drag")
            val after = listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
            // The list is reversed: a swipe up moves the newer rows into view, towards index 0.
            assertTrue("the list scrolled towards the newer rows: $before -> $after", after.first < before.first || (after.first == before.first && after.second < before.second))
            assertTrue("scrolling from $word opened no link", links.isEmpty())
        }
    }

    @Test
    fun aSidewaysDragFromReplyTextOpensTheDrawer() {
        val items = listOf(reply("r1", anchorText))
        assertAnchor(items)
        lateinit var drawer: PushDrawerState
        mount {
            drawer = rememberPushDrawerState()
            PushDrawer(drawer, drawerContent = { Text("Drawer") }) { area -> Box(area) { List(items) } }
        }
        val p = glyph(anchorRow, "see", 1)
        assertFalse(drawer.covered)
        seen.clear()
        // A finger held still lets go at no speed, so the drawer settles by position: past half of its panel (0.75 of the
        // screen, after the touch slop). 300 px was 0.496 of it, the swipe it replaces opened by speed: 360 px in six steps.
        drag(p, Offset(60f, 0f))
        settle()
        arrived("the sideways drag")
        advance(5 * frame)
        assertTrue("a sideways drag from reply text opens the drawer", drawer.covered)
        assertEquals("the drawer's own tick, once", listOf(0, 1, 0), pulses.counts())
    }

    @Test
    fun codeAndTableKeepSidewaysScrollAndCopy() {
        val clipboard = FakeClipboard()
        val wide = listOf("alpha1", "alpha2", "alpha3").map { it.padEnd(60, 'x') }
        val text = "```\nval answer = compute(" + "argument, ".repeat(30) + "last)\n```\n\n| h1 | h2 | h3 |\n|---|---|---|\n| ${wide.joinToString(" | ")} |"
        val items = listOf(reply("r1", text))
        val rows = textRows(items)
        assertEquals(listOf(BlockKind.CODE, BlockKind.TABLE), rows.map { it.kind })
        assertTrue(rows[1].chunk is DisplayChunk.TableSlice)
        mount(clipboard) { List(items) }
        fun scrolled(tag: String) = rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange) and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true)
            .fetchSemanticsNodes().single().config[SemanticsProperties.HorizontalScrollAxisRange].value()
        val codeTag = "reply:r1/b0/c0"
        val tableTag = "reply:r1/b1/c0"
        for ((tag, label) in listOf(codeTag to "answer", tableTag to "alpha1")) {
            val p = visibleGlyph(tag, label)
            assertTrue("$tag starts unscrolled", scrolled(tag) == 0f)
            seen.clear()
            touch { swipe(p, p + Offset(-300f, 0f), durationMillis = 200) }
            settle()
            arrived("the sideways drag on $tag")
            advance(10 * frame)
            assertTrue("$tag scrolled sideways: ${scrolled(tag)}", scrolled(tag) > 0)
        }
        scrollTo(codeTag)
        rule.onNodeWithContentDescription("Copy code").performClick()
        settle()
        advance(5 * frame)
        scrollTo(tableTag)
        rule.onNodeWithContentDescription("Copy table").performClick()
        settle()
        advance(5 * frame)
        assertEquals("each Copy writes its own block's source once", listOf<String?>(blockSource(text, 0), blockSource(text, 1)), clipboard.writes)
        assertTrue(clipboard.writes.first()!!.contains("answer"))
        assertTrue(wide.all { clipboard.writes.last()!!.contains(it) })
    }

    @Test
    fun providerUsesLeafLocalBoundaryAndCopiesAcrossNativeLeaves() {
        lateinit var host: View
        lateinit var stock: androidx.compose.foundation.text.selection.SelectionState
        mount {
            host = LocalView.current
            ConversationSelection {
                stock = requireNotNull(LocalSelectableBody.current)
                Column {
                    for (word in listOf("before", "after")) {
                        val layout = rememberExcerptLayout(word)
                        Text(word, Modifier.testTag(word).accessibleExcerpt(layout), onTextLayout = { layout.result = it })
                    }
                }
            }
        }
        val manager = host.context.getSystemService(AccessibilityManager::class.java)
        shadowOf(manager).setEnabled(true)
        shadowOf(manager).setTouchExplorationEnabled(true)
        settle()
        val provider = requireNotNull(host.accessibilityNodeProvider)
        fun id(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().id
        val first = id("before")
        val second = id("after")
        fun range(id: Int) = requireNotNull(provider.createAccessibilityNodeInfo(id)).let {
            it.textSelectionStart to it.textSelectionEnd
        }
        rule.runOnIdle {
            assertTrue(provider.performAction(second, AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 3)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, 0)
            }))
        }
        settle()
        rule.runOnIdle {
            assertEquals(3 to 0, range(second))
            assertEquals(-1 to -1, range(first))
            assertEquals(listOf("aft"), stock.selectedTexts.map { it.text })
            stock.select(androidx.compose.ui.text.TextRange(2, 9))
        }
        settle()
        rule.runOnIdle {
            assertEquals(2 to 6, range(first))
            assertEquals(0 to 3, range(second))
            assertTrue(provider.performAction(second, AccessibilityNodeInfo.ACTION_COPY, null))
            val clip = host.context.getSystemService(ClipboardManager::class.java).primaryClip
            assertEquals("fore\naft", clip?.getItemAt(0)?.text?.toString())
        }
        settle()
        rule.runOnIdle { assertFalse(provider.performAction(first, AccessibilityNodeInfo.ACTION_COPY, null)) }
    }

    // ---- the trailing collapsed leaf (the review's F6)
    //
    // A stock selection whose far handle rests on the leading caret of a later leaf keeps that leaf as a collapsed (0, 0)
    // entry behind the last selected text. Keyboard and toolbar Copy join the leaves up to the last non-collapsed one; the
    // provider's Copy must write the same bytes. Every selection here is read back leaf by leaf through the Android
    // provider and is copied by all three routes; after a route that releases it the selection is made again for the next
    // route, and what the three wrote is compared at the end, so that one failure shows every route's bytes.

    /** Foundation 1.13 exposes its handle popups in unmerged semantics with this property name. */
    private val handleMatcher = SemanticsMatcher("native selection handle") { node ->
        node.config.any { it.key.name == "SelectionHandleInfo" }
    }

    /** What one Copy route wrote: to the Compose clipboard, and to the platform's, before and after. */
    private class Writes(val compose: List<ByteArray?>, val platformBefore: ByteArray?, val platformAfter: ByteArray?) { }

    /** A clipboard's text as the bytes it holds, with line breaks shown. */
    private fun shown(bytes: ByteArray?): String =
        bytes?.toString(Charsets.UTF_8)?.replace("\r", "\\r")?.replace("\n", "\\n") ?: "nothing"

    private fun assertSameText(what: String, expected: ByteArray?, actual: ByteArray?) {
        assertTrue("$what: expected ${shown(expected)}, nothing was written", actual != null)
        assertArrayEquals("$what: expected ${shown(expected)}, wrote ${shown(actual)}", expected, actual)
    }

    /** What the platform clipboard holds until a route writes to it. */
    private val sentinel = "untouched"

    /** The activity behind a view of the composition: its window's callback reports the floating toolbar. */
    private fun activityOf(view: View): Activity? =
        generateSequence(view.context) { (it as? ContextWrapper)?.baseContext }.filterIsInstance<Activity>().firstOrNull()

    /**
     * The SDK leaves of [providerUsesLeafLocalBoundaryAndCopiesAcrossNativeLeaves], one under the other and named by their
     * text, on the rule's own clock. The stock Copy routes write to [keyboard], the provider's Copy to the real platform
     * clipboard, and the window callback keeps the floating toolbar.
     */
    private inner class Leaves(val words: List<String>) {
        val first = words[0]
        val second = words[1]
        lateinit var host: View
        lateinit var stock: androidx.compose.foundation.text.selection.SelectionState
        val keyboard = FakeClipboard()
        var toolbar: ActionMode? = null
        private var holds = 0

        fun mount() {
            rule.setContent {
                Pressed(keyboard) {
                    Box(Modifier.fillMaxSize().receiver()) {
                        host = LocalView.current
                        ConversationSelection {
                            stock = requireNotNull(LocalSelectableBody.current)
                            Column {
                                for (word in words) {
                                    val excerpt = rememberExcerptLayout(word)
                                    Text(word, Modifier.testTag(word).accessibleExcerpt(excerpt), onTextLayout = { excerpt.result = it })
                                }
                            }
                        }
                    }
                }
            }
            rule.waitForIdle()
            val activity = checkNotNull(activityOf(host)) { "fixture: the host view has no activity" }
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
                        original.onActionModeFinished(mode)
                    }
                }
                platform().setPrimaryClip(ClipData.newPlainText(null, sentinel))
            }
            val manager = host.context.getSystemService(AccessibilityManager::class.java)
            shadowOf(manager).setEnabled(true)
            shadowOf(manager).setTouchExplorationEnabled(true)
            rule.waitForIdle()
        }

        private fun node(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()

        private fun layout(tag: String): TextLayoutResult =
            ArrayList<TextLayoutResult>().also { node(tag).config[SemanticsActions.GetTextLayoutResult].action!!(it) }.single()

        private fun provider() = requireNotNull(host.accessibilityNodeProvider) { "fixture: the host serves no accessibility nodes" }

        private fun info(tag: String) =
            requireNotNull(provider().createAccessibilityNodeInfo(node(tag).id)) { "fixture: Android has no node for the $tag leaf" }

        private fun range(tag: String) = info(tag).let { it.textSelectionStart to it.textSelectionEnd }

        private fun hasCopy(tag: String) = info(tag).actionList.any { it.id == AccessibilityNodeInfo.ACTION_COPY }

        private fun handles() = rule.onAllNodes(handleMatcher, useUnmergedTree = true).fetchSemanticsNodes().size

        fun platform() = host.context.getSystemService(ClipboardManager::class.java)

        private fun platformBytes(): ByteArray? = platform().primaryClip?.let { clip ->
            assertEquals("fixture: one item on the platform clipboard", 1, clip.itemCount)
            assertEquals("fixture: plain text on the platform clipboard", ClipDescription.MIMETYPE_TEXT_PLAIN, clip.description.getMimeType(0))
            clip.getItemAt(0).text?.toString()?.toByteArray(Charsets.UTF_8)
        }

        /** The selection as the stock and the Android sides hold it: two handles, the leaves in order, each range, the stock list. */
        fun assertSelection(firstRange: Pair<Int, Int>, secondRange: Pair<Int, Int>, entries: List<String>) {
            assertEquals("fixture: one pair of native handles", 2, handles())
            assertEquals("fixture: the measured leaves in layout order", words, stock.getSelectableTexts().map { it.text })
            assertEquals("fixture: Android reads the first leaf", first, info(first).text.toString())
            assertEquals("fixture: Android reads the second leaf", second, info(second).text.toString())
            assertEquals("fixture: the first leaf's range", firstRange, range(first))
            assertEquals("fixture: the second leaf's range", secondRange, range(second))
            assertEquals("the stock list of the selected texts", entries, stock.selectedTexts.map { it.text })
        }

        /** A hold on glyph [at] of leaf [tag]: the stock word selection, with its handles and toolbar. */
        private fun hold(tag: String, at: Int) {
            val point = layout(tag).getBoundingBox(at).center
            rule.onNodeWithTag(tag, useUnmergedTree = true).performTouchInput {
                if (holds++ > 0) advanceEventTime(viewConfiguration.doubleTapTimeoutMillis + 50)
                longClick(point)
            }
            rule.waitForIdle()
        }

        /**
         * A point of leaf [tag] whose nearest caret is [offset]: a quarter of a glyph inside that caret, at the middle of
         * its line. The stock drag reader rounds a position to the nearest caret; half a glyph each way is the margin.
         */
        private fun caretPoint(tag: String, offset: Int): Offset {
            val l = layout(tag)
            val line = l.getLineForOffset(offset)
            val caret = l.getCursorRect(offset).left
            val last = offset == l.layoutInput.text.length
            val quarter = (if (last) caret - l.getCursorRect(offset - 1).left else l.getCursorRect(offset + 1).left - caret) / 4
            return node(tag).layoutInfo.coordinates.localToRoot(Offset(if (last) caret - quarter else caret + quarter, (l.getLineTop(line) + l.getLineBottom(line)) / 2))
        }

        /** A point past the last glyph of the line of [offset] in leaf [tag]: the stock drag reader rounds it to the end of the leaf. */
        private fun beyondPoint(tag: String, offset: Int): Offset {
            val l = layout(tag)
            val line = l.getLineForOffset(offset)
            return node(tag).layoutInfo.coordinates.localToRoot(Offset(l.size.width + 16f, (l.getLineTop(line) + l.getLineBottom(line)) / 2))
        }

        /**
         * Where the stock drag of a handle of leaf [tag] parked at [offset] begins. The stock handle sits at the caret, at the
         * bottom of its line whichever handle it is, and the drag starts a pixel above that.
         */
        private fun handleAnchor(tag: String, offset: Int): Offset {
            val l = layout(tag)
            val y = l.getLineBottom(l.getLineForOffset(offset)) - 1f
            return node(tag).layoutInfo.coordinates.localToRoot(Offset(l.getCursorRect(offset).left, y))
        }

        /** A native handle popup. Both are on one line of left-to-right text here: the end handle's is the farther right. */
        private fun handle(end: Boolean): SemanticsNodeInteraction {
            val popups = rule.onAllNodes(handleMatcher, useUnmergedTree = true)
            val found = popups.fetchSemanticsNodes()
            assertEquals("fixture: one pair of native handles", 2, found.size)
            val byX = found.indices.sortedBy { found[it].layoutInfo.coordinates.localToScreen(Offset.Zero).x }
            return popups[if (end) byX.last() else byX.first()]
        }

        /**
         * Drags the handle [popup] so that the edge it moves ends at the last of [stops], points of the root. The first
         * move crosses the touch slop of the handle's own root along its line, one pixel past it; each later move lands
         * where it is sent, because the drag reader sums what the slop let through.
         */
        private fun dragHandle(popup: SemanticsNodeInteraction, anchor: Offset, stops: List<Offset>) {
            popup.performTouchInput {
                down(center)
                moveTo(center + Offset(viewConfiguration.touchSlop + 1f, 0f))
                for (stop in stops) moveTo(center + Offset(viewConfiguration.touchSlop, 0f) + (stop - anchor))
                up()
            }
            rule.waitForIdle()
        }

        /**
         * A touch selection of "fore" in the first leaf whose end handle rests on the leading caret of the second leaf:
         * the stock ranges are (2, 6) and (0, 0). The hold takes the first word whole; its start handle is dragged into
         * the word (a shrinking drag keeps the character it lands on); its end handle is dragged onto the second leaf,
         * which snaps to that word whole, then back to the leaf's first caret.
         */
        fun selectEndingOnTheLeadingCaret() {
            hold(first, at = 4)
            assertSelection(0 to 6, -1 to -1, listOf("before"))
            dragHandle(handle(end = false), handleAnchor(first, 0), listOf(caretPoint(first, 2)))
            assertSelection(2 to 6, -1 to -1, listOf("fore"))
            dragHandle(handle(end = true), handleAnchor(first, 6), listOf(beyondPoint(second, 0), caretPoint(second, 2), caretPoint(second, 0)))
            assertSelection(2 to 6, 0 to 0, listOf("fore", ""))
        }

        /**
         * The same two ranges with the handles reversed: the hold takes the second word whole, and its end handle is
         * dragged up into the first leaf, which that word takes whole, then back to the "fore" of it. The stock ranges are
         * (6, 2) and (0, 0). While the handles are crossed the stock adjustment takes a move of that handle towards the
         * smaller offsets of the leaf as growing by word (the range stays the whole word) and only a move towards the
         * larger offsets as shrinking by character, so the handle passes the first caret before it goes to the second.
         */
        fun selectReversedOntoTheLeadingCaret() {
            hold(second, at = 2)
            assertSelection(-1 to -1, 0 to 5, listOf("after"))
            dragHandle(handle(end = true), handleAnchor(second, second.length), listOf(caretPoint(first, 4), caretPoint(first, 1), caretPoint(first, 2)))
            assertSelection(6 to 2, 0 to 0, listOf("fore", ""))
        }

        /** The stock programmatic range [a, b) of the leaves' joined texts, on a container a hold has focused: only a focused one shows its toolbar. */
        fun selectRange(a: Int, b: Int) {
            hold(first, at = 4)
            rule.runOnIdle { stock.select(TextRange(a, b)) }
            rule.waitForIdle()
        }

        /** The leaf [tag] serves no Copy, and a Copy asked of it is refused without a write. */
        fun assertNoCopyOn(tag: String) {
            assertFalse("fixture: the $tag leaf serves no Copy", hasCopy(tag))
            val before = platformBytes()
            assertFalse("fixture: a Copy asked of the $tag leaf is refused", copyByProvider(tag))
            assertSameText("fixture: the refused Copy writes nothing", before, platformBytes())
        }

        private fun copyByKeyboard(tag: String) {
            rule.onNodeWithTag(tag, useUnmergedTree = true).performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.C) } }
            rule.waitForIdle()
        }

        private fun copyByProvider(tag: String): Boolean {
            val id = node(tag).id
            var copied = false
            rule.runOnIdle { copied = provider().performAction(id, AccessibilityNodeInfo.ACTION_COPY, null) }
            rule.waitForIdle()
            return copied
        }

        private fun copyByToolbar() {
            rule.runOnIdle {
                val mode = checkNotNull(toolbar) { "fixture: the selection has no floating toolbar" }
                val item = checkNotNull(mode.menu.findItem(android.R.id.copy)) { "fixture: the toolbar has no Copy item" }
                assertTrue("fixture: the toolbar's Copy is enabled and visible", item.isEnabled && item.isVisible)
                assertTrue("fixture: the toolbar's Copy takes its action", mode.menu.performIdentifierAction(item.itemId, 0))
            }
            rule.waitForIdle()
        }

        /**
         * A Copy route that releases the selection did: nothing of it stays, a further Copy is refused, and that refused
         * Copy writes nothing more to either clipboard. The Compose count is taken here, after the route's own write: the
         * toolbar's Copy writes to the Compose clipboard before it releases.
         */
        private fun assertReleased() {
            assertEquals("fixture: no handle stays", 0, handles())
            for (tag in listOf(first, second)) {
                assertEquals("fixture: no range stays on the $tag leaf", -1 to -1, range(tag))
                assertFalse("fixture: no Copy action stays on the $tag leaf", hasCopy(tag))
            }
            assertEquals("the stock list is empty", 0, stock.selectedTexts.size)
            val before = platformBytes()
            val count = keyboard.writes.size
            assertFalse("a second provider Copy is refused", copyByProvider(first))
            assertEquals("the refused Copy writes nothing to the Compose clipboard", count, keyboard.writes.size)
            assertSameText("the refused Copy leaves the platform clipboard as it was", before, platformBytes())
        }

        /**
         * [select] makes the selection and checks it; each Copy route then runs on a selection it has just made, the
         * provider's on [first]. What the three wrote is compared at the end, so that one failure shows all of it.
         */
        fun compareEveryRoute(what: String, expected: String, select: () -> Unit) {
            val writes = LinkedHashMap<String, Writes>()
            fun composeSince(from: Int) = keyboard.writes.drop(from).map { it?.toByteArray(Charsets.UTF_8) }
            select()
            var mark = keyboard.writes.size
            val untouched = platformBytes()
            copyByKeyboard(first)
            writes["keyboard"] = Writes(composeSince(mark), untouched, platformBytes())
            assertEquals("$what: the keyboard Copy keeps the selection", 2, handles())
            select()
            mark = keyboard.writes.size
            val held = platformBytes()
            assertTrue("$what: the provider's Copy of the first leaf succeeds", copyByProvider(first))
            writes["provider"] = Writes(composeSince(mark), held, platformBytes())
            assertReleased()
            select()
            mark = keyboard.writes.size
            val kept = platformBytes()
            copyByToolbar()
            writes["toolbar"] = Writes(composeSince(mark), kept, platformBytes())
            assertReleased()
            val report = writes.entries.joinToString(" | ") { (route, w) ->
                "$route: Compose clipboard ${w.compose.map { shown(it) }}, platform ${shown(w.platformBefore)} then ${shown(w.platformAfter)}"
            }
            val want = expected.toByteArray(Charsets.UTF_8)
            for ((route, w) in writes) {
                if (route == "provider") {
                    assertEquals("$what: the provider writes to the platform clipboard alone; $report", 0, w.compose.size)
                    assertSameText("$what: the provider's Copy writes what the stock routes write; $report", want, w.platformAfter)
                } else {
                    // One Ctrl+C makes the stock key handler copy on the key down and once more on the key up, so the
                    // keyboard route writes twice and the toolbar's Copy once. The count is exact, and every write must
                    // hold the stock bytes.
                    val times = if (route == "keyboard") 2 else 1
                    assertEquals("$what: the $route Copy writes $times times; $report", times, w.compose.size)
                    for (bytes in w.compose) assertSameText("$what: the $route Copy; $report", want, bytes)
                    assertSameText("$what: the $route Copy leaves the platform clipboard as it was; $report", w.platformBefore, w.platformAfter)
                }
            }
        }
    }

    @Test
    fun copyRoutesWriteAlikeOnOneLeafAndOnTwoNonemptyLeaves() {
        val leaves = Leaves(listOf("before", "after")).also { it.mount() }
        // Global offset 6 is the end of "before" and the start of "after" alike: the stock programmatic range takes the end
        // of the first leaf, so no range of that kind can hold the second leaf collapsed. The touch selections can.
        leaves.compareEveryRoute("the stock range 2..6, one leaf", "fore") {
            leaves.selectRange(2, 6)
            leaves.assertSelection(2 to 6, -1 to -1, listOf("fore"))
        }
        leaves.compareEveryRoute("the stock range 2..9, two nonempty leaves", "fore\naft") {
            leaves.selectRange(2, 9)
            leaves.assertSelection(2 to 6, 0 to 3, listOf("fore", "aft"))
        }
    }

    @Test
    fun copyRoutesKeepALineBreakThatEndsASelectedLeaf() {
        val leaves = Leaves(listOf("before", "aft\ner")).also { it.mount() }
        // The line break that ends the second leaf's selected text is content of that leaf, not a separator between leaves.
        leaves.compareEveryRoute("the stock range 2..10, a selected leaf ending in its line break", "fore\naft\n") {
            leaves.selectRange(2, 10)
            leaves.assertSelection(2 to 6, 0 to 4, listOf("fore", "aft\n"))
        }
    }

    @Test
    fun aTrailingCollapsedLeafCopiesAsForeFromTheProviderTheKeyboardAndTheToolbar() {
        val leaves = Leaves(listOf("before", "after")).also { it.mount() }
        leaves.compareEveryRoute("F6, a trailing collapsed leaf: before (2, 6), after (0, 0)", "fore") {
            leaves.selectEndingOnTheLeadingCaret()
            leaves.assertNoCopyOn("after")
        }
    }

    @Test
    fun aReversedTrailingCollapsedLeafCopiesAsForeFromEveryCopyRoute() {
        val leaves = Leaves(listOf("before", "after")).also { it.mount() }
        leaves.compareEveryRoute("F6 with the handles reversed: before (6, 2), after (0, 0)", "fore") {
            leaves.selectReversedOntoTheLeadingCaret()
            leaves.assertNoCopyOn("after")
        }
    }

    @Test
    fun replyTextHasNativeSelectionWithoutCustomGestures() {
        val items = listOf(reply("r1", anchorText))
        assertAnchor(items)
        lateinit var host: View
        val chat = state(items).copy(draft = "keep this draft")
        val keyboardClipboard = FakeClipboard()
        mount(keyboardClipboard) {
            host = LocalView.current
            CompositionLocalProvider(LocalUriHandler provides handler) {
                ChatScreen(chat, screenActions, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY)
            }
        }
        val manager = host.context.getSystemService(AccessibilityManager::class.java)
        shadowOf(manager).setEnabled(true)
        shadowOf(manager).setTouchExplorationEnabled(true)
        settle()
        scrollTo(anchorRow)
        val paragraph = textsOf(anchorRow).single { "see" in it.second.layoutInput.text.text }.first
        val row = rule.onNodeWithTag(anchorRow, useUnmergedTree = true).fetchSemanticsNode()
        val all = row.below()
        assertTrue("the paragraph has no click action", SemanticsActions.OnClick !in paragraph.config)
        assertEquals("no long click anywhere in the paragraph", emptyList<SemanticsNode>(), all.filter { SemanticsActions.OnLongClick in it.config })
        assertEquals("no custom action", emptyList<SemanticsNode>(), all.filter { SemanticsActions.CustomActions in it.config })
        assertEquals("two links and an image tile", 3, all.count { SemanticsActions.OnClick in it.config })
        val provider = requireNotNull(host.accessibilityNodeProvider)
        fun info(id: Int) = requireNotNull(provider.createAccessibilityNodeInfo(id)) { "missing Android node $id" }
        fun hasAction(node: AccessibilityNodeInfo, id: Int) = node.actionList.any { it.id == id }
        // Direct provider snapshots have no service connection for getChild(). The upper
        // 32 bits of each framework child ID identify the virtual child, as in ChromeLayoutTest.
        val childId = AccessibilityNodeInfo::class.java.getDeclaredMethod("getChildId", Int::class.java).apply { isAccessible = true }
        fun subtree(id: Int): List<Int> {
            val node = info(id)
            return listOf(id) + (0 until node.childCount).flatMap {
                subtree(((childId.invoke(node, it) as Long) shr 32).toInt())
            }
        }
        fun setRange(start: Int, end: Int) = provider.performAction(paragraph.id, AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end)
        })

        val targets = clickNodes(anchorRow)
        val expected = "see site and $bare now"
        val clipboard = host.context.getSystemService(ClipboardManager::class.java)
        rule.runOnIdle {
            assertTrue("the row is reachable from the Android host", row.id in subtree(View.NO_ID))
            val descendants = subtree(row.id)
            assertTrue("the paragraph is reachable inside its row", paragraph.id in descendants)
            val clickable = descendants.filter { info(it).let { node -> node.isVisibleToUser && hasAction(node, AccessibilityNodeInfo.ACTION_CLICK) } }
            assertEquals("Android exposes exactly both link targets and the image tile", targets.map { it.id }.sorted(), clickable.sorted())
            val node = info(paragraph.id)
            assertTrue(node.isVisibleToUser)
            assertEquals(expected, node.text.toString())
            val linked = node.text as Spanned
            val labels = linked.getSpans(0, linked.length, ClickableSpan::class.java).sortedBy { linked.getSpanStart(it) }
                .map { linked.subSequence(linked.getSpanStart(it), linked.getSpanEnd(it)).toString() }
            assertEquals(listOf("site", bare), labels)
            for ((label, uri) in listOf("site" to named, bare to bare, "tile" to "https://example.org/a.png")) {
                val target = targets.single {
                    if (label == "tile") it.config.getOrNull(SemanticsProperties.ContentDescription).isNullOrEmpty()
                    else it.config.getOrNull(SemanticsProperties.ContentDescription) == listOf(label)
                }
                val button = info(target.id)
                assertTrue("$label is accessible", button.isVisibleToUser && hasAction(button, AccessibilityNodeInfo.ACTION_CLICK))
                assertTrue(provider.performAction(target.id, AccessibilityNodeInfo.ACTION_CLICK, null))
                assertEquals(uri, handler.opened.last())
            }
            assertEquals(listOf(named, bare, "https://example.org/a.png"), handler.opened)
            clipboard.setPrimaryClip(ClipData.newPlainText(null, "before selection"))
            assertTrue(hasAction(node, AccessibilityNodeInfo.ACTION_SET_SELECTION))
            assertTrue("set the reading cursor", setRange(4, 4))
        }
        settle()
        rule.runOnIdle {
            val cursor = info(paragraph.id)
            assertEquals(4 to 4, cursor.textSelectionStart to cursor.textSelectionEnd)
            assertFalse(hasAction(cursor, AccessibilityNodeInfo.ACTION_COPY))
            assertTrue("select an interior excerpt", setRange(4, 12))
        }
        settle()
        rule.runOnIdle {
            val selected = info(paragraph.id)
            assertEquals("Android reports the requested range", 4 to 12, selected.textSelectionStart to selected.textSelectionEnd)
            assertTrue(hasAction(selected, AccessibilityNodeInfo.ACTION_COPY))
            assertTrue(provider.performAction(paragraph.id, AccessibilityNodeInfo.ACTION_COPY, null))
            assertEquals("site and", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        }
        settle()
        rule.runOnIdle {
            assertFalse(hasAction(info(paragraph.id), AccessibilityNodeInfo.ACTION_COPY))
            assertFalse(provider.performAction(paragraph.id, AccessibilityNodeInfo.ACTION_COPY, null))
        }
        rule.runOnIdle {
            assertTrue("set a new service range for native keyboard Copy", setRange(12, 4))
        }
        settle()
        rule.runOnIdle {
            val reversed = info(paragraph.id)
            assertEquals(12 to 4, reversed.textSelectionStart to reversed.textSelectionEnd)
        }
        rule.onNodeWithTag(anchorRow, useUnmergedTree = true).performKeyInput {
            withKeyDown(Key.CtrlLeft) { pressKey(Key.C) }
        }
        settle()
        assertTrue("keyboard copied the service range", keyboardClipboard.writes.isNotEmpty())
        assertTrue(keyboardClipboard.writes.all { it == "site and" })
        rule.runOnIdle { assertTrue(setRange(-1, -1)) }
        settle()
        val point = glyph(anchorRow, "site")
        touch { longClick(point) }
        settle()
        rule.runOnIdle {
            val touched = info(paragraph.id)
            assertEquals("Android sees the word under the finger", 4 to 8, touched.textSelectionStart to touched.textSelectionEnd)
            assertTrue(hasAction(touched, AccessibilityNodeInfo.ACTION_COPY))
            assertTrue(provider.performAction(paragraph.id, AccessibilityNodeInfo.ACTION_COPY, null))
            assertEquals("site", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
            assertEquals(listOf(named, bare, "https://example.org/a.png"), handler.opened)
        }
        settle()
        rule.runOnIdle {
            assertFalse(hasAction(info(paragraph.id), AccessibilityNodeInfo.ACTION_COPY))
            assertFalse(provider.performAction(paragraph.id, AccessibilityNodeInfo.ACTION_COPY, null))
        }
        rule.onNode(isDialog()).assertDoesNotExist()
        rule.onNodeWithTag("chat.key:s").assertIsDisplayed()
        rule.onNodeWithText("keep this draft").assertIsDisplayed()
    }
}
