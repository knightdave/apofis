package pl.rycerz.apofis.ui.chat

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.size
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.stateDescription
import kotlinx.coroutines.delay
import pl.rycerz.apofis.run.Connection
import pl.rycerz.apofis.ui.theme.ApofisTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import pl.rycerz.apofis.R
import pl.rycerz.apofis.chat.AssistantReply
import pl.rycerz.apofis.chat.ChatItem
import pl.rycerz.apofis.chat.Notice
import pl.rycerz.apofis.chat.ToolStep
import pl.rycerz.apofis.chat.UserMessage
import pl.rycerz.apofis.media.Attachment
import pl.rycerz.apofis.media.scanAttachments
import pl.rycerz.apofis.run.AnswerResult
import pl.rycerz.apofis.run.LiveReply
import pl.rycerz.apofis.ui.markdown.BlockKind
import pl.rycerz.apofis.ui.markdown.replyBlocks
import pl.rycerz.apofis.ui.markdown.DisplayChunk
import pl.rycerz.apofis.ui.markdown.LogicalBlock

/** [text] with CRLF and bare CR as LF: done once where text comes in, so every later stage sees one line ending. */
internal fun lf(text: String): String = if (text.indexOf('\r') < 0) text else text.replace("\r\n", "\n").replace('\r', '\n')

/** The rows of block [index] of reply [key]. */
private fun textRows(key: String, index: Int, block: LogicalBlock): List<TextRow> = block.chunks.mapIndexed { c, chunk ->
    val last = c == block.chunks.size - 1
    TextRow("$key/b$index/c$c", chunk, block.kind, block.lang, first = c == 0, joinBelow = !last, fenceClosed = block.closed && last, source = block.source)
}

/** Every text row of a reply, parsed from scratch ([replyBlocks]). */
internal fun replyRows(key: String, text: String, done: Boolean = false, links: Boolean = false): List<TextRow> =
    replyBlocks(lf(text), done = done, links = links).flatMapIndexed { i, b -> textRows(key, i, b) }

/** Blocks at the end of a live reply that appended text may still change. */
private const val REPARSED = 3

/**
 * The text rows of one streamed reply. While the same key's text grows at its end, all but the last [REPARSED] blocks
 * stay and the text is parsed again from the first of those, so a token costs the end of the reply, not all of it. An
 * unchanged block keeps its rows. A reply that defines link references may look different once stored.
 */
internal class ReplyText {
    private var key: String? = null
    private var text = ""
    private var blocks = emptyList<LogicalBlock>()
    private var rows = emptyList<List<TextRow>>()

    fun update(key: String, raw: String): List<TextRow> {
        val new = lf(raw)
        val appended = key == this.key && new.startsWith(text)
        if (!appended || new.length != text.length) {
            val kept = if (appended) blocks.dropLast(REPARSED) else emptyList()
            val from = if (kept.isEmpty()) 0 else blocks[kept.size].start
            val next = kept + replyBlocks(new, from, known = if (appended) blocks else emptyList())
            rows = next.mapIndexed { i, b -> if (appended && blocks.getOrNull(i) == b) rows[i] else textRows(key, i, b) }
            blocks = next
            this.key = key
            text = new
        }
        return rows.flatten()
    }
}

/** One lazy list row. Keys derive from the item's key, so a reply keeps its rows' identity between updates. */
internal sealed interface Row {
    val key: String
}

internal data class DateRow(override val key: String, val day: LocalDate) : Row
internal data class UserRow(val message: UserMessage) : Row {
    override val key get() = message.key
}
internal data class StepsRow(val reply: AssistantReply) : Row {
    override val key get() = reply.key
}

/**
 * One display chunk of a block; [first] and [joinBelow] tell whether it starts its block and whether the block goes on
 * below; [fenceClosed]: this row closes a code block; [source] as in [LogicalBlock].
 */
internal data class TextRow(
    override val key: String,
    val chunk: DisplayChunk,
    val kind: BlockKind,
    val lang: String,
    val first: Boolean,
    val joinBelow: Boolean,
    val fenceClosed: Boolean,
    val source: String,
) : Row

/** Attachment number [index] that a stored reply's text names. */
internal data class AttachmentRow(val reply: AssistantReply, val index: Int, val attachment: Attachment) : Row {
    override val key get() = "${reply.key}/a$index"
}
internal data class FooterRow(val reply: AssistantReply) : Row {
    override val key get() = reply.key + "/end"
}
internal data class NoticeRow(val notice: Notice) : Row {
    override val key get() = notice.key
}

/** At the very bottom: answers that came too late, kept until the next message is sent. */
internal data object GoneRow : Row {
    override val key get() = "notes/gone"
}

/**
 * Turns chat items into rows. A stored item is mapped once: its rows are reused while the item with its key stays equal.
 * The live reply goes through [ReplyText], so a streamed token costs the end of that reply, never the history.
 */
internal class ChatRows(private val zone: ZoneId) {
    private var cache = HashMap<String, Pair<ChatItem, List<Row>>>() // by item key
    private var lastDay: LocalDate? = null
    private val live = ReplyText()

    /** The rows of the stored [items], oldest first. */
    fun rows(items: List<ChatItem>): List<Row> {
        val next = HashMap<String, Pair<ChatItem, List<Row>>>()
        val out = ArrayList<Row>()
        var day: LocalDate? = null
        for (item in items) {
            day = separate(item, day, out)
            val rows = cache[item.key]?.takeIf { it.first == item }?.second ?: rowsOf(item)
            next[item.key] = item to rows
            out += rows
        }
        cache = next
        lastDay = day
        return out
    }

    /** The rows under the last [rows] call's: the live reply [item], its text shown so far being [text]. */
    fun liveRows(item: AssistantReply, text: String): List<Row> = ArrayList<Row>().also { out ->
        separate(item, lastDay, out)
        if (item.steps.isNotEmpty()) out += StepsRow(item)
        out += live.update(item.key, text)
        out += FooterRow(item)
    }

    private fun separate(item: ChatItem, previous: LocalDate?, out: MutableList<Row>): LocalDate? {
        val ts = when (item) {
            is UserMessage -> item.timestamp
            is AssistantReply -> item.timestamp
            is Notice -> return previous
        }
        val day = Instant.ofEpochMilli((ts * 1000).toLong()).atZone(zone).toLocalDate()
        if (day != previous) out += DateRow("d/${item.key}", day)
        return day
    }

    /**
     * [item] mapped to its rows. A stored reply's bare web addresses are links, unless it is shortened or has an
     * outcome: in a cut or unfinished text an address may be only part of the real one.
     */
    private fun rowsOf(item: ChatItem): List<Row> = when (item) {
        is UserMessage -> listOf(UserRow(item))
        is Notice -> listOf(NoticeRow(item))
        is AssistantReply -> buildList {
            if (item.steps.isNotEmpty()) add(StepsRow(item))
            val scan = if (item.live) null else scanAttachments(item.text) // `live` from the item: a live one can borrow a stored key
            val links = !item.live && !item.shortened && item.outcome == null
            if (scan?.tagOnly != true) addAll(replyRows(item.key, item.text, done = !item.live, links = links))
            scan?.attachments?.forEachIndexed { i, a -> add(AttachmentRow(item, i, a)) }
            add(FooterRow(item)) // every reply: live indicators, notices and whole-message Copy
        }
    }
}

/** The transcript, newest at the bottom, in a reversed list so a growing reply stays pinned without scroll calls. */
@Composable
internal fun MessageList(
    items: List<ChatItem>,
    live: LiveReply?,
    notes: Map<RequestRef, AnswerNote>,
    answering: Boolean,
    actions: ChatActions,
    onCancel: (UserMessage) -> Unit,
    onStep: (StepSubject) -> Unit,
    listState: LazyListState,
    contentPadding: PaddingValues,
    zone: ZoneId,
    today: LocalDate,
    modifier: Modifier = Modifier,
    onLink: (String) -> Unit = {},
    liveItem: AssistantReply? = null, // the live reply, under [items]
    onRevealGrew: () -> Unit = {}, // what the run shows at the bottom grew (see below); called after the change is applied
    onNewEnd: () -> Unit = {}, // a run became live where none was, or another program wrote (see below); called after the change is applied
) {
    val builder = remember(zone) { ChatRows(zone) }
    // One sideways scroll per table, shared by its slices (separate list items), by "<reply>/b<index>".
    val tableScrolls = remember { HashMap<String, ScrollState>() }
    val pendingId = live?.pending?.let { RequestRef(it.requestId, it.executionGeneration) }
    // An answer that came too late shows under the reply, live or stored, unless that request is somehow drawn again.
    val gone = notes.any { (ref, note) -> note.result == AnswerResult.GONE && ref != pendingId }
    // Only the live reply is smoothed (controls read its canonical text), and only while a row of it is on screen: off
    // screen, or once the run is known to be over, the whole text shows at once (no replay when the reader scrolls
    // back). Read through derivedStateOf: a scroll recomposes nothing unless that changes.
    val liveKey = liveItem?.key
    val liveOnScreen by remember(listState, liveKey) {
        derivedStateOf { liveKey != null && listState.layoutInfo.visibleItemsInfo.any { isRowOf(it.key, liveKey) } }
    }
    val liveText = if (live != null && liveItem != null) {
        val snap = ApofisTheme.reduceMotion || live.connection == Connection.POLLING || live.status in TERMINAL_STATUSES || !liveOnScreen
        rememberSmoothedText(live.runId, liveItem.text, snap)
    } else {
        null
    }
    // Growth at the bottom for the follow rules, per run and per part, so one part shrinking never hides another growing:
    // a stored item added (polling shows the stored transcript), the newest stored reply's text or steps, the live text
    // as revealed, its steps, a new pending request. A new run's first values are a baseline, not growth.
    // A run that becomes live where the last applied composition had none is reported apart, as a new end: the list only
    // reports it, the follower decides. So is growth with no run at all: another program wrote into the chat. A run already
    // live in the first composition is a baseline and reports nothing.
    // Once per stored list, never per token or tick.
    val newest = remember(items) { items.lastOrNull { it is AssistantReply } as AssistantReply? }
    val anyUnsettled = remember(items) { unsettled(items) }
    val bottom = Bottom(
        live?.runId, items.size, newest?.key, newest?.text?.length ?: 0, newest?.steps?.size ?: 0, liveText?.length ?: 0, liveItem?.steps?.size ?: 0, live?.pending != null,
    )
    val before = remember { arrayOf(bottom) } // at the last applied composition (at first, the first composition's)
    val grewNow by rememberUpdatedState(onRevealGrew)
    val newEndNow by rememberUpdatedState(onNewEnd)
    SideEffect {
        val previous = before[0]
        val grew = bottom.grewFrom(previous)
        if (previous.run == null && (bottom.run != null || grew)) newEndNow() else if (grew) grewNow()
        before[0] = bottom
    }
    val stored = remember(builder, items) { builder.rows(items) }
    val streamed = if (liveItem == null) emptyList() else builder.liveRows(liveItem, liveText ?: liveItem.text)
    // No reply has actions while a run is live or unsettled.
    val active = live != null || anyUnsettled
    val draw: @Composable (Row) -> Unit = { row ->
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
            Box(Modifier.widthIn(max = 860.dp).fillMaxWidth().then(rowTag(row))) {
                when (row) {
                    is DateRow -> DateSeparator(row.day, today)
                    is UserRow -> UserBubble(row.message, onRetry = actions::onRetry, onCancel = onCancel)
                    is StepsRow -> TimelineCard(row.reply, tag = "step:${row.reply.key}", onStep = { i ->
                        // Read at tap time: a step that has since changed kind or gone opens nothing.
                        (row.reply.steps.getOrNull(i) as? ToolStep)?.let { onStep(StepSubject(row.reply.key, i, it.callId.ifEmpty { null }, it.name)) }
                    })
                    // Native selection stays inside this bounded lazy row. Code and tables keep their own
                    // scroll and whole-block Copy controls.
                    is TextRow -> ConversationSelection {
                        if (row.kind == BlockKind.TABLE) {
                            TextBlock(row, onLink, tableScrolls.getOrPut(row.key.substringBeforeLast("/c")) { ScrollState(0) })
                        } else {
                            TextBlock(row, onLink)
                        }
                    }
                    is AttachmentRow -> AttachmentView(row.reply, row.attachment)
                    is FooterRow -> ReplyFooter(
                        row.reply, live.takeIf { row.reply.live }, notes, answering, actions,
                        copy = !active,
                        shownText = if (row.reply.live && liveText != null) liveText else row.reply.text,
                    )
                    is NoticeRow -> NoticeLine(row.notice.text)
                    GoneRow -> Notice(R.string.chat_answer_gone)
                }
            }
        }
    }
    Box(modifier.fillMaxSize()) {
        // Reversed: the first block of items is the bottom one.
        LazyColumn(Modifier.fillMaxSize(), state = listState, reverseLayout = true, contentPadding = contentPadding) {
            if (gone) item(key = GoneRow.key, contentType = GoneRow::class) { draw(GoneRow) }
            for (rows in listOf(streamed, stored)) {
                items(rows.size, key = { rows[rows.size - 1 - it].key }, contentType = { rows[rows.size - 1 - it]::class }) { draw(rows[rows.size - 1 - it]) }
            }
        }
    }
}

/** What the bottom shows, part by part, during [run] or with none (see [MessageList]'s growth signal). */
private data class Bottom(
    val run: String?,
    val items: Int,
    val reply: String?,
    val replyText: Int,
    val replySteps: Int,
    val shown: Int,
    val steps: Int,
    val pending: Boolean,
) {
    fun grewFrom(b: Bottom) = run == b.run && (
        items > b.items || (reply == b.reply && (replyText > b.replyText || replySteps > b.replySteps)) ||
            shown > b.shown || steps > b.steps || (pending && !b.pending)
        )
}

/** Whether lazy item key [key] is a row of reply [reply]: its steps, a text row or its footer. */
private fun isRowOf(key: Any, reply: String): Boolean =
    key is String && (key == reply || key == "$reply/end" || key.startsWith("$reply/b"))

/** Run statuses after which nothing more streams (the follower's terminal set). */
private val TERMINAL_STATUSES = setOf("completed", "failed", "cancelled", "interrupted")

/** How long "Reply ended" stays on the announcer: past Compose's 100 ms accessibility batching and TalkBack's read. */
internal const val ANNOUNCE_MS = 1000L

/**
 * One persistent, invisible 1 dp node; the chat screen places it just below the top bar, above the bar and the bottom
 * area (which hide from accessibility what is under them), so it is never covered, the expanded editor included. It
 * draws nothing and takes no touches. A polite live region the whole time; its state description exists only while it
 * says "Reply ended" (one neutral line for finished, stopped and failed), for [ANNOUNCE_MS] after a run ended: idle,
 * an empty description would still make it a screen-reader focus stop. Ended
 * means the live run id was set and is now another one or none, so run A followed directly by run B still announces A.
 * The previous id is remembered, never saved: a first composition (opening, rotation, process recreation) announces
 * nothing. Streamed text is not a live region, so TalkBack hears one line per run, not every token. The node exists the
 * whole time and only its state description changes, so Compose sends the change from this node itself.
 */
@Composable
internal fun RunEndAnnouncer(runId: String?, modifier: Modifier = Modifier) {
    val ended = stringResource(R.string.chat_reply_ended)
    val previous = remember { arrayOf(runId) }
    var ends by remember { mutableIntStateOf(0) }
    var said by remember { mutableStateOf<String?>(null) }
    SideEffect {
        if (previous[0] != null && previous[0] != runId) ends++
        previous[0] = runId
    }
    LaunchedEffect(ends) { // a new run starting does not cut the hold short; another end restarts it
        if (ends == 0) return@LaunchedEffect
        said = ended
        delay(ANNOUNCE_MS)
        said = null
    }
    Box(
        modifier.size(1.dp).semantics {
            liveRegion = LiveRegionMode.Polite
            said?.let { stateDescription = it }
        },
    )
}

/** The end-to-end tests' id of a row: the item kind and its opaque key (steps are tagged inside [TimelineCard]). */
private fun rowTag(row: Row): Modifier = when (row) {
    is UserRow -> Modifier.testTag("user:${row.key}")
    is TextRow -> Modifier.testTag("reply:${row.key}")
    is NoticeRow -> Modifier.testTag("notice:${row.key}")
    is AttachmentRow -> Modifier.testTag("attachment:${row.key}")
    else -> Modifier
}

@Composable
private fun DateSeparator(day: LocalDate, today: LocalDate) {
    val label = when (day) {
        today -> stringResource(R.string.chat_today)
        today.minusDays(1) -> stringResource(R.string.chat_yesterday)
        else -> remember(day) { day.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)) }
    }
    Text(
        label,
        Modifier.fillMaxWidth().padding(vertical = 12.dp).semantics { heading() },
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
    )
}

@Composable
private fun NoticeLine(text: String) {
    Text(
        text,
        Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 8.dp),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        maxLines = 3,
    )
}
