package pl.rycerz.apofis.ui.drawer

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test
import pl.rycerz.apofis.db.SessionEntity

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

    /** Last week is the seven calendar days before today, counted as dates: the window crosses the change to summer time. */
    @Test
    fun todayLastWeekOlder() {
        val rows = groupSessions(
            listOf(
                session("apofis-a", "Morning plan", at(today, 0, 1)),
                session("apofis-b", "Late night idea", at(today.minusDays(1), 23, 59)),
                session("apofis-c", "Seventh day back", at(today.minusDays(7), 0)),
                session("apofis-d", "Eighth day back", at(today.minusDays(8), 23, 59)),
                session("apofis-e", "Never active", active = null, started = at(today, 8)),
            ),
            query = "",
            selectedKey = null,
            today = today,
            zone = zone,
        )
        assertEquals(
            listOf(
                DrawerRow.Header(GroupLabel.Today),
                chat("apofis-e", "Never active"),
                chat("apofis-a", "Morning plan"),
                DrawerRow.Header(GroupLabel.LastWeek),
                chat("apofis-b", "Late night idea"),
                chat("apofis-c", "Seventh day back"),
                DrawerRow.Header(GroupLabel.Older),
                chat("apofis-d", "Eighth day back"),
            ),
            rows,
        )
    }

    @Test
    fun searchKeepsOnlyMatchesAndTheirHeadings() {
        val rows = groupSessions(
            listOf(
                session("apofis-a", "Notes", at(today, 10), pinned = true),
                session("apofis-b", "Recipes", at(today, 9)),
                session("apofis-c", "Trip plans", at(today.minusDays(3), 9)),
                session("apofis-d", "Old plan", at(today.minusDays(30), 9)),
                session("apofis-e", null, at(today, 8)),
            ),
            query = "PLAN",
            selectedKey = null,
            today = today,
            zone = zone,
        )
        assertEquals(
            listOf(
                DrawerRow.Header(GroupLabel.LastWeek),
                chat("apofis-c", "Trip plans"),
                DrawerRow.Header(GroupLabel.Older),
                chat("apofis-d", "Old plan"),
            ),
            rows,
        )
    }
}
