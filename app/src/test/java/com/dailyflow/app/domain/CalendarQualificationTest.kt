package com.dailyflow.app.domain

import com.dailyflow.app.calendar.*
import java.time.DayOfWeek
import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

class CalendarQualificationTest {
    private fun date(value: String) = LocalDate.parse(value)
    private val start = date("2026-01-01")
    private val today = start

    private fun known(day: LocalDate, type: CalendarDayType, holiday: Boolean? = false) =
        CalendarClassification(day, type, inHolidayPeriod = holiday,
            verification = CalendarVerification(CalendarSourceConfirmation.BUILTIN_REVIEWED, CalendarIntegrityStatus.VERIFIED))

    private fun result(frequency: Frequency, snapshot: CalendarClassification?, day: LocalDate) =
        RecurrenceEngine.qualification(OccurrenceContext(start), RecurrenceRule(frequency), day, today, snapshot)

    @Test fun ordinarySingleDailyAndSelectedWeekdaysIgnoreCalendarAvailability() {
        assertTrue(RecurrenceEngine.occursOn(start, null, start))
        assertFalse(RecurrenceEngine.occursOn(start, null, start.plusDays(1)))
        assertTrue(RecurrenceEngine.occursOn(start, RecurrenceRule(Frequency.DAILY, 2), start.plusDays(2)))
        assertFalse(RecurrenceEngine.occursOn(start, RecurrenceRule(Frequency.DAILY, 2), start.plusDays(3)))
        val weekly = RecurrenceRule(Frequency.WEEKLY, 2, setOf(DayOfWeek.THURSDAY, DayOfWeek.SATURDAY))
        assertTrue(RecurrenceEngine.occursOn(start, weekly, start.plusDays(2)))
        assertFalse(RecurrenceEngine.occursOn(start, weekly, start.plusDays(7)))
        assertTrue(RecurrenceEngine.occursOn(start, weekly, start.plusDays(14)))
    }

    @Test fun weekendMakeupAndHolidayWeekendAreIndependentDimensions() {
        val saturday = date("2026-01-03")
        val holiday = known(saturday, CalendarDayType.NORMAL_REST_DAY, true)
        assertEquals(OccurrenceQualification.MATCH, result(Frequency.REST_DAY, holiday, saturday))
        assertEquals(OccurrenceQualification.MATCH, result(Frequency.HOLIDAY_PERIOD, holiday, saturday))
        assertEquals(OccurrenceQualification.NO_MATCH, result(Frequency.WORKDAY, holiday, saturday))
        val personalWorkFixture = holiday.copy(type = CalendarDayType.NORMAL_WORKDAY)
        assertEquals(OccurrenceQualification.MATCH, result(Frequency.WORKDAY, personalWorkFixture, saturday))
        assertEquals(OccurrenceQualification.MATCH, result(Frequency.HOLIDAY_PERIOD, personalWorkFixture, saturday))
        assertEquals(OccurrenceQualification.NO_MATCH, result(Frequency.REST_DAY, personalWorkFixture, saturday))
        val makeup = known(saturday, CalendarDayType.MAKEUP_WORKDAY)
        assertEquals(OccurrenceQualification.MATCH, result(Frequency.WORKDAY, makeup, saturday))
        assertEquals(OccurrenceQualification.NO_MATCH, result(Frequency.REST_DAY, makeup, saturday))
    }

    @Test fun absentUntrustedWrongDayAndUnconfirmedPeriodRemainPending() {
        val day = start.plusDays(1)
        val untrusted = CalendarClassification(day, CalendarDayType.NORMAL_WORKDAY)
        val wrongDay = known(start, CalendarDayType.NORMAL_WORKDAY)
        for (snapshot in listOf(null, untrusted, wrongDay)) {
            for (f in Frequency.entries.filter { it.usesCalendar }) {
                assertEquals(OccurrenceQualification.PENDING, result(f, snapshot, day))
            }
        }
        val legacy = known(day, CalendarDayType.NORMAL_WORKDAY, null)
        assertEquals(OccurrenceQualification.MATCH, result(Frequency.WORKDAY, legacy, day))
        assertEquals(OccurrenceQualification.PENDING, result(Frequency.HOLIDAY_PERIOD, legacy, day))
    }

    @Test fun explicitExceptionAndCompletionFollowLifecyclePriority() {
        val expired = RecurrenceRule(Frequency.HOLIDAY_PERIOD, untilDate = start)
        val day = start.plusDays(2)
        val futureToday = day.plusDays(1)
        fun resolve(context: OccurrenceContext) = RecurrenceEngine.qualification(context, expired, day, futureToday)
        assertEquals(OccurrenceQualification.NO_MATCH, resolve(OccurrenceContext(start)))
        assertEquals(OccurrenceQualification.MATCH, resolve(OccurrenceContext(start, override = OccurrenceOverride.FORCE)))
        assertEquals(OccurrenceQualification.NO_MATCH, resolve(OccurrenceContext(start, stoppedFrom = day, override = OccurrenceOverride.FORCE)))
        assertEquals(OccurrenceQualification.NO_MATCH, resolve(OccurrenceContext(day.plusDays(1), override = OccurrenceOverride.FORCE)))
        assertEquals(OccurrenceQualification.MATCH, resolve(OccurrenceContext(start, stoppedFrom = day,
            override = OccurrenceOverride.SKIP, completed = true)))
        assertEquals(OccurrenceQualification.NO_MATCH, RecurrenceEngine.qualification(
            OccurrenceContext(start, override = OccurrenceOverride.SKIP), RecurrenceRule(Frequency.DAILY), day, today))
    }

    @Test fun inclusiveEndDateAndPastAutomaticCalendarSuppression() {
        val end = date("2028-02-29")
        val rule = RecurrenceRule(Frequency.REST_DAY, untilDate = end)
        val rest = known(end, CalendarDayType.ADJUSTED_REST_DAY, true)
        assertEquals(OccurrenceQualification.MATCH, RecurrenceEngine.qualification(OccurrenceContext(start), rule, end, end, rest))
        assertEquals(OccurrenceQualification.NO_MATCH, RecurrenceEngine.qualification(OccurrenceContext(start), rule, end, end.plusDays(1), rest))
        assertEquals(OccurrenceQualification.NO_MATCH, RecurrenceEngine.qualification(OccurrenceContext(start), rule, end.plusDays(1), end))
        assertEquals(OccurrenceQualification.NO_MATCH, RecurrenceEngine.qualification(OccurrenceContext(start), rule, start.minusDays(1), start))
        assertEquals(OccurrenceQualification.PENDING, result(Frequency.REST_DAY, null, end.plusYears(2)))
    }

    @Test fun weekMathDoesNotStepOutsideLocalDateAtExtremeDates() {
        val far = LocalDate.MAX
        assertTrue(RecurrenceEngine.occursOn(far, RecurrenceRule(Frequency.WEEKLY, weekdays = setOf(far.dayOfWeek)), far))
        val low = LocalDate.MIN
        assertTrue(RecurrenceEngine.occursOn(low, RecurrenceRule(Frequency.WEEKLY, weekdays = setOf(far.dayOfWeek)), far))
    }

    @Test fun fixedCalendarFrequencyRejectsPeriodAndWeekdayParameters() {
        assertThrows(IllegalArgumentException::class.java) { RecurrenceRule(Frequency.WORKDAY, interval = 2) }
        assertThrows(IllegalArgumentException::class.java) { RecurrenceRule(Frequency.HOLIDAY_PERIOD, weekdays = setOf(DayOfWeek.SUNDAY)) }
    }
}
