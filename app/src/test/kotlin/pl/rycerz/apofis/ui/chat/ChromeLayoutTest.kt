package pl.rycerz.apofis.ui.chat

import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.apofis.chat.DraftImage
import pl.rycerz.apofis.chat.Question
import pl.rycerz.apofis.api.PendingControl
import pl.rycerz.apofis.chat.AssistantReply
import pl.rycerz.apofis.chat.ChatItem
import pl.rycerz.apofis.chat.ComposeError
import pl.rycerz.apofis.chat.SendState
import pl.rycerz.apofis.chat.ToolStep
import pl.rycerz.apofis.chat.UnsentText
import pl.rycerz.apofis.chat.UserMessage
import pl.rycerz.apofis.run.Connection
import pl.rycerz.apofis.run.LiveReply
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.ui.DrawerButton
import pl.rycerz.apofis.ui.FIXED_NOW
import pl.rycerz.apofis.ui.FIXED_TODAY
import pl.rycerz.apofis.ui.NewChatButton
import pl.rycerz.apofis.ui.theme.ApofisTheme

/** The top bar and the message field against the window: they cover nothing the user needs, with insets and keyboard. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class ChromeLayoutTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @Before
    fun edgeToEdge() = rule.runOnUiThread { WindowCompat.setDecorFitsSystemWindows(rule.activity.window, false) }

    /** Window insets in px, as the system would dispatch them. */
    private fun insets(ime: Int = 0, left: Int = 0, right: Int = 0, top: Int = 0) {
        rule.runOnUiThread {
            val i = WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, ime)).setVisible(WindowInsetsCompat.Type.ime(), ime > 0)
                .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(left, 0, 0, 0))
                .setInsets(WindowInsetsCompat.Type.displayCutout(), Insets.of(0, 0, right, 0))
                .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, top, 0, 0))
                .build()
            ViewCompat.dispatchApplyWindowInsets(rule.activity.window.decorView, i)
        }
        rule.waitForIdle()
    }

    private lateinit var list: LazyListState
    private val retried = ArrayList<String>()
    private var retryLoads = 0
    private var sendClicks = 0
    private var drawerTaps = 0
    private var shown by mutableStateOf<ChatUiState?>(null) // the state on screen; set again to change it

    private fun show(state: ChatUiState, fontScale: Float = 1f) {
        shown = state
        val actions = object : ChatActions {
            override fun onRetry(idempotencyKey: String) {
                retried += idempotencyKey
            }

            override fun onSendClick(steerRun: String?, asked: Question?): Boolean {
                sendClicks++
                return true
            }

            override fun onPutBack() { // as the holder does: the unsent text back in the field
                val s = shown!!
                shown = s.copy(draft = s.unsent!!.text, unsent = null, composer = ComposerMode.SEND)
            }
        }
        val newChat: @Composable RowScope.() -> Unit = { NewChatButton {} } // the route's own buttons
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
                    list = rememberLazyListState()
                    ChatScreen(
                        shown!!, actions, onOpenConnection = {}, onRetryLoad = { retryLoads++ },
                        navigationIcon = { DrawerButton { drawerTaps++ } }, appBarActions = newChat,
                        zone = ZoneOffset.UTC, today = FIXED_TODAY, listState = list,
                    )
                }
            }
        }
        rule.waitForIdle()
    }

    private fun chat(items: List<ChatItem>, status: StatusLine = StatusLine.IDLE, live: LiveReply? = null, title: String = "Largest files") =
        ChatUiState("apofis-1", title, status, items, if (live != null) ComposerMode.STOP else ComposerMode.SEND_DISABLED, "", "hermes.example", live).withLive { FIXED_NOW }

    private fun withDraft(state: ChatUiState, lines: Int) = state.copy(composer = ComposerMode.SEND, draft = (1..lines).joinToString("\n") { "Draft line $it" })

    private val failed: List<ChatItem> = (1..30).flatMap {
        listOf(
            UserMessage("u$it", "Message $it", false, FIXED_NOW, SendState.FAILED, "k$it", error = "unconfirmed", attempted = true),
            AssistantReply("r$it", emptyList(), "Answer $it.", FIXED_NOW),
        )
    }

    private fun bounds(m: SemanticsMatcher): Rect = rule.onNode(m, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

    /** A node's full layout rectangle in the root, not clipped by its parents. */
    private fun SemanticsNode.unclipped(): Rect {
        val p = layoutInfo.coordinates.positionInRoot()
        return Rect(p.x, p.y, p.x + size.width, p.y + size.height)
    }

    private fun barBottom() = bounds(hasTestTag("chat.topbar.row")).bottom

    private fun bottomAreaTop() = bounds(hasTestTag("chat.bottom")).top

    private fun px(dp: Int) = with(rule.density) { dp.dp.toPx() }

    private fun tap(r: Rect) {
        rule.onRoot().performTouchInput { click(r.center) }
        rule.waitForIdle()
    }

    /** The texts of the accessibility tree that are visible to the user (TalkBack skips the rest). */
    private fun accessibilityTexts(): List<String> {
        val manager = rule.activity.getSystemService(AccessibilityManager::class.java)
        shadowOf(manager).setEnabled(true)
        shadowOf(manager).setTouchExplorationEnabled(true)
        rule.waitForIdle()
        val content = rule.activity.findViewById<ViewGroup>(android.R.id.content)
        val provider = (content.getChildAt(0) as ViewGroup).getChildAt(0).accessibilityNodeProvider
        val childId = AccessibilityNodeInfo::class.java.getDeclaredMethod("getChildId", Int::class.java).apply { isAccessible = true }
        val out = ArrayList<String>()
        fun walk(id: Int) {
            val n = provider.createAccessibilityNodeInfo(id) ?: return
            if (n.isVisibleToUser) (n.text ?: n.contentDescription)?.let { out += it.toString() }
            for (i in 0 until n.childCount) walk(((childId.invoke(n, i) as Long) shr 32).toInt())
        }
        walk(View.NO_ID)
        return out
    }

    private fun scrollUntil(found: () -> Boolean) {
        for (index in 0..40) for (offset in 0..400 step 20) {
            rule.runOnUiThread { runBlocking { list.scrollToItem(index, offset) } }
            rule.waitForIdle()
            if (found()) return
        }
        error("nothing fits")
    }

    private fun nodes(m: SemanticsMatcher) = rule.onAllNodes(m, useUnmergedTree = true).fetchSemanticsNodes()

    private fun retries() = nodes(hasText("Retry"))

    private fun answers() = nodes(hasText("Answer ", substring = true))

    private fun SemanticsNode.text() = config[SemanticsProperties.Text].joinToString()

    /** The idempotency key of the user row holding [node]. */
    private fun keyOf(node: SemanticsNode): String = generateSequence(node) { it.parent }
        .firstNotNullOf { n -> n.config.getOrNull(SemanticsProperties.TestTag)?.takeIf { it.startsWith("user:") } }.let { "k" + it.removePrefix("user:u") }

    @Test
    fun whatTheBarAndTheComposerCoverTakesNoTapsAndNoFocus() {
        show(chat(failed))
        val height = rule.onRoot().fetchSemanticsNode().size.height
        val underBar: (Rect) -> Boolean = { it.top >= 0f && it.bottom <= barBottom() }
        val underComposer: (Rect) -> Boolean = { it.top >= bottomAreaTop() && it.bottom <= height }
        val visible: (Rect) -> Boolean = { it.top > barBottom() + px(24) && it.bottom < bottomAreaTop() }
        for (covered in listOf(underBar, underComposer)) {
            scrollUntil { retries().any { covered(it.unclipped()) } }
            val hidden = retries().first { covered(it.unclipped()) }
            tap(hidden.unclipped())
            assertFalse("the tap went through", keyOf(hidden) in retried)
            scrollUntil { answers().any { covered(it.unclipped()) } }
            val hiddenText = answers().first { covered(it.unclipped()) }.text()
            val shownText = answers().first { visible(it.unclipped()) }.text()
            val texts = accessibilityTexts()
            assertFalse("hidden '$hiddenText' is read", hiddenText in texts)
            assertTrue("visible '$shownText' is not read", shownText in texts)
        }
        val exposed = retries().first { visible(it.unclipped()) }
        val key = keyOf(exposed)
        tap(exposed.unclipped())
        assertEquals(listOf(key), retried)
    }

    @Test
    fun theLastTextRestsAboveTheComposer() {
        val items = listOf(UserMessage("u1", "Where?", false, FIXED_NOW), AssistantReply("r2", emptyList(), "Use du.\n\nYour Downloads folder is 4 GB.", FIXED_NOW))
        show(chat(items))
        for (lines in listOf(1, 12)) {
            shown = withDraft(chat(items), lines)
            rule.waitForIdle()
            for (ime in listOf(600, 0)) {
                insets(ime = ime)
                val text = bounds(hasText("4 GB", substring = true))
                assertTrue("$lines lines, keyboard $ime: $text under ${bottomAreaTop()}", text.bottom <= bottomAreaTop())
            }
        }
    }

    @Test
    fun approvalButtonsStayAboveTheComposer() {
        val live = LiveReply("run_1", "running", "", listOf(ToolStep("c1", "terminal", "ls", "ok", false, error = false, running = false)), PendingControl("approval", "ctl_1", 2, "rm -rf ~/old", null), Connection.LIVE)
        show(withDraft(chat(listOf(UserMessage("u1", "Clean up", false, FIXED_NOW, runId = "run_1")), StatusLine.WORKING, live), 5).copy(composer = ComposerMode.STEER))
        rule.mainClock.advanceTimeBy(2000)
        val allow = bounds(hasText("Allow once"))
        assertTrue("$allow under the composer ${bottomAreaTop()}", allow.bottom <= bottomAreaTop())
    }

    /** 360 dp landscape at font scale 2.0: with the keyboard the window is low, so the bar goes. */
    @Test
    @Config(qualifiers = "w760dp-h360dp-land-xhdpi")
    fun landscapeWithTheKeyboardHidesTheBarAndKeepsTheComposer() {
        show(withDraft(chat(failed), 1), fontScale = 2f)
        insets(top = 48, ime = 480)
        assertFalse("Open chat list" in accessibilityTexts())
        assertTrue(nodes(hasTestTag("chat.topbar")).isEmpty())
        val send = bounds(hasTestTag("composer.send"))
        val keyboardTop = rule.onRoot().fetchSemanticsNode().size.height - 480
        assertTrue("a whole Send above the keyboard: $send", send.top >= 48f && send.height >= px(48) - 0.5f && send.bottom <= keyboardTop + 0.5f)
        tap(send)
        assertEquals(1, sendClicks)
        val field = bounds(hasTestTag("composer.field"))
        assertTrue("a line of text above the keyboard: $field", field.height >= px(48) - 0.5f && field.bottom <= keyboardTop + 0.5f)
        shown = shown!!.copy(unsent = UnsentText(7, "Which of these can I safely delete?", ComposeError.NOT_STORED))
        rule.waitForIdle()
        rule.onNode(hasText("Put back") and hasClickAction()).performScrollTo().performClick() // the notes scroll to it
        rule.waitForIdle()
        assertEquals("Which of these can I safely delete?", shown!!.draft)
        insets(top = 48)
        tap(bounds(hasContentDescription("Open chat list")))
        assertEquals(1, drawerTaps)
    }

    @Test
    @Config(qualifiers = "w760dp-h360dp-land-xhdpi")
    fun withoutABarNoTextRunsThroughTheStatusIcons() {
        show(chat(listOf(AssistantReply("r1", emptyList(), "word ".repeat(600), FIXED_NOW)))) // lines without a gap
        insets(top = 48, ime = 400)
        val screen = rule.onRoot().captureToImage().toPixelMap()
        val colours = { rows: IntRange -> (0 until screen.width).flatMap { x -> rows.map { y -> screen[x, y] } }.toSet().size }
        assertTrue("text right below", colours(48..96) > 1)
        assertEquals(1, colours(0..47))
    }

    /** A 220 dp window after a failed send: no title bar, and the notice keeps its row, whose Put back returns the text. */
    @Test
    @Config(qualifiers = "w360dp-h220dp-xhdpi")
    fun aShortWindowKeepsTheUnsentRow() {
        val unsent = UnsentText(7, "Which of these can I safely delete?", ComposeError.NOT_STORED)
        show(chat(failed).copy(unsent = unsent))
        insets(top = 48)
        val putBack = rule.onNode(hasText("Put back") and hasClickAction()).fetchSemanticsNode().boundsInRoot
        assertTrue(nodes(hasTestTag("chat.topbar")).isEmpty())
        assertTrue(
            "$putBack between the status bar and the field",
            putBack.top >= 48f - 0.5f && putBack.height >= px(40) - 0.5f && putBack.bottom <= bounds(hasTestTag("composer.field")).top + 0.5f,
        )
        tap(putBack)
        assertEquals(unsent.text, rule.onNode(hasTestTag("composer.field")).fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
    }

    /** The first frame with the keyboard can draw before anything is recomposed: the composer keeps its room in it too. */
    @Test
    fun theKeyboardArrivingOverATallNoticeLeavesTheComposer() {
        show(chat(failed).copy(unsent = UnsentText(7, "Which of these can I safely delete?", ComposeError.NOT_STORED)), fontScale = 2f)
        insets(top = 48)
        insets(top = 48, ime = 1280) // a 96 dp band, less than the notice alone is tall
        val send = bounds(hasTestTag("composer.send"))
        val keyboardTop = rule.onRoot().fetchSemanticsNode().size.height - 1280
        assertTrue("a whole Send above the keyboard: $send", send.height >= px(48) - 0.5f && send.bottom <= keyboardTop + 0.5f)
    }

    /** On its side the keyboard can take the whole window: with no room at all nothing may fail, and everything is back after. */
    @Test
    @Config(qualifiers = "w760dp-h360dp-land-xhdpi")
    fun aKeyboardOverTheWholeWindowIsSurvived() {
        show(withDraft(chat(failed), 1))
        insets(ime = 720)
        insets()
        assertTrue(bounds(hasTestTag("composer.send")).height >= px(48) - 0.5f)
    }

    /** As the keyboard takes the window: a photo is there whole (its Remove has 48 dp) or not at all, and Expand never lies over Send. */
    @Test
    fun aPhotoIsWholeOrAbsentAndExpandNeverCoversSend() {
        show(withDraft(chat(failed), 3).copy(images = listOf(DraftImage(1, null, failed = true))))
        val seen = HashSet<Boolean>()
        for (ime in 0..1360 step 40) {
            insets(ime = ime)
            fun placed(m: SemanticsMatcher) = nodes(m).filter { it.layoutInfo.isPlaced }.map { it.unclipped() }
            val field = placed(hasTestTag("composer.field")).single()
            val photo = placed(hasContentDescription("Remove image"))
            seen += photo.isNotEmpty()
            assertTrue("$ime photo $photo field $field", photo.all { it.height >= px(48) - 0.5f && it.top >= -0.5f && it.bottom <= field.top + 0.5f })
            val send = placed(hasTestTag("composer.send")).single()
            assertTrue("$ime expand", placed(hasContentDescription("Expand the editor")).all { it.bottom <= send.top + 0.5f })
        }
        assertEquals("both seen", setOf(true, false), seen)
    }

    @Test
    fun theExpandedEditorStaysBelowTheBarAndAboveTheKeyboard() {
        show(withDraft(chat(failed), 3))
        rule.onNode(hasContentDescription("Expand the editor")).performClick()
        for (ime in listOf(0, 600)) {
            insets(ime = ime)
            val field = bounds(hasTestTag("composer.field"))
            assertTrue("$field", field.top >= barBottom() && field.bottom <= rule.onRoot().fetchSemanticsNode().size.height - ime)
        }
    }

    @Test
    fun headerGrowsWithLargeText() {
        show(chat(failed, title = "Files"), fontScale = 2f)
        fun clipped(m: SemanticsMatcher): Boolean {
            val results = ArrayList<TextLayoutResult>()
            rule.onNode(m, useUnmergedTree = true).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!(results)
            return results.single().didOverflowHeight
        }
        assertFalse(clipped(hasTestTag("chat.title")))
        assertFalse(clipped(hasText("hermes.example")))
        assertTrue(bounds(hasTestTag("chat.title")).bottom <= bounds(hasText("hermes.example")).top + 1f)
        assertTrue(bounds(hasText("hermes.example")).bottom <= barBottom() + 1f)
    }

    @Test
    @Config(qualifiers = "w760dp-h360dp-land-xhdpi")
    fun barAndRowsStayInsideTheSideInsets() {
        show(chat(failed))
        insets(left = 96, right = 40)
        val width = rule.onRoot().fetchSemanticsNode().size.width
        val rows = nodes(SemanticsMatcher("a row") { it.config.getOrNull(SemanticsProperties.TestTag)?.let { t -> t.startsWith("user:") || t.startsWith("reply:") } == true })
        for (r in rows.map { it.unclipped() } + bounds(hasContentDescription("Open chat list")) + bounds(hasContentDescription("New chat"))) {
            assertTrue("$r inside the insets", r.left >= 95f && r.right <= width - 39f)
        }
    }

    @Test
    @Config(qualifiers = "w360dp-h400dp-xhdpi")
    fun loadFailureRetryIsReachableWithTheKeyboard() {
        show(ChatUiState("", "", StatusLine.LOAD_FAILED, emptyList(), ComposerMode.SEND_DISABLED, ""))
        insets(ime = 320)
        val retry = hasText("Try again") and hasClickAction()
        rule.onNode(retry).performScrollTo()
        rule.waitForIdle()
        val r = rule.onNode(retry).fetchSemanticsNode().boundsInRoot
        assertTrue("$r between the bar and the composer", r.top >= barBottom() && r.bottom <= bottomAreaTop())
        tap(r)
        assertEquals(1, retryLoads)
    }
}
