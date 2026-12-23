package pl.rycerz.apofis.ui.chat

import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import androidx.activity.ComponentActivity
import android.view.View
import android.view.inputmethod.InputConnection
import androidx.compose.foundation.layout.height
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import java.time.ZoneOffset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.ui.FIXED_TODAY
import pl.rycerz.apofis.ui.theme.ApofisTheme
import pl.rycerz.apofis.chat.Composer as DraftHolder
import androidx.compose.ui.test.KeyInjectionScope

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class ComposerViewTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private var draft by mutableStateOf("")
    private var mode by mutableStateOf(ComposerMode.SEND)
    private var busy by mutableStateOf(false)
    private var enter by mutableStateOf(false)
    private var expanded by mutableStateOf(false)
    private var subject by mutableStateOf<Any?>("run-A") // what the primary acts on: the run, or the chat for Send
    private var accept = true // what the test's holder answers
    private var sends = 0 // send attempts
    private var stops = 0
    private var now = 0L
    private val edits = ArrayList<String>()
    private var onSendHook: () -> Boolean = {
        sends++
        accept
    }

    private fun show(fontScale: Float = 1f) {
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                        Composer(
                            draft, mode,
                            onDraftChange = { _, it ->
                                edits += it
                                draft = it
                            },
                            onSend = { onSendHook() },
                            onStop = { stops++ },
                            busy = busy, enterToSend = enter, expanded = expanded, onExpandedChange = { expanded = it }, subject = subject,
                            clock = { ++now }, // a manual clock: every reading is one tick later
                        )
                    }
                }
            }
        }
        rule.waitForIdle()
    }

    private fun field() = rule.onNodeWithTag(FIELD_TAG)
    private fun shownText() = field().fetchSemanticsNode().config[SemanticsProperties.EditableText].text
    private fun bounds(tag: String): Rect = rule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
    private fun described(desc: String): Rect = rule.onNodeWithContentDescription(desc).fetchSemanticsNode().boundsInRoot
    private fun px(dp: Float) = with(rule.density) { dp.dp.toPx() }

    private fun frames(n: Int) = repeat(n) {
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeByFrame()
    }

    private fun composeView(): View = (rule.activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup).getChildAt(0)

    /** The platform input connection of the focused field, as a keyboard sees it. */
    private fun connection(): InputConnection {
        lateinit var ic: InputConnection
        rule.runOnUiThread { ic = composeView().onCreateInputConnection(EditorInfo())!! }
        return ic
    }

    private fun focusAtEnd() {
        field().performClick()
        field().performTextInputSelection(TextRange(draft.length))
        rule.waitForIdle()
    }

    @Test
    fun labelsFollowMode() {
        draft = "hi"
        show()
        fun SemanticsNode.descs(): List<String> = config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() + children.flatMap { it.descs() }
        fun labels(tag: String) = rule.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().map { it.descs().single() }
        fun check(send: String?, sendEnabled: Boolean, stop: Boolean) {
            rule.waitForIdle()
            assertEquals(listOfNotNull(send), labels(SEND_TAG))
            assertEquals(if (stop) listOf("Stop") else emptyList(), labels(STOP_TAG))
            if (send != null) rule.onNodeWithTag(SEND_TAG).let { if (sendEnabled) it.assertIsEnabled() else it.assertIsNotEnabled() }
            if (stop) rule.onNodeWithTag(STOP_TAG).assertIsEnabled()
        }
        mode = ComposerMode.SEND_DISABLED; check("Send", sendEnabled = false, stop = false)
        mode = ComposerMode.SEND; check("Send", sendEnabled = true, stop = false)
        mode = ComposerMode.STEER; check("Send to the running reply", sendEnabled = true, stop = true)
        mode = ComposerMode.STOP; check(null, sendEnabled = false, stop = true)
        busy = true // Stop stays available while a send is stored
        mode = ComposerMode.STEER; check("Send to the running reply", sendEnabled = false, stop = true)
    }

    /** The filled button at the end: the primary control, whatever its action. */
    private fun primaryNode() = rule.onAllNodes(hasTestTag(SEND_TAG) or hasTestTag(STOP_TAG), useUnmergedTree = true).fetchSemanticsNodes().maxBy { it.boundsInRoot.right }

    @Test
    fun aPressHeldAcrossAChangeFiresNothing() {
        mode = ComposerMode.STOP
        show()
        val at = primaryNode().boundsInRoot.center
        rule.onRoot().performTouchInput { down(at) }
        mode = ComposerMode.STEER // dictation put text in while the finger is down
        draft = "dictated"
        rule.waitForIdle()
        rule.onRoot().performTouchInput { up() }
        rule.waitForIdle()
        assertEquals(0 to 0, sends to stops)
        rule.onRoot().performTouchInput { click(primaryNode().boundsInRoot.center) }
        rule.waitForIdle()
        assertEquals(1, sends)
        mode = ComposerMode.STOP // the same button, but another run started under the finger
        draft = ""
        rule.waitForIdle()
        rule.onRoot().performTouchInput { down(at) }
        subject = "run-B"
        rule.waitForIdle()
        rule.onRoot().performTouchInput { up() }
        rule.waitForIdle()
        assertEquals(0, stops)
    }

    /** Two presses in one frame, before the composer redraws: the holder takes the draft once. */
    @Test
    fun doublePressSendsOnce() {
        val scope = CoroutineScope(Job() + Dispatchers.Unconfined)
        val holder = DraftHolder(scope)
        holder.edit("k", "", "hello")
        var stores = 0
        onSendHook = { holder.send("k") { _, _ -> stores++; awaitCancellation() } != null }
        draft = "hello"
        enter = true
        show()
        focusAtEnd()
        rule.mainClock.autoAdvance = false
        rule.onNodeWithTag(SEND_TAG).performClick()
        rule.onNodeWithTag(SEND_TAG).performClick()
        field().performImeAction()
        field().performKeyInput { pressKey(Key.Enter) }
        frames(2)
        assertEquals(1, stores)
        scope.cancel()
    }

    @Test
    fun imeActionSendsOnlyWithEnterToSend() {
        draft = "hi"
        show()
        focusAtEnd()
        val off = connection()
        rule.runOnUiThread { off.performEditorAction(EditorInfo.IME_ACTION_SEND) }
        rule.waitForIdle()
        assertEquals(0, sends)
        enter = true
        rule.waitForIdle()
        assertEquals(ImeAction.Send, field().fetchSemanticsNode().config[SemanticsProperties.ImeAction])
        field().performImeAction()
        rule.waitForIdle()
        assertEquals(1, sends)
    }

    @Test
    fun hardwareEnter() {
        enter = true
        draft = "hi"
        show()
        focusAtEnd()
        fun press(input: KeyInjectionScope.() -> Unit) {
            field().performKeyInput(input)
            rule.waitForIdle()
        }
        press { pressKey(Key.Enter) }
        assertEquals(1, sends)
        assertEquals("Enter that sends inserts nothing", emptyList<String>(), edits)
        press { withKeyDown(Key.ShiftLeft) { pressKey(Key.Enter) } }
        assertEquals(1, sends)
        assertEquals("Shift+Enter inserts one line", listOf("hi\n"), edits)
        enter = false
        rule.waitForIdle()
        press { pressKey(Key.Enter) }
        assertEquals("off: Enter never sends", 1, sends)
        assertEquals("hi\n\n", draft)
    }

    @Test
    fun aSendBeingStoredKeepsTheKeyboardAndTakesNoEdit() {
        draft = "hi"
        show()
        focusAtEnd()
        busy = true
        rule.waitForIdle()
        val typing = connection() // a read-only field has none, and its keyboard closes
        rule.runOnUiThread { typing.commitText("x", 1) }
        rule.waitForIdle()
        assertEquals("hi", shownText())
        assertEquals(emptyList<String>(), edits)
    }

    /** Six or more lines show five; Expand makes the field tall; a refused send keeps it so, an accepted one collapses it. */
    @Test
    fun theEditorExpandsAndCollapsesOnASend() {
        draft = (1..10).joinToString("\n") { "line $it" }
        show()
        val five = px(5 * 19.5f + 28f)
        assertEquals(five, bounds(FIELD_TAG).height, 2f)
        rule.onNodeWithContentDescription("Expand the editor").performClick()
        rule.waitForIdle()
        assertTrue(bounds(FIELD_TAG).height > px(300f))
        accept = false
        rule.onNodeWithTag(SEND_TAG).performClick()
        rule.waitForIdle()
        assertTrue("a refused send collapsed the editor", expanded)
        accept = true
        rule.onNodeWithTag(SEND_TAG).performClick()
        rule.waitForIdle()
        assertFalse(expanded)
        assertEquals(five, bounds(FIELD_TAG).height, 2f)
        assertEquals("expanding writes nothing", emptyList<String>(), edits)
    }

    @Test
    @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun polishAtDoubleFontScaleIsNotClipped() {
        draft = "Zażółć gęślą jaźń\ndrugi wiersz\ntrzeci wiersz"
        mode = ComposerMode.STEER
        show(fontScale = 2f)
        val results = ArrayList<TextLayoutResult>()
        field().fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!(results)
        assertFalse("nothing cut off", results.single().didOverflowHeight)
        val f = bounds(FIELD_TAG)
        for (desc in listOf("Rozwiń edytor", "Zatrzymaj", "Wyślij do trwającej odpowiedzi", "Dodaj zdjęcia")) {
            val b = described(desc)
            assertTrue("$desc target $b", b.width >= px(48f) - 0.5f && b.height >= px(48f) - 0.5f)
            assertFalse("$desc covers the field", b.overlaps(f))
        }
    }

    // ---- inside the chat screen ----

    private var ui by mutableStateOf(ChatUiState("apofis-1", "Composer", StatusLine.IDLE, emptyList(), ComposerMode.SEND, "a", "hermes.example"))
    private val recorded = ArrayList<Pair<String, String>>() // what the edit was made on, then the new text
    private var onEdit: (String, String) -> Unit = { _, _ -> }

    private fun showChat() {
        val actions = object : ChatActions {
            override fun onDraftChange(was: String, text: String) {
                recorded += was to text
                onEdit(was, text)
            }
        }
        rule.setContent {
            ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
                ChatScreen(ui, actions, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY)
            }
        }
        rule.waitForIdle()
    }

    @Test
    fun theFieldShowsTheHoldersDraft() {
        showChat()
        field().performTextInputSelection(TextRange(1))
        field().performTextInput("b")
        rule.waitForIdle()
        assertEquals(listOf("a" to "ab"), recorded)
        assertEquals("an edit shows only once the holder has it", "a", shownText())
        ui = ui.copy(draft = "") // sent
        rule.waitForIdle()
        assertEquals("", shownText())
        ui = ui.copy(draft = "put back")
        rule.waitForIdle()
        assertEquals("put back", shownText())
        assertEquals("a state change is never written back as an edit", 1, recorded.size)
    }

    /** A keyboard may edit several times before a redraw, also on a field that still shows a text already sent. */
    @Test
    fun editsInOneFrameAllReachTheHolderAndALateOneBringsNothingBack() {
        val scope = CoroutineScope(Job() + Dispatchers.Unconfined)
        val holder = DraftHolder(scope)
        holder.edit("k", "", "a")
        onEdit = { was, text -> holder.edit("k", was, text) }
        showChat()
        focusAtEnd()
        rule.mainClock.autoAdvance = false
        val typing = connection()
        rule.runOnUiThread {
            typing.setSelection(1, 1)
            typing.commitText("b", 1)
            typing.commitText("c", 1)
        }
        assertEquals("abc", holder.current("k").draft)
        holder.send("k") { _, _ -> } // stored; the field has not redrawn
        rule.runOnUiThread { typing.commitText("d", 1) }
        rule.waitUntil { holder.current("k").draft.isEmpty() && !holder.current("k").sending }
        scope.cancel()
    }

    @Test
    fun backCollapsesBeforeLeaving() {
        ui = ui.copy(draft = "one\ntwo\nthree")
        showChat()
        rule.onNodeWithContentDescription("Expand the editor").performClick()
        rule.waitForIdle()
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
        rule.onNodeWithContentDescription("Expand the editor").assertExists()
        assertFalse("Back left the chat instead of collapsing", rule.activity.isFinishing)
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        assertTrue("collapsed, Back leaves", rule.activity.isFinishing)
    }
}
