package pl.rycerz.apofis.ui.chat

import android.content.ClipboardManager
import android.view.ActionMode
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.test.click
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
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
import pl.rycerz.apofis.chat.AssistantReply
import pl.rycerz.apofis.chat.ChatItem
import pl.rycerz.apofis.chat.UserMessage
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.ui.FIXED_NOW
import pl.rycerz.apofis.ui.FIXED_TODAY
import pl.rycerz.apofis.ui.theme.ApofisTheme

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
    private var ui by mutableStateOf(state("s", listOf(reply("r1", "Pick some of these words"))))

    private val actions = object : ChatActions {}
    private var leftChat by mutableStateOf(false)

    @Composable
    private fun Host() = ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
        CompositionLocalProvider(LocalClipboard provides clipboard, LocalUriHandler provides links) {
            longPressTimeout = LocalViewConfiguration.current.longPressTimeoutMillis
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

    private fun state(key: String, items: List<ChatItem>) =
        ChatUiState(key, "Chat $key", StatusLine.IDLE, items, ComposerMode.SEND, "keep this draft")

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

    private fun assertChat(key: String) {
        rule.onNodeWithTag("chat.key:$key").assertIsDisplayed()
        assertEquals(0, dialogs())
        val field = rule.onNodeWithTag(FIELD_TAG, useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode()
        assertEquals("keep this draft", field.config[SemanticsProperties.EditableText].text)
        assertEquals(0, rule.onAllNodes(hasContentDescription("Select text")).fetchSemanticsNodes().size)
    }

    @Test
    fun holdDragAndToolbarCopyWritesTheHighlightedExcerpt() {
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
    fun anotherMessageTakesTheSelectionAndAnOutsideTapClearsIt() {
        mount(state("s", listOf(UserMessage("u1", "first words", false, FIXED_NOW), reply("b", "second words"))))
        selectWord("user:u1", "first", "first")
        selectWord("reply:b/b0/c0", "second", "second")
        val writes = clipboard.writes.toList()
        val point = glyph("user:u1", "first")
        chatSurface().performTouchInput { click(point) }
        rule.waitForIdle()
        copySelection("reply:b/b0/c0", "second")
        assertEquals(writes, clipboard.writes)
        assertChat("s")
    }

    @Test
    fun quoteListTableAndCodeTextSelect() {
        mount(state("s", emptyList()))
        val bodies = listOf("> Quote words" to "Quote", "- List words" to "List", "| Name | Age |\n|---|---|\n| Alice | 22 |" to "Alice", "```kotlin\nval answer = 42\n```" to "answer")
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
    fun anAccessibilityServiceSelectsAPartAndCopiesIt() {
        mount(state("s", listOf(reply("r1", "Pick some of these words"))))
        val text = rule.onNode(textMatcher("reply:r1/b0/c0", "some"), useUnmergedTree = true)
        text.performSemanticsAction(SemanticsActions.SetSelection) { it(5, 12, false) }
        rule.waitForIdle()
        text.performSemanticsAction(SemanticsActions.CopyText)
        val copied = rule.activity.getSystemService(ClipboardManager::class.java).primaryClip
        assertEquals("some of", copied?.getItemAt(0)?.text?.toString())
    }

    @Test
    fun aLinkInAReplyOpensWithEnterAndWithAScreenReadersClick() {
        mount(state("s", listOf(reply("r1", "See [first](https://a.example) and [second](https://b.example)."))))
        fun link(label: String) = rule.onNode(hasContentDescription(label) and hasClickAction(), useUnmergedTree = true)
        link("second").requestFocus()
        link("second").performKeyInput { pressKey(Key.Enter) }
        link("first").performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(listOf("https://b.example", "https://a.example"), links.opened)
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
}
