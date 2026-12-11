package com.dailyflow.app.domain

import com.dailyflow.app.calendar.CalendarClassification
import java.time.LocalDate

data class WeekDaySummary(
    val date: LocalDate,
    val total: Int,
    val completed: Int,
    val pending: Int,
    val calendar: CalendarClassification?,
)

internal fun DecisionDay.weekSummary(date: LocalDate): WeekDaySummary {
    var total = 0
    var completed = 0
    var pending = 0
    for (task in tasks) {
        when (task.qualification) {
            OccurrenceQualification.MATCH -> {
                total++
                if (task.completed) completed++
            }
            OccurrenceQualification.PENDING -> pending++
            OccurrenceQualification.NO_MATCH -> Unit
        }
    }
    return WeekDaySummary(date, total, completed, pending, calendar)
}
