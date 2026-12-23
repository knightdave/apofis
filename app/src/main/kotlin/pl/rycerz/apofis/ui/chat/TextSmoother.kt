package pl.rycerz.apofis.ui.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import pl.rycerz.apofis.ui.text.graphemeCut
import pl.rycerz.apofis.ui.theme.Motion

/** Characters: a larger backlog is shown at once, so the reveal never lags far behind a burst. */
private const val SMOOTH_LAG_BUDGET = 1200

/** How much of [text] shows one tick after [shown] characters did: a quarter of the rest, at a grapheme boundary. */
internal fun nextShown(text: String, shown: Int): Int {
    val behind = text.length - shown
    if (behind > SMOOTH_LAG_BUDGET) return text.length
    return graphemeCut(text, shown, shown + minOf(behind, maxOf(2, behind / 4)), up = true)
}

/**
 * The live reply's text as shown: [target] revealed in slices, one every [Motion.SMOOTH_TICK] ms while behind. The first
 * composition for a run shows what it has at once (nothing replays after a rotation), and so does [snap] (polling,
 * reduced motion, a terminal run, the live reply off screen), which also stays shown once it is turned off again.
 */
@Composable
internal fun rememberSmoothedText(runId: String, target: String, snap: Boolean): String {
    var shown by remember(runId) { mutableIntStateOf(target.length) }
    val latest by rememberUpdatedState(target)
    SideEffect { if (snap || shown > target.length) shown = target.length }
    LaunchedEffect(runId, snap) {
        while (!snap) {
            snapshotFlow { shown < latest.length }.first { it }
            delay(Motion.SMOOTH_TICK.toLong())
            if (shown < latest.length) shown = nextShown(latest, shown)
        }
    }
    return if (snap) target else target.take(shown)
}
