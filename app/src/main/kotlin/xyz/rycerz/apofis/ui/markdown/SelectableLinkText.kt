package xyz.rycerz.apofis.ui.markdown

import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text as semanticsText
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt
import xyz.rycerz.apofis.ui.chat.LocalSelectableBody

/**
 * The link drawn under [point]: a character of the link, on the line at [point], whose own box holds it. Every box of
 * the link's part of that line is tested, not only the boxes beside the nearest caret: a cluster drawn as one glyph may
 * give its whole width to one character and none to the others, and bidi reorders boxes. The gap between the parts of
 * a wrapped or reordered link, the space at a soft break, and plain text inside the link's bounds hold no box of it.
 */
private fun TextLayoutResult.linkAt(point: Offset, links: List<MdSpan>): MdSpan? {
    val length = layoutInput.text.length
    if (length == 0 || lineCount == 0) return null
    val line = getLineForVerticalPosition(point.y)
    if (point.y < getLineTop(line) || point.y >= getLineBottom(line)) return null
    val start = getLineStart(line)
    val end = minOf(getLineEnd(line, visibleEnd = true), length)
    return links.firstOrNull { link ->
        (maxOf(link.start, start) until minOf(link.end, end)).any { getBoundingBox(it).contains(point) }
    }
}

// The stock text detector sees Main before this modifier and consumes a repeat-tap up.
// Leave the down and all movement available to selection and scrolling. Check each press
// after Main, then arbitrate the release before the text resolves it as a double tap.
private suspend fun AwaitPointerEventScope.linkRelease(down: PointerInputChange): PointerInputChange? {
    while (true) {
        val pressed = awaitPointerEvent(PointerEventPass.Final).changes.singleOrNull() ?: return null
        if (pressed.isConsumed || pressed.id != down.id) return null
        val change = awaitPointerEvent(PointerEventPass.Initial).changes.singleOrNull() ?: return null
        if (change.isConsumed || change.id != down.id ||
            change.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis ||
            (change.position - down.position).getDistance() > viewConfiguration.touchSlop
        ) return null
        if (!change.pressed) return change
    }
}

private val activationKeys = setOf(Key.Enter, Key.NumPadEnter, Key.DirectionCenter, Key.Spacebar)

/**
 * The text keeps the press and drag for native selection. Each link has an independent focus and
 * accessibility target over its laid-out range. Only a short tap beginning and ending on the same
 * link opens it; a link's stock clickable child would consume the down before text selection saw it.
 */
@Composable
internal fun SelectableLinkText(
    text: MdText,
    links: List<MdSpan>,
    layout: () -> TextLayoutResult?,
    tones: LinkTones,
    accessibleText: AnnotatedString,
    onLink: (String) -> Unit,
    modifier: Modifier,
    drawText: @Composable (Modifier) -> Unit,
) {
    val selection = LocalSelectableBody.current
    val open by rememberUpdatedState(onLink)
    // The gesture loop outlives a composition: read the layout of the latest one, not the one it started in.
    val laidOut by rememberUpdatedState(layout)
    var pressed by remember(text) { mutableStateOf<MdSpan?>(null) }
    var focused by remember(text) { mutableStateOf<MdSpan?>(null) }
    Box(modifier) {
        drawText(Modifier.semantics { semanticsText = accessibleText }.pointerInput(text, selection) {
            awaitEachGesture {
                val down = awaitFirstDown()
                val link = laidOut()?.linkAt(down.position, links) ?: return@awaitEachGesture
                pressed = link
                try {
                    val up = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                        linkRelease(down)
                    }
                    if (up != null && laidOut()?.linkAt(up.position, links) == link) {
                        up.consume()
                        selection?.clear()
                        open(checkNotNull(link.url))
                    }
                } finally {
                    pressed = null
                }
            }
        }.drawBehind {
            val span = pressed ?: focused
            if (span != null) {
                val current = layout()
                if (current != null && current.layoutInput.text.text == text.text) {
                    drawPath(current.getPathForRange(span.start, span.end), if (pressed != null) tones.pressed else tones.focused)
                }
            }
        })
        val current = layout()
        if (current != null && current.layoutInput.text.text == text.text) {
            // Absolute coordinates from TextLayoutResult, including when the paragraph is RTL.
            Box(Modifier.matchParentSize(), contentAlignment = AbsoluteAlignment.TopLeft) {
                for (link in links) key(link) {
                    val url = checkNotNull(link.url)
                    val bounds = current.getPathForRange(link.start, link.end).getBounds()
                    val density = LocalDensity.current
                    var held by remember { mutableStateOf<Key?>(null) }
                    Spacer(Modifier
                        .absoluteOffset { IntOffset(bounds.left.roundToInt(), bounds.top.roundToInt()) }
                        .size(with(density) { bounds.width.toDp() }, with(density) { bounds.height.toDp() })
                        .onFocusChanged {
                            if (it.isFocused) focused = link else {
                                if (focused == link) focused = null
                                held = null
                            }
                        }
                        .onKeyEvent { event ->
                            if (event.key !in activationKeys) return@onKeyEvent false
                            if (event.type == KeyEventType.KeyDown) held = event.key
                            if (event.type == KeyEventType.KeyUp && held == event.key) {
                                held = null
                                open(url)
                            }
                            true
                        }
                        .focusable()
                        .semantics {
                            contentDescription = text.text.substring(link.start, link.end)
                            onClick(label = url) {
                                open(url)
                                true
                            }
                        })
                }
            }
        }
    }
}
