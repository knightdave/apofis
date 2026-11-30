package xyz.rycerz.apofis.ui.chat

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
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.rycerz.apofis.R
import xyz.rycerz.apofis.chat.AssistantReply
import xyz.rycerz.apofis.images.DecodeLimits
import xyz.rycerz.apofis.images.Decoded
import xyz.rycerz.apofis.images.ImageFailure
import xyz.rycerz.apofis.images.ImageInput
import xyz.rycerz.apofis.images.REPLY_FORMATS
import xyz.rycerz.apofis.images.decodeBounded
import xyz.rycerz.apofis.media.Attachment
import xyz.rycerz.apofis.media.AttachmentKind
import xyz.rycerz.apofis.media.AttachmentState
import xyz.rycerz.apofis.media.Attachments
import xyz.rycerz.apofis.ui.image.LocalImageOpen
import xyz.rycerz.apofis.ui.image.LocalImageStore
import xyz.rycerz.apofis.ui.image.LocalThumbCache
import xyz.rycerz.apofis.ui.image.ViewerImage
import xyz.rycerz.apofis.ui.image.fitSize
import xyz.rycerz.apofis.ui.image.rememberDecoded
import xyz.rycerz.apofis.ui.markdown.COPY_NOTE_MS
import xyz.rycerz.apofis.ui.markdown.CopyResult
import xyz.rycerz.apofis.ui.markdown.copyText
import xyz.rycerz.apofis.ui.theme.ApofisTheme

/** The row's pixel cap: an ordinary chart or photo draws inline; a larger picture is the Large tile (spec 6.3). */
internal val AgentRowLimits = DecodeLimits(maxPixels = 24_000_000L, formats = REPLY_FORMATS)

/** The chat's picture coordinator; null (previews, goldens, no image store) shows every picture row as Off. */
val LocalAttachments = staticCompositionLocalOf<Attachments?> { null }

/**
 * Where a bound picture row does its file work: the decode's file lookup and the Retry's hashing read of the store.
 * `Dispatchers.IO` unless the host provides another dispatcher.
 */
internal val LocalAttachmentIo = staticCompositionLocalOf<CoroutineDispatcher> { Dispatchers.IO }

/**
 * The row of [attachment], named by stored [reply] (spec 6.2). Its lazy slot is keyed by index, so a refresh can put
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

/** One Retry of a bound picture: the generation its tap read, unchanged to the end of the attempt it started. */
private class Retry(val generation: Long)

/**
 * A bound picture (spec 6.3): decoded from the image store at the row's cap, memoised in the thumb cache. Ok is Shown,
 * TOO_LARGE is Large (Open picture hands it to the viewer), any other failure is Failed with the row's own Retry, which
 * keeps the binding while the stored bytes still hash to their name and asks the coordinator to repair it otherwise.
 *
 * Everything here belongs to one digest (the key at the call site), as the row belongs to one coordinator, reply and
 * path. So the Retry under way, its file read and its decode, is cancelled when the digest changes or the row leaves:
 * its completion never reaches a row that shows another picture, or no row. One Retry at a time is admitted: a tap
 * claims it synchronously, and the claim ends only when that attempt has ended.
 */
@Composable
private fun BoundTile(attachments: Attachments, replyKey: String, path: String, digest: String) {
    // Every local is read here, in composition; the lambdas below only use these values.
    val store = LocalImageStore.current
    val cache = LocalThumbCache.current
    val context = LocalContext.current
    val open = LocalImageOpen.current
    val io = LocalAttachmentIo.current
    val scope = rememberCoroutineScope()
    val key = "agent:$digest"
    var attempt by remember { mutableIntStateOf(0) } // keys the decode; 0 is the first one, every later one a validated Retry's
    var claimed by remember { mutableStateOf<Retry?>(null) } // the Retry under way, from its tap until its attempt ended
    // An ordinary decode may read the cache. A validated Retry decodes afresh: the cache is shared by digest across the
    // connection, so another row can put a failure back between the tap's eviction and the new attempt's lookup. From its
    // first composition on, a Retry's attempt gives the decode below no cache: it makes no lookup and caches its own result.
    CompositionLocalProvider(LocalThumbCache provides cache.takeIf { attempt == 0 }) {
        val decoded = key(attempt) {
            // The Retry that started this decode, taken once when its attempt is first composed (null: the first decode).
            val started = remember { Snapshot.withoutReadObservation { claimed } }
            val d = rememberDecoded(key) {
                val file = withContext(io) { store?.file(digest) }
                val result = if (file == null) {
                    Decoded.Failed(ImageFailure.UNREADABLE)
                } else {
                    decodeBounded(context, ImageInput.Stored(file), ROW_SIDE, limits = AgentRowLimits)
                }
                if (started != null) cache?.put(key, result) // a Retry's attempt caches its own; BUSY never happens to a stored file
                result
            }
            if (started != null) {
                // Its decode found no picture: the bound bytes are wrong. Evict the failure just cached, so a new binding of
                // the same digest decodes again, then repair against the generation read at that tap.
                if ((d as? Decoded.Failed)?.reason == ImageFailure.NOT_AN_IMAGE) {
                    LaunchedEffect(Unit) {
                        cache?.remove(key)
                        attachments.repair(replyKey, path, digest, started.generation)
                    }
                }
                // Its result is drawn, so that attempt ended: a later tap is admitted.
                if (d != null) SideEffect { if (claimed === started) claimed = null }
            }
            d
        }
        val retry: () -> Unit = {
            if (claimed == null) {
                val started = Retry(attachments.generation(replyKey, path)) // read before anything suspends
                claimed = started // synchronously: further taps do nothing until that attempt ended
                cache?.remove(key)
                scope.launch {
                    if (withContext(io) { store?.read(digest) } != null) {
                        attempt++ // only now: no decode starts before the file is validated
                    } else {
                        cache?.remove(key)
                        attachments.repair(replyKey, path, digest, started.generation)
                        claimed = null // that attempt ended
                    }
                }
            }
        }
        val openViewer = open?.let { o -> { o(ViewerImage.Stored(digest)) } }
        when (decoded) {
            null -> FileTile(path, R.string.attachment_loading)
            is Decoded.Ok -> PictureTile(decoded.bitmap, path, openViewer)
            is Decoded.Failed -> if (decoded.reason == ImageFailure.TOO_LARGE) {
                FileTile(path, R.string.attachment_preview_too_large, onOpen = openViewer)
            } else {
                FileTile(path, R.string.attachment_failed, onRetry = retry)
            }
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
