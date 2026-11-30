package xyz.rycerz.apofis.ui.chat

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import java.time.ZoneOffset
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import xyz.rycerz.apofis.chat.AssistantReply
import xyz.rycerz.apofis.images.Decoded
import xyz.rycerz.apofis.media.AttachmentState
import xyz.rycerz.apofis.media.Attachments
import xyz.rycerz.apofis.settings.ThemeMode
import xyz.rycerz.apofis.ui.FIXED_NOW
import xyz.rycerz.apofis.ui.FIXED_TODAY
import xyz.rycerz.apofis.ui.image.LocalThumbCache
import xyz.rycerz.apofis.ui.image.ThumbCache
import xyz.rycerz.apofis.ui.shot

/**
 * A stored reply with an agent picture and a fallback tile, through the real list (spec 8, T2). The picture's decode is
 * in the thumb cache before the first frame, so the golden never catches a decode half done.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class AgentPictureScreenshotTest {
    @get:Rule
    val rule = createComposeRule()

    private val digest = "a".repeat(64)

    /** Four colored quarters and a white diagonal, as the image goldens draw them. */
    private fun picture(w: Int, h: Int): Bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { b ->
        val canvas = Canvas(b)
        val paint = Paint()
        listOf(0xFF1E88E5, 0xFFE53935, 0xFF43A047, 0xFFFDD835).forEachIndexed { i, color ->
            paint.color = color.toInt()
            canvas.drawRect((i % 2) * w / 2f, (i / 2) * h / 2f, (i % 2 + 1) * w / 2f, (i / 2 + 1) * h / 2f, paint)
        }
        paint.color = android.graphics.Color.WHITE
        paint.strokeWidth = h / 20f
        canvas.drawLine(0f, 0f, w.toFloat(), h.toFloat(), paint)
    }

    /** The chart is bound; the photo cannot be fetched (a status line and two buttons). */
    private val attachments = object : Attachments {
        override fun state(replyKey: String, path: String): Flow<AttachmentState> =
            MutableStateFlow(if (path.endsWith("chart.png")) AttachmentState.Bound(digest) else AttachmentState.Unavailable)
        override fun retry(replyKey: String, path: String) {}
        override fun generation(replyKey: String, path: String) = 0L
        override fun repair(replyKey: String, path: String, digest: String, generation: Long) {}
    }

    private fun agentPicture(name: String, mode: ThemeMode) {
        val cache = ThumbCache().apply { put("agent:$digest", Decoded.Ok(picture(600, 400))) }
        val reply = AssistantReply("r1", emptyList(), "Here is the chart.\nMEDIA:/srv/out/chart.png\nMEDIA:/srv/out/photo.jpg", FIXED_NOW)
        rule.shot(name, mode) {
            CompositionLocalProvider(LocalThumbCache provides cache, LocalAttachments provides attachments) {
                MessageList(
                    listOf(reply), null, emptyMap(), answering = false, actions = object : ChatActions {}, onCancel = {}, onStep = {},
                    listState = rememberLazyListState(), contentPadding = PaddingValues(), zone = ZoneOffset.UTC, today = FIXED_TODAY,
                    modifier = Modifier.height(500.dp).background(MaterialTheme.colorScheme.surface),
                )
            }
        }
    }

    @Test
    fun agent_picture_light() = agentPicture("agent_picture_light", ThemeMode.LIGHT)

    @Test
    fun agent_picture_dark() = agentPicture("agent_picture_dark", ThemeMode.DARK)
}
