package xyz.rycerz.apofis.ui.chat

import android.os.Looper
import android.view.ViewConfiguration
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
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.performScrollToIndex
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
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.LayoutInfo
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.platform.LocalHapticFeedback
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
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextLayoutResult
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

/** Action rows, the user bubble collapse, the Select view and the long press that opens it. */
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
        onSelect: (String) -> Unit = {},
        current: (() -> List<ChatItem>)? = null,
        live: LiveReply? = null,
        onLink: (String) -> Unit = {},
        listState: LazyListState = rememberLazyListState(),
        acceptSelect: ((String) -> Boolean)? = null,
        actions: ChatActions = object : ChatActions {},
        onCancel: (UserMessage) -> Unit = {},
    ) = MessageList(
        items, live, emptyMap(), answering = false, actions = actions, onCancel = onCancel, onStep = {},
        listState = listState, contentPadding = PaddingValues(), zone = ZoneOffset.UTC, today = FIXED_TODAY,
        onSelect = onSelect, current = current, onLink = onLink, acceptSelect = acceptSelect,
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
        assertEquals(1, count("Select text"))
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
        var selected: String? = null
        val message = UserMessage("u1", "first\r\nsecond", false, FIXED_NOW, SendState.SENT, idempotencyKey = null)
        rule.setContent { Themed(clipboard = clipboard) { List(listOf(message), onSelect = { selected = it }) } }
        rule.onNodeWithContentDescription("Copy").performClick()
        rule.waitForIdle()
        assertEquals(listOf<String?>("first\nsecond"), clipboard.writes)
        rule.onNodeWithContentDescription("Select text").performClick()
        assertEquals("u1", selected)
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
        val selected = ArrayList<String>()
        var items by mutableStateOf<List<ChatItem>>(listOf(reply("r1", "Hello")))
        rule.setContent { Themed(clipboard = clipboard) { List(items, onSelect = { selected += it }) } }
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
        rule.onNodeWithContentDescription("Select text").performClick()
        rule.onNodeWithContentDescription("Select text").performClick()
        assertEquals("a double tap selects once", listOf("r1"), selected)
        later()
        rule.onNodeWithContentDescription("Select text").performClick()
        assertEquals(2, selected.size)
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

    private fun bubbleText(): String = rule.onAllNodes(hasAnyAncestor(hasTestTag("user:u1")) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true)
        .fetchSemanticsNodes().map(::text).maxBy { it.length }

    private fun text(node: SemanticsNode) = node.config[SemanticsProperties.Text].joinToString("", transform = AnnotatedString::text)

    @Test
    fun longUserMessageCollapses() {
        val text = (1..30).joinToString("\n") { "line $it" }
        rule.setContent { Themed { List(listOf(UserMessage("u1", text, false, FIXED_NOW))) } }
        rule.onNodeWithText("Show more").performClick()
        rule.onNodeWithText("Show less").assertExists()
        assertEquals(text, bubbleText())
        rule.onNodeWithText("Show less").performClick()
        rule.onNodeWithText("Show more").assertExists()
    }

    @Test
    fun shortUserMessageHasNoToggle() {
        val nine = (1..USER_COLLAPSED_LINES).joinToString("\n") { "line $it" }
        rule.setContent { Themed { List(listOf(UserMessage("u1", nine, false, FIXED_NOW))) } }
        rule.waitForIdle()
        assertEquals(0, rule.onAllNodes(hasText("Show more")).fetchSemanticsNodes().size)
        assertEquals(nine, bubbleText())
    }

    @Test
    fun hugeUserMessageIsNotLaidOutWholeWhenCollapsedOrExpanded() {
        var message by mutableStateOf(UserMessage("u1", "", false, FIXED_NOW))
        val selected = ArrayList<String>()
        rule.setContent { Themed { List(listOf(message), onSelect = { selected += it }) } }
        val inputs = listOf(
            "w".repeat(100_000), "line\n".repeat(10_000), "😀".repeat(50_000), "start" + "\n".repeat(50_000) + "end",
            "title\n" + "w".repeat(10_000), // expanding must not rewind to the early line break
        )
        for ((n, text) in inputs.withIndex()) {
            // Unsent too: the full message is reachable from any bubble.
            message = UserMessage("u1", text, false, FIXED_NOW, if (n % 2 == 0) SendState.SENT else SendState.FAILED, idempotencyKey = "k")
            rule.waitForIdle()
            val shown = bubbleText()
            assertTrue("collapsed shows a bounded prefix: ${shown.length}", shown.length <= COLLAPSED_MAX_CHARS + GRAPHEME_SLACK)
            assertTrue(text.startsWith(shown))
            rule.onNodeWithText("Show more").performClick()
            rule.waitForIdle()
            val page = bubbleText()
            assertTrue("expanded shows one bounded piece: ${page.length}", page.length <= PAGE_CHARS + GRAPHEME_SLACK)
            assertTrue("expanding never shows less than before", page.startsWith(shown))
            assertTrue(text.startsWith(page) && page.length < text.length)
            assertEquals("no second Show more", 0, rule.onAllNodes(hasText("Show more")).fetchSemanticsNodes().size)
            rule.onNodeWithText("Show full message").performClick()
            assertEquals("the reader, not a row action", "full:u1", selected.removeLast())
            rule.onNodeWithText("Show less").performClick()
            rule.waitForIdle()
        }
    }

    @Test
    @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun theFullMessageControlHasItsOwnLabelInPolish() {
        val message = UserMessage("u1", "w".repeat(20_000), false, FIXED_NOW)
        rule.setContent { Themed { List(listOf(message)) } }
        rule.onNodeWithText("Pokaż więcej").performClick()
        rule.onNodeWithText("Pokaż całą wiadomość").assertIsDisplayed()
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

    @Test
    fun selectOpensFullScreenText() {
        var state by mutableStateOf(state(listOf(reply("r1", "Pick some of these words"))))
        rule.setContent { Themed { ChatScreen(state, object : ChatActions {}, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY) } }
        fun inDialog(text: String) = rule.onAllNodes(hasText(text) and hasAnyAncestor(isDialog())).fetchSemanticsNodes().size
        rule.onNodeWithContentDescription("Select text").performClick()
        rule.onNodeWithText("Select text").assertExists()
        assertEquals(1, inDialog("Pick some of these words"))
        rule.onNodeWithContentDescription("Back").performClick()
        assertEquals(0, rule.onAllNodes(isDialog()).fetchSemanticsNodes().size)

        // The view follows its key: a refresh that removes the message closes it.
        later()
        rule.onNodeWithContentDescription("Select text").performClick()
        assertEquals(1, rule.onAllNodes(isDialog()).fetchSemanticsNodes().size)
        state = state(listOf(reply("r2", "Something else")))
        rule.waitForIdle()
        assertEquals(0, rule.onAllNodes(isDialog()).fetchSemanticsNodes().size)
        state = state(listOf(reply("r1", "Pick some of these words")))
        rule.waitForIdle()
        assertEquals("closed for good, not hidden until the key comes back", 0, rule.onAllNodes(isDialog()).fetchSemanticsNodes().size)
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

    @Test
    fun aRestoredSelectViewOnAShortenedMessageShowsItWhole() {
        val tester = StateRestorationTester(rule)
        val long = (0 until 12).joinToString("") { "piece$it ".padEnd(PAGE_CHARS, '.') }
        var state by mutableStateOf(state(listOf(reply("r1", long))))
        tester.setContent { Themed { ChatScreen(state, object : ChatActions {}, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY) } }
        rule.onNodeWithContentDescription("Select text").performClick()
        val list = rule.onNode(hasScrollToIndexAction() and hasAnyAncestor(isDialog()))
        for (i in 0..7) {
            list.performScrollToIndex(i)
            rule.waitForIdle()
        }
        state = ChatUiState("s", "Chat", StatusLine.IDLE, emptyList(), ComposerMode.SEND_DISABLED, "", loaded = false)
        tester.emulateSavedInstanceStateRestore()
        rule.waitForIdle()
        state = state(listOf(reply("r1", "word")))
        rule.waitForIdle()
        rule.onNode(hasText("word") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        val items = rule.onNode(hasScrollToIndexAction() and hasAnyAncestor(isDialog())).fetchSemanticsNode().config[SemanticsProperties.CollectionInfo].rowCount
        assertEquals(1, items)
    }

    @Test
    fun aSelectViewSavedDeepAndRestoredOntoAShorterBodyWithoutLoadingShowsItWhole() {
        val tester = StateRestorationTester(rule)
        val long = (0 until 12).joinToString("") { "piece$it ".padEnd(PAGE_CHARS, '.') }
        var state by mutableStateOf(state(listOf(reply("r1", long))))
        tester.setContent { Themed { ChatScreen(state, object : ChatActions {}, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY) } }
        rule.onNodeWithContentDescription("Select text").performClick()
        val list = rule.onNode(hasScrollToIndexAction() and hasAnyAncestor(isDialog()))
        for (i in 0..7) {
            list.performScrollToIndex(i)
            rule.waitForIdle()
        }
        // Saved while the deep view is still mounted; the retained owner already holds the shorter body on restore.
        state = state(listOf(reply("r1", "word")))
        tester.emulateSavedInstanceStateRestore()
        rule.waitForIdle()
        rule.onNode(hasText("word") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        assertEquals(1, rule.onNode(hasScrollToIndexAction() and hasAnyAncestor(isDialog())).fetchSemanticsNode().config[SemanticsProperties.CollectionInfo].rowCount)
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
    fun aRestoredSelectViewWaitsForTheTranscript() {
        val tester = StateRestorationTester(rule)
        var state by mutableStateOf(state(listOf(reply("r1", "Pick these words"))))
        tester.setContent { Themed { ChatScreen(state, object : ChatActions {}, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY) } }
        rule.onNodeWithContentDescription("Select text").performClick()
        assertEquals(1, rule.onAllNodes(isDialog()).fetchSemanticsNodes().size)
        state = ChatUiState("s", "Chat", StatusLine.IDLE, emptyList(), ComposerMode.SEND_DISABLED, "", loaded = false)
        tester.emulateSavedInstanceStateRestore()
        rule.waitForIdle()
        assertEquals("loading: nothing shown yet", 0, rule.onAllNodes(isDialog()).fetchSemanticsNodes().size)
        state = state(listOf(reply("r1", "Edited\r\nwords")))
        rule.waitForIdle()
        assertEquals(1, rule.onAllNodes(hasText("Edited\nwords") and hasAnyAncestor(isDialog())).fetchSemanticsNodes().size)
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
    fun aMismatchedSendKeepsTheFooterCopyAndSelectOff() {
        rule.mainClock.autoAdvance = false
        val clipboard = FakeClipboard()
        val selected = ArrayList<String>()
        val shown = listOf<ChatItem>(UserMessage("u1", "ask", false, FIXED_NOW - 70), reply("r2", "partial"))
        val skew = shown + UserMessage("p123", "ask", false, FIXED_NOW, SendState.SENT, "k", runId = "A")
        var now = shown
        rule.setContent { Themed(clipboard = clipboard) { List(shown, onSelect = { selected += it }, current = { now }) } }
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
        val selected = ArrayList<String>()
        val r1 = reply("r1", "Earlier answer")
        val asked = UserMessage("u2", "Next?", false, FIXED_NOW)
        val r3 = reply("r3", "Stored so far")
        val drawn = listOf<ChatItem>(r1, asked, r3)
        var now = drawn
        rule.setContent { Themed(clipboard = clipboard) { List(drawn, onSelect = { selected += it }, current = { now }) } }
        rule.mainClock.advanceTimeByFrame()
        now = listOf(r1, asked.copy(runId = "A"), r3) // a run for that turn is pending again before the next frame
        bottomMost("Copy").performClick()
        bottomMost("Select text").performClick()
        rule.mainClock.advanceTimeBy(5 * frame)
        assertTrue(clipboard.writes.isEmpty())
        assertTrue(selected.isEmpty())
        assertNull("while a run is unsettled no reply qualifies", actionable(now, "r1"))
    }

    @Test
    fun aSentMessageThatFailedBeforeTheRedrawHasNoActions() {
        rule.mainClock.autoAdvance = false
        val clipboard = FakeClipboard()
        val selected = ArrayList<String>()
        val sent = UserMessage("p1", "Remember the milk", false, FIXED_NOW, SendState.SENT, idempotencyKey = "k")
        var now = listOf<ChatItem>(sent)
        rule.setContent { Themed(clipboard = clipboard) { List(listOf(sent), onSelect = { selected += it }, current = { now }) } }
        rule.mainClock.advanceTimeByFrame()
        now = listOf(sent.copy(state = SendState.FAILED)) // same key and body, an unconfirmed finish
        rule.onNodeWithContentDescription("Copy").performClick()
        rule.onNodeWithContentDescription("Select text").performClick()
        rule.mainClock.advanceTimeBy(5 * frame)
        assertTrue(clipboard.writes.isEmpty())
        assertTrue(selected.isEmpty())
        assertNull(actionable(now, "p1"))
        assertEquals("the full-message reader still opens it", "Remember the milk", actionable(now, "p1", fullMessage = true))
    }

    @Test
    fun theFullMessageReaderOpensAFailedMessage() {
        val failed = UserMessage("p1", "w".repeat(20_000), false, FIXED_NOW, SendState.FAILED, idempotencyKey = "k")
        rule.setContent { Themed { ChatScreen(state(listOf(failed)), object : ChatActions {}, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY) } }
        rule.onNodeWithText("Show more").performClick()
        rule.onNodeWithText("Show full message").performClick()
        rule.waitForIdle()
        assertEquals(1, rule.onAllNodes(isDialog()).fetchSemanticsNodes().size)
        rule.onNode(hasText("Select text") and hasAnyAncestor(isDialog())).assertIsDisplayed()
    }

    @Test
    fun anOpenSelectViewClosesWhenItsReplyBecomesPartOfAPendingTurn() {
        val r1 = reply("r1", "Earlier answer")
        val asked = UserMessage("u2", "Next?", false, FIXED_NOW)
        val r3 = reply("r3", "Stored so far")
        var state by mutableStateOf(state(listOf(r1, asked, r3)))
        rule.setContent { Themed { ChatScreen(state, object : ChatActions {}, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY) } }
        bottomMost("Select text").performClick()
        assertEquals(1, rule.onAllNodes(isDialog()).fetchSemanticsNodes().size)
        state = state(listOf(r1, asked.copy(runId = "A"), r3), LiveReply("A", "running", "", emptyList(), null, Connection.POLLING))
        rule.waitForIdle()
        assertEquals(0, rule.onAllNodes(isDialog()).fetchSemanticsNodes().size)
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
            val select = rule.onNodeWithContentDescription("Zaznacz tekst").fetchSemanticsNode().boundsInRoot
            val min = 48 * 2f // 48 dp at xhdpi
            for (b in listOf(copy, select)) assertTrue("target $b", b.width >= min && b.height >= min)
            assertTrue("Copy before Select, apart: $copy $select", copy.right <= select.left)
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
                Box(Modifier.width(width)) { UserBubble(message, onRetry = {}, onCancel = {}, actions = RowActions({ listOf(message) }, {})) }
            }
        }
        rule.onNodeWithText("Show more").assertExists()
        width = 1500.dp
        rule.waitForIdle()
        assertEquals(0, rule.onAllNodes(hasText("Show more")).fetchSemanticsNodes().size)
    }

    /**
     * The footer draws Copy and Select by the tap check's own bounded rule: a long whitespace prefix with a text tail has
     * the row (without walking the prefix), and a body over the page cap counts as text unread, exactly as [actionable].
     */
    @Test
    fun theFooterDrawsActionsByTheTapChecksBoundedRule() {
        var reply by mutableStateOf(AssistantReply("r1", emptyList(), " ".repeat(1_000_000) + "x", 0.0))
        rule.setContent { Themed { ReplyFooter(reply, null, emptyMap(), answering = false, object : ChatActions {}, RowActions({ listOf(reply) }, {})) } }
        for (text in listOf(" ".repeat(1_000_000) + "x", " ".repeat(PAGE_CHARS + 1), "  ", "ok")) {
            reply = reply.copy(text = text)
            rule.waitForIdle()
            val drawn = rule.onAllNodes(hasContentDescription("Copy")).fetchSemanticsNodes().isNotEmpty()
            assertEquals("${text.length} characters", actionable(listOf(reply), "r1") != null, drawn)
        }
    }

    // ---- Milestone 6, P10b: the long press on reply text and sent bubbles (path S1), in the real list and screen.
    //
    // Every gesture is a real pointer injected at the root, at the centre of a character that is measured in the text's own
    // layout and carried to that root, and that lies on visible text clear of the top bar, the bottom area and the floating
    // scroll button (where the surface has them); a finger comes up on the window it went down on. Every long-press wait is
    // a step of the test clock. A negative result counts only with its arrival witnessed (a receiver above the list saw the
    // down and the up) or with a same-kind control that does select.

    /** Feedback of every kind, counted: an accepted long press gives exactly the platform's long-press pulse. */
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
    private val builtIn = ArrayList<HapticFeedbackType>()
    private val selects = ArrayList<String>() // the Select requests the list made, by key
    private val links = ArrayList<String>() // the addresses the list asked to open
    private val seen = ArrayList<Seen>()
    private var timeout = 0L
    private var slop = 0f

    private val anchorText = "> see [site](https://example.org) and https://example.org/x now\n>\n> ![tile](https://example.org/a.png)"
    private val anchorRow = "reply:r1/b0/c0"
    private val named = "https://example.org"
    private val bare = "https://example.org/x"

    /** [Themed] with counted feedback: the app's [Haptics] and Compose's own long-press feedback, which must stay silent. */
    @Composable
    private fun Pressed(clipboard: Clipboard = FakeClipboard(), content: @Composable () -> Unit) = Themed(clipboard = clipboard) {
        val feedback = remember {
            object : HapticFeedback {
                override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
                    builtIn += hapticFeedbackType
                }
            }
        }
        val view = LocalViewConfiguration.current
        timeout = view.longPressTimeoutMillis
        slop = view.touchSlop
        CompositionLocalProvider(LocalHaptics provides pulses, LocalHapticFeedback provides feedback, content = content)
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

    /**
     * The finger comes up on the window it went down on. The Select page that an accepted hold opens is a window of its
     * own with its own root, so then the chat's window is found by a node of the chat (the bottom area) and not by [onRoot].
     */
    private fun lift() {
        val chat = if (rule.onAllNodes(isRoot()).fetchSemanticsNodes().size == 1) rule.onRoot() else rule.onNodeWithTag("chat.bottom", useUnmergedTree = true)
        chat.performTouchInput { up() }
    }

    /** Down at [p], held [ms] past the long-press timeout on the test clock, then up. */
    private fun hold(p: Offset, ms: Long = 50) {
        seen.clear()
        touch { down(p) }
        rule.mainClock.advanceTimeBy(timeout + ms, ignoreFrameDuration = true)
        lift()
        settle()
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

    /** The centre of [node] (a control or a tile, not text), required to lie on the screen. */
    private fun centreOf(node: SemanticsNode): Offset {
        val point = node.boundsInRoot.center
        val root = rule.onRoot().fetchSemanticsNode().boundsInRoot
        assertTrue("$point is not on the screen $root", root.contains(point) && unobstructed(point))
        return point
    }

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
     * A glyph of some reply text that is on screen now, with the key of its reply: nothing is scrolled, so a list that is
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
                .map { row.removePrefix("reply:").substringBefore("/b") to it }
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

    private fun inDialog(text: String) = rule.onAllNodes(hasText(text) and hasAnyAncestor(isDialog())).fetchSemanticsNodes().size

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

    @Test
    fun longPressOnReplyProseOpensSelect() {
        mount { List(listOf(reply("r1", "Pick some of these words")), onSelect = { selects += it }) }
        val p = glyph("reply:r1/b0/c0", "some", 1)
        tap(p)
        arrived("a click on prose")
        assertEquals("a click on prose selects nothing", emptyList<String>(), selects)
        assertEquals(listOf(0, 0, 0), pulses.counts())
        hold(p) // the same glyph held: the control that a missed press cannot pass
        assertEquals(listOf("r1"), selects)
        assertEquals("one long-press pulse: no light, no selection", listOf(0, 0, 1), pulses.counts())
        assertEquals("Compose's own long-press feedback stays off", emptyList<HapticFeedbackType>(), builtIn)
    }

    @Test
    fun longPressReachesHeadingsAndQuotes() {
        val items = listOf(reply("r1", "# Title\n\n> quoted\n\nend"))
        assertEquals(listOf("r1/b0/c0", "r1/b1/c0", "r1/b2/c0"), textRows(items).map { it.key })
        mount { List(items, onSelect = { selects += it }) }
        hold(glyph("reply:r1/b0/c0", "Title", 2))
        assertEquals("the heading", listOf("r1"), selects)
        later()
        hold(glyph("reply:r1/b1/c0", "quoted", 2))
        assertEquals("the quote text", listOf("r1", "r1"), selects)
        assertEquals(listOf(0, 0, 2), pulses.counts())
    }

    @Test
    fun longPressReachesListBodiesAndContinuations() {
        val items = listOf(reply("r1", "- item one\n- " + "word ".repeat(800)))
        val rows = textRows(items)
        // The cut item is the second: c0 holds the first item, c1 is the piece that draws the bullet, c2 a continuation.
        fun item(i: Int) = ((rows[i].chunk as DisplayChunk.Blocks).blocks.single() as MdBlock.ListBlock).items.single()
        assertTrue("c0 is the first item", rows[0].key == "r1/b0/c0")
        assertTrue("c1 is piece 0, which draws the bullet", rows[1].key == "r1/b0/c1" && !item(1).continued)
        assertTrue("c2 is a continuation", rows[2].key == "r1/b0/c2" && item(2).continued)
        mount { List(items, onSelect = { selects += it }) }
        hold(glyph("reply:r1/b0/c0", "one", 1))
        assertEquals("the item body", listOf("r1"), selects)
        later()
        hold(visibleGlyph("reply:r1/b0/c2", "word"))
        assertEquals("a word of the continuation", listOf("r1", "r1"), selects)
        assertEquals(listOf(0, 0, 2), pulses.counts())
    }

    @Test
    fun longPressOnLiteralTextOpensSelect() {
        // 101 columns are one over the table budget: a finished reply keeps this table as literal text.
        val table = "|" + "h|".repeat(101) + "\n|" + "-|".repeat(101) + "\n|a|" + "c|".repeat(100)
        val items = listOf(reply("r1", table))
        val row = textRows(items).single()
        assertEquals(BlockKind.TABLE, row.kind)
        assertTrue("a literal chunk: ${row.chunk}", row.chunk is DisplayChunk.Literal)
        mount { List(items, onSelect = { selects += it }) }
        hold(glyph("reply:r1/b0/c0", "|a|", 1))
        assertEquals(listOf("r1"), selects)
        assertEquals(listOf(0, 0, 1), pulses.counts())
    }

    @Test
    fun longPressOnALinkOpensSelectNotTheLink() {
        val items = listOf(reply("r1", anchorText))
        assertAnchor(items)
        mount { List(items, onSelect = { selects += it }, onLink = { links += it }) }
        val glyphs = listOf(named to glyph(anchorRow, "site"), bare to glyph(anchorRow, "example.org/x"))
        for ((url, p) in glyphs) {
            val before = links.size
            tap(p)
            arrived("a tap on $url")
            assertEquals("a tap opens $url once", listOf(url), links.drop(before))
        }
        assertEquals(listOf(named, bare), links)
        assertEquals("a tap selects nothing", emptyList<String>(), selects)
        assertEquals(listOf(0, 0, 0), pulses.counts())
        for ((url, p) in glyphs) {
            hold(p)
            assertEquals("a hold on $url opens no link, while down or on release", listOf(named, bare), links)
            later() // the next hold is a Select again, past the double-tap window
        }
        assertEquals("both holds select", listOf("r1", "r1"), selects)
        assertEquals(listOf(0, 0, 2), pulses.counts())
    }

    @Test
    fun onlySentBubbleTextTakesALongPress() {
        val items = listOf<ChatItem>(
            UserMessage("u1", "Sent words here", false, FIXED_NOW, SendState.SENT, idempotencyKey = "k1"),
            UserMessage("p2", "Queued words here", false, FIXED_NOW, SendState.QUEUED, idempotencyKey = "k2"),
            UserMessage("p3", "Sending words here", false, FIXED_NOW, SendState.SENDING, idempotencyKey = "k3"),
            UserMessage("p4", "Failed words here", false, FIXED_NOW, SendState.FAILED, idempotencyKey = "k4"),
        )
        val retried = ArrayList<String>()
        val cancelled = ArrayList<String>()
        mount {
            List(
                items, onSelect = { selects += it },
                actions = object : ChatActions { override fun onRetry(idempotencyKey: String) { retried += idempotencyKey } },
                onCancel = { cancelled += it.key },
            )
        }
        val points = listOf("u1", "p2", "p3", "p4").associateWith { glyph("user:$it", "words", 2) }
        hold(points.getValue("u1"))
        assertEquals("a sent bubble: its message key, not the full-message key", listOf("u1"), selects)
        assertEquals("one pulse", listOf(0, 0, 1), pulses.counts())
        later()
        // The press covers the whole tinted bubble, not only the text's own box: a point inside the bubble's left padding.
        val box = textsOf("user:u1").single().first.layoutInfo.coordinates.boundsInRoot()
        val rim = Offset(box.left - with(rule.density) { 6.dp.toPx() }, box.center.y)
        hold(rim)
        assertEquals("a hold on the bubble's padding", listOf("u1", "u1"), selects)
        assertEquals(listOf(0, 0, 2), pulses.counts())
        later()
        // Beside the bubble, inside its row: 8 dp outside the tinted edge (the padding is 12 dp), still within the box that
        // holds the bubble (75 percent of the row). The press belongs to the bubble, not to the box around it.
        val padding = with(rule.density) { 12.dp.toPx() }
        val beside = Offset(box.left - padding - with(rule.density) { 8.dp.toPx() }, box.center.y)
        val row = boundsOf("user:u1")!!
        assertTrue("the point is in the bubble's row and outside the tinted bubble: $beside, row $row, bubble edge ${box.left - padding}", row.contains(beside) && beside.x < box.left - padding)
        hold(beside)
        arrived("the hold beside the bubble")
        assertEquals("a hold beside the bubble selects nothing", listOf("u1", "u1"), selects)
        assertEquals("and gives no feedback", listOf(0, 0, 2), pulses.counts())
        for (key in listOf("p2", "p3", "p4")) {
            hold(points.getValue(key))
            arrived("a hold on the unsent bubble $key")
            assertEquals("$key takes no long press", listOf("u1", "u1"), selects)
            assertEquals("$key gives no feedback", listOf(0, 0, 2), pulses.counts())
        }
        // The press is a pointer handler only: no bubble text gains a click, a long click or a custom action.
        for (key in listOf("u1", "p2", "p3", "p4")) {
            val text = textsOf("user:$key").single { "words" in it.second.layoutInput.text.text }.first
            assertTrue("$key: no click action", SemanticsActions.OnClick !in text.config)
            assertTrue("$key: no long click action", SemanticsActions.OnLongClick !in text.config)
            assertTrue("$key: no custom action", SemanticsActions.CustomActions !in text.config)
        }
        // What the unsent bubbles had before keeps working.
        rule.onNodeWithText("Retry").performClick()
        assertEquals(listOf("k4"), retried)
        rule.onNodeWithContentDescription("Cancel sending").performClick()
        rule.onNodeWithContentDescription("Remove message").performClick()
        assertEquals(listOf("p2", "p4"), cancelled)
    }

    @Test
    fun aSentMessageThatFailedBeforeTheRedrawRefusesTheLongPress() {
        val sent = UserMessage("p1", "Remember the milk", false, FIXED_NOW, SendState.SENT, idempotencyKey = "k")
        var now = listOf<ChatItem>(sent)
        mount { List(listOf(sent), onSelect = { selects += it }, current = { now }) }
        val p = glyph("user:p1", "milk", 2)
        now = listOf(sent.copy(state = SendState.FAILED)) // the same key and body, an unconfirmed finish, before the next frame
        hold(p)
        arrived("the hold on the failed message")
        assertEquals("a message that failed since it was drawn takes no long press", emptyList<String>(), selects)
        assertEquals(listOf(0, 0, 0), pulses.counts())
        now = listOf(sent) // the control: the same hold on the same glyph, once it counts as sent again
        hold(p)
        assertEquals(listOf("p1"), selects)
        assertEquals(listOf(0, 0, 1), pulses.counts())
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
    private fun mountScreen(first: ChatUiState, auto: Boolean = true) {
        screenState = first
        rule.mainClock.autoAdvance = auto
        rule.setContent {
            Pressed {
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

    private fun tapSelect() {
        rule.onNodeWithContentDescription("Select text").performClick()
        settle()
    }

    private fun back() {
        rule.onNodeWithContentDescription("Back").performClick()
        settle()
        assertEquals("the page is gone", 0, dialogs())
    }

    @Test
    fun longPressOpensTheSelectPageForThatReply() {
        val items = listOf(reply("r1", anchorText))
        assertAnchor(items)
        mountScreen(state(items))
        hold(glyph(anchorRow, "see", 1))
        assertEquals("one Select page", 1, dialogs())
        assertEquals("with the raw text of that reply", 1, inDialog(anchorText))
        assertEquals(listOf(0, 0, 1), pulses.counts())
        assertEquals("Compose's own long-press feedback stays off", emptyList<HapticFeedbackType>(), builtIn)
        assertEquals(emptyList<String>(), handler.opened)
    }

    @Test
    fun aCoveredChatRefusesTheLongPressAndSpendsNothing() {
        val items = listOf(reply("r1", anchorText))
        assertAnchor(items)
        mountScreen(state(items))
        // (1) The drawer covers the chat while a hold is down, with no recomposition: nothing opens and nothing pulses; at
        // once, with the chat uncovered, the same hold works (the refused one spent nothing).
        seen.clear()
        touch { down(glyph(anchorRow, "see", 1)) }
        covered = true
        rule.mainClock.advanceTimeBy(timeout + 50, ignoreFrameDuration = true)
        lift()
        settle()
        arrived("the covered hold")
        assertEquals("covered: no page", 0, dialogs())
        assertEquals("covered: no feedback of any kind", listOf(0, 0, 0), pulses.counts())
        covered = false
        hold(glyph(anchorRow, "see", 1))
        assertEquals("uncovered, at once: one page", 1, dialogs())
        assertEquals(1, inDialog(anchorText))
        assertEquals(listOf(0, 0, 1), pulses.counts())
        back()
        later()
        // (2) Across paths: a covered hold, then the footer Select at once.
        covered = true
        hold(glyph(anchorRow, "see", 1))
        arrived("the covered hold, second time")
        assertEquals(0, dialogs())
        assertEquals("a refused hold gives no second pulse", listOf(0, 0, 1), pulses.counts())
        covered = false
        tapSelect()
        assertEquals("the footer Select at once: one page", 1, dialogs())
        back()
        later()
        // (3) The footer Select while covered, then a hold at once.
        covered = true
        tapSelect()
        assertEquals("covered: the footer opens nothing", 0, dialogs())
        covered = false
        hold(glyph(anchorRow, "see", 1))
        assertEquals("the hold at once: one page", 1, dialogs())
        assertEquals(listOf(0, 0, 2), pulses.counts())
    }

    @Test
    fun longPressDoesNothingWhileARunIsLiveOrUnsettled() {
        val r1 = reply("r1", anchorText)
        assertAnchor(listOf(r1))
        val asked = UserMessage("u2", "Next?", false, FIXED_NOW, runId = "A") // its pending send is not settled yet
        val streaming = LiveReply("A", "running", "streamed live words", emptyList(), null, Connection.LIVE)
        val polling = LiveReply("A", "running", "", emptyList(), null, Connection.POLLING)
        mountScreen(state(listOf(r1, asked), streaming))
        hold(glyph("reply:live/b0/c0", "live", 1)) // the live reply's own text takes the press and refuses it
        arrived("the hold on the live text")
        assertEquals("the live text selects nothing", 0, dialogs())
        assertEquals(listOf(0, 0, 0), pulses.counts())
        screenState = state(listOf(r1, asked, reply("r3", "Half of the")), polling)
        settle()
        hold(glyph(anchorRow, "see", 1))
        arrived("the hold while the run is live")
        assertEquals("live: no page", 0, dialogs())
        assertEquals(listOf(0, 0, 0), pulses.counts())
        // The run's end reaches the screen before the transcript that settled it: still unsettled.
        screenState = state(listOf(r1, asked, reply("r3", "Half of the")))
        settle()
        hold(glyph(anchorRow, "see", 1))
        arrived("the hold while the send is unsettled")
        assertEquals("unsettled: no page", 0, dialogs())
        assertEquals(listOf(0, 0, 0), pulses.counts())
        // The final transcript: the send settled and the final body stored. The same hold, on the same row, now selects.
        screenState = state(listOf(r1, asked.copy(runId = null), reply("r3", "Half of the answer, now whole.")))
        settle()
        hold(glyph(anchorRow, "see", 1))
        assertEquals("settled: one page", 1, dialogs())
        assertEquals(1, inDialog(anchorText))
        assertEquals(listOf(0, 0, 1), pulses.counts())
    }

    @Test
    fun longPressChecksEligibilityAtActionTime() {
        val r1 = reply("r1", anchorText)
        assertAnchor(listOf(r1))
        val asked = UserMessage("u2", "Next?", false, FIXED_NOW)
        val r3 = reply("r3", "Stored so far")
        val drawn = listOf<ChatItem>(r1, asked, r3)
        var now = drawn // the owner's state, changed without a new frame
        mount { List(drawn, onSelect = { selects += it }, current = { now }, onLink = { links += it }) }
        val see = glyph(anchorRow, "see", 1)
        seen.clear()
        touch { down(see) }
        now = listOf(r1, asked.copy(runId = "A"), r3) // a run for that turn is pending again before the next frame
        rule.mainClock.advanceTimeBy(timeout + 50, ignoreFrameDuration = true)
        touch { up() }
        settle()
        arrived("the hold while the run is pending")
        assertEquals("while a run is unsettled no reply takes the press", emptyList<String>(), selects)
        assertEquals(listOf(0, 0, 0), pulses.counts())
        // A refused press reports it, and the hold is left to the platform: on a link glyph the release opens the link once,
        // as with no detector. A press that wrongly said yes would consume the release and nothing would open.
        hold(glyph(anchorRow, "site"))
        arrived("the refused hold on the named link")
        assertEquals("a refused hold on the named link: the release opens it once, as with no detector", listOf(named), links)
        assertEquals("and nothing is selected", emptyList<String>(), selects)
        assertEquals(listOf(0, 0, 0), pulses.counts())
        now = drawn
        hold(see) // at once: the refused holds spent nothing
        assertEquals(listOf("r1"), selects)
        assertEquals(listOf(0, 0, 1), pulses.counts())
    }

    @Test
    fun aLongPressThenASelectTapLaunchOnce() {
        val items = listOf(reply("r1", anchorText))
        assertAnchor(items)
        mount { List(items, onSelect = { selects += it }) }
        hold(glyph(anchorRow, "see", 1))
        assertEquals(listOf("r1"), selects)
        rule.onNodeWithContentDescription("Select text").performClick() // at once: inside the hold's double-tap window
        settle()
        assertEquals("a Select tap right after an accepted hold launches nothing more", listOf("r1"), selects)
        later()
        rule.onNodeWithContentDescription("Select text").performClick()
        settle()
        assertEquals("past the window it launches again", listOf("r1", "r1"), selects)
        assertEquals("the footer has no pulse", listOf(0, 0, 1), pulses.counts())
    }

    @Test
    fun holdingALinkOnTheScreenOpensSelectOnceAndNoBrowser() {
        val items = listOf(reply("r1", anchorText))
        assertAnchor(items)
        mountScreen(state(items))
        val clicks = rule.onAllNodes(hasClickAction() and hasAnyAncestor(hasTestTag(anchorRow)), useUnmergedTree = true).fetchSemanticsNodes()
        assertEquals("both links and the image tile are clickable nodes of the anchor row", 3, clicks.size)
        for ((i, link) in listOf(named to "site", bare to "example.org/x").withIndex()) {
            if (i > 0) later() // the second Select is past the first one's double-tap window
            holdLinkOnTheScreen(anchorRow, link.second, anchorText, link.first)
        }
        assertEquals(listOf(named, bare), handler.opened)
        assertEquals(2, pulses.longPress)
    }

    /**
     * The hold on a link on the real screen, in Astra's sequence: down at the freshly measured glyph of [label] in the row
     * [tag], held past the timeout; with the finger still down the page is up once with [raw] once in it, one pulse is
     * counted and the browser has not been asked; the up on the chat's own window adds no page, pulse or opener call; Back;
     * a fresh short tap on a freshly measured glyph opens [url] once.
     */
    private fun holdLinkOnTheScreen(tag: String, label: String, raw: String, url: String) {
        val before = pulses.longPress
        val opened = handler.opened.size
        val centre = glyph(tag, label)
        seen.clear()
        touch { down(centre) }
        rule.mainClock.advanceTimeBy(timeout + 50, ignoreFrameDuration = true)
        rule.waitForIdle() // the screen recomposes with the finger still down
        // Before any up: the page is up, once, and nothing else happened.
        assertEquals("$label: one page while the finger is down", 1, dialogs())
        assertEquals("$label: the raw reply text once in it", 1, inDialog(raw))
        assertEquals("$label: one pulse", before + 1, pulses.longPress)
        assertEquals("$label: no browser while down", opened, handler.opened.size)
        // The release of that same gesture, on its original window (the page is a window of its own now).
        rule.onNodeWithTag(tag, useUnmergedTree = true).performTouchInput {
            advanceEventTime(timeout + 50)
            up()
        }
        rule.waitForIdle()
        assertTrue("$label: the up reached the chat", seen.isNotEmpty() && !seen.last().pressed)
        assertEquals("$label: still one page after the release", 1, dialogs())
        assertEquals(1, inDialog(raw))
        assertEquals("$label: the release adds no pulse", before + 1, pulses.longPress)
        assertEquals("$label: the release opens no browser", opened, handler.opened.size)
        back()
        // A fresh short tap on a freshly measured glyph opens that address once.
        tap(glyph(tag, label))
        assertEquals("$label: a fresh tap opens $url once", listOf(url), handler.opened.drop(opened))
        assertEquals("the tap selects nothing", 0, dialogs())
    }

    // ---- the first gesture on a surface: no warm-up, no retry
    //
    // Changes of a mounted text that happen with no finger down, as found so far, each with its first gesture proved in
    // this section: a stored reply gains a bare link when the chat settles; a bubble that was sending is sent and its text
    // gains the press; a short paragraph gains an inline code span (a drawing modifier after the press, the same row and
    // chunk class); a lazy slot is reused by another row (the press, the key and the links are then that row's). These are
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
        // A hold on the new link, in Astra's sequence: the page is up while the finger is down, the release on the original
        // window opens nothing, Back, the glyph measured again, a fresh tap opens the address once more.
        holdLinkOnTheScreen(row, "example.org/x", text, bare)
        assertEquals("the two first taps and the one after the hold", listOf(bare, bare, bare), handler.opened)
        assertEquals("the hold on the new link gave one long-press pulse and no other feedback", listOf(0, 0, 1), pulses.counts())
    }

    @Test
    fun aBubbleThatBecomesSentTakesItsFirstHold() {
        // A change of a mounted text's gesture setup that the list makes with no finger down: a bubble that was sending is
        // sent, and its text gains the press.
        var one by mutableStateOf(UserMessage("p1", "First sending words", false, FIXED_NOW, SendState.SENDING, idempotencyKey = "k1"))
        var two by mutableStateOf(UserMessage("p2", "Second sending words", false, FIXED_NOW, SendState.SENDING, idempotencyKey = "k2"))
        mount { List(listOf(one, two), onSelect = { selects += it }, current = { listOf(one, two) }) }
        hold(glyph("user:p1", "words", 2))
        arrived("a hold on the bubble that is still sending")
        assertEquals(emptyList<String>(), selects)
        one = one.copy(state = SendState.SENT)
        settle()
        hold(glyph("user:p1", "words", 2))
        assertEquals("the first hold after it was sent, on the stepped clock", listOf("p1"), selects)
        later()
        rule.mainClock.autoAdvance = true // the same on the rule's own clock
        two = two.copy(state = SendState.SENT)
        settle()
        hold(glyph("user:p2", "words", 2))
        assertEquals("the first hold after it was sent, on the rule's clock", listOf("p1", "p2"), selects)
        assertEquals(listOf(0, 0, 2), pulses.counts())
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
                links = text.getLinkAnnotations(0, text.length).map { (it.item as LinkAnnotation.Clickable).tag },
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

    @Test
    fun theFirstTapOnALinkInAReusedListSlotOpensItsOwnAddress() {
        val replies = (1..14).map { reply("r$it", "Reply $it: see [site $it](https://example.org/$it) for the details") }
        fun row(k: Int) = "reply:r$k/b0/c0"
        val target = 2
        mountScreen(state(replies))
        for (auto in listOf(true, false)) {
            rule.mainClock.autoAdvance = auto
            remount()
            // Towards the oldest reply, one reply at a time, by the semantics scroll action: no finger on anything.
            val hosted = IdentityHashMap<LayoutInfo, MutableList<String>>()
            hostedBy("reply:", hosted)
            for (k in 13 downTo target) {
                scrollTo(row(k))
                hostedBy("reply:", hosted)
            }
            val text = textsOf(row(target)).single { "see" in it.second.layoutInput.text.text }
            val shown = hosted.getValue(text.first.layoutInfo)
            assertTrue("the text node of reply $target showed ${shown.first()} first: a reused slot (it showed $shown), auto=$auto", shown.size > 1 && shown.first() != row(target))
            assertEquals("the row shows its own link and no other, auto=$auto", 1, clickNodes(row(target)).size)
            assertFirstTapOpens(row(target), "site $target", "https://example.org/$target", "a reused slot, auto=$auto")
            // Then one hold on the same row: one Select page for that reply, and no opener call.
            val opened = handler.opened.size
            val pulsed = pulses.longPress
            hold(glyph(row(target), "site $target"))
            assertEquals("a hold in the reused slot: one Select page, auto=$auto", 1, dialogs())
            assertEquals("for reply $target, its raw text once, auto=$auto", 1, inDialog(replies[target - 1].text))
            assertEquals("and no opener call, auto=$auto", opened, handler.opened.size)
            assertEquals("one pulse, auto=$auto", pulsed + 1, pulses.longPress)
            back()
            // The control: the first tap on the newest reply of a fresh surface that was never scrolled.
            remount()
            assertFirstTapOpens(row(14), "site 14", "https://example.org/14", "a fresh surface, auto=$auto")
        }
    }

    @Test
    fun theFirstHoldOnAReusedBubbleSelectsItsOwnMessage() {
        val sent = (1..14).map { UserMessage("u$it", "Question $it about the details", false, FIXED_NOW) }
        val target = 2
        mountScreen(state(sent))
        for (auto in listOf(true, false)) {
            rule.mainClock.autoAdvance = auto
            remount()
            val hosted = IdentityHashMap<LayoutInfo, MutableList<String>>()
            hostedBy("user:", hosted)
            for (k in 13 downTo target) {
                scrollTo("user:u$k")
                hostedBy("user:", hosted)
            }
            val text = textsOf("user:u$target").single { "about" in it.second.layoutInput.text.text }
            val shown = hosted.getValue(text.first.layoutInfo)
            assertTrue("the text node of bubble $target showed ${shown.first()} first: a reused slot (it showed $shown), auto=$auto", shown.size > 1 && shown.first() != "user:u$target")
            val pulsed = pulses.longPress
            hold(glyph("user:u$target", "about", 2)) // the first gesture on this surface
            assertEquals("the first hold on the reused bubble: one Select page, auto=$auto", 1, dialogs())
            assertEquals("for its own message, auto=$auto", 1, inDialog(sent[target - 1].text))
            assertEquals("one pulse, auto=$auto", pulsed + 1, pulses.longPress)
            back()
        }
    }

    // ---- what takes no press, and what must keep working under it

    private fun advance(ms: Long) = rule.mainClock.advanceTimeBy(ms, ignoreFrameDuration = true)

    private fun clickNodes(tag: String) = rule.onAllNodes(hasClickAction() and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true).fetchSemanticsNodes()

    private fun SemanticsNode.below(): List<SemanticsNode> = children.flatMap { listOf(it) + it.below() }

    @Test
    fun codeTableAndTilesTakeNoLongPress() {
        val code = reply("r2", "```\ncode line one\n```")
        val table = reply("r3", "| h1 | h2 |\n|---|---|\n| cell one | cell two |")
        val tasks = reply("r4", "- [x] done task\n- plain\n- ![t](https://example.org/a.png)")
        val ordered = reply("r5", "10. ten\n11. ![t](https://example.org/b.png)")
        val items = listOf(reply("r1", anchorText), code, table, tasks, ordered)
        assertAnchor(items.take(1))
        val rows = textRows(items).associateBy { it.key }
        assertEquals(setOf("r1/b0/c0", "r2/b0/c0", "r3/b0/c0", "r4/b0/c0", "r5/b0/c0"), rows.keys)
        assertEquals(BlockKind.CODE, rows.getValue("r2/b0/c0").kind)
        assertTrue("a parsed table: ${rows.getValue("r3/b0/c0").chunk}", rows.getValue("r3/b0/c0").chunk is DisplayChunk.TableSlice)
        for (key in listOf("r4/b0/c0", "r5/b0/c0")) assertTrue("a list is blocks", rows.getValue(key).chunk is DisplayChunk.Blocks)

        // The same rows with no provider: the control for what a hold does to a tile.
        var bareSurface by mutableStateOf(false)
        mount {
            if (bareSurface) {
                Column { for (key in listOf("r1/b0/c0", "r4/b0/c0", "r5/b0/c0")) Box(Modifier.testTag("bare:$key")) { TextBlock(rows.getValue(key), onLink = { links += it }) } }
            } else {
                List(items, onSelect = { selects += it }, onLink = { links += it })
            }
        }
        fun tile(tag: String, alt: String) = rule.onNode(hasClickAction() and hasText(alt) and hasAnyAncestor(hasTestTag(tag)))
        fun tileCentre(tag: String, alt: String) = tile(tag, alt).also { scrollTo(tag) }.fetchSemanticsNode().let(::centreOf)
        fun nothingSelected(what: String) {
            arrived(what)
            assertEquals("$what: nothing selected", emptyList<String>(), selects)
            assertEquals("$what: no feedback", listOf(0, 0, 0), pulses.counts())
        }

        hold(glyph("reply:r2/b0/c0", "line", 1))
        nothingSelected("the code text")
        hold(glyph("reply:r3/b0/c0", "cell one", 2))
        nothingSelected("a parsed table cell")
        scrollTo("reply:r4/b0/c0")
        val dot = textsOf("reply:r4/b0/c0").first { it.second.layoutInput.text.text == "•" }
        hold(dot.first.layoutInfo.coordinates.localToRoot(dot.second.getBoundingBox(0).center))
        nothingSelected("the bullet marker")
        val box = rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ToggleableState) and hasAnyAncestor(hasTestTag("reply:r4/b0/c0"))).fetchSemanticsNode()
        val inBox = box.boundsInRoot.topLeft + with(rule.density) { Offset(8.dp.toPx(), 10.dp.toPx()) }
        assertTrue("the point is inside the task row ${box.boundsInRoot}", box.boundsInRoot.contains(inBox))
        hold(inBox)
        nothingSelected("the task box")
        hold(glyph("reply:r5/b0/c0", "10.", 1))
        nothingSelected("the ordered marker")

        // A hold on a tile opens its link on release, with the provider and without it, and selects nothing.
        val tiles = listOf(Triple("reply:r1/b0/c0", "tile", "r1/b0/c0"), Triple("reply:r4/b0/c0", "t", "r4/b0/c0"), Triple("reply:r5/b0/c0", "t", "r5/b0/c0"))
        val withProvider = tiles.map { (tag, alt, _) ->
            val before = links.size
            hold(tileCentre(tag, alt))
            nothingSelected("the tile $alt of $tag")
            links.drop(before)
        }
        assertEquals("a hold on each tile opens its address on release", listOf(listOf("https://example.org/a.png"), listOf("https://example.org/a.png"), listOf("https://example.org/b.png")), withProvider)
        links.clear()
        bareSurface = true
        settle()
        val without = tiles.map { (_, alt, key) ->
            val before = links.size
            hold(centreOf(rule.onNode(hasClickAction() and hasText(alt) and hasAnyAncestor(hasTestTag("bare:$key"))).fetchSemanticsNode()))
            links.drop(before)
        }
        assertEquals("the same holds with no provider", withProvider, without)
    }

    @Test
    fun longPressOnFooterControlsIsNotStolen() {
        val clipboard = FakeClipboard()
        val items = listOf(reply("r1", anchorText))
        assertAnchor(items)
        mount(clipboard) { List(items, onSelect = { selects += it }) }
        fun centre(description: String) = centreOf(rule.onNodeWithContentDescription(description).fetchSemanticsNode())
        hold(centre("Copy"))
        arrived("a hold on Copy")
        advance(5 * frame)
        assertTrue("at most one write: ${clipboard.writes}", clipboard.writes.size <= 1)
        assertEquals("a hold on Copy selects nothing", emptyList<String>(), selects)
        assertEquals("and gives no long-press pulse", listOf(0, 0, 0), pulses.counts())
        later()
        val writes = clipboard.writes.size
        tap(centre("Copy")) // the control: a plain tap at the same point writes
        advance(5 * frame)
        assertEquals("a tap on Copy writes once", writes + 1, clipboard.writes.size)
        hold(centre("Select text"))
        assertEquals("a hold on Select is its tap", listOf("r1"), selects)
        assertEquals("and no long-press pulse", listOf(0, 0, 0), pulses.counts())
    }

    @Test
    fun aSecondPointerCancelsTheLongPress() {
        val items = listOf(reply("r1", anchorText))
        assertAnchor(items)
        mount { List(items, onSelect = { selects += it }) }
        val a = glyph(anchorRow, "see", 1)
        val b = glyph(anchorRow, "now", 1)
        hold(a) // the control: this glyph held alone presses once
        assertEquals(listOf("r1"), selects)
        assertEquals(listOf(0, 0, 1), pulses.counts())
        selects.clear()
        later()
        seen.clear()
        touch { down(0, a) }
        advance(100)
        touch { down(1, b) }
        advance(2 * timeout)
        touch { up(1); up(0) }
        settle()
        assertEquals("both fingers reached the list", 2, seen.map { it.id }.distinct().size)
        assertEquals("a second finger cancels the press", emptyList<String>(), selects)
        assertEquals("and no second pulse", listOf(0, 0, 1), pulses.counts())
    }

    @Test
    fun aSlopCrossingDragThenAHoldNeverSelects() {
        val items = listOf(reply("r1", anchorText))
        assertAnchor(items)
        mount { List(items, onSelect = { selects += it }) }
        val p = glyph(anchorRow, "see", 1)
        hold(p) // the control
        assertEquals(listOf("r1"), selects)
        selects.clear()
        later()
        seen.clear()
        touch { down(p) }
        advance(100)
        touch { moveBy(Offset(2 * slop, 0f)) }
        advance(2 * timeout)
        touch { up() }
        settle()
        arrived("the drag and hold")
        assertTrue("the drag arrived: down, move, up", seen.size >= 3)
        assertEquals("a drag past the slop, then a long hold, selects nothing", emptyList<String>(), selects)
        assertEquals(listOf(0, 0, 1), pulses.counts())
    }

    @Test
    fun aHoldInTheGapBetweenTwoShortParagraphsSelectsNothing() {
        // Two one-line paragraphs of one quote. Each is shorter than the minimum touch target, and Compose hands a contact
        // just outside such a node to its pointer handler: the gap between the two is not empty ground for a press.
        val items = listOf(reply("r1", "> first\n>\n> second"))
        val chunk = textRows(items).single().chunk as DisplayChunk.Blocks
        assertEquals("one row: a quote of two paragraphs", listOf("Paragraph", "Paragraph"), (chunk.blocks.single() as MdBlock.Quote).blocks.map { it.javaClass.simpleName })
        mount { List(items, onSelect = { selects += it }) }
        val tag = "reply:r1/b0/c0"
        scrollTo(tag)
        val boxes = textsOf(tag).associate { it.second.layoutInput.text.text to it.first.layoutInfo.coordinates.boundsInRoot() }
        assertEquals("the two intended text nodes", setOf("first", "second"), boxes.keys)
        val first = boxes.getValue("first")
        val second = boxes.getValue("second")
        val minimum = with(rule.density) { 48.dp.toPx() }
        assertTrue("two texts, one under the other, with a gap: $first $second", first.bottom + 1f < second.top)
        // One pixel below the first text and one pixel above the second: each is in the middle of its text box, outside it, and
        // inside that text's reach, so each is a near hit of one of the two nodes (the top, the bottom of the rectangle).
        val gaps = listOf(
            Triple(Offset(first.center.x, first.bottom + 1f), first, first.bottom),
            Triple(Offset(second.center.x, second.top - 1f), second, second.top),
        )
        for ((gap, owner, edge) in gaps) {
            assertTrue("the point is strictly between the boxes and in neither: $gap", first.bottom < gap.y && gap.y < second.top && !first.contains(gap) && !second.contains(gap))
            assertTrue("the text is shorter than the minimum touch target, which reaches the point: ${owner.height}", owner.height < minimum && kotlin.math.abs(gap.y - edge) <= (minimum - owner.height) / 2)
            assertTrue("the point is unobstructed: $gap", unobstructed(gap))
            hold(gap)
            arrived("the hold at $gap")
            assertEquals("a hold at $gap between $first and $second (the list saw ${trace()}) selects nothing", emptyList<String>(), selects)
            assertEquals("and gives no feedback", listOf(0, 0, 0), pulses.counts())
        }
        hold(glyph(tag, "first")) // the control: a hold inside the adjacent paragraph selects
        assertEquals(listOf("r1"), selects)
        assertEquals(listOf(0, 0, 1), pulses.counts())
    }

    @Test
    fun aTouchThatStopsAFlingSelectsNothing() {
        // The owner flings the list and touches it to stop it, then keeps the finger still: that touch means "stop".
        val items = (1..30).map { reply("r$it", "Reply $it has a few words to fill a line or two of the chat") }
        lateinit var listState: LazyListState
        mount {
            listState = rememberLazyListState()
            List(items, onSelect = { selects += it }, listState = listState)
        }
        fun position() = listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
        val screen = rule.onRoot().fetchSemanticsNode().boundsInRoot
        val from = Offset(screen.center.x, screen.top + screen.height / 4)
        touch { swipe(from, from + Offset(0f, 400f), durationMillis = 100) } // fast, towards the older replies
        repeat(3) { rule.mainClock.advanceTimeByFrame() }
        val moving = position()
        rule.mainClock.advanceTimeByFrame()
        assertTrue("a fling is in progress and the list moves: $moving -> ${position()}", listState.isScrollInProgress && position() != moving)
        val (key, p) = replyGlyphNow()
        seen.clear()
        touch { down(p) } // the touch that stops it
        rule.mainClock.advanceTimeByFrame()
        val stopped = position()
        rule.mainClock.advanceTimeBy(timeout + 50, ignoreFrameDuration = true)
        lift()
        settle()
        arrived("the touch that stops the fling")
        assertEquals("the touch stopped the fling: the list stood still while the finger held it", stopped, position())
        assertEquals("a touch that stops a fling and holds still selects nothing (on $key at $p, the list saw ${trace()})", emptyList<String>(), selects)
        assertEquals(listOf(0, 0, 0), pulses.counts())
        hold(glyph("reply:$key/b0/c0", "has", 1)) // the control: the same text, the list at rest
        assertEquals(listOf(key), selects)
        assertEquals(listOf(0, 0, 1), pulses.counts())
    }

    @Test
    fun aDragOnReplyTextScrollsAndNeverSelects() {
        // The outcome of a drag that starts on reply text. Measured, not a property of the library: a detector that consumed
        // every change from the down left this test green (the drawer test went red); a detector with no slop and no
        // consumption cancellation selects in the held-still part and fails both this test and the drawer test.
        val items = listOf(reply("r1", anchorText)) + (2..12).map { reply("r$it", "Reply $it has a few words to fill a line or two of the chat") }
        assertAnchor(items.take(1))
        lateinit var listState: LazyListState
        mount {
            listState = rememberLazyListState()
            List(items, onSelect = { selects += it }, listState = listState)
        }
        val p = glyph(anchorRow, "see", 1) // the oldest reply, scrolled in
        val before = listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
        seen.clear()
        drag(p, Offset(0f, -50f)) // 300 px up in six steps, then the finger stays still for two timeouts: a press could fire in that time
        settle()
        arrived("the drag")
        val after = listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
        // The list is reversed: a swipe up moves the newer rows into view, towards index 0.
        assertTrue("the list scrolled towards the newer rows: $before -> $after", after.first < before.first || (after.first == before.first && after.second < before.second))
        assertEquals("a drag selects nothing", emptyList<String>(), selects)
        assertEquals(listOf(0, 0, 0), pulses.counts())
    }

    @Test
    fun aSidewaysDragFromReplyTextOpensTheDrawer() {
        val items = listOf(reply("r1", anchorText))
        assertAnchor(items)
        lateinit var drawer: PushDrawerState
        mount {
            drawer = rememberPushDrawerState()
            PushDrawer(drawer, drawerContent = { Text("Drawer") }) { area -> Box(area) { List(items, onSelect = { selects += it }) } }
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
        assertEquals("and selects nothing", emptyList<String>(), selects)
        assertEquals("the drawer's own tick, once; no long-press pulse", listOf(0, 1, 0), pulses.counts())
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
        mount(clipboard) { List(items, onSelect = { selects += it }) }
        fun scrolled(tag: String) = rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange) and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true)
            .fetchSemanticsNodes().single().config[SemanticsProperties.HorizontalScrollAxisRange].value()
        val codeTag = "reply:r1/b0/c0"
        val tableTag = "reply:r1/b1/c0"
        hold(visibleGlyph(codeTag, "answer"))
        arrived("the hold on code")
        assertEquals("a hold on code selects nothing", emptyList<String>(), selects)
        hold(visibleGlyph(tableTag, "alpha1"))
        arrived("the hold on a table cell")
        assertEquals("a hold on a table cell selects nothing", emptyList<String>(), selects)
        assertEquals(listOf(0, 0, 0), pulses.counts())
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
        assertEquals("a drag selects nothing", emptyList<String>(), selects)
        assertEquals(listOf(0, 0, 0), pulses.counts())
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
    fun replyTextHasNoNewSemanticsActions() {
        val items = listOf(reply("r1", anchorText))
        assertAnchor(items)
        mount { List(items, onSelect = { selects += it }, onLink = { links += it }) }
        scrollTo(anchorRow)
        val paragraph = textsOf(anchorRow).single { "see" in it.second.layoutInput.text.text }.first
        val all = listOf(paragraph) + paragraph.below()
        assertTrue("the paragraph has no click action", SemanticsActions.OnClick !in paragraph.config)
        assertEquals("no long click anywhere in the paragraph", emptyList<SemanticsNode>(), all.filter { SemanticsActions.OnLongClick in it.config })
        assertEquals("no custom action", emptyList<SemanticsNode>(), all.filter { SemanticsActions.CustomActions in it.config })
        assertEquals("only the two links' click actions", 2, all.count { SemanticsActions.OnClick in it.config })
    }
}
