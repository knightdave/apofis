package pl.rycerz.apofis.ui.drawer

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.click
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import java.time.ZoneOffset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.apofis.api.ApprovalChoice
import pl.rycerz.apofis.api.PendingControl
import pl.rycerz.apofis.chat.AssistantReply
import pl.rycerz.apofis.chat.ChatItem
import pl.rycerz.apofis.chat.Question
import pl.rycerz.apofis.chat.UserMessage
import pl.rycerz.apofis.run.Connection
import pl.rycerz.apofis.run.LiveReply
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.ui.DrawerButton
import pl.rycerz.apofis.ui.FIXED_NOW
import pl.rycerz.apofis.ui.FIXED_TODAY
import pl.rycerz.apofis.ui.closingOnSelect
import pl.rycerz.apofis.ui.chat.ChatActions
import pl.rycerz.apofis.ui.chat.ChatScreen
import pl.rycerz.apofis.ui.chat.ChatUiState
import pl.rycerz.apofis.ui.chat.ComposerMode
import pl.rycerz.apofis.ui.chat.SEND_TAG
import pl.rycerz.apofis.ui.chat.LocalAnswerClock
import pl.rycerz.apofis.ui.chat.StatusLine
import pl.rycerz.apofis.ui.chat.withLive
import pl.rycerz.apofis.ui.theme.ApofisTheme
import pl.rycerz.apofis.ui.theme.Haptics
import pl.rycerz.apofis.ui.theme.LocalHaptics

/**
 * The push drawer driven by touch and Back on a manual clock stepped in whole frames. The window is 360 dp at 2x, so the
 * panel is 270 dp, 540 px. No blur is drawn (a blurred draw can blank later captures).
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class DrawerUiTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val panel = 540f
    private lateinit var state: PushDrawerState
    private lateinit var scope: CoroutineScope
    private var openings = 0
    private var selections = 0
    private var hides = 0
    private val list = LazyListState()

    private val haptics = object : Haptics {
        override fun light() = Unit
        override fun selection() {
            selections++
        }
    }

    private val items: List<ChatItem> = (1..30).flatMap {
        listOf(
            UserMessage("u$it", "Question $it", steered = false, timestamp = FIXED_NOW),
            AssistantReply("r$it", emptyList(), "Answer $it, long enough to wrap onto a second line of the chat screen.", FIXED_NOW),
        )
    }
    private val chat = ChatUiState("apofis-1", "Drawer", StatusLine.IDLE, items, ComposerMode.SEND, "Some typed text in the composer", "hermes.example")

    private fun withPending(pending: PendingControl): ChatUiState {
        val live = LiveReply("run_1", "running", "Checking.", emptyList(), pending, Connection.LIVE)
        return chat.copy(items = items.take(4), live = live).withLive { FIXED_NOW }
    }

    private val approval = PendingControl("approval", "ctl_1", 1, "rm -rf ~/old", null)

    private val approvals = ArrayList<ApprovalChoice>()
    private var sends = 0
    private val recording = object : ChatActions {
        override fun onSendClick(steerRun: String?, asked: Question?): Boolean {
            sends++
            return false
        }

        override fun onApproval(runId: String, requestId: String, executionGeneration: Long, choice: ApprovalChoice) {
            approvals += choice
        }
    }
    private var shownChat by mutableStateOf(chat)

    private val rows = listOf(
        DrawerRow.Header(GroupLabel.Today),
        DrawerRow.Chat("apofis-1", "Largest files", selected = true, running = false, needsInput = false),
        DrawerRow.Chat("apofis-2", "Garden beds", selected = false, running = false, needsInput = false),
    )

    private fun drawerOf(rows: List<DrawerRow>, actions: DrawerActions = object : DrawerActions {}, onSettings: () -> Unit = {}): @Composable () -> Unit = {
        DrawerContent(rows, "", false, hasArchived = false, actions = actions, onQuery = {}, onNewChat = {}, onArchived = {}, onSettings = onSettings)
    }

    /** The chat as the app wires it: the drag area, and `covered` from the drawer not being fully closed. */
    private val chatContent: @Composable (Modifier) -> Unit = { drag ->
        ChatScreen(
            shownChat, recording, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY, listState = list, dragArea = drag,
            covered = state.covered,
            navigationIcon = { DrawerButton { scope.launch { state.open() } } },
        )
    }

    private fun show(
        initial: PushDrawerValue = PushDrawerValue.Closed,
        fontScale: Float = 1f,
        drawer: @Composable () -> Unit = drawerOf(rows),
        content: @Composable (Modifier) -> Unit = chatContent,
    ) {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            val density = LocalDensity.current
            ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = false, blur = false) {
                CompositionLocalProvider(
                    LocalHaptics provides haptics,
                    LocalDensity provides Density(density.density, fontScale),
                    LocalAnswerClock provides { rule.mainClock.currentTime },
                    LocalSoftwareKeyboardController provides keyboard,
                ) {
                    state = rememberPushDrawerState(initial)
                    scope = rememberCoroutineScope()
                    PushDrawer(state, drawer, onOpening = { openings++ }, content = content)
                }
            }
        }
        frames(2)
    }

    private val keyboard = object : SoftwareKeyboardController {
        override fun show() = Unit
        override fun hide() {
            hides++
        }
    }

    /** [n] whole frames; test-thread state writes are announced first, as the manual clock does not. */
    private fun frames(n: Int = 1) = repeat(n) {
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeByFrame()
    }

    /** Longer than a settle (250 ms) plus the frame the settle rule waits. */
    private fun settled() = frames(30)

    /** Down at [from] (default the middle), [moves] moves of [dx] px in all, each a 16 ms event; held unless [release]. */
    private fun drag(dx: Float, moves: Int, node: SemanticsNodeInteraction = rule.onRoot(), from: (TouchInjectionScope.() -> Offset)? = null, release: Boolean = true) {
        node.performTouchInput {
            down(from?.invoke(this) ?: center)
            repeat(moves) { moveBy(Offset(dx / moves, 0f)) }
            if (release) up()
        }
    }

    private fun up(node: SemanticsNodeInteraction = rule.onRoot()) = node.performTouchInput { up() }

    private fun code(): (TouchInjectionScope.() -> Offset) = { Offset(width - 40f, centerY) }

    private fun runCode(block: suspend () -> Unit) = rule.runOnIdle { scope.launch { block() } }

    private fun assertClosed() {
        assertFalse(state.isOpen)
        assertEquals(0f, state.fraction)
    }

    private fun assertOpen() {
        assertTrue(state.isOpen)
        assertEquals(1f, state.fraction)
    }

    @Test
    fun theDrawerFollowsDragsAndFlings() {
        show()
        drag(0.3f * panel, 40) // slow, under half: snaps back
        settled()
        assertClosed()
        assertEquals(0, openings)
        val before = selections
        drag(0.6f * panel, 40) // slow, past half
        settled()
        assertOpen()
        drag(-0.2f * panel, 4, rule.onNodeWithTag("drawer.scrim"), from = code()) // a fling closes
        settled()
        assertClosed()
        drag(0.2f * panel, 4) // and a fling opens
        settled()
        assertOpen()
        assertEquals("the list is refreshed once per opening", 2, openings)
        assertEquals("one haptic at each end reached", 3, selections - before)
    }

    private val longLine = "val answer = listOf(" + (1..40).joinToString { "\"item$it\"" } + ")"
    private val wideTable = "| Name of the column | Second column here | Third column of it | Fourth column wide |\n|---|---|---|---|\n" +
        "| a fairly long cell | another long cell | yet another cell | the last long cell |"

    private fun replyWith(text: String) = chat.copy(items = items.take(2) + AssistantReply("md", emptyList(), text, FIXED_NOW))

    /** A swipe 35 degrees off horizontal, 10 moves held, starting at [from] on [node]; asserts the drawer per frame. */
    private fun diagonal(node: SemanticsNodeInteraction, toward: Float = 1f, stays: Boolean) {
        node.performTouchInput {
            down(center)
            repeat(10) { moveBy(Offset(toward * 17f, 11.9f)) }
        }
        repeat(3) {
            frames()
            if (stays) assertEquals("the drawer moved", if (state.isOpen) 1f else 0f, state.fraction)
        }
        if (!stays) assertTrue("the drawer did not move", state.fraction > 0f)
        up()
        settled()
    }

    /** Ownership is decided at the down: a 35 degree swipe on a scrolling code block, a scrolling table or the search field never moves the drawer. */
    @Test
    fun diagonalSwipesOnSidewaysOwnersLeaveTheDrawer() {
        shownChat = replyWith("Code:\n\n```\n$longLine\n```\n\n$wideTable")
        show()
        diagonal(rule.onNodeWithText(longLine, substring = true), stays = true)
        diagonal(rule.onNodeWithText("a fairly long cell"), stays = true)
        assertClosed()
        runCode { state.open() }
        settled()
        diagonal(rule.onNodeWithContentDescription("Search chats"), toward = -1f, stays = true)
        assertOpen()
    }

    /** The same diagonal swipe on plain transcript text moves the drawer. */
    @Test
    fun diagonalSwipeOnPlainTextMovesTheDrawer() {
        show()
        diagonal(rule.onNodeWithText("Answer 29, long enough to wrap onto a second line of the chat screen."), stays = false)
    }

    /**
     * A table that fits (two short columns, at 2.625x where each cell and the divider round on their own) is no
     * sideways scroller: a swipe that starts on it moves the drawer.
     */
    @Test
    @Config(qualifiers = "w411dp-h860dp-420dpi")
    fun fittedTableLetsTheDrawerMove() {
        shownChat = replyWith("| abcde | fghij |\n|---|---|\n| klmno | pqrst |")
        show()
        drag(0.6f * state.width, 40, rule.onNodeWithText("klmno"), release = false)
        frames()
        assertTrue("the fitted table kept the swipe", state.fraction > 0.2f)
        up()
        settled()
        assertOpen()
    }

    @Test
    fun verticalScrollIsNotStolen() {
        show()
        rule.onRoot().performTouchInput {
            down(center)
            repeat(20) { moveBy(Offset(2f, 20f)) } // dx 20 dp, dy 200 dp
        }
        frames()
        assertEquals(0f, state.fraction)
        assertTrue("the list did not scroll", list.canScrollBackward)
        up()
        settled()
        assertClosed()
    }

    @Test
    fun composerDoesNotOpenDrawer() {
        show()
        val field = rule.onNodeWithTag("composer.field")
        drag(0.6f * panel, 40, field, release = false)
        frames()
        assertEquals(0f, state.fraction)
        up(field)
        settled()
        assertClosed()
        field.performTouchInput {
            down(center)
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100) // a text selection
            repeat(20) { moveBy(Offset(10f, 0f)) }
        }
        frames()
        assertEquals(0f, state.fraction)
        up(field)
        settled()
        assertClosed()
    }

    /** A drag whose node disappears mid-drag (the row re-keyed, the chat replaced) still ends at an end. */
    @Test
    fun dragWhoseNodeDisappearsStillSettles() {
        var shown by mutableStateOf(true)
        show(drawer = drawerOf(emptyList())) { drag -> if (shown) Box(Modifier.fillMaxSize().then(drag)) }
        drag(0.3f * panel, 20, release = false)
        frames()
        assertTrue(state.fraction > 0.2f)
        shown = false
        frames(3)
        up()
        settled()
        assertClosed()
    }

    /** Open, the drawer's scrim takes the chat's touches: a tap where Send was closes the drawer and sends nothing. */
    @Test
    fun aTapWhereSendWasSendsNothingUnderTheDrawer() {
        show()
        val send = rule.onNodeWithTag(SEND_TAG, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.center
        runCode { state.open() }
        settled()
        rule.onRoot().performTouchInput { click(Offset(width - 40f, send.y)) } // Send is pushed off this edge
        settled()
        assertEquals(0, sends)
        assertClosed()
        frames(40)
        rule.onNodeWithTag(SEND_TAG, useUnmergedTree = true).performClick()
        frames()
        assertEquals(1, sends)
    }

    /** A one-finger drag that starts on a button moves the drawer and presses nothing. */
    @Test
    fun aDragThatStartsOnAButtonActsNot() {
        shownChat = withPending(approval)
        show()
        frames(40)
        drag(0.6f * panel, 30, rule.onNodeWithText("Allow once"))
        settled()
        assertOpen()
        assertTrue("$approvals", approvals.isEmpty())
    }

    /** Back belongs to the open drawer: the grown editor under it stays grown. */
    @Test
    fun backUnderTheOpenDrawerDoesNotReachTheChat() {
        shownChat = chat.copy(draft = (1..5).joinToString("\n") { "Line $it" })
        show()
        rule.onNodeWithContentDescription("Expand the editor").performClick()
        frames(30)
        runCode { state.open() }
        settled()
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        settled()
        assertClosed()
        rule.onNodeWithContentDescription("Collapse the editor").assertExists()
    }

    @Test
    fun scrimBackAndTalkBackDismissClose() {
        show(PushDrawerValue.Open)
        rule.onNodeWithTag("drawer.scrim").performTouchInput { click(Offset(width - 40f, centerY)) }
        settled()
        assertClosed()
        runCode { state.open() }
        settled()
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        settled()
        assertClosed()
        assertFalse(rule.activity.isFinishing)
        runCode { state.open() }
        settled()
        rule.onNodeWithTag("drawer.panel").performSemanticsAction(SemanticsActions.Dismiss)
        settled()
        assertClosed()
    }

    @Test
    fun openingHidesTheKeyboardAndATapFocusesTheSearch() {
        show()
        rule.onNodeWithTag("composer.field").performSemanticsAction(SemanticsActions.RequestFocus)
        frames(2)
        runCode { state.open() }
        settled()
        assertEquals(1, hides)
        val search = rule.onNodeWithContentDescription("Search chats")
        search.assertIsNotFocused() // opening brings no keyboard up
        search.performTouchInput { click() }
        settled()
        search.assertIsFocused()
    }

    /** The rows as ChatRoute wires them; the side that is hidden is not there for TalkBack. */
    @Test
    fun aTapOpensARowAndClosesALongPressOffersItsActions() {
        val selected = ArrayList<String>()
        val longPressed = ArrayList<String>()
        val delegate = object : DrawerActions {
            override fun onSelect(key: String) {
                selected += key
            }
            override fun onLongPress(key: String) {
                longPressed += key
            }
        }
        val untitled = DrawerRow.Chat("apofis-3", "", selected = false, running = false, needsInput = false)
        show(drawer = { drawerOf(rows + untitled, closingOnSelect(delegate, state, scope) {})() })
        rule.onNodeWithText("Garden beds").assertDoesNotExist()
        runCode { state.open() }
        settled()
        rule.onNodeWithTag("composer.field").assertDoesNotExist()
        rule.onAllNodesWithText("New chat").assertCountEquals(2) // the entry and the untitled row
        val row = rule.onNodeWithText("Garden beds")
        assertEquals(listOf("Rename", "Pin", "Archive", "Delete"), row.fetchSemanticsNode().config[SemanticsActions.CustomActions].map { it.label })
        row.performTouchInput { longClick() }
        settled()
        assertEquals(listOf("apofis-2"), longPressed)
        assertOpen()
        row.performClick()
        settled()
        assertEquals(listOf("apofis-2"), selected)
        assertClosed()
    }

    @Test
    fun theDrawersOwnEntriesOpenTheirPlaces() {
        val opened = ArrayList<String>()
        rule.setContent {
            ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
                DrawerContent(rows, "", false, hasArchived = true, actions = object : DrawerActions {}, onQuery = {}, onNewChat = { opened += "new" }, onArchived = { opened += "archived" }, onSettings = { opened += "settings" })
            }
        }
        for (label in listOf("Settings", "Archived", "New chat")) rule.onNodeWithText(label).performClick()
        assertEquals(listOf("settings", "archived", "new"), opened)
    }

    /** Insets as the system would dispatch them, in px. */
    private fun insets(top: Int = 0, bottom: Int = 0, cutoutLeft: Int = 0, cutoutRight: Int = 0, ime: Int = 0) {
        rule.runOnUiThread {
            WindowCompat.setDecorFitsSystemWindows(rule.activity.window, false)
            val i = WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, top, 0, 0))
                .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, bottom))
                .setInsets(WindowInsetsCompat.Type.displayCutout(), Insets.of(cutoutLeft, 0, cutoutRight, 0))
                .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, ime)).setVisible(WindowInsetsCompat.Type.ime(), ime > 0)
                .build()
            ViewCompat.dispatchApplyWindowInsets(rule.activity.window.decorView, i)
        }
        frames(2)
    }

    @Test
    fun thePanelStaysClearOfTheSystemBars() {
        show(PushDrawerValue.Open)
        insets(top = 60, bottom = 80, cutoutLeft = 50)
        assertTrue(rule.onNodeWithContentDescription("Search chats").getBoundsInRoot().top >= 30.dp)
        assertTrue(rule.onNodeWithText("Settings").getBoundsInRoot().bottom <= 760.dp - 40.dp)
        assertTrue(rule.onNodeWithText("New chat").getBoundsInRoot().left >= 25.dp)
    }

    /** With the keyboard up and large text the fixed header and footer leave no row: the panel scrolls as one. */
    @Test
    fun shortWindowKeepsResultsAndSettingsReachable() {
        val selected = ArrayList<String>()
        var settings = 0
        rule.runOnUiThread { WindowCompat.setDecorFitsSystemWindows(rule.activity.window, false) } // before composing, so insets arrive
        val many = listOf(DrawerRow.Header(GroupLabel.Today)) + (1..12).map { DrawerRow.Chat("apofis-$it", "Chat number $it", selected = false, running = false, needsInput = false) }
        show(
            PushDrawerValue.Open,
            fontScale = 2f,
            drawer = drawerOf(
                many,
                object : DrawerActions {
                    override fun onSelect(key: String) {
                        selected += key
                    }
                },
                onSettings = { settings++ },
            ),
        )
        insets(ime = 1220) // 610 dp of the 760 dp window: 150 dp left, less than the large header and footer need
        frames(3)
        rule.mainClock.autoAdvance = true // a scroll animates
        for (text in listOf("Chat number 9", "Settings")) rule.onNodeWithText(text).performScrollTo().assertIsDisplayed().performClick()
        assertEquals(listOf("apofis-9"), selected)
        assertEquals(1, settings)
    }

    // ---- rows that arrive above the others ----

    /** Forty own chats of last week, more than three times what the panel shows at once. */
    private val older = listOf(DrawerRow.Header(GroupLabel.LastWeek)) + (1..40).map { DrawerRow.Chat("apofis-$it", "Chat number $it", selected = false, running = false, needsInput = false) }
    private var listed by mutableStateOf<List<DrawerRow>>(older)

    /** Today's first chat arrives, with its header, above every row. */
    private fun todayArrives() {
        listed = listOf(DrawerRow.Header(GroupLabel.Today), DrawerRow.Chat("apofis-new", "Chat of today", selected = false, running = false, needsInput = false)) + older
        frames(3)
    }

    /** Whether the panel shows [text]; the chat behind it has a "Today" of its own. */
    private fun inPanel(text: String) = rule.onNode(hasText(text) and hasAnyAncestor(hasTestTag("drawer.panel"))).isDisplayed()

    @Test
    fun rowsThatArriveAreShownAtTheTopAndDoNotMoveAScrolledList() {
        show(PushDrawerValue.Open, drawer = { drawerOf(listed)() })
        todayArrives()
        assertTrue("the new rows are out of view above the top", inPanel("Today") && inPanel("Chat of today"))
        listed = older
        frames(3)
        rule.onNode(hasScrollToIndexAction() and hasAnyAncestor(hasTestTag("drawer.panel"))).performScrollToIndex(20)
        frames(2)
        todayArrives()
        assertTrue("a scrolled list was moved", inPanel("Chat number 20") && !inPanel("Chat of today"))
    }
}
