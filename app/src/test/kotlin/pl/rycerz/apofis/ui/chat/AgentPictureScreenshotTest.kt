package pl.rycerz.apofis.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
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
import pl.rycerz.apofis.chat.AssistantReply
import pl.rycerz.apofis.images.Decoded
import pl.rycerz.apofis.media.AttachmentState
import pl.rycerz.apofis.media.Attachments
import pl.rycerz.apofis.ui.FIXED_NOW
import pl.rycerz.apofis.ui.FIXED_TODAY
import pl.rycerz.apofis.ui.image.LocalThumbCache
import pl.rycerz.apofis.ui.image.ThumbCache
import pl.rycerz.apofis.ui.picture
import pl.rycerz.apofis.ui.shot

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

    /** The chart is bound; the photo cannot be fetched (a status line and two buttons). */
    private val attachments = object : Attachments {
        override fun state(replyKey: String, path: String): Flow<AttachmentState> =
            MutableStateFlow(if (path.endsWith("chart.png")) AttachmentState.Bound(digest) else AttachmentState.Unavailable)
        override fun retry(replyKey: String, path: String) {}
    }

    @Test
    fun agent_picture_light() {
        val cache = ThumbCache().apply { put("agent:$digest", Decoded.Ok(picture(600, 400))) }
        val reply = AssistantReply("r1", emptyList(), "Here is the chart.\nMEDIA:/srv/out/chart.png\nMEDIA:/srv/out/photo.jpg", FIXED_NOW)
        rule.shot("agent_picture_light") {
            CompositionLocalProvider(LocalThumbCache provides cache, LocalAttachments provides attachments) {
                MessageList(
                    listOf(reply), null, emptyMap(), answering = false, actions = object : ChatActions {}, onCancel = {}, onStep = {},
                    listState = rememberLazyListState(), contentPadding = PaddingValues(), zone = ZoneOffset.UTC, today = FIXED_TODAY,
                    modifier = Modifier.height(500.dp).background(MaterialTheme.colorScheme.surface),
                )
            }
        }
    }
}
