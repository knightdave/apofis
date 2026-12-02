package xyz.rycerz.apofis.ui.theme

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp

/**
 * Pointers that went down on an element that owns sideways drags (a sideways scroller that can scroll, an editable
 * field). The push drawer reads this when the same down reaches it (children see an event first) and leaves that whole
 * gesture alone, whatever its angle and whatever happens to the element meanwhile.
 * shortcut: one set for the process, keyed by pointer id; two windows reusing an id at once could collide, never seen with one drawer.
 */
internal object SidewaysClaims {
    private val claimed = HashSet<PointerId>()

    fun isClaimed(id: PointerId): Boolean = id in claimed

    fun claim(id: PointerId) {
        claimed += id
    }

    fun release(id: PointerId) {
        claimed -= id
    }
}

/**
 * This element owns every sideways drag that starts on it, while [owns] says so at the down: the push drawer never
 * moves for that gesture.
 */
fun Modifier.claimSideways(owns: () -> Boolean = { true }): Modifier = pointerInput(Unit) {
    awaitEachGesture {
        val id = awaitFirstDown(requireUnconsumed = false).id
        if (!owns()) return@awaitEachGesture
        SidewaysClaims.claim(id)
        try {
            do {
                val event = awaitPointerEvent()
            } while (event.changes.any { it.id == id && it.pressed })
        } finally {
            SidewaysClaims.release(id)
        }
    }
}

/**
 * A long press on this element, for [onLongPress] to take or refuse. One finger stays within the touch slop of its
 * down for the long-press timeout; until then nothing is called and nothing is consumed. The press is cancelled, and
 * the rest of that gesture never fires, when the finger lifts, moves past the slop (any sample of a batched move
 * counts, not only its last), is cancelled, another finger is down anywhere in this window (also on another element: a
 * gesture that starts with a second finger never starts; a finger in another window, such as the keyboard, is not
 * seen), or another handler consumes a change of it (also later, as a handler below this element may in its own Final
 * pass, after this element has read it). At the timeout [onLongPress] says whether the screen took it. If not, nothing
 * else happens and nothing is consumed. If so, every further change of the gesture is consumed before any child sees it
 * (the Initial pass) until all fingers are up: a link under the finger does not open on that release and nothing
 * scrolls. A press never starts from a down outside this element's own rectangle (Compose also hands a node smaller
 * than the minimum touch target a contact near it: the gap beside a short text is no part of the text, and for a bubble
 * the rectangle is the padded box; a hold that starts outside this element's rectangle is not this element's: inside a
 * link's finger target it is the link's and opens it on release), nor from a down an ancestor has already consumed
 * (a list that this touch stops: the touch means stop). A link is not such a case: it is a child of the text and takes
 * its down in the Main pass, after this element has read the down in the Initial pass, so a gesture that starts on a
 * link presses like any other. This element never consumes the down. No semantics.
 */
internal fun Modifier.textLongPress(onLongPress: () -> Boolean): Modifier = pointerInput(onLongPress) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        if (currentEvent.hasOtherFinger(down.id)) return@awaitEachGesture
        val at = down.position
        if (down.isConsumed || at.x < 0f || at.y < 0f || at.x >= size.width || at.y >= size.height) return@awaitEachGesture
        val slop = viewConfiguration.touchSlop
        val away = { p: Offset -> (p - down.position).getDistance() > slop }
        var last: PointerInputChange? = null // the last change after the down: a handler below this one may still consume it
        val cancelled = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull { it.id == down.id }
                val over = last?.isConsumed == true || change == null || !change.pressed || event.hasOtherFinger(down.id) ||
                    away(change.position) || change.historical.any { away(it.position) } // a batch may have left the slop and come back
                last = change
                val taken = !over && awaitPointerEvent(PointerEventPass.Final).changes.any { it.id == down.id && it.isConsumed }
            } while (!over && !taken)
            true
        }
        if (cancelled != null || last?.isConsumed == true || !onLongPress()) return@awaitEachGesture
        do {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            event.changes.forEach { it.consume() }
        } while (event.changes.any { it.pressed })
    }
}

/**
 * Another finger is down besides [id]. A touch event carries every finger of its touch sequence, so its count also sees
 * a finger that went down on a sibling (whose changes never reach this element's) and a down that is not the first of
 * the sequence. A synthetic event has no touch event behind it, so the changes delivered here count too.
 */
private fun PointerEvent.hasOtherFinger(id: PointerId): Boolean = (motionEvent?.pointerCount ?: 1) > 1 || changes.any { it.id != id && it.pressed }

/**
 * The one rule for every sideways scroller: it scrolls, and owns the swipe, only when its measured range is known (not
 * the unmeasured Int.MAX_VALUE) and larger than a 2 dp rounding tolerance ([tolerancePx]).
 */
internal fun ScrollState.scrollsSideways(tolerancePx: Float): Boolean = maxValue != Int.MAX_VALUE && maxValue > tolerancePx

/**
 * A sideways scroller (code row, table, approval command) under [scrollsSideways]: the same answer drives scrolling
 * (read in composition) and the claim (read live at the down). A disabled horizontalScroll still measures and publishes
 * its range, so the answer cannot flip back and forth.
 */
fun Modifier.sidewaysScroll(state: ScrollState, density: Density): Modifier {
    val tolerance = with(density) { 2.dp.toPx() }
    return claimSideways { state.scrollsSideways(tolerance) }.horizontalScroll(state, enabled = state.scrollsSideways(tolerance))
}
