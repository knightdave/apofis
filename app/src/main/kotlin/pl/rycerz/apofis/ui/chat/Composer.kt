package pl.rycerz.apofis.ui.chat

import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.offset
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import pl.rycerz.apofis.R
import pl.rycerz.apofis.chat.DraftImage
import pl.rycerz.apofis.ui.image.ImagePlaceholder
import pl.rycerz.apofis.ui.image.ImageThumb
import pl.rycerz.apofis.ui.image.LocalImageOpen
import pl.rycerz.apofis.ui.image.ViewerImage
import pl.rycerz.apofis.ui.theme.ApofisIconButton
import pl.rycerz.apofis.ui.theme.ApofisTheme
import pl.rycerz.apofis.ui.theme.BackdropState
import pl.rycerz.apofis.ui.theme.EaseOutCubic
import pl.rycerz.apofis.ui.theme.Motion
import pl.rycerz.apofis.ui.theme.disabledFill
import pl.rycerz.apofis.ui.theme.frostedGlass
import pl.rycerz.apofis.ui.theme.wash
import kotlin.math.ceil
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

// Test tags (end-to-end tests find the buttons by these ids).
internal const val SEND_TAG = "composer.send"
internal const val STOP_TAG = "composer.stop"
internal const val FIELD_TAG = "composer.field"
internal const val MODEL_TAG = "composer.model"
internal const val SPEAK_TAG = "composer.speak"

/** The card's outer margin above and below; the chat's bottom fade ends at the card's bottom edge (ChatScreen). */
internal val COMPOSER_MARGIN = 8.dp
private val CARD_PADDING = 8.dp

/** Whether the main button works: a send in flight ([busy]) blocks another send or steer, never Stop. Drawing only. */
internal fun primaryEnabled(mode: ComposerMode, busy: Boolean) = when (mode) {
    ComposerMode.SEND_DISABLED -> false
    ComposerMode.SEND, ComposerMode.STEER, ComposerMode.SEND_AFTER, ComposerMode.ANSWER -> !busy
    ComposerMode.STOP -> true
}

/** The expand button shows once the text is three lines tall, and always while expanded (it collapses). */
internal fun showsExpand(lineCount: Int, expanded: Boolean): Boolean = expanded || lineCount >= 3

/** What an Enter key event does: goes to the field, attempts a send, or is consumed. */
internal enum class EnterKey { FIELD, SEND, CONSUME }

/**
 * Stateless. With Enter to send off, or for any other key, the field gets it. On: a first key-down without Shift attempts
 * a send (consumed whether the holder accepts or not), a first key-down with Shift goes to the field (a newline), and
 * every repeat and key-up of Enter is consumed, so a held key never sends twice nor types a newline.
 */
internal fun enterKey(enterToSend: Boolean, enter: Boolean, down: Boolean, repeatCount: Int, shift: Boolean): EnterKey = when {
    !enterToSend || !enter -> EnterKey.FIELD
    down && repeatCount == 0 -> if (shift) EnterKey.FIELD else EnterKey.SEND
    else -> EnterKey.CONSUME
}

/** A window lower than this above the keyboard (landscape with it open) has no top bar, and the composer keeps to itself. */
internal val LOW_BAND = 240.dp

/**
 * The composer: a glass card with the strip of draft [images] (each with a remove control, [onRemoveImage], disabled
 * while [busy]) over the field, with Plus (the photo picker, [onAttach]; disabled unless [attachEnabled]) before it and
 * Expand over the actions after it (Stop before the primary button while steering, answering or sending after the reply,
 * else the microphone, [onSpeak]; null: there is none). While the user speaks, [bar] stands in the field's place.
 *
 * With a [model] the card has two lines while the user is typing: the text above, and under it Plus, the model button
 * ([onModel]) and the actions, which keep their places in the card's lower corners. Typing is having the focus anywhere
 * in the composer ([focused]; so a hardware keyboard reaches the button) until the keyboard is closed; an edit after that
 * (a floating or a hardware keyboard) is typing again. Not for an answer: that goes to the run that asked. [onTyping] is
 * called whenever typing starts.
 *
 * The text is the holder's [draft]; only user edits call [onDraftChange]. [onSend] asks the holder and returns whether
 * it took the draft; only then the composer collapses. The button, the IME action (only with [enterToSend]) and
 * hardware Enter (see [enterKey]) all go through it. [busy]: see [primaryEnabled]; the field also takes no edits then.
 * [focusRequester] focuses the field. [settled] ([rememberSettled]) is asked by the actions that can appear under a
 * finger: Stop, which stands where Send or the microphone was, the microphone, which comes back where the bar's check was,
 * and every way of sending an answer.
 *
 * Collapsed, the text shows 1 to 5 lines; [expanded], the composer takes all the height it is given. In a short window
 * the text's lines come before the card's padding and margins, then those before the strip. In a [low] one the text
 * shows two lines at most and there is no Expand. The second line needs [room]: the height the composer may count on.
 */
@Composable
internal fun Composer(
    draft: String,
    mode: ComposerMode,
    onDraftChange: (String, String) -> Unit, // the text the edit was made on, then the new one
    onSend: () -> Boolean,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
    busy: Boolean = false,
    enterToSend: Boolean = false,
    expanded: Boolean = false,
    onExpandedChange: (Boolean) -> Unit = {},
    backdrop: BackdropState? = null,
    settled: () -> Boolean = { true },
    images: List<DraftImage> = emptyList(),
    attachEnabled: Boolean = true,
    onAttach: () -> Unit = {},
    onRemoveImage: (Long) -> Unit = {},
    focusRequester: FocusRequester = remember { FocusRequester() },
    focused: Boolean = false,
    model: ModelLabel? = null,
    onModel: () -> Unit = {},
    onTyping: () -> Unit = {},
    low: Boolean = false,
    room: Dp = Dp.Infinity,
    onSpeak: (() -> Unit)? = null,
    bar: (@Composable () -> Unit)? = null,
) {
    val shape = RoundedCornerShape(20.dp)
    val scheme = MaterialTheme.colorScheme
    val colors = ApofisTheme.colors
    val style = MaterialTheme.typography.bodyLarge.copy(color = scheme.onSurface)
    val submit = { if ((mode != ComposerMode.ANSWER || settled()) && onSend()) onExpandedChange(false) }
    var lines by remember { mutableIntStateOf(1) }
    val manyLines by remember { derivedStateOf { showsExpand(lines, expanded = false) } }
    val density = LocalDensity.current
    val line = with(density) { lineHeightPx(style) }
    val padding = with(density) { fieldPaddingPx(line) }
    val pad = with(density) { padding.toDp() / 2 }
    val hint = if (mode == ComposerMode.ANSWER) R.string.chat_clarify_hint else R.string.chat_message_hint
    var closed by remember { mutableStateOf(false) } // the keyboard was closed and nothing typed since
    var inField by remember { mutableStateOf(false) }
    val edited: (String, String) -> Unit = { was, text ->
        closed = false
        onDraftChange(was, text)
    }
    val keyboard = keyboardOpens()
    LaunchedEffect(focused) {
        closed = false
        if (focused) snapshotFlow { keyboard.value }.dropWhile { !it }.collect { closed = !it && inField } // it also closes when the focus goes on to a button
    }
    val typing = focused && !closed && model != null && mode != ComposerMode.ANSWER
    val typingNow by rememberUpdatedState(onTyping)
    var two by remember { mutableStateOf(false) } // the second line is wanted
    LaunchedEffect(typing) {
        if (typing) {
            typingNow()
            withTimeoutOrNull(KEYBOARD_WAIT) { snapshotFlow { keyboard.value }.first { it } } // then its height is known, and whether the line has room above it
        }
        two = typing
    }
    // A full line has no room to move to its place.
    val second by animateFloatAsState(if (two) 1f else 0f, if (two && lines > 1) snap() else tween(Motion.COMPOSER_TYPING, easing = EaseOutCubic), label = "second line")
    val strip = if (images.isEmpty()) 0.dp else REMOVE_RISE + DRAFT_THUMB + STRIP_GAP
    // The text's 1 to 5 lines, with the field's padding; the text rounds each line up to a whole pixel.
    val text = with(density) { (ceil(line).toInt() * lines.coerceIn(1, 5) + padding).toDp() }
    val secondFits = !low && room - text - COMPOSER_MARGIN * 4 - strip >= 48.dp
    val secondLine = secondFits && two
    val progress = if (secondFits) second else 0f
    val tools = 48.dp * progress
    val open = expanded && !low
    val wantsExpand = !low && (expanded || manyLines)
    val expandWidth = if (wantsExpand) 48.dp else 0.dp
    val stopBeside = mode == ComposerMode.STEER || mode == ComposerMode.SEND_AFTER || mode == ComposerMode.ANSWER
    val actions = if (stopBeside || onSpeak != null) 96.dp else 48.dp

    val row = if (wantsExpand && tools == 0.dp) 96.dp else 48.dp + tools // the least the field's row takes
    val least = if (bar != null) 48.dp else maxOf(text + tools, row) // and with the text's lines
    // The card's padding first, then its margins: each only as far as the text leaves room.
    Box(modifier.fillMaxWidth().padding(horizontal = MARGIN_X).roomyPadding(COMPOSER_MARGIN, least + COMPOSER_MARGIN * 2)) {
        Box(Modifier.matchParentSize().frostedGlass(backdrop, shape, colors.glassFill, colors.glassBorder)) // the card
        Column(
            Modifier
                .fillMaxWidth()
                .animateContentSize(if (open) tween(Motion.COMPOSER_EXPAND, easing = EaseOutCubic) else snap(), Alignment.BottomStart)
                .padding(horizontal = CARD_PADDING)
                .roomyPadding(COMPOSER_MARGIN, least),
        ) {
            val photos = rememberLazyListState()
            if (images.isNotEmpty()) {
                // Whole or not at all: a strip cut partway would cut its 48 dp remove targets. Lazy: a Put back may restore
                // many photos, and only the tiles on screen are composed (and decoded).
                // Expanded it is measured first, so it has to leave the text's lines their height.
                Box((if (open) Modifier else Modifier.weight(1f, fill = false)).wholeOrNothing(if (open) least else 0.dp).padding(bottom = STRIP_GAP)) {
                    LazyRow(Modifier.height(REMOVE_RISE + DRAFT_THUMB).semantics { traversalIndex = -2f }, state = photos, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        itemsIndexed(images, key = { _, image -> image.id }) { i, image -> DraftThumb(image, i, images.size, busy, onRemoveImage) }
                    }
                }
            }
            if (bar != null) bar() else Box((if (open) Modifier.weight(1f) else Modifier).fillMaxWidth().heightIn(min = row)) {
                // First, so that a hardware keyboard goes from left to right.
                ApofisIconButton(onClick = onAttach, contentDescription = stringResource(R.string.chat_attach), modifier = Modifier.align(Alignment.BottomStart), enabled = attachEnabled, visualSize = 24.dp) {
                    Icon(painterResource(R.drawable.lucide_plus), null, Modifier.size(20.dp), tint = colors.muted)
                }
                // The text starts right of Plus, and moves to the card's start as the second line comes.
                val start = if (secondLine) FIELD_INSET else 48.dp
                DraftField(
                    draft, edited, submit, busy, enterToSend, if (open) Int.MAX_VALUE else if (low) 2 else 5, style, pad, focusRequester, hint,
                    onFocus = { inField = it },
                    Modifier
                        .align(Alignment.BottomStart)
                        .padding(start = start, end = if (secondLine) expandWidth else actions, bottom = tools)
                        .offset(x = lerp(48.dp, FIELD_INSET, progress) - start)
                        .then(if (open) Modifier.fillMaxHeight() else Modifier),
                ) { lines = it }
                if (wantsExpand) {
                    ApofisIconButton(
                        modifier = Modifier.align(Alignment.TopEnd).wholeOrNothing(48.dp), // never over Send
                        onClick = { onExpandedChange(!expanded) },
                        contentDescription = stringResource(if (expanded) R.string.composer_collapse else R.string.composer_expand),
                        visualSize = 24.dp,
                    ) {
                        Icon(painterResource(if (expanded) R.drawable.lucide_minimize_2 else R.drawable.lucide_maximize_2), null, Modifier.size(16.dp), tint = colors.expandIcon)
                    }
                }
                Row(Modifier.align(Alignment.BottomEnd)) {
                    if (stopBeside) {
                        RoundButton(R.drawable.lucide_square, R.string.chat_stop, enabled = true, filled = false, tag = STOP_TAG, modifier = Modifier.onlySettled(settled), onClick = onStop)
                    } else if (onSpeak != null) {
                        ApofisIconButton(onClick = onSpeak, contentDescription = stringResource(R.string.chat_speak), modifier = Modifier.testTag(SPEAK_TAG).onlySettled(settled), enabled = attachEnabled, visualSize = 24.dp) {
                            Icon(painterResource(R.drawable.lucide_mic), null, Modifier.size(20.dp), tint = colors.muted)
                        }
                    }
                    PrimaryButton(mode, busy || mode == ComposerMode.ANSWER && draft.isBlank(), settled, submit, onStop = { if (settled()) onStop() })
                }
                if (secondLine && model != null) {
                    ModelButton(model, onModel, Modifier.align(Alignment.BottomStart).padding(start = 48.dp, end = actions + FIELD_INSET).graphicsLayer { alpha = progress })
                }
            }
        }
    }
}

/** All of the content where it fits with [spare] left, else none: not placed, so it is not drawn, touched or read. */
private fun Modifier.wholeOrNothing(spare: Dp) = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity))
    val fits = placeable.height <= constraints.maxHeight - spare.roundToPx()
    layout(placeable.width, if (fits) placeable.height else 0) { if (fits) placeable.place(0, 0) }
}

/** [most] above and below, as far as the height there is leaves [content] room. */
private fun Modifier.roomyPadding(most: Dp, content: Dp) = layout { measurable, constraints ->
    val pad = minOf(most.roundToPx(), (constraints.maxHeight - content.roundToPx()) / 2).coerceAtLeast(0)
    val placeable = measurable.measure(constraints.offset(vertical = -2 * pad))
    layout(placeable.width, placeable.height + 2 * pad) { placeable.place(0, pad) }
}

/** Field padding (above and below together): one line as tall as a 48 dp target, 4 to 14 dp a side (14 dp at scale 1). */
private fun Density.fieldPaddingPx(line: Float): Int = ceil(((48.dp.toPx() - line) / 2).coerceIn(4.dp.toPx(), 14.dp.toPx())).toInt() * 2 // each side a whole pixel, as Compose rounds it

internal fun Density.lineHeightPx(style: TextStyle): Float =
    if (style.lineHeight.isEm) style.lineHeight.value * style.fontSize.toPx() else style.lineHeight.toPx()

private const val KEYBOARD_WAIT = 200L // ms until typing goes on without a keyboard on the screen

/** Whether the keyboard is open or opening: known when it starts to move. False for one that covers nothing (floating, hardware). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun keyboardOpens(): State<Boolean> {
    val density = LocalDensity.current
    val end = WindowInsets.imeAnimationTarget
    return remember(end, density) { derivedStateOf { end.getBottom(density) > 0 } }
}

/** The chat's model and thinking level, right of Plus: a pill in a 48 dp target. What does not fit is cut from the name, down to [NAME_MIN], then from the level. */
@Composable
private fun ModelButton(model: ModelLabel, onClick: () -> Unit, modifier: Modifier) {
    val source = remember { MutableInteractionSource() }
    Box(
        modifier
            .testTag(MODEL_TAG)
            .heightIn(min = 48.dp)
            .clickable(source, null, onClickLabel = stringResource(R.string.model_change), role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        val style = MaterialTheme.typography.bodyMedium
        Layout(
            {
                Text(model.name ?: stringResource(R.string.model_default), style = style, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (model.level != null) Text(stringResource(reasoningLabel(model.level)), Modifier.padding(start = 6.dp), style = style, color = ApofisTheme.colors.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            },
            Modifier
                .clip(CircleShape)
                .heightIn(min = 36.dp)
                .background(ApofisTheme.colors.chipFill)
                .wash(source, CircleShape)
                .padding(horizontal = 14.dp),
        ) { parts, c ->
            val least = minOf(parts[0].maxIntrinsicWidth(c.maxHeight), NAME_MIN.roundToPx())
            val level = parts.getOrNull(1)?.measure(Constraints(maxWidth = (c.maxWidth - least).coerceAtLeast(0)))
            val name = parts[0].measure(Constraints(maxWidth = (c.maxWidth - (level?.width ?: 0)).coerceAtLeast(0)))
            val height = maxOf(name.height, c.minHeight)
            layout(name.width + (level?.width ?: 0), height) {
                name.placeRelative(0, (height - name.height) / 2)
                level?.placeRelative(name.width, (height - level.height) / 2)
            }
        }
    }
}

private val NAME_MIN = 72.dp

/**
 * The field: the holder's [draft] with the field's own selection, in a scope of its own, so moving the cursor recomposes
 * the field only. A change the field did not make (a palette fill, Put back, another buffer) puts the cursor at the end.
 * A send still takes the holder's text, and nothing reads the composing region. An edit is passed on with the text it was
 * made on, so two edits in one frame both reach the holder, one made on a text the holder has replaced changes nothing,
 * and a change of the selection alone is not an edit.
 */
@Composable
private fun DraftField(
    draft: String,
    onDraftChange: (String, String) -> Unit, // the text the edit was made on, then the new one
    submit: () -> Unit,
    busy: Boolean,
    enterToSend: Boolean,
    maxLines: Int,
    style: TextStyle,
    pad: Dp,
    focusRequester: FocusRequester,
    hint: Int,
    onFocus: (Boolean) -> Unit,
    modifier: Modifier,
    onLines: (Int) -> Unit,
) {
    var own by remember { mutableStateOf(TextFieldValue(draft, TextRange(draft.length))) }
    val seen = remember { arrayOf(draft) } // not state: only the holder's last text
    val was = remember { arrayOf(draft) } // the text the next edit is made on: the one drawn, then the last edit's
    was[0] = draft
    if (draft != seen[0]) {
        seen[0] = draft
        if (draft != own.text) own = TextFieldValue(draft, TextRange(draft.length))
    }
    BasicTextField(
        own.copy(text = draft),
        { v ->
            // While [busy] it shows the text being stored, which no keystroke may change. Not readOnly: that closes the keyboard.
            if (!busy || v.text == draft) {
                own = v
                val before = was[0]
                was[0] = v.text
                if (v.text != before) onDraftChange(before, v.text)
            }
        },
        modifier
            .fillMaxWidth()
            .focusRequester(focusRequester)
            .onFocusChanged { onFocus(it.isFocused) }
            .semantics { traversalIndex = -1f } // read before the buttons
            .testTag(FIELD_TAG)
            .onPreviewKeyEvent { e ->
                val enter = e.key == Key.Enter || e.key == Key.NumPadEnter
                when (enterKey(enterToSend, enter, e.type == KeyEventType.KeyDown, e.nativeKeyEvent.repeatCount, e.isShiftPressed)) {
                    EnterKey.FIELD -> false
                    EnterKey.SEND -> true.also { submit() }
                    EnterKey.CONSUME -> true
                }
            },
        textStyle = style,
        keyboardOptions = KeyboardOptions(imeAction = if (enterToSend) ImeAction.Send else ImeAction.Default),
        keyboardActions = KeyboardActions(onSend = { if (enterToSend) submit() }),
        maxLines = maxLines,
        onTextLayout = { onLines(it.lineCount) },
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        decorationBox = { inner ->
            Box(Modifier.padding(start = 4.dp, top = pad, bottom = pad)) {
                if (draft.isEmpty()) Text(stringResource(hint), style = MaterialTheme.typography.bodyLarge, color = ApofisTheme.colors.muted)
                inner()
            }
        },
    )
}

private val FIELD_INSET = 4.dp // the text above the second line starts this far inside the card's padding
private val DRAFT_THUMB = 88.dp
private val STRIP_GAP = 8.dp // between the strip and the field's row
// The remove target rises this far above its photo, so the 48 dp target ends above the photo's centre (a tap there opens it).
private val REMOVE_RISE = 11.dp

/**
 * One draft photo: ready (opens the viewer when the chat provides one), processing (the spinner) or failed (the
 * placeholder), with its remove control at the top end: an 18 dp chip 4 dp from the corner, in a 48 dp target that
 * rises [REMOVE_RISE] above the photo; disabled while [busy].
 */
@Composable
private fun DraftThumb(image: DraftImage, index: Int, count: Int, busy: Boolean, onRemove: (Long) -> Unit) {
    val colors = ApofisTheme.colors
    val open = LocalImageOpen.current
    Box {
        Box(Modifier.padding(top = REMOVE_RISE).size(DRAFT_THUMB)) {
            val digest = image.digest
            if (image.processing) {
                Box(Modifier.matchParentSize().clip(MaterialTheme.shapes.small), contentAlignment = Alignment.Center) {
                    ImagePlaceholder(Modifier.matchParentSize(), stringResource(R.string.chat_image_processing), glyph = false, glyphSize = 0.dp)
                    Spinner(24.dp, MaterialTheme.colorScheme.primary)
                }
            } else {
                ImageThumb(digest, DRAFT_THUMB, stringResource(R.string.chat_image, index + 1, count), if (digest != null && open != null) ({ open(ViewerImage.Stored(digest)) }) else null)
            }
        }
        ApofisIconButton(
            onClick = { onRemove(image.id) },
            contentDescription = stringResource(R.string.chat_image_remove),
            modifier = Modifier.align(Alignment.TopEnd),
            enabled = !busy,
            visualSize = 48.dp,
        ) {
            Box(Modifier.fillMaxSize().padding(top = REMOVE_RISE + 4.dp, end = 4.dp), contentAlignment = Alignment.TopEnd) {
                Box(Modifier.size(18.dp).background(colors.thumbChip, CircleShape), contentAlignment = Alignment.Center) {
                    Icon(painterResource(R.drawable.lucide_x), null, Modifier.size(12.dp), tint = colors.thumbChipGlyph)
                }
            }
        }
    }
}

internal val MARGIN_X = 12.dp // the card's side margin; the slash palette uses it too

/** The primary button: Send, Steer, Answer or Stop, one stable control (one focus target, one labelled node) whatever the mode. */
@Composable
private fun PrimaryButton(mode: ComposerMode, busy: Boolean, settled: () -> Boolean, submit: () -> Unit, onStop: () -> Unit) {
    val stop = mode == ComposerMode.STOP
    val label = when (mode) {
        ComposerMode.STEER -> R.string.chat_steer
        ComposerMode.STOP -> R.string.chat_stop
        ComposerMode.SEND_AFTER -> R.string.chat_send_after
        ComposerMode.ANSWER -> R.string.chat_answer
        else -> R.string.chat_send
    }
    RoundButton(
        if (stop) R.drawable.lucide_square else R.drawable.lucide_arrow_up,
        label,
        enabled = primaryEnabled(mode, busy),
        tag = if (stop) STOP_TAG else SEND_TAG,
        modifier = if (stop || mode == ComposerMode.ANSWER) Modifier.onlySettled(settled) else Modifier, // these two can appear under a finger
        onClick = if (stop) onStop else submit,
    )
}

/** A 32 dp circle with an 18 dp glyph inside a 48 dp touch target; the glyph swaps with a scale and fade. */
@Composable
internal fun RoundButton(@DrawableRes icon: Int, label: Int, enabled: Boolean, tag: String, modifier: Modifier = Modifier, filled: Boolean = true, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val fill = if (enabled && filled) scheme.primary else Color.Transparent
    // Disabled: the button fades the opaque glyph to 0.38, drawn over the 0.12 fill behind it (outside that fade).
    val tint = when {
        !enabled -> scheme.onSurface
        filled -> scheme.onPrimary
        else -> scheme.primary
    }
    Box(contentAlignment = Alignment.Center) {
        if (!enabled) Box(Modifier.size(32.dp).background(scheme.disabledFill, CircleShape))
        ApofisIconButton(onClick = onClick, contentDescription = stringResource(label), modifier.testTag(tag), enabled = enabled, visualSize = 32.dp) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(fill, CircleShape)
                    .then(if (filled) Modifier else Modifier.border(1.5.dp, scheme.primary, CircleShape)),
                contentAlignment = Alignment.Center,
            ) {
                val swap = tween<Float>(Motion.GLYPH_SWAP, easing = EaseOutCubic)
                AnimatedContent(icon, transitionSpec = { (scaleIn(swap, 0.6f) + fadeIn(swap)) togetherWith (scaleOut(swap, 0.6f) + fadeOut(swap)) }, label = "glyph") {
                    Icon(painterResource(it), contentDescription = null, Modifier.size(18.dp), tint = tint)
                }
            }
        }
    }
}
