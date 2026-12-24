package pl.rycerz.apofis.ui.chat

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.performScrollTo
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.unit.dp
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
import pl.rycerz.apofis.chat.ReasoningStep
import pl.rycerz.apofis.chat.Step
import pl.rycerz.apofis.chat.ToolStep
import pl.rycerz.apofis.run.Connection
import pl.rycerz.apofis.run.LiveReply
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.ui.FIXED_TODAY
import pl.rycerz.apofis.ui.theme.ApofisTheme

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class TimelineTest {
    @get:Rule
    val rule = createComposeRule()

    private fun tool(i: Int) = ToolStep("c$i", "terminal", "command=echo $i", "ok", resultTruncated = false, error = false, running = false)

    private fun tools(n: Int): List<Step> = List(n) { tool(it) }

    @Composable
    private fun Themed(content: @Composable () -> Unit) =
        ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false, content = content)

    private fun nodes(prefix: String) = rule.onAllNodes(
        SemanticsMatcher("tag starts with $prefix") { it.config.getOrElseNullable(SemanticsProperties.TestTag) { null }?.startsWith(prefix) == true },
        useUnmergedTree = true,
    ).fetchSemanticsNodes()

    @Composable
    private fun Messages(items: List<ChatItem>, live: AssistantReply?, run: LiveReply? = null) = MessageList(
        items, run, emptyMap(), answering = false, actions = object : ChatActions {}, onCancel = {}, onStep = {},
        listState = rememberLazyListState(), contentPadding = PaddingValues(), zone = ZoneOffset.UTC, today = FIXED_TODAY, liveItem = live,
    )

    @Test
    fun aTapOnTheCardShowsTheStepsAndAnotherHidesThem() {
        val tapped = ArrayList<Int>()
        rule.setContent { Themed { TimelineCard(AssistantReply("r1", tools(5), "", 0.0), "step:r1", CardWord.WORKING, onStep = { tapped += it }) } }
        val card = rule.onNodeWithTag("step:r1")
        card.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assert(hasStateDescription("Collapsed"))
            .assertTextEquals("Working") // the dots are not read aloud
            .assertHeightIsAtLeast(48.dp)
        assertEquals(0, nodes("step:r1:").size)
        card.performClick()
        card.assert(hasStateDescription("Expanded"))
        assertEquals(5, nodes("step:r1:").size)
        rule.onNodeWithTag("step:r1:0:terminal").assertHeightIsAtLeast(48.dp)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)) // a tool step opens its sheet: a button
            .performClick()
        assertEquals(listOf(0), tapped)
        card.performClick()
        assertEquals(0, nodes("step:r1:").size)
    }

    @Test
    fun reasoningOpensAndClosesWithState() {
        val reply = AssistantReply("r1", listOf(ReasoningStep("first line\nsecond line"), tool(1)), "", 0.0)
        val tapped = ArrayList<Int>()
        rule.setContent { Themed { TimelineCard(reply, "step:r1", onStep = { tapped += it }) } }
        rule.onNodeWithTag("step:r1").performClick()
        val step = rule.onNodeWithTag("step:r1:0")
        step.assert(hasStateDescription("Collapsed")).assertHeightIsAtLeast(48.dp)
        assertEquals(0, rule.onAllNodes(hasText("second line", substring = true)).fetchSemanticsNodes().size)
        step.performClick()
        step.assert(hasStateDescription("Expanded"))
        rule.onNodeWithText("first line\nsecond line", useUnmergedTree = true).assertExists()
        step.performClick()
        step.assert(hasStateDescription("Collapsed"))
        assertTrue("a reasoning tap opens no sheet", tapped.isEmpty())
    }

    @Test
    fun expandedStateSurvivesTheSwapToStoredRows() {
        val live = AssistantReply("r2", tools(5), "partial", 0.0, live = true)
        val stored = AssistantReply("r2", tools(5), "partial and done", 0.0)
        var items by mutableStateOf(emptyList<ChatItem>())
        var streaming by mutableStateOf<AssistantReply?>(live)
        rule.setContent { Themed { Messages(items, streaming) } }
        rule.onNodeWithTag("step:r2").performClick()
        assertEquals(5, nodes("step:r2:").size)
        items = listOf(stored)
        streaming = null
        rule.waitForIdle()
        assertEquals("the stored reply keeps the card expanded", 5, nodes("step:r2:").size)
    }

    @Test
    fun theNextReplyStartsClosed() {
        val merger = LiveMerger { 0.0 }
        fun during(run: String) = LiveReply(run, "running", "", listOf(tool(0)), null, Connection.LIVE)
        var run by mutableStateOf<LiveReply?>(during("A"))
        rule.setContent { Themed { Messages(emptyList(), merger.merge(emptyList(), run).second, run) } }
        rule.onNodeWithText("Working").performClick().assert(hasStateDescription("Expanded"))
        run = null
        rule.waitForIdle()
        run = during("B")
        rule.waitForIdle()
        rule.onNodeWithText("Working").assert(hasStateDescription("Collapsed"))
    }

    /** The card in a scrolling page, as in the list, so rows below the screen can be scrolled to. */
    @Composable
    private fun Scrolling(content: @Composable () -> Unit) = Column(Modifier.verticalScroll(rememberScrollState())) { content() }

    @Test
    fun expandedLongRunIsPagedAndEveryStepIsReachable() {
        rule.setContent { Themed { Scrolling { TimelineCard(AssistantReply("r1", tools(90), "", 0.0), "step:r1", onStep = {}) } } }
        rule.onNodeWithTag("step:r1").performClick()
        fun page() = nodes("step:r1:").map { it.config[SemanticsProperties.TestTag] }
        fun range(r: IntRange) = r.map { "step:r1:$it:terminal" }
        assertEquals(range(80 until 90), page())
        repeat(2) { rule.onNodeWithText("Earlier steps").performScrollTo().performClick() }
        assertEquals(range(0 until STEP_PAGE), page())
        rule.onNodeWithText("Later steps").performScrollTo().performClick()
        assertEquals(range(STEP_PAGE until 2 * STEP_PAGE), page())
    }

    @Test
    fun longReasoningOpensOnePageAtATime() {
        val text = (1..400).joinToString("\n") { "thought $it " + "x".repeat(it % 90) }
        rule.setContent { Themed { Scrolling { TimelineCard(AssistantReply("r1", listOf(ReasoningStep(text)), "", 0.0), "step:r1", onStep = {}) } } }
        rule.onNodeWithTag("step:r1").performClick()
        rule.onNodeWithTag("step:r1:0").performClick()
        val parts = StringBuilder()
        var guard = 0
        while (true) {
            val body = rule.onNodeWithTag("reasoning:0.page", useUnmergedTree = true).fetchSemanticsNode().config[SemanticsProperties.Text].joinToString("")
            assertTrue(body.length <= TEXT_PAGE_CHARS)
            parts.append(body)
            val next = rule.onNodeWithContentDescription("Next part")
            if (SemanticsProperties.Disabled in next.fetchSemanticsNode().config) break
            next.performScrollTo().performClick()
            assertTrue(++guard < 1000)
        }
        assertEquals("the pages together are the whole trace", text, parts.toString())
        rule.onNodeWithContentDescription("Previous part").performScrollTo().performClick()
        rule.onNodeWithText("Part $guard", substring = true).assertExists()
    }
}
