package xyz.rycerz.apofis.ui.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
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
import xyz.rycerz.apofis.chat.Notice
import xyz.rycerz.apofis.chat.ToolStep
import xyz.rycerz.apofis.chat.UserMessage
import xyz.rycerz.apofis.ui.FIXED_NOW
import xyz.rycerz.apofis.settings.ThemeMode
import xyz.rycerz.apofis.ui.FIXED_TODAY
import xyz.rycerz.apofis.ui.DrawerButton
import xyz.rycerz.apofis.ui.theme.ApofisTheme

/** The tags and states the end-to-end suite (e2e/src) reads, on the unmerged tree as the accessibility service sees them. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class E2eTagsTest {
    @get:Rule
    val rule = createComposeRule()

    private fun count(tag: String) = rule.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().size

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun stepTagsAndStates() {
        val steps = List(5) { ToolStep("c$it", "terminal", "ls -la /srv/$it", null, false, error = false, running = it == 4) }
        val items = Joined(emptyList(), listOf(AssistantReply("live", steps, "", 0.0, live = true)))
        rule.setContent {
            ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
                Box(Modifier.semantics { testTagsAsResourceId = true }) {
                    MessageList(
                        items, null, emptyMap(), answering = false, actions = object : ChatActions {}, onCancel = {}, onStep = {},
                        listState = rememberLazyListState(), contentPadding = PaddingValues(), zone = ZoneOffset.UTC, today = FIXED_TODAY,
                    )
                }
            }
        }
        assertEquals(1, count("step:live:3:terminal"))
        val running = rule.onAllNodes(hasTestTag("step:live:4:terminal"), useUnmergedTree = true).fetchSemanticsNodes().single()
        assertEquals("Running", running.config.getOrElseNullable(SemanticsProperties.StateDescription) { null })
        val ownTexts = rule.onAllNodes(hasText("ls -la /srv/4") and hasAnyAncestor(hasTestTag("step:live:4:terminal")), useUnmergedTree = true)
        assertEquals(1, ownTexts.fetchSemanticsNodes().size)
        assertTrue(rule.onAllNodes(hasText("ls -la /srv/3") and hasAnyAncestor(hasTestTag("step:live:3:terminal")), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        assertEquals(0, count("step:live:0:terminal"))

        rule.onNodeWithText("Show 3 more steps").performClick()
        for (i in 0..4) assertEquals(1, count("step:live:$i:terminal"))
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun userReplyNoticeTags() {
        val items = listOf(
            UserMessage("u1", "Where are my files?", false, FIXED_NOW),
            AssistantReply("r2", emptyList(), "In **Downloads**.\n\nSecond paragraph.", FIXED_NOW),
            Notice("n3", "info", "Stopped"),
        )
        rule.setContent {
            ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
                Box(Modifier.semantics { testTagsAsResourceId = true }) {
                    MessageList(
                        items, null, emptyMap(), answering = false, actions = object : ChatActions {}, onCancel = {}, onStep = {},
                        listState = rememberLazyListState(), contentPadding = PaddingValues(), zone = ZoneOffset.UTC, today = FIXED_TODAY,
                    )
                }
            }
        }
        fun within(tag: String, text: String) =
            rule.onAllNodes(hasText(text) and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true).fetchSemanticsNodes().size
        assertEquals(1, within("user:u1", "Where are my files?"))
        assertEquals(1, within("reply:r2/b0/c0", "In Downloads."))
        assertEquals(1, count("notice:n3"))
        val itemTag = Regex("(user|reply|step|notice):.*")
        val actions = rule.onAllNodes(hasContentDescription("Copy") or hasContentDescription("Select text"), useUnmergedTree = true).fetchSemanticsNodes()
        assertEquals("a user row and a reply row, whole-message Copy on each", 2, actions.size)
        for (node in actions) assertEquals(null, node.config.getOrElseNullable(SemanticsProperties.TestTag) { null })
        val tagged = rule.onAllNodes(SemanticsMatcher("tagged") { it.config.contains(SemanticsProperties.TestTag) }, useUnmergedTree = true)
            .fetchSemanticsNodes().map { it.config[SemanticsProperties.TestTag] }.filter { itemTag.matches(it) }
        assertEquals(listOf("notice:n3", "reply:r2/b0/c0", "reply:r2/b1/c0", "user:u1"), tagged.sorted())
        // The reply's action row is in its footer, outside every tagged item.
        val replyActions = rule.onAllNodes(
            hasContentDescription("Copy") and hasAnyAncestor(SemanticsMatcher("item") { n -> n.config.getOrElseNullable(SemanticsProperties.TestTag) { null }?.let(itemTag::matches) == true }).not(),
            useUnmergedTree = true,
        ).fetchSemanticsNodes()
        assertEquals(1, replyActions.size)
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun chromeTags() {
        val state = ChatUiState("apofis-1", "", StatusLine.IDLE, emptyList(), ComposerMode.SEND_DISABLED, "", "hermes.example")
        rule.setContent {
            ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
                Box(Modifier.semantics { testTagsAsResourceId = true }) {
                    ChatScreen(state, object : ChatActions {}, onOpenConnection = {}, navigationIcon = { DrawerButton {} }, zone = ZoneOffset.UTC, today = FIXED_TODAY)
                }
            }
        }
        assertEquals(1, count("chat.key:apofis-1"))
        assertEquals(1, count("chat.title"))
        assertEquals(1, rule.onAllNodes(hasTestTag("chat.title") and hasText("New chat"), useUnmergedTree = true).fetchSemanticsNodes().size)
        assertEquals(1, count("status.line"))
        assertEquals(1, rule.onAllNodes(hasContentDescription("Open chat list"), useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    /** The end-to-end driver types into the editable node tagged composer.field; expanding keeps it the one tagged node. */
    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun composerTags() {
        val state = ChatUiState("apofis-1", "", StatusLine.IDLE, emptyList(), ComposerMode.SEND, "one\ntwo\nthree", "hermes.example")
        rule.setContent {
            ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
                Box(Modifier.semantics { testTagsAsResourceId = true }) {
                    ChatScreen(state, object : ChatActions {}, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY)
                }
            }
        }
        fun field() = rule.onAllNodes(hasTestTag(FIELD_TAG), useUnmergedTree = true).fetchSemanticsNodes().single()
        assertTrue("composer.field is not the editable node", field().config.contains(SemanticsProperties.EditableText))
        assertEquals(1, count(SEND_TAG))
        rule.onNodeWithContentDescription("Expand the editor").performClick()
        rule.waitForIdle()
        assertTrue(field().config.contains(SemanticsProperties.EditableText))
        assertEquals("one\ntwo\nthree", field().config[SemanticsProperties.EditableText].text)
    }
}
