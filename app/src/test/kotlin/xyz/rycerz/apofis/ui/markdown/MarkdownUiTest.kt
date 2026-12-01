package xyz.rycerz.apofis.ui.markdown

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.test.core.app.ApplicationProvider
import java.time.ZoneOffset
import xyz.rycerz.apofis.chat.AssistantReply
import xyz.rycerz.apofis.ui.chat.ChatRows
import xyz.rycerz.apofis.ui.chat.TextBlock
import xyz.rycerz.apofis.ui.chat.TextRow
import xyz.rycerz.apofis.ui.chat.copySource
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import kotlinx.coroutines.test.runTest
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.font.FontWeight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import xyz.rycerz.apofis.settings.ThemeMode
import xyz.rycerz.apofis.ui.theme.ApofisTheme

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class MarkdownUiTest {
    @get:Rule
    val rule = createComposeRule()

    private val frames = 20 * 16L

    @Composable
    private fun Themed(content: @Composable () -> Unit) =
        ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false, content = content)

    private fun same(a: ImageBitmap, b: ImageBitmap) = a.toPixelMap().buffer.contentEquals(b.toPixelMap().buffer)

    @Test
    fun linksShowPressAndKeyboardFocus() {
        rule.mainClock.autoAdvance = false
        val opened = ArrayList<String>()
        lateinit var inputMode: InputModeManager
        val chunk = DisplayChunk.Blocks(parseMarkdown("before [first](https://a.b) and [second](https://c.d) after"))
        rule.setContent {
            Themed {
                inputMode = LocalInputModeManager.current
                MarkdownChunk(chunk, { opened += it }, Modifier.testTag("md"))
            }
        }
        rule.mainClock.advanceTimeBy(frames)
        val md = rule.onNodeWithTag("md")
        val idle = md.captureToImage()
        val links = rule.onAllNodes(hasClickAction(), useUnmergedTree = true)
        assertEquals(2, links.fetchSemanticsNodes().size)

        links[0].performTouchInput { down(center) }
        rule.mainClock.advanceTimeBy(frames)
        val pressed = md.captureToImage()
        links[0].performTouchInput { up() }
        rule.mainClock.advanceTimeBy(frames)
        assertEquals(listOf("https://a.b"), opened)
        assertTrue("released link still looks pressed", same(idle, md.captureToImage()))

        rule.runOnUiThread { inputMode.requestInputMode(InputMode.Keyboard) }
        links[0].requestFocus()
        rule.mainClock.advanceTimeBy(frames)
        val firstFocused = md.captureToImage()
        links[1].requestFocus()
        rule.mainClock.advanceTimeBy(frames)
        val secondFocused = md.captureToImage()

        assertFalse("pressed link looks idle", same(idle, pressed))
        assertFalse("focused link looks idle", same(idle, firstFocused))
        assertFalse("which link has focus is not visible", same(firstFocused, secondFocused))
        assertEquals(listOf("https://a.b"), opened) // focus alone opens nothing
    }

    @Test
    fun taskItemsExposeReadOnlyCheckedState() {
        val chunk = DisplayChunk.Blocks(parseMarkdown("- [ ] open\n- [x] done"))
        rule.setContent { Themed { MarkdownChunk(chunk, {}) } }
        fun state(value: ToggleableState) = SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, value)
        assertEquals(1, rule.onAllNodes(state(ToggleableState.Off) and hasText("open")).fetchSemanticsNodes().size)
        assertEquals(1, rule.onAllNodes(state(ToggleableState.On) and hasText("done")).fetchSemanticsNodes().size)
        assertEquals(0, rule.onAllNodes(hasClickAction(), useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    @Test
    fun copyButtonsCopyTheWholeBlockAndShowPressAndFocus() {
        rule.mainClock.autoAdvance = false
        lateinit var inputMode: InputModeManager
        val body = (1..300).joinToString("\n") { "val v$it = \"s$it\" // $it" }
        val table = "| a | b |\n|---|---|\n| 1 | 2 |"
        val items = listOf(AssistantReply("r1", emptyList(), "```kotlin\n$body\n```\n\n$table", 0.0))
        val rows = ChatRows(ZoneOffset.UTC).rows(items).filterIsInstance<TextRow>()
        val code = rows.first { it.kind == BlockKind.CODE }
        assertTrue(rows.count { it.kind == BlockKind.CODE } > 1) // the block is split, Copy still takes all of it
        val tableRow = rows.first { it.kind == BlockKind.TABLE }
        rule.setContent {
            Themed {
                inputMode = LocalInputModeManager.current
                Column {
                    TextBlock(tableRow, source = { copySource(items, tableRow.key) })
                    TextBlock(code, source = { copySource(items, code.key) }) // only its header needs to be on screen
                }
            }
        }
        rule.mainClock.advanceTimeBy(frames)
        val clipboard = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
        for ((description, expected) in listOf("Copy code" to body, "Copy table" to table)) {
            val button = rule.onNodeWithContentDescription(description)
            button.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)).assert(hasClickAction())
            val idle = button.captureToImage()
            button.performTouchInput { down(center) }
            rule.mainClock.advanceTimeBy(frames)
            assertFalse("$description shows no press", same(idle, button.captureToImage()))
            button.performTouchInput { up() }
            rule.mainClock.advanceTimeBy(frames)
            rule.waitForIdle()
            assertEquals(description, expected, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
            assertTrue("$description still looks pressed", same(idle, button.captureToImage()))
            rule.runOnUiThread { inputMode.requestInputMode(InputMode.Keyboard) }
            button.requestFocus()
            rule.mainClock.advanceTimeBy(frames)
            assertFalse("$description shows no focus", same(idle, button.captureToImage()))
            rule.runOnUiThread { inputMode.requestInputMode(InputMode.Touch) }
        }
    }

    // ---- fix round 1: Copy within the clipboard's limits, with a message ----

    /** A clipboard that records what is put on it, or throws like a rejected Binder transaction. */
    private class FakeClipboard(val fail: Boolean = false) : Clipboard {
        var clip: String? = "previous"
        override suspend fun getClipEntry(): ClipEntry? = null
        override suspend fun setClipEntry(clipEntry: ClipEntry?) {
            if (fail) throw RuntimeException("android.os.TransactionTooLargeException")
            clip = clipEntry?.clipData?.getItemAt(0)?.text?.toString()
        }
        override val nativeClipboard get() = throw UnsupportedOperationException()
    }

    @Test
    fun copyRefusesWhatTheClipboardCannotCarry() = runTest {
        val ok = FakeClipboard()
        assertEquals(CopyResult.COPIED, copyText(ok, "x".repeat(MAX_CLIP_CHARS)))
        assertEquals("x".repeat(MAX_CLIP_CHARS), ok.clip)
        for (big in listOf("x\n".repeat(524_288), "😀".repeat(MAX_CLIP_CHARS / 2 + 1), "ł".repeat(MAX_CLIP_CHARS + 1))) {
            val clipboard = FakeClipboard()
            assertEquals(CopyResult.TOO_LARGE, copyText(clipboard, big))
            assertEquals("never truncated, the old clip stays", "previous", clipboard.clip)
        }
        val failing = FakeClipboard(fail = true)
        assertEquals(CopyResult.FAILED, copyText(failing, "small"))
        assertEquals("previous", failing.clip)
    }

    @Test
    fun copySaysWhatHappened() {
        rule.mainClock.autoAdvance = false
        var clipboard by mutableStateOf(FakeClipboard())
        var source by mutableStateOf("abc")
        val row = ChatRows(ZoneOffset.UTC).rows(listOf(AssistantReply("r1", emptyList(), "```kotlin\nval x = 1\n```", 0.0)))
            .filterIsInstance<TextRow>().single()
        rule.setContent {
            Themed { CompositionLocalProvider(LocalClipboard provides clipboard) { TextBlock(row, source = { source }) } }
        }
        rule.mainClock.advanceTimeBy(frames)
        fun tap(): String? {
            rule.onNodeWithContentDescription("Copy code").performClick()
            rule.mainClock.advanceTimeBy(frames)
            rule.waitForIdle()
            return clipboard.clip
        }
        assertEquals("abc", tap())
        rule.onNodeWithText("Copied").assertExists()
        rule.mainClock.advanceTimeBy(COPY_NOTE_MS)
        rule.onNodeWithText("Copied").assertDoesNotExist()

        source = "x".repeat(MAX_CLIP_CHARS + 1)
        assertEquals("previous", FakeClipboard().also { clipboard = it }.let { tap() })
        rule.onNodeWithText("Too large to copy").assertExists()

        clipboard = FakeClipboard(fail = true)
        source = "abc"
        rule.mainClock.advanceTimeBy(frames)
        assertEquals("previous", tap())
        rule.onNodeWithText("Could not copy").assertExists()
    }

    // ---- Milestone 6, P01: the ruled weights of the headings and the table header, read from the drawn layouts ----

    /** The layout of the one text node that shows [text]. */
    private fun layoutOf(text: String): TextLayoutResult {
        val results = ArrayList<TextLayoutResult>()
        rule.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!(results)
        return results.single()
    }

    @Test
    fun headingsAndHeaderUseTheRuledWeights() {
        val chunk = DisplayChunk.Blocks(parseMarkdown("# H1\n## H2\n### H3\n#### H4\n##### H5\n###### H6\n\nBody"))
        val table = ChatRows(ZoneOffset.UTC).rows(listOf(AssistantReply("r1", emptyList(), "| Head |\n|---|\n| cell |", 0.0))).filterIsInstance<TextRow>().single()
        rule.setContent { Themed { Column { MarkdownChunk(chunk, {}); TextBlock(table) } } }

        // Part 1: six headings and the body paragraph.
        for (h in listOf("H1", "H2", "H3", "H4", "H5", "H6")) rule.onNodeWithText(h, useUnmergedTree = true).assert(isHeading())
        assertFalse("Body is not a heading", rule.onNodeWithText("Body", useUnmergedTree = true).fetchSemanticsNode().config.contains(SemanticsProperties.Heading))
        fun weight(text: String) = layoutOf(text).layoutInput.style.fontWeight
        for (h in listOf("H1", "H2", "H3", "H4")) assertEquals("$h weight", FontWeight.SemiBold, weight(h))
        for (text in listOf("H5", "H6", "Body")) assertEquals("$text weight", FontWeight.Normal, weight(text))
        val sizes = listOf("H1" to 22.765f, "H2" to 19.939f, "H3" to 17.741f, "H4" to 15.7f, "H5" to 14.758f, "H6" to 13.816f, "Body" to 15.7f)
        for ((text, sp) in sizes) assertEquals("$text size", sp, layoutOf(text).layoutInput.style.fontSize.value, 0.01f)

        // Part 2: the header cell and the body cell of a production table row.
        val head = layoutOf("Head").layoutInput.style
        assertEquals("Head weight", FontWeight.SemiBold, head.fontWeight)
        assertEquals("Head size", 13f, head.fontSize.value, 0.01f)
        val cell = layoutOf("cell").layoutInput.style
        assertNull("cell weight", cell.fontWeight)
        assertEquals("cell size", 13.5f, cell.fontSize.value, 0.01f)
    }

    // ---- Milestone 6, P03: how a later piece of a cut list item is drawn ----

    @Test
    fun aContinuedItemDrawsNoMarkerAndNoTaskState() {
        fun chunk(ordered: Boolean, text: String, task: Boolean = false, checked: Boolean = false, continued: Boolean = false): DisplayChunk {
            val item = MdListItem(task, checked, listOf(MdBlock.Paragraph(MdText(text, emptyList()))), continued)
            return DisplayChunk.Blocks(listOf(MdBlock.ListBlock(ordered, if (ordered) 10 else 1, listOf(item))))
        }
        fun pieces(ordered: Boolean, task: Boolean) = listOf(
            chunk(ordered, "first piece", task, checked = task),
            chunk(ordered, "second piece", task, checked = task, continued = true),
        )
        var chunks by mutableStateOf(pieces(ordered = true, task = false))
        var muted = Color.Unspecified
        rule.setContent {
            Themed {
                muted = ApofisTheme.colors.muted
                Column { chunks.forEachIndexed { i, c -> MarkdownChunk(c, {}, Modifier.testTag("piece$i")) } }
            }
        }
        fun left(text: String) = rule.onNodeWithText(text, useUnmergedTree = true).getUnclippedBoundsInRoot().left
        fun texts() = rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true)
            .fetchSemanticsNodes().map { node -> node.config[SemanticsProperties.Text].joinToString { it.text } }
        /** Whether anything is drawn to the left of [text] in chunk [piece]: the marker's place. */
        fun markerDrawn(piece: Int, text: String): Boolean {
            val width = with(rule.density) { left(text).roundToPx() }
            val pixels = rule.onNodeWithTag("piece$piece").captureToImage().toPixelMap()
            return (0 until width).any { x -> (0 until pixels.height).any { y -> pixels[x, y] != pixels[0, pixels.height - 1] } }
        }

        // An ordered item: one number, no marker node for the continuation, and both texts start at the same x.
        assertEquals(1, rule.onAllNodes(hasText("10."), useUnmergedTree = true).fetchSemanticsNodes().size)
        assertEquals(listOf("10.", "first piece", "second piece"), texts()) // in reading order
        assertEquals(left("first piece"), left("second piece"))

        // A checked task item: one task state, on the first piece; the continuation is plain, but still muted and struck.
        chunks = pieces(ordered = true, task = true)
        val stated = SemanticsMatcher.keyIsDefined(SemanticsProperties.ToggleableState)
        val on = SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.On)
        assertEquals(1, rule.onAllNodes(stated).fetchSemanticsNodes().size)
        assertEquals(1, rule.onAllNodes(on and hasText("first piece")).fetchSemanticsNodes().size)
        rule.onNodeWithText("second piece").assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.ToggleableState))
        val merging = SemanticsMatcher("merges its descendants") { it.config.isMergingSemanticsOfDescendants }
        assertEquals("only the first piece merges", 1, rule.onAllNodes(merging, useUnmergedTree = true).fetchSemanticsNodes().size)
        assertEquals(0, rule.onAllNodes(hasClickAction(), useUnmergedTree = true).fetchSemanticsNodes().size)
        assertEquals(listOf("first piece", "second piece"), texts())
        assertEquals(left("first piece"), left("second piece"))
        assertTrue("the first piece draws its box", markerDrawn(0, "first piece"))
        assertFalse("the continuation draws no box", markerDrawn(1, "second piece"))
        for (text in listOf("first piece", "second piece")) {
            val input = layoutOf(text).layoutInput
            assertEquals("$text colour", muted, input.style.color)
            assertTrue("$text struck", input.text.spanStyles.any { it.item.textDecoration == TextDecoration.LineThrough && it.start == 0 && it.end == text.length })
        }

        // Bullets: a continuation takes its own slice's marker width, so a task slice stays at least a box wide and a
        // plain one stays as narrow as its bullet.
        chunks = listOf(
            chunk(false, "task text", task = true),
            chunk(false, "task more", task = true, continued = true),
            chunk(false, "plain first"),
            chunk(false, "plain second", continued = true),
        )
        assertEquals(left("task text"), left("task more"))
        assertEquals(left("plain first"), left("plain second"))
        assertTrue(left("task text") > left("plain first"))
        assertEquals(1, rule.onAllNodes(hasText("•"), useUnmergedTree = true).fetchSemanticsNodes().size)
    }
}
