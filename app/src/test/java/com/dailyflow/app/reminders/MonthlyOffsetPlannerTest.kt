package com.dailyflow.app.reminders

import com.dailyflow.app.data.RecurrenceRuleEntity
import com.dailyflow.app.data.TaskEntity
import com.dailyflow.app.domain.Frequency
import java.time.*
import org.junit.Assert.*
import org.junit.Test

class MonthlyOffsetPlannerTest {
    private fun state(day: Int, offset: Int, start: LocalDate = LocalDate.of(2000, 1, 1),
        override: ReminderOverrideEntity? = null, minute: Int = 480): ReminderSnapshot {
        val task = TaskEntity("monthly", "Synthetic monthly", "", start, createdAt = Long.MIN_VALUE, updatedAt = Long.MIN_VALUE)
        val rule = RecurrenceRuleEntity(task.id, Frequency.MONTHLY, 1, 0, null, monthDay = day)
        return ReminderSnapshot(listOf(task), listOf(rule), emptyList(), emptyList(), emptyList(),
            listOf(ReminderRuleEntity(task.id, true, minute, offset)), listOfNotNull(override), emptyList())
    }

    private fun assertPlan(occurrence: LocalDate, offset: Int, zone: ZoneId = ZoneId.of("Asia/Hong_Kong"),
        minute: Int = 480, start: LocalDate = LocalDate.of(2000, 1, 1)) {
        val s = state(occurrence.dayOfMonth, offset, start = start, minute = minute)
        val due = occurrence.plusDays(offset.toLong()).atStartOfDay().plusMinutes(minute.toLong()).atZone(zone).toInstant()
        val key = ReminderKey("monthly", occurrence)
        val earliest = due.minusSeconds(60)
        assertEquals(key, s.next(earliest, zone, due.toEpochMilli())?.key)
        assertEquals(listOf(key), s.due(due, zone, occurrence, earliest.toEpochMilli()).map { it.key })
    }

    @Test fun crossMonthCrossYearAndNarrowOffsetWindows() {
        assertPlan(LocalDate.of(2027, 1, 1), -1)
        assertPlan(LocalDate.of(2027, 3, 31), -3)
        assertPlan(LocalDate.of(2027, 3, 31), -32)
        assertPlan(LocalDate.of(2028, 2, 29), -1)
        assertPlan(LocalDate.of(2028, 3, 29), -367)
        assertPlan(LocalDate.of(2026, 12, 15), 17)
        assertPlan(LocalDate.of(9999, 12, 31), -3652059, start = LocalDate.of(1, 1, 1))
        assertPlan(LocalDate.of(2, 1, 1), 3652059, start = LocalDate.of(1, 1, 1))
    }

    @Test fun missingDatesAreNotClampedAndDisabledOverrideWins() {
        val zone = ZoneOffset.UTC
        val feb28 = LocalDate.of(2027, 2, 28)
        val start = feb28.atStartOfDay().toInstant(zone)
        assertNull(state(29, 0).next(start, zone, start.plusSeconds(86399).toEpochMilli()))
        val target = LocalDate.of(2027, 3, 31)
        val due = target.minusDays(367).atTime(8, 0).toInstant(zone)
        assertNull(state(31, -367, override = ReminderOverrideEntity("monthly", target, false, 480, 0))
            .next(due.minusSeconds(1), zone, due.toEpochMilli()))
    }

    @Test fun zoneGapOverlapAndSkippedLocalDayKeepTheOccurrenceKey() {
        val ny = ZoneId.of("America/New_York")
        assertPlan(LocalDate.of(2028, 3, 12).plusDays(400), -400, ny, minute = 150)
        assertPlan(LocalDate.of(2028, 11, 5).plusDays(400), -400, ny, minute = 90)
        assertPlan(LocalDate.of(2011, 12, 30).plusDays(400), -400, ZoneId.of("Pacific/Apia"))
    }
}
