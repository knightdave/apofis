package xyz.rycerz.apofis.ui.chat

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import xyz.rycerz.apofis.chat.AssistantReply
import xyz.rycerz.apofis.chat.ChatItem
import xyz.rycerz.apofis.chat.SendState
import xyz.rycerz.apofis.chat.UserMessage
import xyz.rycerz.apofis.run.Connection
import xyz.rycerz.apofis.run.LiveReply
import xyz.rycerz.apofis.settings.ThemeMode
import xyz.rycerz.apofis.ui.FIXED_NOW
import xyz.rycerz.apofis.ui.FIXED_TODAY
import xyz.rycerz.apofis.ui.markdown.DisplayChunk
import xyz.rycerz.apofis.ui.markdown.LocalTextLongPress
import xyz.rycerz.apofis.ui.markdown.MarkdownChunk
import xyz.rycerz.apofis.ui.markdown.parseMarkdown
import xyz.rycerz.apofis.ui.theme.ApofisTheme
import xyz.rycerz.apofis.ui.theme.Haptics
import xyz.rycerz.apofis.ui.theme.LocalHaptics

/**
 * One Select step for the footer button and the long press (Milestone 6, P10a): it spends the double-tap guard, the
 * pulse and the gesture only when the screen accepts. Guard times are an injected clock (`t`), never inferred from the
 * gestures around an action; holds and taps are real pointers on a glyph and on the footer button.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // the holds go to measured glyphs
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class SelectAcceptanceTest {
    @get:Rule
    val rule = createComposeRule()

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

    private fun reply(key: String, text: String) = AssistantReply(key, emptyList(), text, FIXED_NOW)

    private fun state(items: List<ChatItem>, live: LiveReply? = null) =
        ChatUiState("s", "Chat", StatusLine.IDLE, withLive(items, live) { FIXED_NOW }, ComposerMode.SEND_DISABLED, "", live = live)

    @Composable
    private fun Themed(content: @Composable () -> Unit) =
        ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false, content = content)

    // ---- the guard

    @Test
    fun selectNowSpendsTheGuardOnlyOnAcceptance() {
        var clock = 1000L
        var allow = false
        val asked = ArrayList<String>()
        fun rowActions(items: List<ChatItem>) = RowActions({ items }, {}, TapGuard({ clock }, 300), accept = { asked += it; allow })

        val one = rowActions(listOf(reply("r1", "a"), reply("r2", "b")))
        assertFalse("the screen refuses", one.selectNow("r1"))
        assertEquals("the screen was asked", listOf("r1"), asked)
        assertTrue("a refusal spends nothing", one.guard.allows("select:r1"))
        allow = true
        assertTrue("the screen accepts", one.selectNow("r1"))
        assertEquals(listOf("r1", "r1"), asked)
        clock = 1001
        assertTrue("another message's Select has a guard of its own", one.selectNow("r2"))
        assertTrue("and Copy on the first message is another action: still allowed", one.guard.allows("copy:r1"))
        clock = 1299
        asked.clear()
        assertFalse("inside the double-tap window", one.selectNow("r1"))
        assertTrue("the screen is not asked inside the window", asked.isEmpty())
        clock = 1300
        assertTrue("at the window's end", one.selectNow("r1"))
        assertEquals(listOf("r1"), asked)

        // Not eligible by the same rule the Select button draws by: refused before the screen is asked.
        val live = AssistantReply("live", emptyList(), "typing", FIXED_NOW, live = true)
        val asking = UserMessage("u1", "go", false, FIXED_NOW, runId = "A") // its pending send is not settled yet
        val failed = UserMessage("p1", "failed", false, FIXED_NOW, SendState.FAILED, idempotencyKey = "k")
        val ineligible = mapOf(
            "the live reply itself" to (listOf<ChatItem>(live) to "live"),
            "a stored reply while a run is live" to (Joined(listOf<ChatItem>(reply("r1", "a")), listOf<ChatItem>(live)) to "r1"),
            "a stored reply while a send is unsettled" to (listOf(asking, reply("r1", "a")) to "r1"),
            "a failed bubble" to (listOf<ChatItem>(failed) to "p1"),
        )
        for ((what, case) in ineligible) {
            asked.clear()
            assertFalse(what, rowActions(case.first).selectNow(case.second))
            assertTrue("$what: the screen is never asked", asked.isEmpty())
        }

        // The defaults (tests and previews): the screen's answer is yes, through onSelect.
        val picked = ArrayList<String>()
        val plain = RowActions({ listOf(reply("r1", "a")) }, { picked += it })
        assertTrue(plain.selectNow("r1"))
        assertEquals(listOf("r1"), picked)
    }

    // ---- the fixture of the gesture tests: the reply's text and its footer, mounted once

    private val r1 = reply("r1", "Pick some of these words")
    private var t = 0L
    private var refuse = false
    private val asked = ArrayList<String>()
    private val selected = ArrayList<String>()
    private val pulses = Pulses()
    private val builtIn = ArrayList<HapticFeedbackType>()
    private var timeout = 0L

    private fun newActions() = RowActions({ listOf<ChatItem>(r1) }, { selected += it }, TapGuard({ t }, 300), accept = { key -> asked += key; !refuse && selected.add(key) })

    private var actions by mutableStateOf(newActions())

    private fun show() {
        rule.mainClock.autoAdvance = false // every wait is an explicit step of the test clock
        rule.setContent {
            Themed {
                CompositionLocalProvider(
                    LocalHaptics provides pulses,
                    LocalHapticFeedback provides object : HapticFeedback {
                        override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
                            builtIn += hapticFeedbackType
                        }
                    },
                ) {
                    timeout = LocalViewConfiguration.current.longPressTimeoutMillis
                    val press = remember { { actions.longPressSelect("r1", pulses) } }
                    Column {
                        CompositionLocalProvider(LocalTextLongPress provides press) {
                            MarkdownChunk(DisplayChunk.Blocks(parseMarkdown(r1.text, links = true)), onLink = {})
                        }
                        MessageActionRow(r1, actions)
                    }
                }
            }
        }
        frames()
    }

    private fun frames() = repeat(3) { rule.mainClock.advanceTimeByFrame() }

    /** The centre of the glyph [at] characters into [label], in the root that gets the gesture; it must lie on the visible text. */
    private fun glyph(label: String, at: Int): Offset {
        val node = rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult), useUnmergedTree = true).fetchSemanticsNode()
        val results = ArrayList<TextLayoutResult>()
        node.config[SemanticsActions.GetTextLayoutResult].action!!(results)
        val layout = results.single()
        val index = layout.layoutInput.text.text.indexOf(label)
        assertTrue("$label is not in ${layout.layoutInput.text.text}", index >= 0)
        val text = node.layoutInfo.coordinates // where the text is laid out
        val point = text.localToRoot(layout.getBoundingBox(index + at).center)
        assertTrue("$point is not on the visible text ${text.boundsInRoot()}", text.boundsInRoot().contains(point))
        return point
    }

    /** Down at [p], held 50 ms past the long-press timeout on the test clock, then up. */
    private fun hold(p: Offset) {
        rule.onRoot().performTouchInput { down(p) }
        rule.mainClock.advanceTimeBy(timeout + 50, ignoreFrameDuration = true)
        rule.onRoot().performTouchInput { up() }
    }

    private fun tapSelect() = rule.onNodeWithContentDescription("Select text").performClick()

    @Test
    fun aLongPressAndASelectTapLaunchOnceAtTheirAcceptanceTimes() {
        show()
        val words = glyph("words", 2)

        // Order A: a hold accepted at t = 1000, a tap inside its window, a tap at the window's end.
        t = 1000
        hold(words)
        assertEquals("the hold", listOf("r1"), selected)
        t = 1299
        tapSelect()
        assertEquals("a tap 299 ms after the hold is inside its window", listOf("r1"), selected)
        t = 1300
        tapSelect()
        assertEquals("a tap 300 ms after it launches", listOf("r1", "r1"), selected)
        assertEquals("one pulse, for the hold", listOf(0, 0, 1), pulses.counts())

        // Order B, a fresh guard: a tap at 5000, a hold accepted at 5299 (refused), the same hold at 5300 (accepted).
        selected.clear()
        actions = newActions()
        frames()
        t = 5000
        tapSelect()
        assertEquals("the tap", listOf("r1"), selected)
        t = 5299
        hold(words)
        assertEquals("a hold accepted 299 ms after the tap is refused", listOf("r1"), selected)
        assertEquals("a refused hold has no pulse", listOf(0, 0, 1), pulses.counts())
        t = 5300
        hold(words) // the same press on the same glyph does launch: the one before landed and was refused by the guard
        assertEquals("a hold 300 ms after the tap launches", listOf("r1", "r1"), selected)
        assertEquals("a pulse for the accepted hold", listOf(0, 0, 2), pulses.counts())
        assertEquals("Compose's own long-press haptic stays off", emptyList<HapticFeedbackType>(), builtIn)
    }

    @Test
    fun longPressSelectPulsesOnceOnlyWhenAccepted() {
        show()
        val words = glyph("words", 2)
        t = 1000
        refuse = true
        hold(words)
        assertEquals("the press landed and the screen refused it", listOf("r1"), asked)
        assertEquals("a refused hold pulses nothing (light, selection, long press)", listOf(0, 0, 0), pulses.counts())
        assertEquals(emptyList<HapticFeedbackType>(), builtIn)
        assertEquals(emptyList<String>(), selected)

        refuse = false
        hold(words)
        assertEquals(listOf("r1", "r1"), asked)
        assertEquals("an accepted hold: one long-press pulse, no light, no selection", listOf(0, 0, 1), pulses.counts())
        assertEquals("Compose's own long-press haptic stays off", emptyList<HapticFeedbackType>(), builtIn)
        assertEquals(listOf("r1"), selected)
    }

    @Test
    fun aRefusalOnEitherPathSpendsNothingForTheOther() {
        show()
        val words = glyph("words", 2)
        t = 1000 // both action calls of an order fall in one guard window, whatever the main clock does

        // Order 1: the footer is refused, then a hold is accepted at once.
        actions = newActions()
        frames()
        refuse = true
        tapSelect()
        assertEquals("the footer tap landed and the screen refused it", listOf("r1"), asked)
        assertEquals(emptyList<String>(), selected)
        assertEquals(0, pulses.longPress)
        refuse = false
        hold(words)
        assertEquals(listOf("r1", "r1"), asked)
        assertEquals("the hold is not suppressed by the refused tap", listOf("r1"), selected)
        assertEquals("a pulse, for the accepted hold", 1, pulses.longPress)

        // Order 2, a fresh guard: a hold is refused, then the footer is accepted at once.
        asked.clear()
        selected.clear()
        actions = newActions()
        frames()
        refuse = true
        hold(words)
        assertEquals("the hold landed and the screen refused it", listOf("r1"), asked)
        assertEquals(emptyList<String>(), selected)
        assertEquals("a refused hold has no pulse", 1, pulses.longPress)
        refuse = false
        tapSelect()
        assertEquals(listOf("r1", "r1"), asked)
        assertEquals("the footer is not suppressed by the refused hold", listOf("r1"), selected)
        assertEquals("the footer has no pulse", 1, pulses.longPress)
    }

    // ---- the screen's answer

    private fun dialogs() = rule.onAllNodes(isDialog()).fetchSemanticsNodes().size

    private fun inDialog(text: String) = rule.onAllNodes(hasText(text) and hasAnyAncestor(isDialog())).fetchSemanticsNodes().size

    @Test
    fun aCoveredChatAcceptsNoSelectAndSpendsNothing() {
        var covered = false
        val text = "Pick some of these words"
        rule.setContent {
            Themed { ChatScreen(state(listOf(reply("r1", text))), object : ChatActions {}, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY, coveredNow = { covered }) }
        }
        covered = true
        tapSelect()
        rule.waitForIdle()
        assertEquals("covered: the tap is dropped", 0, dialogs())
        covered = false
        tapSelect() // at once: the dropped tap spent no guard
        rule.waitForIdle()
        assertEquals("uncovered: one dialog", 1, dialogs())
        assertEquals(1, inDialog(text))
    }

    @Test
    fun theScreenRefusesAKeyTheDialogWouldNotShow() {
        val settled = state(listOf(reply("r1", "x")))
        val polling = LiveReply("A", "running", "", emptyList(), null, Connection.POLLING)
        // The owner's state now: a polling run, built without withLive, so its items are the plain list the footer's own check passes.
        val running = settled.copy(items = listOf(reply("r1", "x")), live = polling)
        var now = running
        rule.setContent {
            Themed { ChatScreen(settled, object : ChatActions {}, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY, currentState = { now }) }
        }
        rule.waitForIdle()
        tapSelect()
        rule.waitForIdle()
        assertEquals("the screen refuses while a run is live: no dialog", 0, dialogs())
        now = settled
        tapSelect() // at once: the refusal spent no guard
        rule.waitForIdle()
        assertEquals("settled: one dialog", 1, dialogs())
        assertEquals(1, inDialog("x"))
    }

    @Test
    fun theScreenSearchesOnlyTheStoredHeadOfAJoinedList() {
        val r1 = reply("r1", "x")
        val settled = state(listOf(r1))
        // The same message in the tail of a joined list (the live part) and not in its stored head: the dialog searches the
        // head only, so it could not show this key.
        val tailOnly = settled.copy(items = Joined(emptyList(), listOf(r1)))
        // A joined list equals the plain list of the same items, and an equal state would not recompose the screen: the title differs.
        val inHead = settled.copy(title = "Chat in the head")
        var shown by mutableStateOf(tailOnly)
        rule.setContent {
            Themed { ChatScreen(shown, object : ChatActions {}, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY) }
        }
        rule.waitForIdle()
        tapSelect()
        rule.waitForIdle()
        assertEquals("a key found only in the tail: refused, no dialog", 0, dialogs())
        shown = inHead // the stored head holds it now
        rule.waitForIdle()
        tapSelect() // at once: the refusal spent no guard
        rule.waitForIdle()
        assertEquals("in the stored head: one dialog", 1, dialogs())
        assertEquals(1, inDialog("x"))
    }

    @Test
    fun anOpenSelectRefusesAnotherRequestAndSpendsNothing() {
        val first = "First reply words"
        val second = "Second reply words"
        rule.setContent {
            Themed { ChatScreen(state(listOf(reply("r1", first), reply("r2", second))), object : ChatActions {}, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY) }
        }
        rule.waitForIdle()
        val buttons = rule.onAllNodesWithContentDescription("Select text")
        assertEquals("a Select button under each reply", 2, buttons.fetchSemanticsNodes().size)
        fun shown() = listOf(first, second).filter { inDialog(it) == 1 }

        buttons[0].performClick()
        rule.waitForIdle()
        val open = shown().single()
        val other = listOf(first, second).single { it != open }
        buttons[1].performClick() // another message's Select, while this one is open
        rule.waitForIdle()
        assertEquals("a Select is open: the second request is refused, one dialog", 1, dialogs())
        assertEquals("and the page still shows the first message", listOf(open), shown())

        rule.onNodeWithContentDescription("Back").performClick()
        rule.waitForIdle()
        assertEquals(0, dialogs())
        buttons[1].performClick() // at once: the refused request spent nothing for that message
        rule.waitForIdle()
        assertEquals("the other message opens at once", listOf(other), shown())

        rule.onNodeWithContentDescription("Back").performClick()
        rule.waitForIdle()
        buttons[1].performClick() // the control: that message's guard is spent now, so this tap is dropped
        rule.waitForIdle()
        assertEquals("a tap right after an accepted one is dropped: the guard window spans this whole sequence", 0, dialogs())
    }
}
