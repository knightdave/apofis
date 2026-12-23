package pl.rycerz.apofis.ui.chat

import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import pl.rycerz.apofis.ui.theme.Motion

/**
 * Keeps the end of the reversed list in view while the reader is there, and holds the scroll button's state. A drag
 * lets go at once; a scroll that comes to rest within 56 dp of the end takes hold again, farther away it does not.
 */
@Stable
internal class Follower(private val list: LazyListState) {
    // Not before the first layout with rows says so: a restored position many screens up is a reader's.
    var following = false
    var recentlyScrolled by mutableStateOf(false)
    var dismissed by mutableStateOf(false) // the button was tapped: hidden until the next scroll rests
    val buttonVisible by derivedStateOf { !dismissed && list.canScrollBackward && (list.isScrollInProgress || recentlyScrolled) }

    /** Called once a change of rows is applied and before the list measures it. Never against another scroll. */
    fun pin() {
        if (following && !list.isScrollInProgress) list.requestScrollToItem(0)
    }
}

@Composable
internal fun rememberFollow(list: LazyListState): Follower {
    val follower = remember(list) { Follower(list) }
    val threshold = with(LocalDensity.current) { 56.dp.toPx() }
    LaunchedEffect(follower) {
        fun atEnd() = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == 0 }?.let { -it.offset <= threshold } == true
        // The first layout that shows rows: an empty one (the transcript still loading) decides nothing.
        snapshotFlow { list.layoutInfo.viewportSize.height > 0 && list.layoutInfo.totalItemsCount > 0 }.first { it }
        follower.following = atEnd()
        snapshotFlow { list.isScrollInProgress }.drop(1).collectLatest { scrolling -> // the first value is not a rest
            if (scrolling) {
                follower.recentlyScrolled = true
                return@collectLatest
            }
            follower.following = atEnd()
            follower.dismissed = false
            if (list.canScrollBackward) delay(Motion.SCROLL_BUTTON_HIDE.toLong()) // cancelled by the next scroll
            follower.recentlyScrolled = false
        }
    }
    LaunchedEffect(follower) {
        list.interactionSource.interactions.collect { if (it is DragInteraction.Start) follower.following = false }
    }
    return follower
}
