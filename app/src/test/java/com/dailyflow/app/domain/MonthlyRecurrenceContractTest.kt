package com.dailyflow.app.domain

import java.time.LocalDate
import java.time.YearMonth
import org.junit.Assert.*
import org.junit.Test

class MonthlyRecurrenceContractTest {
    private val anchor = LocalDate.of(2026, 12, 1)

    @Test fun fixedDayMatchesAllAndOnlyRealDatesAcrossLeapAndCommonYears() {
        for (day in 1..31) {
            val rule = RecurrenceRule(Frequency.MONTHLY, monthDay = day)
            for (year in 2027..2028) for (month in 1..12) {
                val targetMonth = YearMonth.of(year, month)
                val first = targetMonth.atDay(1)
                val last = targetMonth.atEndOfMonth()
                val expected = if (targetMonth.isValidDay(day)) listOf(targetMonth.atDay(day)) else emptyList()
                val actual = (1..targetMonth.lengthOfMonth()).map(targetMonth::atDay)
                    .filter { RecurrenceEngine.occursOn(anchor, rule, it) }
                assertEquals(expected, actual)
                assertEquals(expected.firstOrNull(), RecurrenceEngine.nextMonthlyDate(rule, first, last))
            }
        }
    }

    @Test fun boundaryAndInvalidParameters() {
        val rule = RecurrenceRule(Frequency.MONTHLY, monthDay = 31)
        assertEquals(LocalDate.of(2027, 1, 31), RecurrenceEngine.nextMonthlyDate(rule,
            LocalDate.of(2027, 1, 1), LocalDate.of(2027, 1, 31)))
        assertEquals(LocalDate.of(2027, 3, 31), RecurrenceEngine.nextMonthlyDate(rule,
            LocalDate.of(2027, 2, 1), LocalDate.of(2027, 3, 31)))
        assertNull(RecurrenceEngine.nextMonthlyDate(rule, LocalDate.of(2027, 2, 1), LocalDate.of(2027, 3, 30)))
        assertNull(RecurrenceEngine.nextMonthlyDate(rule.copy(untilDate = LocalDate.of(9999, 12, 30)),
            LocalDate.of(9999, 12, 1), LocalDate.of(9999, 12, 31)))
        assertFalse(RecurrenceEngine.occursOn(LocalDate.of(2027, 1, 1), rule, anchor.plusDays(30)))
        for (day in listOf(null, 0, 32)) {
            assertThrows(IllegalArgumentException::class.java) { RecurrenceRule(Frequency.MONTHLY, monthDay = day) }
        }
        assertThrows(IllegalArgumentException::class.java) { rule.copy(interval = 2) }
        assertEquals(setOf(Frequency.WORKDAY, Frequency.REST_DAY, Frequency.HOLIDAY_PERIOD),
            Frequency.entries.filter { it.usesCalendar }.toSet())
    }

    @Test fun pauseSuppressesForceButRetainsCompletedHistory() {
        val date = LocalDate.of(2027, 6, 15)
        val rule = RecurrenceRule(Frequency.MONTHLY_PAUSED, monthDay = 15)
        val context = OccurrenceContext(anchor, override = OccurrenceOverride.FORCE)
        assertEquals(OccurrenceQualification.NO_MATCH, RecurrenceEngine.qualification(context, rule, date, date))
        assertEquals(OccurrenceQualification.MATCH, RecurrenceEngine.qualification(context.copy(completed = true), rule, date, date))
        assertEquals(OccurrenceQualification.MATCH, RecurrenceEngine.qualification(context, rule.copy(frequency = Frequency.MONTHLY), date.plusDays(1), date))
    }
}
