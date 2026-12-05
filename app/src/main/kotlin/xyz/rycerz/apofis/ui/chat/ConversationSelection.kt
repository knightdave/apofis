@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")

package xyz.rycerz.apofis.ui.chat

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.text.selection.LocalSelectionRegistrar
import androidx.compose.foundation.text.selection.Selection
import androidx.compose.foundation.text.selection.SelectionRegistrarImpl
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.foundation.text.selection.rememberSelectionState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.copyText
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setSelection
import androidx.compose.ui.semantics.textSelectionRange
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import xyz.rycerz.apofis.ui.theme.shortTapUp

internal class ActiveConversationSelection(val available: () -> Boolean = { true }) {
    var current by mutableStateOf<SelectionState?>(null)
    val hasSelection get() = current != null

    fun clear() { current?.clear() }
}

internal val LocalConversationSelection = staticCompositionLocalOf<ActiveConversationSelection?> { null }
internal val LocalSelectableBody = staticCompositionLocalOf<SelectionState?> { null }

internal class ExcerptLayout {
    var result by mutableStateOf<TextLayoutResult?>(null, referentialEqualityPolicy())
}

@Composable
internal fun rememberExcerptLayout(text: String) = remember(text) { ExcerptLayout() }

/** Foundation 1.13 exposes selected text publicly, but only its registrar has the local
 * offsets painted by the handles. Read those anchors for both touch and service selection.
 */
@Composable
internal fun Modifier.accessibleExcerpt(layout: ExcerptLayout): Modifier {
    val state = LocalSelectableBody.current ?: return this
    val owner = LocalConversationSelection.current
    val registrar = LocalSelectionRegistrar.current as? SelectionRegistrarImpl ?: return this
    val context = LocalContext.current
    fun leaf() = layout.result?.layoutInput?.text?.let { measured ->
        registrar.selectables.singleOrNull { it.getText() === measured }
    }
    fun range(): TextRange? {
        val selections = registrar.subselections
        val id = leaf()?.selectableId ?: return null
        return selections[id]?.let { TextRange(it.start.offset, it.end.offset) }
    }
    return semantics {
        val local = range()
        if (local != null) textSelectionRange = local
        setSelection { start, end, _ ->
            if (owner?.available?.invoke() == false) return@setSelection false
            if (start == -1 && end == -1) {
                if (range() != null) state.clear()
                return@setSelection true
            }
            val measured = layout.result ?: return@setSelection false
            val text = measured.layoutInput.text
            if (start !in 0..text.length || end !in 0..text.length) return@setSelection false
            val ordered = state.getSelectableTexts()
            val index = ordered.indices.singleOrNull { ordered[it] === text } ?: return@setSelection false
            val base = ordered.take(index).sumOf { it.length }
            if (owner?.current !== state) owner?.clear()
            if (index > 0 && (start == 0 || end == 0)) {
                // Global offset zero of a later leaf also denotes the end of its predecessor.
                val id = leaf()?.selectableId ?: return@setSelection false
                fun anchor(offset: Int) = Selection.AnchorInfo(measured.getBidiRunDirection(offset), offset, id)
                state.manager?.setSelection(Selection(anchor(start), anchor(end), start > end))
            } else {
                state.select(TextRange(base + start, base + end))
            }
            range() == TextRange(start, end)
        }
        if (local != null && !local.collapsed) copyText {
            if (owner?.available?.invoke() == false || range()?.collapsed != false) return@copyText false
            // Same extractor as stock keyboard and toolbar Copy: no separator after the last nonempty leaf.
            val excerpt = state.manager?.getSelectedText()?.text
            if (excerpt.isNullOrEmpty()) return@copyText false
            try {
                context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(null, excerpt))
                state.clear()
                true
            } catch (_: RuntimeException) {
                false
            }
        }
    }
}

@Composable
internal fun ConversationSelection(content: @Composable () -> Unit) {
    val state = rememberSelectionState()
    val owner = LocalConversationSelection.current ?: remember { ActiveConversationSelection() }
    if (state.selection != null) {
        DisposableEffect(state, owner) {
            owner.current = state
            onDispose { if (owner.current === state) owner.current = null }
        }
    }
    CompositionLocalProvider(LocalSelectableBody provides state) {
        SelectionContainer(state, content = content)
    }
}

/** Observe a tap anywhere in this chat without stealing it from the composer, a link or a row action. */
internal fun Modifier.dismissSelectionOnTap(selected: ActiveConversationSelection?): Modifier {
    if (selected == null) return this
    return pointerInput(selected) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (shortTapUp(down, PointerEventPass.Initial) != null) selected.clear()
        }
    }
}
