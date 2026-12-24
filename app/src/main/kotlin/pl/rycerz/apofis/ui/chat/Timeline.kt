package pl.rycerz.apofis.ui.chat

import androidx.annotation.StringRes
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.graphics.Color
import pl.rycerz.apofis.ui.text.graphemeCut
import pl.rycerz.apofis.ui.theme.ApofisIconButton
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.sp
import pl.rycerz.apofis.R
import pl.rycerz.apofis.api.TERMINAL_STATUSES
import pl.rycerz.apofis.chat.AssistantReply
import pl.rycerz.apofis.chat.ReasoningStep
import pl.rycerz.apofis.chat.Step
import pl.rycerz.apofis.chat.ToolStep
import pl.rycerz.apofis.run.Connection
import pl.rycerz.apofis.run.LiveReply
import pl.rycerz.apofis.ui.theme.ApofisTheme
import pl.rycerz.apofis.ui.theme.ChatText
import pl.rycerz.apofis.ui.theme.EaseOutCubic
import pl.rycerz.apofis.ui.theme.Motion
import pl.rycerz.apofis.ui.theme.dotWave
import pl.rycerz.apofis.ui.theme.rememberTimeMs
import pl.rycerz.apofis.ui.theme.waveDot

private const val MIN_SHOWN_DURATION_S = 0.1

// The one-line title and preview are cut before layout: a 1 MB name would otherwise be measured whole on every pass.
// The sheet shows the whole value; the end-to-end suite only reads short previews, which pass unchanged.
internal const val ONE_LINE_MAX = 1000

/** An expanded card shows at most this many steps at a time, with Earlier and Later rows to move through the rest. */
internal const val STEP_PAGE = 40

/** Long text (reasoning, a tool's arguments or result) is laid out one page at a time: at most this many characters... */
internal const val TEXT_PAGE_CHARS = 1500

/** ...and at most this many line breaks. */
internal const val TEXT_PAGE_LINES = 24

/** What a reply's card says, and whether dots run behind it. */
internal enum class CardWord(@StringRes val text: Int, val dots: Boolean) {
    WORKING(R.string.chat_status_working, true),
    CATCHING_UP(R.string.chat_catching_up, true),
    WAITING(R.string.steps_waiting, false), // for the user's answer, or for the server to start the run
    STEPS(R.string.steps_title, false), // nothing runs: a finished reply, or a run that is over or lost
}

/** The word for the reply of run [live]; null: a stored reply. */
internal fun cardWord(live: LiveReply?): CardWord = when {
    live == null || live.status == "unknown" || live.status in TERMINAL_STATUSES -> CardWord.STEPS
    live.pending != null || live.status == "queued" -> CardWord.WAITING
    live.connection == Connection.POLLING -> CardWord.CATCHING_UP
    else -> CardWord.WORKING
}

/** The page of an open card that follows the newest steps (until the reader moves to another page). */
private const val NEWEST = -1

/**
 * The page to show of [size] steps, in chunks of [STEP_PAGE] counted from the oldest: [page], or the last, growing one
 * for [NEWEST] and for a page that is not there.
 */
private fun shownPage(size: Int, page: Int): Int {
    val last = if (size == 0) 0 else (size - 1) / STEP_PAGE
    return if (page < 0 || page > last) last else page
}

/**
 * The reply's card: one row with [word], tagged [tag]. A tap on it shows the reasoning and tool steps below it, on a
 * rail and paged when there are many ([STEP_PAGE]); another tap hides them. Tool step i is tagged "[tag]:i:<tool name>",
 * a reasoning step "[tag]:i" (indices in [AssistantReply.steps]). [onStep] gets a tapped tool step's index; reasoning
 * opens in place. Expanded, page and open states are saved by reply key, so a stored reply that takes over a live one's
 * key keeps them.
 */
@Composable
internal fun TimelineCard(reply: AssistantReply, tag: String, word: CardWord = CardWord.STEPS, onStep: (Int) -> Unit) {
    val click by rememberUpdatedState(onStep)
    val open = remember { { i: Int -> click(i) } } // stable, so streamed text recomposes no step row
    Steps(reply.key, reply.steps, word, tag, open, reply.live)
}

@Composable
private fun Steps(replyKey: String, steps: List<Step>, word: CardWord, tag: String, onStep: (Int) -> Unit, live: Boolean) {
    var expanded by rememberSaveable(replyKey) { mutableStateOf(false) }
    var page by rememberSaveable(replyKey) { mutableIntStateOf(NEWEST) } // the one saved paging state
    var opened by rememberSaveable(replyKey) { mutableStateOf(emptyList<Int>()) }
    Column(
        Modifier
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .fillMaxWidth()
            .background(ApofisTheme.colors.timelineFill, RoundedCornerShape(16.dp))
            .animateContentSize(tween(Motion.TIMELINE_SIZE, easing = EaseOutCubic))
            .padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        val toggle = {
            expanded = !expanded
            page = NEWEST
        }
        // Without steps only a working reply gets some here: catching up, they are in the stored part above.
        WordRow(word, expanded, Modifier.testTag(tag), toggle.takeIf { word == CardWord.WORKING || steps.isNotEmpty() })
        if (expanded) {
            val shown = shownPage(steps.size, page)
            val start = shown * STEP_PAGE
            val end = minOf(steps.size, start + STEP_PAGE)
            // From the page shown (the index clamped on read): one tap always moves exactly one page.
            if (start > 0) PageRow(stringResource(R.string.steps_earlier)) { page = shown - 1 }
            for (i in start until end) {
                val step = steps[i]
                // Keyed by what the row shows: another call at the same index is a new row, so a press on the old one ends.
                key(i, step is ReasoningStep, (step as? ToolStep)?.callId, (step as? ToolStep)?.takeIf { it.callId.isEmpty() }?.name) {
                    val rail = Rail(above = i > start, below = i < end - 1)
                    when (step) {
                        is ToolStep -> ToolRow(step, rail, Modifier.testTag("$tag:$i:${step.name}"), live) { onStep(i) }
                        is ReasoningStep -> ReasoningRow(step, rail, i, i in opened, Modifier.testTag("$tag:$i")) {
                            opened = if (i in opened) opened - i else opened + i
                        }
                    }
                }
            }
            if (end < steps.size) PageRow(stringResource(R.string.steps_later)) { page = shown + 1 }
        }
    }
}

@Composable
private fun PageRow(label: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(32.dp))
        Text(label, style = MaterialTheme.typography.labelLarge, color = ApofisTheme.colors.timelineStrong)
    }
}

/** Whether the connector runs up to the step before and down to the step after. */
private data class Rail(val above: Boolean, val below: Boolean)

/** The row that is always there: [word] and its dots, behind an arrow where a tap shows or hides something. */
@Composable
private fun WordRow(word: CardWord, expanded: Boolean, modifier: Modifier, onToggle: (() -> Unit)?) {
    val state = stringResource(if (expanded) R.string.state_expanded else R.string.state_collapsed)
    val rotation by animateFloatAsState(if (expanded) 180f else 0f, tween(Motion.CHEVRON, easing = EaseOutCubic), label = "expand")
    val strong = ApofisTheme.colors.timelineStrong
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .then(if (onToggle == null) Modifier else Modifier.clickable(role = Role.Button, onClick = onToggle).semantics(mergeDescendants = true) { stateDescription = state }),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(24.dp), contentAlignment = Alignment.Center) {
            if (onToggle != null) Icon(painterResource(R.drawable.lucide_chevron_down), null, Modifier.size(16.dp).rotate(rotation), tint = strong)
        }
        Box(Modifier.width(8.dp))
        Text(stringResource(word.text), Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodyLarge, color = strong) // measured after the dots, which keep their width
        if (word.dots) WorkingDots()
    }
}

/** One, two, three dots, each for a third of [Motion.WORKING_PERIOD]; all three, still, under reduced motion. Not read aloud: the word says it. */
@Composable
internal fun WorkingDots() {
    val still = ApofisTheme.reduceMotion
    val time = rememberTimeMs(Motion.WORKING_PERIOD)
    val shown by remember(still, time) { derivedStateOf { if (still) 3 else (time.value * 3 / Motion.WORKING_PERIOD).toInt() + 1 } } // a redraw per dot, not per frame
    Row(Modifier.clearAndSetSemantics {}) {
        repeat(3) { i ->
            Text(".", Modifier.drawWithContent { if (i < shown) drawContent() }, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
private fun ToolRow(step: ToolStep, rail: Rail, modifier: Modifier, live: Boolean, onClick: () -> Unit) {
    val colors = ApofisTheme.colors
    val scheme = MaterialTheme.colorScheme
    val state = when {
        step.running -> stringResource(R.string.chat_tool_running)
        step.error -> stringResource(R.string.chat_tool_failed)
        else -> null
    }
    val duration = step.durationSeconds?.takeIf { it >= MIN_SHOWN_DURATION_S && it.isFinite() }?.let { stringResource(R.string.chat_tool_duration, it) }
    StepRow(
        rail,
        modifier.clickable(role = Role.Button, onClick = onClick).semantics(mergeDescendants = true) { if (state != null) stateDescription = state },
        icon = {
            when {
                step.running -> MiniDots(animate = live) // only a step of the live run is the active one
                step.error -> Icon(painterResource(R.drawable.lucide_triangle_exclamation_point), null, Modifier.size(18.dp), tint = scheme.error)
                else -> Icon(painterResource(R.drawable.lucide_wrench), null, Modifier.size(18.dp), tint = colors.timelineStrong)
            }
        },
        trailing = {
            if (duration != null) Text(duration, Modifier.padding(start = 8.dp), style = MaterialTheme.typography.labelSmall, color = colors.timelineBody)
            Icon(painterResource(R.drawable.lucide_chevron_right), null, Modifier.padding(start = 4.dp).size(16.dp), tint = colors.timelineBody)
        },
    ) {
        Text(
            displayPrefix(step.name, ONE_LINE_MAX),
            style = MaterialTheme.typography.labelMedium,
            color = if (step.error) scheme.error else colors.timelineStrong,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (step.argsPreview.isNotEmpty()) {
            Text(
                displayPrefix(step.argsPreview, ONE_LINE_MAX),
                style = ChatText.code.copy(fontSize = 12.5.sp),
                color = colors.timelineBody,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ReasoningRow(step: ReasoningStep, rail: Rail, index: Int, open: Boolean, modifier: Modifier, onToggle: () -> Unit) {
    val colors = ApofisTheme.colors
    val state = stringResource(if (open) R.string.state_expanded else R.string.state_collapsed)
    val rotation by animateFloatAsState(if (open) 90f else 0f, tween(Motion.CHEVRON, easing = EaseOutCubic), label = "reasoning")
    val turn = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -rotation else rotation // the mirrored chevron turns the other way to point down
    StepRow(
        rail,
        modifier.clickable(role = Role.Button, onClick = onToggle).semantics(mergeDescendants = true) { stateDescription = state },
        icon = { Icon(painterResource(R.drawable.lucide_lightbulb), null, Modifier.size(18.dp), tint = colors.timelineStrong) },
        trailing = {
            Icon(painterResource(R.drawable.lucide_chevron_right), null, Modifier.padding(start = 4.dp).size(16.dp).rotate(turn), tint = colors.timelineBody)
        },
        body = if (open && step.text.isNotEmpty()) {
            {
                PagedText(step.text, "reasoning:$index", colors.timelineBody) { part, m ->
                    Text(part, m, style = MaterialTheme.typography.bodySmall, color = colors.timelineBody)
                }
            }
        } else {
            null
        },
    ) {
        Text(stringResource(R.string.chat_reasoning), style = MaterialTheme.typography.labelLarge, color = colors.timelineStrong)
    }
}

/**
 * One step: a 24 dp rail cell with its icon, 8 dp, the texts, the trailing items; [body] below the header, beside the
 * rail. The 1 dp connector is drawn behind the rail from the icon to the neighbouring steps.
 */
@Composable
private fun StepRow(
    rail: Rail,
    modifier: Modifier,
    icon: @Composable () -> Unit,
    trailing: @Composable () -> Unit,
    body: (@Composable () -> Unit)? = null,
    texts: @Composable () -> Unit,
) {
    val connector = ApofisTheme.colors.timelineConnector
    var header by remember { mutableIntStateOf(0) }
    Column(
        modifier
            .fillMaxWidth()
            .drawBehind {
                val x = if (layoutDirection == LayoutDirection.Rtl) size.width - 12.dp.toPx() else 12.dp.toPx()
                val y = header / 2f
                val gap = 12.dp.toPx() // icon half height plus air
                val width = 1.dp.toPx()
                if (rail.above && y - gap > 0f) drawLine(connector, Offset(x, 0f), Offset(x, y - gap), width)
                if (rail.below && y + gap < size.height) drawLine(connector, Offset(x, y + gap), Offset(x, size.height), width)
            },
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).onSizeChanged { header = it.height }.padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.width(24.dp), contentAlignment = Alignment.Center) { icon() }
            Box(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) { texts() }
            trailing()
        }
        if (body != null) Box(Modifier.padding(start = 32.dp, bottom = 8.dp)) { body() }
    }
}

/**
 * Three 3 dp dots in [MaterialTheme.colorScheme.primary]: a running tool step, in a wave ([dotWave]) while [animate]
 * (the step belongs to the live run). Otherwise, and under reduced motion, all three are solid and do not move: a
 * stored call without a result in an idle chat stays still.
 */
@Composable
internal fun MiniDots(modifier: Modifier = Modifier, animate: Boolean = true) {
    val primary = MaterialTheme.colorScheme.primary
    val still = ApofisTheme.reduceMotion || !animate
    val time = rememberTimeMs(Motion.DOTS_PERIOD, active = animate)
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
        repeat(3) { i ->
            val dot = if (still) {
                Modifier.background(primary, CircleShape)
            } else {
                Modifier.drawBehind { waveDot(primary, dotWave(time.value, i)) } // read in the draw phase only
            }
            Box(Modifier.size(3.dp).then(dot))
        }
    }
}

/**
 * [text] one page at a time, with Previous and Next buttons and "Part k". The only saved state is the page index,
 * clamped on every read. [charLimit] and [lineLimit] bound each part ([pageEnd]).
 * [page] draws a page's text with the modifier it is given (tagged "[tag].page"); the pager is tagged [tag]. Page-local
 * state is keyed by the shown index, so native selection cannot leak into another part.
 */
@Composable
internal fun PagedText(
    text: String,
    tag: String,
    labelColor: Color,
    charLimit: Int = TEXT_PAGE_CHARS,
    lineLimit: Int? = TEXT_PAGE_LINES,
    page: @Composable (String, Modifier) -> Unit,
) {
    val starts = remember(text, charLimit, lineLimit) {
        val out = arrayListOf(0)
        var next = pageEnd(text, 0, charLimit, lineLimit)
        while (next < text.length) {
            out += next
            next = pageEnd(text, next, charLimit, lineLimit)
        }
        out
    }
    var index by rememberSaveable(tag) { mutableIntStateOf(0) }
    val shown = index.coerceIn(0, starts.lastIndex)
    val end = starts.getOrElse(shown + 1) { text.length }
    Column(Modifier.testTag(tag)) {
        key(shown) { // page-local state, including native selection, never leaks into another part
            page(text.substring(starts[shown], end), Modifier.testTag("$tag.page"))
        }
        if (shown > 0 || end < text.length) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                // Pure functions of the page shown: activations queued before the next frame land on the same page.
                ApofisIconButton({ index = maxOf(0, shown - 1) }, stringResource(R.string.page_previous), enabled = shown > 0, visualSize = 24.dp) {
                    Icon(painterResource(R.drawable.lucide_chevron_right), null, Modifier.size(16.dp).rotate(180f), tint = labelColor)
                }
                Text(stringResource(R.string.page_part, shown + 1), style = MaterialTheme.typography.labelSmall, color = labelColor)
                ApofisIconButton({ if (end < text.length) index = shown + 1 }, stringResource(R.string.page_next), enabled = end < text.length, visualSize = 24.dp) {
                    Icon(painterResource(R.drawable.lucide_chevron_right), null, Modifier.size(16.dp), tint = labelColor)
                }
            }
        }
    }
}

/**
 * The end of the page of [text] that starts at [start] (a grapheme boundary): at most [charLimit] characters
 * and [lineLimit] line breaks (CR, LF and CRLF each count once), after the last line break in reach, else at
 * the last grapheme boundary at or before the cap ([graphemeCut] down). Reads at most the page and one code point
 * past it. With no line bound, take the whole character budget and finish its grapheme within the usual slack.
 */
internal fun pageEnd(text: CharSequence, start: Int, charLimit: Int = TEXT_PAGE_CHARS, lineLimit: Int? = TEXT_PAGE_LINES): Int {
    val cap = start + minOf(charLimit, text.length - start) // never past Int range
    // User bubbles expand by characters, so an early newline cannot shorten the collapsed excerpt.
    if (lineLimit == null) return graphemeCut(text, start, cap, up = true)
    val limit = cap
    var i = start
    var lines = 0
    var afterBreak = -1
    while (i < limit) {
        val c = text[i]
        if (c == '\r' || c == '\n') {
            if (c == '\r' && i + 1 < text.length && text[i + 1] == '\n') {
                if (i + 1 >= limit) break // the pair does not fit: never split CRLF
                i++
            }
            afterBreak = i + 1
            if (++lines == lineLimit) return afterBreak
        }
        i++
    }
    if (i == text.length) return text.length
    return if (afterBreak > start) afterBreak else graphemeCut(text, start, cap, up = false)
}

/** [text] cut to at most [limit] characters at the last grapheme boundary (one-line titles and the live tool previews). */
internal fun displayPrefix(text: String, limit: Int): String = if (text.length <= limit) text else text.substring(0, graphemeCut(text, 0, limit, up = false))

