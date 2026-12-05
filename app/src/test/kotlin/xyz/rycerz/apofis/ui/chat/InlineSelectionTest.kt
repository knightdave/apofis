package xyz.rycerz.apofis.ui.chat

import android.view.ActionMode
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.performSemanticsAction
import xyz.rycerz.apofis.chat.SendState
import xyz.rycerz.apofis.run.Connection
import xyz.rycerz.apofis.run.LiveReply
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.TextLayoutResult
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import xyz.rycerz.apofis.chat.AssistantReply
import xyz.rycerz.apofis.chat.ChatItem
import xyz.rycerz.apofis.chat.UserMessage
import xyz.rycerz.apofis.settings.ThemeMode
import xyz.rycerz.apofis.ui.FIXED_NOW
import xyz.rycerz.apofis.ui.FIXED_TODAY
import xyz.rycerz.apofis.ui.theme.ApofisTheme

/** Native text selection through the real conversation, not a callback or a separate selection route. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class InlineSelectionTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private class FakeClipboard : Clipboard {
        val writes = ArrayList<String?>()
        override suspend fun getClipEntry(): ClipEntry? = null
        override suspend fun setClipEntry(clipEntry: ClipEntry?) {
            writes += clipEntry?.clipData?.getItemAt(0)?.text?.toString()
        }
        override val nativeClipboard get() = throw UnsupportedOperationException()
    }

    private class RecordingLinks : UriHandler {
        val opened = ArrayList<String>()
        override fun openUri(uri: String) {
            opened += uri
        }
    }

    private val clipboard = FakeClipboard()
    private val links = RecordingLinks()
    private var longPressTimeout = 0L
    private var touchSlop = 0f
    private var ui by mutableStateOf(state("s", listOf(reply("r1", "Pick some of these words"))))

    private val sendActions = mutableListOf<String>()
    private val actions = object : ChatActions {
        override fun onRetry(idempotencyKey: String) { sendActions += "retry $idempotencyKey" }
        override fun onCancel(idempotencyKey: String) { sendActions += "cancel $idempotencyKey" }
    }
    private var leftChat by mutableStateOf(false)
    private lateinit var inputMode: InputModeManager

    @Composable
    private fun Host() = ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
        CompositionLocalProvider(LocalClipboard provides clipboard, LocalUriHandler provides links) {
            longPressTimeout = LocalViewConfiguration.current.longPressTimeoutMillis
            touchSlop = LocalViewConfiguration.current.touchSlop
            inputMode = LocalInputModeManager.current
            BackHandler(enabled = !leftChat) { leftChat = true }
            if (!leftChat) key(ui.sessionKey) { // AppNav keys the route by session
                ChatScreen(ui, actions, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY)
            }
        }
    }

    private fun mount(first: ChatUiState) {
        ui = first
        rule.setContent { Host() }
        rule.waitForIdle()
    }

    private fun reply(key: String, text: String) = AssistantReply(key, emptyList(), text, FIXED_NOW)

    private fun state(key: String, items: List<ChatItem>, draft: String = "keep this draft") =
        ChatUiState(key, "Chat $key", StatusLine.IDLE, items, ComposerMode.SEND, draft)

    private fun textMatcher(tag: String, label: String) =
        SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult) and
            hasAnyAncestor(hasTestTag(tag)) and hasText(label, substring = true)

    private fun textNode(tag: String, label: String): Pair<SemanticsNode, TextLayoutResult> {
        val node = rule.onNode(textMatcher(tag, label), useUnmergedTree = true).fetchSemanticsNode()
        val layouts = ArrayList<TextLayoutResult>()
        node.config[SemanticsActions.GetTextLayoutResult].action!!(layouts)
        return node to layouts.single()
    }

    /** A measured glyph centre in the root that receives the real pointer. */
    private fun glyph(tag: String, label: String, at: Int = label.lastIndex): Offset {
        val (node, layout) = textNode(tag, label)
        val index = layout.layoutInput.text.text.indexOf(label) + at
        val point = node.layoutInfo.coordinates.localToRoot(layout.getBoundingBox(index).center)
        assertTrue("$point is outside the text ${node.boundsInRoot}", node.boundsInRoot.contains(point))
        return point - chatSurface().fetchSemanticsNode().boundsInRoot.topLeft
    }

    private fun copySelection(tag: String, label: String) {
        rule.onNode(textMatcher(tag, label), useUnmergedTree = true).performKeyInput {
            withKeyDown(Key.CtrlLeft) { pressKey(Key.C) }
        }
        rule.waitForIdle()
    }

    private fun selectWord(tag: String, label: String, expected: String) {
        val point = glyph(tag, label)
        val before = clipboard.writes.size
        chatSurface().performTouchInput { longClick(point) }
        rule.waitForIdle()
        copySelection(tag, label)
        val copied = clipboard.writes.drop(before)
        assertTrue("the copy key wrote nothing for $label", copied.isNotEmpty())
        copied.forEach { assertEquals(expected, it) }
        assertEquals("selection stays in the conversation", 0, dialogs())
    }

    private fun chatSurface() = rule.onNodeWithTag("chat.key:${ui.sessionKey}", useUnmergedTree = true)

    private fun dialogs() = rule.onAllNodes(isDialog()).fetchSemanticsNodes().size

    private fun assertChat(key: String, draft: String = "keep this draft") {
        rule.onNodeWithTag("chat.key:$key").assertIsDisplayed()
        assertEquals(0, dialogs())
        val field = rule.onNodeWithTag(FIELD_TAG, useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode()
        assertEquals(draft, field.config[SemanticsProperties.EditableText].text)
        assertEquals(0, rule.onAllNodes(hasContentDescription("Select text")).fetchSemanticsNodes().size)
    }

    @Test
    fun assistantLongPressExtendsAndCopiesWithoutLeavingTheChat() {
        mount(state("s", listOf(reply("r1", "Pick some of these words"))))
        val tag = "reply:r1/b0/c0"
        val start = glyph(tag, "some", 1)
        val end = glyph(tag, "these")
        chatSurface().performTouchInput {
            down(start)
            advanceEventTime(longPressTimeout + 100)
            moveTo(end)
            up()
        }
        rule.waitForIdle()
        copySelection(tag, "Pick some")
        assertEquals("some of these", clipboard.writes.last())
        val writes = clipboard.writes.size
        rule.onNodeWithTag(FIELD_TAG, useUnmergedTree = true).performClick()
        copySelection(tag, "Pick some")
        assertEquals("focusing the composer dismisses the old selection", writes, clipboard.writes.size)
        assertChat("s")
    }

    @Test
    fun toolbarCopyAfterHoldAndDragWritesTheHighlightedExcerpt() {
        var floating: ActionMode? = null
        rule.activityRule.scenario.onActivity { activity ->
            val original = checkNotNull(activity.window.callback)
            activity.window.callback = object : Window.Callback by original {
                override fun onActionModeStarted(mode: ActionMode) {
                    original.onActionModeStarted(mode)
                    if (mode.type == ActionMode.TYPE_FLOATING) floating = mode
                }

                override fun onActionModeFinished(mode: ActionMode) {
                    if (floating === mode) floating = null
                    original.onActionModeFinished(mode)
                }
            }
        }
        mount(state("s", listOf(reply("r1", "Pick some of these words"))))
        val tag = "reply:r1/b0/c0"
        val start = glyph(tag, "some", 1)
        val end = glyph(tag, "these")
        chatSurface().performTouchInput {
            down(start)
            advanceEventTime(longPressTimeout + 100)
            moveTo(end)
            up()
        }
        rule.waitForIdle()
        assertTrue(clipboard.writes.isEmpty())
        assertChat("s")
        rule.activityRule.scenario.onActivity {
            val mode = floating ?: throw AssertionError("the selection has no active floating ActionMode")
            val copy = mode.menu.findItem(android.R.id.copy) ?: throw AssertionError("the toolbar has no Copy item")
            assertTrue(copy.isEnabled && copy.isVisible)
            assertTrue(mode.menu.performIdentifierAction(copy.itemId, 0))
        }
        rule.waitForIdle()
        assertEquals(listOf("some of these"), clipboard.writes)
        copySelection(tag, "some")
        assertEquals("toolbar Copy released the selection", 1, clipboard.writes.size)
        assertChat("s")
    }

    // Foundation 1.13 exposes its handle nodes in unmerged semantics with this property name.
    private fun handles() = rule.onAllNodes(SemanticsMatcher("native selection handle") { node ->
        node.config.any { it.key.name == "SelectionHandleInfo" }
    }, useUnmergedTree = true)

    @Test
    fun draggingTheEndHandleExtendsASelectionStartedOnALink() {
        mount(state("s", listOf(reply("r1", "Try [site](https://example.org) today"))))
        val tag = "reply:r1/b0/c0"
        val start = glyph(tag, "site", 1)
        chatSurface().performTouchInput { longClick(start) }
        rule.waitForIdle()
        val targets = handles()
        val nodes = targets.fetchSemanticsNodes()
        assertEquals(2, nodes.size)
        // This fixture is one LTR line. The handles are separate popup roots, so compare screen x.
        val end = nodes.indices.maxBy { nodes[it].layoutInfo.coordinates.localToScreen(Offset.Zero).x }
        val layout = textNode(tag, "today").second
        assertEquals(1, layout.lineCount)
        val text = layout.layoutInput.text.text
        val endOfSite = text.indexOf("site") + "site".length
        val width = layout.getCursorRect(text.length).left - layout.getCursorRect(endOfSite).left
        // Pass the last caret, avoiding any dependency on which half of the last glyph the handle hits.
        targets[end].performTouchInput {
            down(center)
            repeat(8) { moveBy(Offset((width + touchSlop * 2) / 8, 0f)) }
            up()
        }
        rule.waitForIdle()
        copySelection(tag, "site")
        assertEquals("site today", clipboard.writes.last())
        assertTrue(links.opened.isEmpty())
        assertChat("s")
    }

    @Test
    fun backClearsTheSelectionBeforeNavigation() {
        mount(state("s", listOf(reply("r1", "Select these words"))))
        val tag = "reply:r1/b0/c0"
        val point = glyph(tag, "these")
        chatSurface().performTouchInput { longClick(point) }
        rule.waitForIdle()
        assertEquals("selection handles before Back", 2, handles().fetchSemanticsNodes().size)
        rule.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
        assertTrue(!leftChat)
        assertEquals(0, handles().fetchSemanticsNodes().size)
        assertChat("s")
        copySelection(tag, "these")
        assertTrue(clipboard.writes.isEmpty())
        rule.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
        assertTrue(leftChat)
        chatSurface().assertDoesNotExist()
    }

    @Test
    fun anotherRowTakesTheSelectionAndAnOutsideTapClearsIt() {
        mount(state("s", listOf(reply("a", "first words"), reply("b", "second words"))))
        selectWord("reply:a/b0/c0", "first", "first")
        selectWord("reply:b/b0/c0", "second", "second")
        val writes = clipboard.writes.toList()
        val point = glyph("reply:a/b0/c0", "first")
        chatSurface().performTouchInput { click(point) }
        rule.waitForIdle()
        copySelection("reply:b/b0/c0", "second")
        assertEquals(writes, clipboard.writes)
        assertChat("s")
    }

    @Test
    fun bareLinkSupportsTouchSelectionTapKeyboardAndAccessibility() {
        val url = "https://example.org/path"
        mount(state("s", listOf(reply("r1", "Visit $url today"))))
        val tag = "reply:r1/b0/c0"
        selectWord(tag, "path", "path")
        assertTrue(links.opened.isEmpty())
        val point = glyph(tag, "path")
        chatSurface().performTouchInput { click(point) }
        rule.waitForIdle()
        assertEquals(listOf(url), links.opened)
        val action = rule.onNode(hasClickAction() and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true)
        action.performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(listOf(url, url), links.opened)
        rule.runOnUiThread { inputMode.requestInputMode(InputMode.Keyboard) }
        action.performSemanticsAction(SemanticsActions.RequestFocus)
        action.performKeyInput { pressKey(Key.Enter) }
        assertEquals(listOf(url, url, url), links.opened)
        assertChat("s")
    }

    @Test
    fun selectionsUseTheRenderedHeadingQuoteListLiteralAndTableText() {
        // An over-budget table is a literal row. Its first visible word is the selection target.
        val literal = "|literal|" + "h|".repeat(100) + "\n|" + "-|".repeat(101) + "\n|" + "v|".repeat(101)
        val bodies = listOf("# Heading words" to "Heading", "> Quote words" to "Quote", "- List words" to "List",
            literal to "literal", "| Name | Age |\n|---|---|\n| Alice | 22 |" to "Alice")
        mount(state("s", emptyList()))
        for ((index, fixture) in bodies.withIndex()) {
            val (markdown, word) = fixture
            ui = state("s", listOf(reply("r$index", markdown)))
            rule.waitForIdle()
            val tag = "reply:r$index/b0/c0"
            rule.onNode(textMatcher(tag, word), useUnmergedTree = true).performScrollTo()
            selectWord(tag, word, word)
        }
        assertChat("s")
    }

    @Test
    fun unsentBubblesAndLiveReplySelectVisibleWords() {
        val queued = UserMessage("u1", "queued draft", false, FIXED_NOW, SendState.QUEUED, idempotencyKey = "q")
        mount(state("s", listOf(queued)))
        selectWord("user:u1", "draft", "draft")
        rule.onNodeWithContentDescription("Cancel sending").performClick()
        assertEquals(listOf("cancel q"), sendActions)
        ui = state("s", listOf(queued.copy(state = SendState.FAILED)))
        rule.waitForIdle()
        selectWord("user:u1", "draft", "draft")
        rule.onNodeWithText("Retry").performClick()
        rule.onNodeWithContentDescription("Remove message").performClick()
        assertEquals(listOf("cancel q", "retry q", "cancel q"), sendActions)
        rule.onNodeWithContentDescription("Copy").assertDoesNotExist()
        val live = LiveReply("run", "running", "live output", emptyList(), null, Connection.LIVE)
        ui = state("s", withLive(emptyList(), live) { FIXED_NOW }).copy(live = live)
        rule.waitForIdle()
        selectWord("reply:live/b0/c0", "output", "output")
        rule.onNodeWithContentDescription("Copy").assertDoesNotExist()
        assertChat("s")
    }

    @Test
    fun userBubbleCopiesAnExcerptAndKeepsWholeMessageCopy() {
        mount(state("s", listOf(UserMessage("u1", "Remember the milk", false, FIXED_NOW))))
        val tag = "user:u1"
        selectWord(tag, "milk", "milk")
        assertChat("s")
        rule.onNodeWithContentDescription("Copy").performClick()
        rule.waitForIdle()
        assertEquals("Remember the milk", clipboard.writes.last())
    }

    @Test
    fun markdownAndLinksCopyDisplayedTextAndKeepShortTaps() {
        mount(state("s", listOf(reply("r1", "A **bold choice** and [site](https://example.org)."))))
        val tag = "reply:r1/b0/c0"
        selectWord(tag, "bold", "bold")
        selectWord(tag, "site", "site")
        assertTrue("a selection hold opened no link", links.opened.isEmpty())
        val point = glyph(tag, "site", 1)
        chatSurface().performTouchInput { click(point) }
        rule.waitForIdle()
        assertEquals(listOf("https://example.org"), links.opened)
        assertChat("s")
    }

    @Test
    fun codeTextSelectsWithoutTakingOverBlockCopyOrHorizontalScroll() {
        mount(state("s", listOf(reply("r1", "```kotlin\nval answer = 42\n```"))))
        val tag = "reply:r1/b0/c0"
        selectWord(tag, "answer", "answer")
        assertTrue(
            "the code row retains horizontal scrolling",
            rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange) and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty(),
        )
        rule.onNodeWithContentDescription("Copy code").performClick()
        rule.waitForIdle()
        assertEquals("val answer = 42", clipboard.writes.last())
        assertChat("s")
    }

    @Test
    fun changingChatsInvalidatesTheOldSelectionEvenWhenMessageKeysRepeat() {
        val tag = "reply:r1/b0/c0"
        mount(state("one", listOf(reply("r1", "old selection words"))))
        selectWord(tag, "old", "old")
        ui = state("two", listOf(reply("r1", "new selection words")), draft = "second chat draft")
        rule.waitForIdle()
        val writes = clipboard.writes.size
        copySelection(tag, "new selection")
        assertEquals("the old selection copied nothing in the new chat", writes, clipboard.writes.size)
        selectWord(tag, "new", "new")
        assertChat("two", "second chat draft")
    }

    @Test
    fun longUserMessagePagesSelectsInlineAndKeepsConversationControls() {
        val text = "x".repeat(PAGE_CHARS) + "\nomega target tail"
        mount(state("s", listOf(UserMessage("u1", text, false, FIXED_NOW))))
        val tag = "user:u1"
        rule.onNodeWithText("Show more").performClick()
        rule.onNodeWithContentDescription("Next part").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Part 2").assertIsDisplayed()
        rule.onNode(textMatcher(tag, "omega"), useUnmergedTree = true).performScrollTo()
        val shown = textNode(tag, "omega").second.layoutInput.text.text
        assertTrue("only one bounded part is laid out: ${shown.length}", shown.length <= PAGE_CHARS && shown.length < text.length)
        assertEquals("the later part is reachable in the conversation", "\nomega target tail", shown)
        val start = glyph(tag, "omega", 1)
        val end = glyph(tag, "target")
        chatSurface().performTouchInput {
            down(start)
            advanceEventTime(longPressTimeout + 100)
            moveTo(end)
            up()
        }
        rule.waitForIdle()
        copySelection(tag, "omega")
        assertEquals("omega target", clipboard.writes.last())
        assertEquals("paging and selection opened no reader", 0, dialogs())
        assertChat("s")
        val pageWrites = clipboard.writes.toList()
        rule.onNodeWithContentDescription("Previous part").performScrollTo().performClick()
        rule.waitForIdle()
        copySelection(tag, "xxxxx")
        assertEquals("page one has no selection from page two", pageWrites, clipboard.writes)
        rule.onNodeWithContentDescription("Next part").performScrollTo().performClick()
        rule.waitForIdle()
        copySelection(tag, "omega")
        assertEquals("returning to page two does not revive its selection", pageWrites, clipboard.writes)
        rule.onNodeWithContentDescription("Copy").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals("whole-message Copy is independent of the visible part", text, clipboard.writes.last())
        ui = state("two", listOf(UserMessage("u1", "new chat words", false, FIXED_NOW)), draft = "second chat draft")
        rule.waitForIdle()
        val writes = clipboard.writes.size
        copySelection(tag, "new chat")
        assertEquals("the old page selection copied nothing in the new chat", writes, clipboard.writes.size)
        selectWord(tag, "new", "new")
        assertChat("two", "second chat draft")
    }
}
