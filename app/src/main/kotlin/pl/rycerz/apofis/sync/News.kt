package pl.rycerz.apofis.sync

import androidx.room.withTransaction
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import pl.rycerz.apofis.api.ApiError
import pl.rycerz.apofis.api.HermesApi
import pl.rycerz.apofis.api.MessageDto
import pl.rycerz.apofis.chat.startsTurn
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.NoticeOutboxEntity
import pl.rycerz.apofis.db.SessionEntity
import pl.rycerz.apofis.notify.Notice
import pl.rycerz.apofis.notify.NoticeSink

private const val TAIL = 10 // rows read from the end of a chat: its last word and the bookkeeping rows that can follow it
private const val MAX_READS = 8 // chats whose end one look reads; the rest waits for the next look
private const val SILENT_S = 3600 // a turn without a sign of life for this long is no longer waited for

/** What Hermes stamps on an answer it goes on from: tool calls, a check of its own work, something still running. */
private val INTERIM = setOf(
    "tool_calls", "incomplete", "verification_required", "background_completion_pending", "verify_hook_continue", "kanban_terminal_required",
)

/** How a chat ends: [notice] tells of its row [id], written at server time [at]; null when there is nothing to tell. */
internal data class LastWord(val notice: Notice?, val id: Long, val at: Double)

/**
 * The last word of a chat, from its newest [rows], oldest first ([whole]: it has no others); null while a turn is being
 * answered. A turn a person stopped ends without a notice, except before its first word: that looks like a failed one.
 * Rows outside the turns (session_meta, notices of other surfaces) say nothing. See docs/hermes-api-notes.md.
 */
internal fun lastWord(rows: List<MessageDto>, whole: Boolean): LastWord? {
    for (row in rows.asReversed()) {
        val kind = row.displayKind
        val goesOn = row.finishReason in INTERIM || row.toolCallsJson.orEmpty().let { it.isNotEmpty() && it != "[]" }
        val notice = when {
            kind == "failed_turn" || kind == "content_refused" -> Notice.FAILED
            row.startsTurn() || kind == "steer" || row.role == "tool" -> return null
            row.role != "assistant" -> continue
            kind == "hidden" || row.finishReason == "interrupted" -> null
            kind != null -> continue
            goesOn || row.content.isBlank() -> return null
            whole && rows.none { it.startsTurn() } -> Notice.MESSAGE // nobody asked: a post
            else -> Notice.FINISHED
        }
        return LastWord(notice, row.id, row.timestamp)
    }
    return LastWord(null, 0, 0.0)
}

/**
 * Tells what no run of this phone explains: the end of a reply another program asked for, or a program's post. Each is told
 * once, like the end of an own run: [SessionEntity.toldAt] moves on in the transaction that writes the notice.
 */
class News(
    private val api: HermesApi,
    private val db: AppDatabase,
    private val notices: NoticeSink,
    private val generation: Long,
    private val active: () -> Boolean = { true },
    private val now: () -> Long = System::currentTimeMillis,
) {
    // Chats whose end showed a turn being answered, with the listed state of then: read again only once that state moves.
    private val answering = ConcurrentHashMap<String, Pair<Double?, Int>>()

    /** Reads the end of each chat that moved since it was last told. True while a turn goes on in one, or some are left over. */
    suspend fun tell(): Boolean {
        var again = false
        var reads = 0
        for (row in db.sessionDao().untold()) {
            val state = row.lastActiveAt to row.messageCount
            if (answering[row.key] != state) {
                if (++reads > MAX_READS) return true
                val rows = try {
                    api.lastMessages(row.currentId, TAIL).messages
                } catch (e: ApiError) {
                    if (e is ApiError.Network || e is ApiError.Unavailable || e is ApiError.Unauthorized) throw e
                    continue // this chat cannot be read now, or is gone; the others can
                }
                val word = lastWord(rows, whole = rows.size < TAIL)
                if (word != null) {
                    answering -= row.key
                    settle(row, word)
                    continue
                }
                answering[row.key] = state
            }
            if (now() / 1000.0 - (row.lastActiveAt ?: 0.0) < SILENT_S) again = true
        }
        return again
    }

    /** Not cancellable: what is marked as told is also handed to the notifier, not left for a later, silent replay. */
    private suspend fun settle(row: SessionEntity, word: LastWord): Unit = withContext(NonCancellable) {
        val dao = db.sessionDao()
        val event = db.withTransaction {
            val told = dao.get(row.key)?.toldAt
            // Decided again here: another look may have told it, and a run of this phone that began meanwhile tells its own end.
            if (!active() || told == null || row.key in dao.busyKeys()) return@withTransaction null
            dao.setTold(row.key, maxOf(row.lastActiveAt ?: 0.0, word.at))
            if (word.notice == null || word.at <= told) return@withTransaction null
            val id = "msg:${word.id}"
            // The phone's clock, as for own runs: later than every run of this chat that was told before.
            NoticeOutboxEntity(id, row.key, id, now(), word.notice.name, generation, now()).also { db.noticeOutboxDao().upsert(it) }
        } ?: return@withContext
        notices.notice(event.sessionKey, event.runId, event.runStartedAt, Notice.valueOf(event.notice), event.eventId, generation, replay = false)
    }
}
