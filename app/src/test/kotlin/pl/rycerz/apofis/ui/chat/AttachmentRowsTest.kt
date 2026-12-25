package pl.rycerz.apofis.ui.chat

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import java.time.ZoneId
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
import pl.rycerz.apofis.chat.Step
import pl.rycerz.apofis.chat.ToolStep
import pl.rycerz.apofis.media.Attachment
import pl.rycerz.apofis.media.AttachmentKind.FILE
import pl.rycerz.apofis.media.AttachmentKind.PICTURE
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.ui.FIXED_TODAY
import pl.rycerz.apofis.ui.theme.ApofisTheme

/** The attachment rows of a stored reply and copying from them. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class AttachmentRowsTest {
    @get:Rule
    val rule = createComposeRule()

    private val chart = "/srv/out/chart.png"
    private val pdf = "/srv/out/report.pdf"
    private val step = ToolStep("c1", "image_generate", "{}", "ok", resultTruncated = false, error = false, running = false)

    private fun reply(key: String, text: String, steps: List<Step> = emptyList(), live: Boolean = false, ts: Double = 0.0) =
        AssistantReply(key, steps, text, ts, live = live)

    private fun rows(items: List<ChatItem>) = ChatRows(ZoneId.of("UTC")).rows(items)

    private fun local(items: List<ChatItem>) = rows(items).filter { it !is DateRow }

    // ---- rows ----

    @Test
    fun rowsInOrderStepsTextAttachmentsFooter() {
        val text = "Here it is.\nMEDIA:$chart\nMEDIA:$pdf"
        val r = reply("r1", text, steps = listOf(step))
        val got = local(listOf(r))
        val expected = listOf(StepsRow(r)) + replyRows("r1", text, done = true, links = true) +
            listOf(AttachmentRow(r, 0, Attachment(chart, PICTURE)), AttachmentRow(r, 1, Attachment(pdf, FILE)), FooterRow(r, readable = true))
        assertEquals(expected, got)
        assertEquals("duplicate keys crash the list", got.size, got.map { it.key }.toSet().size)
    }

    @Test
    fun liveItemGetsNoAttachmentRows() {
        val live = ChatRows(ZoneId.of("UTC")).liveRows(reply("r5", "MEDIA:$chart", live = true), "MEDIA:$chart", CardWord.WORKING)
        assertTrue(live.none { it is AttachmentRow })
    }

    // ---- tiles ----

    private class FakeClipboard : Clipboard {
        val writes = ArrayList<String?>()
        override suspend fun getClipEntry(): ClipEntry? = null
        override suspend fun setClipEntry(clipEntry: ClipEntry?) {
            writes += clipEntry?.clipData?.getItemAt(0)?.text?.toString()
        }
        override val nativeClipboard get() = throw UnsupportedOperationException()
    }

    /** A reply that is only the tag draws no tag line: the path button gives the path, the footer Copy the raw text. */
    @Test
    fun aTagOnlyReplyCopiesThePathAndTheRawText() {
        val clipboard = FakeClipboard()
        rule.setContent {
            ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
                CompositionLocalProvider(LocalClipboard provides clipboard) {
                    MessageList(
                        listOf(reply("r1", "MEDIA:$chart")), null, emptyMap(), answering = false, actions = object : ChatActions {},
                        onCancel = {}, onStep = {}, listState = rememberLazyListState(), contentPadding = PaddingValues(),
                        zone = ZoneOffset.UTC, today = FIXED_TODAY,
                    )
                }
            }
        }
        rule.onNodeWithText("MEDIA:$chart").assertDoesNotExist()
        rule.onNodeWithText("Copy file path").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Copied").assertExists()
        rule.onNodeWithContentDescription("Copy").performClick()
        rule.waitForIdle()
        assertEquals(listOf<String?>(chart, "MEDIA:$chart"), clipboard.writes)
    }
}
