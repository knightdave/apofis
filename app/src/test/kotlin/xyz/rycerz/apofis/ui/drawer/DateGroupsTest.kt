package xyz.rycerz.apofis.ui.drawer

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test
import xyz.rycerz.apofis.db.SessionEntity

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
}
