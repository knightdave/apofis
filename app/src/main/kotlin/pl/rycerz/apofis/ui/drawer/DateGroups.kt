package pl.rycerz.apofis.ui.drawer

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import pl.rycerz.apofis.db.SessionEntity
import pl.rycerz.apofis.sync.isTemporaryKey

sealed interface DrawerRow {
    data class Header(val label: GroupLabel) : DrawerRow

    /** [title] is empty for an untitled chat, shown as "New chat", or as "Conversation" when it is [readOnly]. */
    data class Chat(val key: String, val title: String, val selected: Boolean, val running: Boolean, val needsInput: Boolean, val readOnly: Boolean = false) : DrawerRow
}

sealed interface GroupLabel {
    data object Pinned : GroupLabel
    data object Today : GroupLabel
    data object LastWeek : GroupLabel
    data object Older : GroupLabel
}

/**
 * The drawer list: a Pinned group, then Today, the seven days before it (Last week), and Older. [sessions] is the
 * non-archived list; [query] keeps the chats whose title contains it (case-insensitive) and the headers of their groups.
 */
fun groupSessions(sessions: List<SessionEntity>, query: String, selectedKey: String?, today: LocalDate, zone: ZoneId): List<DrawerRow> {
    val q = query.trim()
    val groups = sessions
        .filter { (q.isEmpty() || it.title.orEmpty().contains(q, ignoreCase = true)) && !(it.key == selectedKey && isTemporaryKey(it.key)) }
        .sortedByDescending { it.lastActiveAt ?: it.startedAt }
        .groupBy { s ->
            val day = Instant.ofEpochMilli(((s.lastActiveAt ?: s.startedAt) * 1000).toLong()).atZone(zone).toLocalDate()
            when {
                s.pinned -> GroupLabel.Pinned
                day >= today -> GroupLabel.Today /* a future day (a skewed clock) too */
                day >= today.minusDays(7) -> GroupLabel.LastWeek
                else -> GroupLabel.Older
            }
        }
    // groupBy keeps first-seen order, which is newest first; only Pinned has to move to the top.
    val ordered = groups.entries.sortedBy { if (it.key == GroupLabel.Pinned) 0 else 1 }
    return ordered.flatMap { (label, rows) -> listOf(DrawerRow.Header(label)) + rows.map { it.toRow(selected = it.key == selectedKey) } }
}

internal fun SessionEntity.toRow(selected: Boolean = false) = DrawerRow.Chat(key, title.orEmpty(), selected, running = false, needsInput = false, readOnly)
