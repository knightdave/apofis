package pl.rycerz.apofis.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.test.assertIsDisplayed
import pl.rycerz.apofis.ui.theme.backdropSource
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.dp
import java.time.ZoneOffset
import org.junit.Assert.assertFalse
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
import pl.rycerz.apofis.ui.drawnPixels
import pl.rycerz.apofis.ui.theme.ApofisTheme
import pl.rycerz.apofis.ui.theme.LocalBlur
import pl.rycerz.apofis.ui.theme.Motion
import pl.rycerz.apofis.ui.theme.frostedGlass
import pl.rycerz.apofis.ui.theme.rememberBackdropState

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class ChromeUiTest {
    @get:Rule
    val rule = createComposeRule()

    private val items: List<ChatItem> = (1..30).flatMap {
        listOf(
            UserMessage("u$it", "Question $it", steered = false, timestamp = FIXED_NOW),
            AssistantReply("r$it", emptyList(), "Answer $it, long enough to wrap onto a second line of the chat screen.", FIXED_NOW),
        )
    } // 60 items

    private fun frames(n: Int = 1) = repeat(n) {
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeByFrame()
    }

    private lateinit var list: LazyListState

    private fun show(initial: ChatUiState): (ChatUiState) -> Unit {
        rule.mainClock.autoAdvance = false
        var ui by mutableStateOf(initial)
        rule.setContent {
            ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
                list = rememberLazyListState()
                ChatScreen(ui, object : ChatActions {}, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY, listState = list)
            }
        }
        frames(10)
        return { ui = it }
    }

    private fun chat(title: String = "Chrome") = ChatUiState("apofis-1", title, StatusLine.IDLE, items, ComposerMode.SEND_DISABLED, "", "hermes.example")

    private val button = hasContentDescription("Scroll to the latest message")

    private fun buttonShown() = rule.onAllNodes(button).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun scrollButtonHidesAfterIdle() {
        show(chat())
        assertFalse(buttonShown()) // at the bottom, not scrolling
        rule.onNode(hasScrollToIndexAction()).performTouchInput { swipeDown(startY = top + height / 4, endY = bottom - height / 4) } // away from the bottom; starts below the bar
        frames()
        assertTrue(list.canScrollBackward)
        assertTrue(buttonShown())
        var guard = 0
        while (list.isScrollInProgress) frames().also { check(guard++ < 600) }
        // Scrolling ended during the last frame: the last frame before 2000 ms keeps the button on screen.
        frames(Motion.SCROLL_BUTTON_HIDE / 16 - 1)
        rule.onNode(button).assertIsDisplayed()
        // The first frame past it starts the exit; after the exit animation the button is gone.
        frames(2 + Motion.SCROLL_BUTTON_SLIDE / 16 + 2)
        assertFalse(buttonShown())
    }

    /** I8: inside the glass the backdrop's sharp ink is replaced by its blur; just outside it is unchanged. */
    @Test
    fun glassReplacesTheSharpBackdrop() {
        rule.setContent {
            CompositionLocalProvider(LocalBlur provides true) {
                val state = rememberBackdropState()
                Box(Modifier.testTag("page").size(120.dp).background(Color.White)) {
                    // The source: a black stroke on the page (the page itself belongs to the parent, as in the chat).
                    Box(Modifier.fillMaxSize().backdropSource(state, Color.White)) {
                        Box(Modifier.align(Alignment.Center).size(2.dp, 120.dp).background(Color.Black))
                    }
                    Box(Modifier.align(Alignment.Center).size(60.dp).frostedGlass(state, RectangleShape, Color.Transparent, Color.Transparent, blur = 12.dp))
                }
            }
        }
        val px = rule.onNodeWithTag("page").drawnPixels()
        val inside = px[120, 120].luminance()
        val outside = px[120, 10].luminance()
        assertTrue("outside the glass the stroke is sharp: $outside", outside < 0.1f)
        assertTrue("inside the glass the stroke is blurred away: $inside", inside > 0.6f)
    }
}
