package pl.rycerz.apofis.ui.chat

import android.graphics.Bitmap
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.rycerz.apofis.R
import pl.rycerz.apofis.chat.AssistantReply
import pl.rycerz.apofis.images.DecodeLimits
import pl.rycerz.apofis.images.Decoded
import pl.rycerz.apofis.images.ImageFailure
import pl.rycerz.apofis.images.ImageInput
import pl.rycerz.apofis.images.REPLY_FORMATS
import pl.rycerz.apofis.images.decodeBounded
import pl.rycerz.apofis.media.Attachment
import pl.rycerz.apofis.media.AttachmentKind
import pl.rycerz.apofis.media.AttachmentState
import pl.rycerz.apofis.media.Attachments
import pl.rycerz.apofis.ui.image.LocalImageOpen
import pl.rycerz.apofis.ui.image.LocalImageStore
import pl.rycerz.apofis.ui.image.LocalThumbCache
import pl.rycerz.apofis.ui.image.ViewerImage
import pl.rycerz.apofis.ui.image.fitSize
import pl.rycerz.apofis.ui.image.rememberDecoded
import pl.rycerz.apofis.ui.markdown.COPY_NOTE_MS
import pl.rycerz.apofis.ui.markdown.CopyResult
import pl.rycerz.apofis.ui.markdown.copyText
import pl.rycerz.apofis.ui.theme.ApofisTheme

/** The row's pixel cap: an ordinary chart or photo draws inline; a larger picture is the Large tile. */
internal val AgentRowLimits = DecodeLimits(maxPixels = 24_000_000L, formats = REPLY_FORMATS)

/** The chat's picture coordinator; null (previews, goldens, no image store) shows every picture row as Off. */
val LocalAttachments = staticCompositionLocalOf<Attachments?> { null }

/**
 * The row of [attachment], named by stored [reply]. Its lazy slot is keyed by index, so a refresh can put
 * another path into it: everything inside (the state collection, the Copy note) belongs to one coordinator, reply and
 * path, and starts afresh when one of them changes.
 */
@Composable
internal fun AttachmentView(reply: AssistantReply, attachment: Attachment) {
    val attachments = LocalAttachments.current
    key(attachments, reply.key, attachment.path) { AttachmentTile(attachments, reply, attachment) }
}

/**
 * A FILE never asks for a state. A PICTURE collects `state()` while the row is composed (collecting is the demand) and
 * shows the file tile of that state.
 */
@Composable
private fun AttachmentTile(attachments: Attachments?, reply: AssistantReply, attachment: Attachment) {
    if (attachment.kind == AttachmentKind.FILE) return FileTile(attachment.path, status = null)
    val state = if (attachments == null) {
        AttachmentState.Off
    } else {
        val flow = remember(attachments, reply.key, attachment.path) { attachments.state(reply.key, attachment.path) }
        flow.collectAsState(AttachmentState.Loading).value
    }
    when (state) {
        // ---- Bound: decoded from the phone's store and drawn, or Large or the row's own Failed ----
        // Keyed by the digest too, so that everything a Retry remembers belongs to the digest it was tapped for.
        is AttachmentState.Bound -> key(state.digest) { // only a coordinator binds
            BoundTile(attachments!!, reply.key, attachment.path, state.digest)
        }
        // ---- every other state ----
        AttachmentState.Off -> FileTile(attachment.path, R.string.attachment_off)
        AttachmentState.Loading -> FileTile(attachment.path, R.string.attachment_loading)
        AttachmentState.Unavailable -> FileTile(attachment.path, R.string.attachment_unavailable) { attachments?.retry(reply.key, attachment.path) }
        AttachmentState.Failed -> FileTile(attachment.path, R.string.attachment_failed) { attachments?.retry(reply.key, attachment.path) }
        AttachmentState.TooLarge -> FileTile(attachment.path, R.string.attachment_too_large)
        AttachmentState.NotPicture -> FileTile(attachment.path, R.string.attachment_not_picture)
    }
}

/**
 * A bound picture: decoded from the image store at the row's cap, memoised in the thumb cache. A picture too large for
 * the row still opens in the viewer. Retry decodes a file that is still whole again, and has a lost or damaged one
 * fetched again.
 */
@Composable
private fun BoundTile(attachments: Attachments, replyKey: String, path: String, digest: String) {
    val store = LocalImageStore.current
    val cache = LocalThumbCache.current
    val context = LocalContext.current
    val open = LocalImageOpen.current
    val scope = rememberCoroutineScope()
    val cacheKey = "agent:$digest"
    var attempt by remember { mutableIntStateOf(0) }
    val decoded = key(attempt) {
        rememberDecoded(cacheKey) {
            val file = withContext(Dispatchers.IO) { store?.file(digest) }
            if (file == null) Decoded.Failed(ImageFailure.UNREADABLE) else decodeBounded(context, ImageInput.Stored(file), ROW_SIDE, limits = AgentRowLimits)
        }
    }
    val openViewer = open?.let { o -> { o(ViewerImage.Stored(digest)) } }
    when (decoded) {
        null -> FileTile(path, R.string.attachment_loading)
        is Decoded.Ok -> PictureTile(decoded.bitmap, path, openViewer)
        is Decoded.Failed -> if (decoded.reason == ImageFailure.TOO_LARGE) {
            FileTile(path, R.string.attachment_preview_too_large, onOpen = openViewer)
        } else {
            FileTile(path, R.string.attachment_failed, onRetry = {
                cache?.remove(cacheKey)
                scope.launch {
                    if (withContext(Dispatchers.IO) { store?.read(digest) } != null) attempt++ else attachments.retry(replyKey, path)
                }
            })
        }
    }
}

/**
 * The drawn picture: 240 dp tall at the reply text's width, fitted, as a reply's data image is drawn. The `Image` carries
 * the label and the image role; the box is clickable only (a sideways drag stays the drawer's) and opens the viewer.
 */
@Composable
private fun PictureTile(bitmap: Bitmap, path: String, onOpen: (() -> Unit)?) {
    val label = stringResource(R.string.attachment_image, path.substringAfterLast('/'))
    BoxWithConstraints(
        Modifier
            .padding(horizontal = 20.dp, vertical = 4.dp) // the reply prose inset, as the file tile
            .fillMaxWidth()
            .height(240.dp)
            .clip(MaterialTheme.shapes.medium)
            .background(ApofisTheme.colors.thumbPlaceholder)
            .then(if (onOpen == null) Modifier else Modifier.clickable(role = Role.Button, onClick = onOpen)),
        contentAlignment = Alignment.Center,
    ) {
        val fitted = fitSize(bitmap.width, bitmap.height, Size(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat()))
        Image(
            remember(bitmap) { bitmap.asImageBitmap() },
            label,
            Modifier.size(with(LocalDensity.current) { DpSize(fitted.width.toDp(), fitted.height.toDp()) }),
            contentScale = ContentScale.FillBounds,
        )
    }
}

private const val ROW_SIDE = 1024

/**
 * A file tile at the text width: kind icon, the name (labelled `File: <name>`), a [status] line when given, Copy file
 * path, and Retry when [onRetry] is given. Both buttons pass the chat's gate at tap time, so a covered chat drops them.
 * Open picture, when [onOpen] is given, calls the viewer opener, which the chat screen gates itself.
 */
@Composable
private fun FileTile(path: String, @StringRes status: Int?, onOpen: (() -> Unit)? = null, onRetry: (() -> Unit)? = null) {
    val colors = ApofisTheme.colors
    val gate = LocalChatGate.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var note by remember { mutableStateOf<CopyResult?>(null) }
    var taps by remember { mutableIntStateOf(0) }
    LaunchedEffect(taps) {
        delay(COPY_NOTE_MS)
        note = null
    }
    val name = path.substringAfterLast('/')
    val label = stringResource(R.string.attachment_file, name)
    Row(
        Modifier
            .padding(horizontal = 20.dp, vertical = 4.dp) // the reply prose inset (TextBlock); stacked tiles stay apart
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(colors.codeFill)
            .padding(start = 12.dp, top = 8.dp, end = 4.dp),
    ) {
        val icon = if (status == null) R.drawable.lucide_file_text else R.drawable.lucide_image // only a FILE has no status
        Icon(painterResource(icon), null, Modifier.padding(top = 2.dp).size(20.dp), tint = colors.muted)
        Box(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(
                name,
                Modifier.semantics { contentDescription = label },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (status != null) Text(stringResource(status), style = MaterialTheme.typography.bodySmall, color = colors.muted)
            FlowRow { // wraps, so a narrow or large-text tile keeps every button reachable
                SmallTextButton(R.string.attachment_copy_path, { gate { scope.launch { note = copyText(clipboard, path); taps++ } } })
                if (onRetry != null) SmallTextButton(R.string.chat_retry, { gate(onRetry) })
                if (onOpen != null) SmallTextButton(R.string.attachment_open, onOpen)
            }
            note?.let {
                Text(
                    stringResource(it.note),
                    Modifier.padding(start = 12.dp, end = 8.dp, bottom = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.muted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
