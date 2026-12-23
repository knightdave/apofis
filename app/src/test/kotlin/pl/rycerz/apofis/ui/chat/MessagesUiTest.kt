package pl.rycerz.apofis.ui.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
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
import pl.rycerz.apofis.chat.ComposeError
import pl.rycerz.apofis.chat.SendState
import pl.rycerz.apofis.chat.UnsentText
import pl.rycerz.apofis.chat.UserMessage
import pl.rycerz.apofis.run.Connection
import pl.rycerz.apofis.run.LiveReply
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.sync.SendError
import pl.rycerz.apofis.ui.FIXED_NOW
import pl.rycerz.apofis.ui.FIXED_TODAY
import pl.rycerz.apofis.ui.drawer.PushDrawer
import pl.rycerz.apofis.ui.drawer.PushDrawerState
import pl.rycerz.apofis.ui.drawer.rememberPushDrawerState
import pl.rycerz.apofis.ui.markdown.MAX_CLIP_CHARS
import pl.rycerz.apofis.ui.theme.ApofisTheme

/** Message rows: their actions, unsent states, long text and the drawer gesture. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class MessagesUiTest {
    @get:Rule
    val rule = createComposeRule()

    private val writes = ArrayList<String?>()
    private val clipboard = object : Clipboard {
        override suspend fun getClipEntry(): ClipEntry? = null
        override suspend fun setClipEntry(clipEntry: ClipEntry?) {
            writes += clipEntry?.clipData?.getItemAt(0)?.text?.toString()
        }
        override val nativeClipboard get() = throw UnsupportedOperationException()
    }

    @Composable
    private fun Themed(content: @Composable () -> Unit) =
        ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
            CompositionLocalProvider(LocalClipboard provides clipboard, content = content)
        }

    @Composable
    private fun Messages(items: List<ChatItem>, actions: ChatActions = object : ChatActions {}, onCancel: (UserMessage) -> Unit = {}) = MessageList(
        items, null, emptyMap(), answering = false, actions = actions, onCancel = onCancel, onStep = {},
        listState = rememberLazyListState(), contentPadding = PaddingValues(), zone = ZoneOffset.UTC, today = FIXED_TODAY,
    )

    private fun count(description: String) = rule.onAllNodes(hasContentDescription(description)).fetchSemanticsNodes().size

    private fun reply(key: String, text: String) = AssistantReply(key, emptyList(), text, FIXED_NOW)

    @Test
    fun noReplyHasActionsWhileARunIsLiveOrUnsettled() {
        val r1 = reply("r1", "Earlier answer")
        val asked = UserMessage("u2", "Next?", false, FIXED_NOW, runId = "A") // its pending send is not settled yet
        val partial = reply("r3", "Half of the")
        fun state(items: List<ChatItem>, live: LiveReply? = null) =
            ChatUiState("s", "Chat", StatusLine.IDLE, items, ComposerMode.SEND_DISABLED, "", live = live).withLive { FIXED_NOW }
        var ui by mutableStateOf(state(listOf(r1, asked, partial), LiveReply("A", "running", "", emptyList(), null, Connection.POLLING)))
        rule.setContent { Themed { ChatScreen(ui, object : ChatActions {}, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY) } }
        // Reply rows are start aligned, a user bubble's Copy is not.
        fun replyCopies() = rule.onAllNodes(hasContentDescription("Copy")).fetchSemanticsNodes().count { it.boundsInRoot.left < 100f }
        assertEquals("live", 0, replyCopies())
        ui = state(listOf(r1, asked, partial)) // the run ended before its final transcript arrived
        rule.waitForIdle()
        assertEquals("unsettled", 0, replyCopies())
        ui = state(listOf(r1, asked.copy(runId = null), reply("r3", "Half of the answer, now whole.")))
        rule.waitForIdle()
        assertEquals(2, replyCopies())
    }

    @Test
    fun aFailedMessageSaysWhyAndCanBeSentAgainOrRemoved() {
        val retried = ArrayList<String>()
        val removed = ArrayList<String>()
        val items = listOf(
            UserMessage("p1", "queued", false, FIXED_NOW, SendState.QUEUED, idempotencyKey = "k1"),
            UserMessage("p2", "big", false, FIXED_NOW, SendState.FAILED, idempotencyKey = "k2", error = SendError.TOO_LARGE),
        )
        val actions = object : ChatActions {
            override fun onRetry(idempotencyKey: String) {
                retried += idempotencyKey
            }
        }
        rule.setContent { Themed { Messages(items, actions, onCancel = { removed += it.key }) } }
        assertEquals("an unsent message has no Copy", 0, count("Copy"))
        rule.onNodeWithText("Message too large for the server").assertIsDisplayed()
        rule.onNodeWithText("Retry").performClick()
        rule.onAllNodes(hasContentDescription("Remove message"))[count("Remove message") - 1].performClick()
        assertEquals(listOf("k2"), retried)
        assertEquals(listOf("p2"), removed)
    }

    /** A long table is several rows of the list, one inside a list item too: a sideways swipe moves them together. */
    @Test
    @Config(qualifiers = "w360dp-h4000dp-xhdpi")
    fun theSlicesOfALongTableScrollSidewaysTogether() {
        val table = "| n | " + "a wide column of this table | ".repeat(5) + "\n|" + "---|".repeat(6) + "\n" + (1..60).joinToString("") { "| $it |" + " cell |".repeat(5) + "\n" }
        var text by mutableStateOf(table)
        rule.setContent { Themed { Messages(listOf(reply("r1", text))) } }
        val slices = SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange)
        for (t in listOf(table, "- item\n\n" + table.trimEnd().lines().joinToString("\n") { "  $it" })) {
            text = t
            rule.waitForIdle()
            rule.onAllNodes(slices)[0].performTouchInput { swipeLeft() }
            val at = rule.onAllNodes(slices).fetchSemanticsNodes().map { it.config[SemanticsProperties.HorizontalScrollAxisRange].value() }
            assertEquals(2, at.size)
            assertTrue("$at", at[0] > 0f && at[0] == at[1])
        }
    }

    @Test
    fun eachConfirmationDialogActsOnWhatItAskedAboutAndItsOtherButtonOnlyCloses() {
        val calls = ArrayList<String>()
        val actions = object : ChatActions {
            override fun onConfirmRetry(idempotencyKey: String) { calls += "send $idempotencyKey" }
            override fun onDismissRetry(idempotencyKey: String) { calls += "close $idempotencyKey" }
            override fun onConfirmCancel(idempotencyKey: String, mayHaveSentShown: Boolean) { calls += "remove $idempotencyKey" }
            override fun onDismissCancel(idempotencyKey: String) { calls += "close $idempotencyKey" }
            override fun onConfirmDiscard(id: Long) { calls += "discard $id" }
            override fun onDismissDiscard() { calls += "close discard" }
        }
        val failed = UserMessage("p1", "big", false, FIXED_NOW, SendState.FAILED, idempotencyKey = "k1")
        val chat = ChatUiState("s", "Chat", StatusLine.IDLE, listOf(failed), ComposerMode.SEND_DISABLED, "")
        var ui by mutableStateOf(chat)
        rule.setContent { Themed { ChatScreen(ui, actions, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY) } }
        fun tap(label: String) = rule.onNode(hasText(label) and hasAnyAncestor(isDialog())).performClick()
        for ((asked, confirm, close) in listOf(
            Triple(chat.copy(confirmRetry = failed), "Send again", "Cancel"),
            Triple(chat.copy(confirmCancel = "k1"), "Remove", "Keep"),
            Triple(chat.copy(confirmDiscard = UnsentText(7, "lost", ComposeError.NOT_STORED)), "Discard", "Keep"),
        )) {
            ui = asked
            rule.waitForIdle()
            tap(close)
            tap(confirm)
        }
        assertEquals(listOf("close k1", "send k1", "close k1", "remove k1", "close discard", "discard 7"), calls)
    }

    @Test
    fun copyGivesTheStoredTextWithLfEndings() {
        rule.setContent { Themed { Messages(listOf(UserMessage("u1", "first\r\nsecond\rthird", false, FIXED_NOW))) } }
        rule.onNodeWithContentDescription("Copy").performClick()
        rule.waitForIdle()
        assertEquals(listOf<String?>("first\nsecond\nthird"), writes)
        rule.onNodeWithText("Copied").assertExists()
    }

    @Test
    fun copyRefusesTooLargeTextVisibly() {
        rule.setContent { Themed { Messages(listOf(reply("r1", "x".repeat(MAX_CLIP_CHARS + 1)))) } }
        rule.onNodeWithContentDescription("Copy").performClick()
        rule.waitForIdle()
        assertTrue(writes.isEmpty())
        rule.onNodeWithText("Too large to copy").assertExists()
    }

    private fun pageText() = rule.onNodeWithTag("user:u1/text.page", useUnmergedTree = true).fetchSemanticsNode()
        .config[SemanticsProperties.Text].joinToString("") { it.text }

    @Test
    fun aLongUserMessageCollapsesAndAHugeOneIsReadInParts() {
        val long = (1..30).joinToString("\n") { "line $it" }
        var message by mutableStateOf(UserMessage("u1", "short", false, FIXED_NOW))
        rule.setContent { Themed { Messages(listOf(message)) } }
        assertEquals(0, rule.onAllNodes(hasText("Show more")).fetchSemanticsNodes().size)
        message = message.copy(text = long)
        rule.waitForIdle()
        rule.onNodeWithText("Show more").performClick()
        assertEquals(long, pageText())
        rule.onNodeWithText("Show less").performScrollTo().performClick()
        rule.onNodeWithText("Show more").assertExists()
        val huge = "w".repeat(100_000)
        message = message.copy(text = huge)
        rule.waitForIdle()
        rule.onNodeWithText("Show more").performClick()
        val first = pageText()
        assertTrue("one bounded part: ${first.length}", huge.startsWith(first) && first.length < huge.length)
        rule.onNodeWithContentDescription("Next part").performScrollTo().performClick()
        rule.onNodeWithText("Part 2").assertIsDisplayed()
    }

    @Test
    fun aSidewaysDragFromReplyTextOpensTheDrawer() {
        lateinit var drawer: PushDrawerState
        rule.setContent {
            Themed {
                drawer = rememberPushDrawerState()
                PushDrawer(drawer, drawerContent = { Text("Drawer") }) { area -> Box(area) { Messages(listOf(reply("r1", "Some reply text to drag on"))) } }
            }
        }
        rule.onNodeWithText("Some reply text to drag on", useUnmergedTree = true).performTouchInput {
            down(Offset(20f, centerY))
            repeat(6) { moveBy(Offset(60f, 0f)) }
            advanceEventTime(1_000) // a finger held still lets go at no speed: the drawer settles by position
            up()
        }
        rule.waitForIdle()
        assertTrue(drawer.covered)
    }
}
