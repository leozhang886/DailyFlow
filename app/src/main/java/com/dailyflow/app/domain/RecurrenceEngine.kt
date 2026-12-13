package com.dailyflow.app.domain

import com.dailyflow.app.calendar.CalendarClassification
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.ChronoUnit

enum class OccurrenceQualification { MATCH, NO_MATCH, PENDING }
enum class OccurrenceOverride { FOLLOW_RULE, FORCE, SKIP }

data class OccurrenceContext(
    val startDate: LocalDate,
    val ruleAnchor: LocalDate = startDate,
    val stoppedFrom: LocalDate? = null,
    val override: OccurrenceOverride = OccurrenceOverride.FOLLOW_RULE,
    val completed: Boolean = false,
)

object RecurrenceEngine {
    fun occursOn(startDate: LocalDate, rule: RecurrenceRule?, date: LocalDate): Boolean =
        qualification(OccurrenceContext(startDate), rule, date, date) == OccurrenceQualification.MATCH

    fun qualification(
        context: OccurrenceContext,
        rule: RecurrenceRule?,
        date: LocalDate,
        today: LocalDate,
        calendar: CalendarClassification? = null,
    ): OccurrenceQualification {
        if (date < context.startDate) return OccurrenceQualification.NO_MATCH
        if (context.completed) return OccurrenceQualification.MATCH
        if (context.stoppedFrom != null && date >= context.stoppedFrom) return OccurrenceQualification.NO_MATCH
        if (rule?.frequency == Frequency.MONTHLY_PAUSED) return OccurrenceQualification.NO_MATCH
        if (rule?.frequency == Frequency.MONTHLY && date.year !in 1..9999) return OccurrenceQualification.NO_MATCH
        when (context.override) {
            OccurrenceOverride.FORCE -> return OccurrenceQualification.MATCH
            OccurrenceOverride.SKIP -> return OccurrenceQualification.NO_MATCH
            OccurrenceOverride.FOLLOW_RULE -> Unit
        }
        if (rule == null) return match(date == context.startDate)
        val anchor = context.ruleAnchor
        if (date < anchor || (rule.untilDate != null && date > rule.untilDate)) return OccurrenceQualification.NO_MATCH
        val currentDay = calendar?.takeIf { it.date == date }
        val verified = currentDay?.takeIf { it.yearConfirmed }
        val personal = currentDay?.personalWorkStatus
        if (rule.frequency.usesCalendar && date < today) return OccurrenceQualification.NO_MATCH
        return when (rule.frequency) {
            Frequency.DAILY -> match(ChronoUnit.DAYS.between(anchor, date) % rule.interval == 0L)
            Frequency.WEEKLY -> {
                val startMonday = anchor.toEpochDay() - (anchor.dayOfWeek.value - 1)
                val queryMonday = date.toEpochDay() - (date.dayOfWeek.value - 1)
                match((queryMonday - startMonday) / 7 % rule.interval == 0L && date.dayOfWeek in rule.weekdays)
            }
            Frequency.WORKDAY -> match(if (personal != null) personal == com.dailyflow.app.calendar.CalendarWorkStatus.WORK else verified?.isWorkday)
            Frequency.REST_DAY -> match(if (personal != null) personal == com.dailyflow.app.calendar.CalendarWorkStatus.REST else verified?.isRestDay)
            Frequency.HOLIDAY_PERIOD -> match(verified?.inHolidayPeriod)
            Frequency.MONTHLY -> match(date.dayOfMonth == rule.monthDay)
            Frequency.MONTHLY_PAUSED -> OccurrenceQualification.NO_MATCH
        }
    }

    /** First standard occurrence in one active version; single-day exceptions are resolved separately. */
    internal fun nextMonthlyDate(rule: RecurrenceRule, from: LocalDate, through: LocalDate): LocalDate? {
        require(rule.frequency == Frequency.MONTHLY)
        val first = maxOf(from, LocalDate.of(1, 1, 1))
        val last = minOf(through, rule.untilDate ?: through, LocalDate.of(9999, 12, 31))
        if (first > last) return null
        val firstMonth = YearMonth.from(first)
        val lastMonth = YearMonth.from(last)
        val day = requireNotNull(rule.monthDay)
        for (offset in 0L..2L) {
            val month = firstMonth.plusMonths(offset)
            if (month > lastMonth) break
            if (month.isValidDay(day)) {
                val date = month.atDay(day)
                if (date in first..last) return date
            }
        }
        return null
    }

    private fun match(qualified: Boolean?): OccurrenceQualification = when (qualified) {
        true -> OccurrenceQualification.MATCH
        false -> OccurrenceQualification.NO_MATCH
        null -> OccurrenceQualification.PENDING
    }
}
