package pl.rycerz.apofis.ui.chat

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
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
import pl.rycerz.apofis.chat.ToolStep
import pl.rycerz.apofis.chat.UserMessage
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.ui.FIXED_NOW
import pl.rycerz.apofis.ui.FIXED_TODAY
import pl.rycerz.apofis.ui.theme.ApofisTheme

/** While the drawer covers the chat, the screen's own launchers do nothing ([ChatGateTest] covers the view model's actions). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class ChatLaunchersGateTest {
    @get:Rule
    val rule = createComposeRule()

    private var covered = false
    private val opened = ArrayList<String>()
    private lateinit var list: LazyListState

    private val history: List<ChatItem> = (1..20).flatMap {
        listOf(UserMessage("u$it", "Question $it", steered = false, timestamp = FIXED_NOW), AssistantReply("a$it", emptyList(), "Answer $it", FIXED_NOW))
    }
    private val reply = AssistantReply(
        "r1",
        listOf(ToolStep("c1", "terminal", "command=ls", "ok", resultTruncated = false, error = false, running = false)),
        "See [the docs](https://example.com/docs).",
        FIXED_NOW,
    )
    private val ui = ChatUiState("k", "Chat", StatusLine.IDLE, history + reply, ComposerMode.SEND, "", "hermes.example")

    private fun frames(n: Int = 1) = repeat(n) {
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeByFrame()
    }

    private fun host() {
        rule.mainClock.autoAdvance = false
        val handler = object : UriHandler {
            override fun openUri(uri: String) {
                opened += uri
            }
        }
        rule.setContent {
            ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
                CompositionLocalProvider(LocalUriHandler provides handler, LocalAnswerClock provides { rule.mainClock.currentTime }) {
                    list = rememberLazyListState()
                    ChatScreen(ui, object : ChatActions {}, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY, listState = list, coveredNow = { covered })
                }
            }
        }
        frames(10)
    }

    private fun windows() = rule.onAllNodes(isDialog()).fetchSemanticsNodes().size

    private fun shown(m: SemanticsMatcher) = rule.onAllNodes(m, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private val step = hasText("terminal") and hasClickAction()
    private val link = hasClickAction() and hasAnyAncestor(SemanticsMatcher("in r1's text") { it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("reply:r1/") == true })
    private val button = hasContentDescription("Scroll to the latest message")

    private fun tap(m: SemanticsMatcher, unmerged: Boolean = false) {
        rule.onNode(m, useUnmergedTree = unmerged).performClick()
        frames(5)
    }

    private fun scrollAway(): Int {
        rule.onNode(hasScrollToIndexAction()).performTouchInput { // a drag away from the bottom: the button shows
            down(center)
            repeat(10) { moveBy(Offset(0f, 30f)) }
            advanceEventTime(200) // the finger rests before lifting: no fling
            up()
        }
        frames(10)
        assertTrue("the button is shown", shown(button))
        return list.firstVisibleItemScrollOffset
    }

    @Test
    fun theScreensLaunchersDoNothingWhileCoveredAndWorkOnceUncovered() {
        host()
        // Covered: nothing opens, scrolls or fires.
        covered = true
        tap(step)
        tap(link, unmerged = true)
        assertEquals("a window opened under the drawer", 0, windows())
        assertTrue(opened.isEmpty())
        val offset = scrollAway()
        tap(button)
        frames(60)
        assertEquals("the scroll button moved the list under the drawer", offset, list.firstVisibleItemScrollOffset)

        // Uncovered: each works once.
        covered = false
        scrollAway()
        tap(button)
        frames(120)
        assertEquals(0, list.firstVisibleItemIndex)
        assertEquals(0, list.firstVisibleItemScrollOffset)
        tap(link, unmerged = true)
        assertEquals(listOf("https://example.com/docs"), opened)
        tap(step)
        assertEquals("the tool sheet opened", 1, windows())
        assertTrue(shown(hasTestTag("sheet.result") or hasAnyAncestor(hasTestTag("sheet.result"))))
    }
}
