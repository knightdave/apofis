package xyz.rycerz.apofis.ui.drawer

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.rycerz.apofis.db.SessionEntity
import xyz.rycerz.apofis.sync.OtherEntry
import xyz.rycerz.apofis.sync.OtherLease
import xyz.rycerz.apofis.sync.OtherRef
import xyz.rycerz.apofis.sync.otherKey

class DateGroupsTest {
    // A zone far from UTC, so a test that ignored the zone would put the late-evening chat on the wrong day.
    private val zone = ZoneId.of("America/Los_Angeles")
    private val today = LocalDate.of(2026, 3, 10)

    private fun at(date: LocalDate, hour: Int, minute: Int = 0) =
        LocalDateTime.of(date, java.time.LocalTime.of(hour, minute)).atZone(zone).toEpochSecond().toDouble()

    private fun session(key: String, title: String?, active: Double?, pinned: Boolean = false, started: Double = 0.0) = SessionEntity(
        key = key, currentId = key, lineageIds = "", title = title, pinned = pinned, archived = false, startedAt = started,
        lastActiveAt = active, messageCount = 1, preview = null, stale = false, existsOnServer = true,
    )

    private fun chat(key: String, title: String, selected: Boolean = false) = DrawerRow.Chat(key, title, selected, running = false, needsInput = false)

    @Test
    fun pinnedFirst() {
        val rows = groupSessions(
            listOf(
                session("apofis-new", "Weekly groceries", at(today, 9)),
                session("apofis-old", "Tax return notes", at(today.minusDays(40), 12), pinned = true),
            ),
            query = "",
            selectedKey = "apofis-new",
            today = today,
            zone = zone,
        )
        assertEquals(
            listOf(
                DrawerRow.Header(GroupLabel.Pinned),
                chat("apofis-old", "Tax return notes"),
                DrawerRow.Header(GroupLabel.Today),
                chat("apofis-new", "Weekly groceries", selected = true),
            ),
            rows,
        )
    }

    @Test
    fun todayLastWeekOlder() {
        val older = today.minusDays(9)
        val rows = groupSessions(
            listOf(
                session("apofis-c", "Bike repair", at(older, 12)),
                session("apofis-b", "Late night idea", at(today.minusDays(1), 23, 59)),
                session("apofis-a", "Morning plan", at(today, 0, 1)),
                session("apofis-d", "Started only", active = null, started = at(today, 8)),
            ),
            query = "",
            selectedKey = null,
            today = today,
            zone = zone,
        )
        assertEquals(
            listOf(
                DrawerRow.Header(GroupLabel.Today),
                chat("apofis-d", "Started only"),
                chat("apofis-a", "Morning plan"),
                DrawerRow.Header(GroupLabel.LastWeek),
                chat("apofis-b", "Late night idea"),
                DrawerRow.Header(GroupLabel.Older),
                chat("apofis-c", "Bike repair"),
            ),
            rows,
        )
    }

    @Test
    fun searchKeepsGroups() {
        val rows = groupSessions(
            listOf(
                session("apofis-a", "Trip plans", at(today, 10)),
                session("apofis-b", "Recipes", at(today, 9)),
                session("apofis-c", "Plant care", at(today.minusDays(3), 9)),
                session("apofis-d", "Untitled", active = at(today, 8)).copy(title = null),
            ),
            query = "PLAN",
            selectedKey = null,
            today = today,
            zone = zone,
        )
        assertEquals(
            listOf(
                DrawerRow.Header(GroupLabel.Today),
                chat("apofis-a", "Trip plans"),
                DrawerRow.Header(GroupLabel.LastWeek),
                chat("apofis-c", "Plant care"),
            ),
            rows,
        )
    }

    @Test
    fun searchDropsTheHeadingOfAGroupWithoutAMatch() {
        val rows = groupSessions(
            listOf(
                session("apofis-a", "Notes", at(today, 10), pinned = true),
                session("apofis-b", "Recipes", at(today, 9)),
                session("apofis-c", "Trip plans", at(today.minusDays(3), 9)),
                session("apofis-d", "Old plan", at(today.minusDays(30), 9)),
            ),
            query = "plan",
            selectedKey = null,
            today = today,
            zone = zone,
        )
        assertEquals(
            "a group without a match keeps no heading",
            listOf(
                DrawerRow.Header(GroupLabel.LastWeek),
                chat("apofis-c", "Trip plans"),
                DrawerRow.Header(GroupLabel.Older),
                chat("apofis-d", "Old plan"),
            ),
            rows,
        )
    }

    @Test
    fun untitledUsesEmptyTitle() {
        val rows = groupSessions(listOf(session("apofis-a", null, at(today, 10))), "", null, today, zone)
        assertEquals(listOf(DrawerRow.Header(GroupLabel.Today), chat("apofis-a", "")), rows)
    }

    /** The group each chat is listed under, by key. */
    private fun labelsOf(sessions: List<SessionEntity>): Map<String, GroupLabel> {
        var group: GroupLabel? = null
        val labels = linkedMapOf<String, GroupLabel>()
        for (row in groupSessions(sessions, "", null, today, zone)) {
            when (row) {
                is DrawerRow.Header -> group = row.label
                is DrawerRow.Chat -> labels[row.key] = checkNotNull(group)
                is DrawerRow.Other -> Unit
            }
        }
        return labels
    }

    /** Last week is the seven calendar days before today, counted as dates, not as 7 * 86400 seconds from the start of today. */
    @Test
    fun lastWeekIsTheSevenDaysBeforeToday() {
        // The window crosses the 2026-03-08 change to summer time: startOfToday minus 7 * 86400 s is today-8 23:00, not the start of today-7.
        val labels = labelsOf(
            listOf(
                session("apofis-a", "First minute of yesterday", at(today.minusDays(1), 0)),
                session("apofis-b", "First minute of the seventh day back", at(today.minusDays(7), 0)),
                session("apofis-c", "Last minute of the seventh day back", at(today.minusDays(7), 23, 59)),
                session("apofis-d", "Last minute of the eighth day back", at(today.minusDays(8), 23, 59)),
            ),
        )
        assertEquals("today-1 00:00", GroupLabel.LastWeek, labels["apofis-a"])
        assertEquals("today-7 00:00", GroupLabel.LastWeek, labels["apofis-b"])
        assertEquals("today-7 23:59", GroupLabel.LastWeek, labels["apofis-c"])
        assertEquals("today-8 23:59", GroupLabel.Older, labels["apofis-d"])
    }

    /** A chat whose last activity lies in the future (a skewed clock) is Today, first. */
    @Test
    fun futureDayIsToday() {
        val rows = groupSessions(
            listOf(
                session("apofis-b", "This morning", at(today, 9)),
                session("apofis-c", "Plant care", at(today.minusDays(3), 9)),
                session("apofis-a", "Skewed clock", at(today.plusDays(2), 9)),
            ),
            query = "",
            selectedKey = null,
            today = today,
            zone = zone,
        )
        assertEquals(
            "today+2 09:00 is Today, first",
            listOf(
                DrawerRow.Header(GroupLabel.Today),
                chat("apofis-a", "Skewed clock"),
                chat("apofis-b", "This morning"),
                DrawerRow.Header(GroupLabel.LastWeek),
                chat("apofis-c", "Plant care"),
            ),
            rows,
        )
    }

    /** A chat that was never active is grouped by its start time, in Older when it started eight days ago. */
    @Test
    fun startedAtFallbackGroups() {
        val rows = groupSessions(listOf(session("apofis-a", "Never active", active = null, started = at(today.minusDays(8), 9))), "", null, today, zone)
        assertEquals(listOf(DrawerRow.Header(GroupLabel.Older), chat("apofis-a", "Never active")), rows)
    }

    /** A group exists only while it holds a chat: nothing between Today and Older when no chat is a week old. */
    @Test
    fun noEmptyGroups() {
        val rows = groupSessions(
            listOf(
                session("apofis-a", "This morning", at(today, 9)),
                session("apofis-b", "A month ago", at(today.minusDays(30), 9)),
            ),
            query = "",
            selectedKey = null,
            today = today,
            zone = zone,
        )
        assertEquals(
            listOf(
                DrawerRow.Header(GroupLabel.Today),
                chat("apofis-a", "This morning"),
                DrawerRow.Header(GroupLabel.Older),
                chat("apofis-b", "A month ago"),
            ),
            rows,
        )
    }

    // ---- other clients' chats ----

    private fun ref(id: String) = OtherRef(id, OtherLease(Any()), otherKey(id))

    private fun other(ref: OtherRef, label: String, time: Double, pinned: Boolean = false, archived: Boolean = false) =
        OtherEntry(ref, label, pinned, archived, time, time)

    // A handle equals only itself, so the expected rows reuse these very ones.
    private val f = ref("tip-f")
    private val g = ref("tip-g")
    private val h = ref("tip-h")
    private val p = ref("tip-p")

    private val listed = listOf(
        other(f, "Backup notes", at(today, 10)),
        other(g, "Check the backup job", at(today.minusDays(2), 12)),
        other(h, "", at(today.minusDays(10), 12)),
    )

    private val ownSessions = listOf(
        session("apofis-c", "Bike repair", at(today.minusDays(9), 12)),
        session("apofis-b", "Late night idea", at(today.minusDays(1), 23, 59)),
        session("apofis-a", "Morning plan", at(today, 0, 1)),
        session("apofis-d", "Started only", active = null, started = at(today, 8)),
    )

    /** Others stand in the same rolling groups as own chats, newest first in each whatever the kind. */
    @Test
    fun othersMergeIntoTheRollingGroups() {
        val rows = groupSessions(
            listOf(
                session("apofis-a", "Morning plan", at(today, 9)),
                session("apofis-b", "Bike repair", at(today.minusDays(3), 12)),
                session("apofis-c", "Tax return notes", at(today.minusDays(9), 12)),
            ),
            query = "",
            selectedKey = null,
            today = today,
            zone = zone,
            others = listed + other(p, "Router settings", at(today.minusDays(30), 12), pinned = true),
        )
        assertEquals(
            "the Others did not merge into the groups by time",
            listOf(
                DrawerRow.Header(GroupLabel.Pinned),
                DrawerRow.Other(p, "Router settings"),
                DrawerRow.Header(GroupLabel.Today),
                DrawerRow.Other(f, "Backup notes"),
                chat("apofis-a", "Morning plan"),
                DrawerRow.Header(GroupLabel.LastWeek),
                DrawerRow.Other(g, "Check the backup job"),
                chat("apofis-b", "Bike repair"),
                DrawerRow.Header(GroupLabel.Older),
                chat("apofis-c", "Tax return notes"),
                DrawerRow.Other(h, ""),
            ),
            rows,
        )

        val tie = at(today, 9)
        val mixed = groupSessions(
            listOf(session("apofis-a", "Morning plan", tie)), "", null, today, zone,
            others = listOf(
                OtherEntry(f, "Backup notes", pinned = false, archived = false, startedAt = at(today.minusDays(9), 10), lastActive = tie),
                OtherEntry(g, "First steps", pinned = false, archived = false, startedAt = at(today.minusDays(2), 8), lastActive = null),
            ),
        )
        assertEquals(
            "the groups lost activity time, start time or own priority on a tie",
            listOf(
                DrawerRow.Header(GroupLabel.Today),
                chat("apofis-a", "Morning plan"),
                DrawerRow.Other(f, "Backup notes"),
                DrawerRow.Header(GroupLabel.LastWeek),
                DrawerRow.Other(g, "First steps"),
            ),
            mixed,
        )
    }

    /** An archived Other belongs to Archived alone, also when it is pinned. */
    @Test
    fun anArchivedOtherIsNeverInTheGroups() {
        val rows = groupSessions(
            listOf(session("apofis-a", "Morning plan", at(today, 9))),
            query = "",
            selectedKey = null,
            today = today,
            zone = zone,
            others = listOf(other(p, "Router settings", at(today.minusDays(30), 12), pinned = true, archived = true)),
        )
        assertTrue("an archived Other is in the groups", rows.none { it is DrawerRow.Other })
        assertEquals("the own chat left its group", listOf(DrawerRow.Header(GroupLabel.Today), chat("apofis-a", "Morning plan")), rows)
    }

    /** An Other is found by its label, an untitled one by the neutral title it shows; an own untitled chat by neither. */
    @Test
    fun searchFindsAnOtherByWhatItShows() {
        val own = listOf(
            session("apofis-a", "Morning plan", at(today, 9)),
            session("apofis-u", null, at(today, 8)),
        )
        fun search(query: String) = groupSessions(own, query, null, today, zone, others = listed, fallback = "Rozmowa")
        fun titles(rows: List<DrawerRow>) = rows.filterIsInstance<DrawerRow.Other>().map { it.title }
        assertTrue("backup did not find both labelled Others", titles(search("backup")) == listOf("Backup notes", "Check the backup job"))
        val untitled = search("rozm")
        assertTrue("the fallback did not find the untitled Other", titles(untitled) == listOf(""))
        assertTrue("the fallback found an own untitled row", untitled.none { it is DrawerRow.Chat })
    }

    @Test
    fun ownRowsSearchAsBefore() {
        assertEquals(
            "own rows searched differently",
            listOf(DrawerRow.Header(GroupLabel.Older), chat("apofis-c", "Bike repair")),
            groupSessions(ownSessions, "bike", null, today, zone, others = listed, fallback = "Rozmowa"),
        )
    }

    @Test
    fun ownRowsAreUnchangedWithoutOthers() {
        assertEquals(
            "own rows changed without Others",
            listOf(
                DrawerRow.Header(GroupLabel.Today),
                chat("apofis-d", "Started only"),
                chat("apofis-a", "Morning plan"),
                DrawerRow.Header(GroupLabel.LastWeek),
                chat("apofis-b", "Late night idea"),
                DrawerRow.Header(GroupLabel.Older),
                chat("apofis-c", "Bike repair"),
            ),
            groupSessions(ownSessions, "", null, today, zone, others = emptyList()),
        )
    }
}
