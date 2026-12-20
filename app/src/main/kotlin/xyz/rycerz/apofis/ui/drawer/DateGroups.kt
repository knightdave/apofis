package xyz.rycerz.apofis.ui.drawer

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import xyz.rycerz.apofis.db.SessionEntity
import xyz.rycerz.apofis.sync.OtherEntry
import xyz.rycerz.apofis.sync.OtherRef
import xyz.rycerz.apofis.sync.isTemporaryKey

sealed interface DrawerRow {
    data class Header(val label: GroupLabel) : DrawerRow

    /** [title] is empty for an untitled chat, shown as "New chat". */
    data class Chat(val key: String, val title: String, val selected: Boolean, val running: Boolean, val needsInput: Boolean) : DrawerRow

    /** Another client's conversation: read only; [title] is its label, "" for the neutral fallback; it opens through [ref] only. */
    data class Other(val ref: OtherRef, val title: String) : DrawerRow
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
 * [others] join as display records; an untitled one is searched by [fallback].
 */
fun groupSessions(
    sessions: List<SessionEntity>, query: String, selectedKey: String?, today: LocalDate, zone: ZoneId,
    others: List<OtherEntry> = emptyList(), fallback: String = "",
): List<DrawerRow> {
    val q = query.trim()
    class Shown(val pinned: Boolean, val time: Double, val row: DrawerRow) // one display record per chat of either kind
    val own = sessions
        .filter { (q.isEmpty() || it.title.orEmpty().contains(q, ignoreCase = true)) && !(it.key == selectedKey && isTemporaryKey(it.key)) }
        .map { Shown(it.pinned, it.lastActiveAt ?: it.startedAt, DrawerRow.Chat(it.key, it.title.orEmpty(), it.key == selectedKey, running = false, needsInput = false)) }
    // An archived Other shows in Archived only; an Other is searched by what it shows.
    val other = others
        .filter { !it.archived && (q.isEmpty() || it.label.ifEmpty { fallback }.contains(q, ignoreCase = true)) }
        .map { Shown(it.pinned, it.lastActive ?: it.startedAt, DrawerRow.Other(it.ref, it.label)) }
    val groups = (own + other).sortedByDescending { it.time }.groupBy { s ->
        if (s.pinned) {
            GroupLabel.Pinned
        } else {
            val day = Instant.ofEpochMilli((s.time * 1000).toLong()).atZone(zone).toLocalDate()
            when {
                day >= today -> GroupLabel.Today /* a future day (a skewed clock) too */
                day >= today.minusDays(7) -> GroupLabel.LastWeek
                else -> GroupLabel.Older
            }
        }
    }
    // groupBy keeps first-seen order, which is newest first; only Pinned has to move to the top.
    val ordered = groups.entries.sortedBy { if (it.key == GroupLabel.Pinned) 0 else 1 }
    return ordered.flatMap { (label, rows) -> listOf(DrawerRow.Header(label)) + rows.map { it.row } }
}
