package com.dailyflow.app.data

import com.dailyflow.app.calendar.CalendarDecisionSnapshot
import com.dailyflow.app.domain.*
import java.security.MessageDigest
import java.time.LocalDate
import java.time.ZoneId

/** All callers interpret old exception rows and current rules using the same occurrence decision. */
internal fun occurrenceOverride(present: Boolean, deleted: Boolean?, mode: String?) =
    mode?.let(OccurrenceOverride::valueOf) ?: when {
        deleted == true -> OccurrenceOverride.SKIP
        present -> OccurrenceOverride.FORCE
        else -> OccurrenceOverride.FOLLOW_RULE
    }

internal data class OccurrenceDecision(val qualification: OccurrenceQualification, val stamp: String)

internal fun occurrenceDecision(
    task: TaskEntity, date: LocalDate, today: LocalDate, zone: ZoneId,
    rule: RecurrenceRule?, anchor: LocalDate, exception: OccurrenceOverride,
    exceptionPresent: Boolean, completed: Boolean, calendar: CalendarDecisionSnapshot?,
    titleOverride: String? = null, noteOverride: String? = null,
    minuteOverride: Int? = null, timeOverridden: Boolean? = null, priorityOverride: Priority? = null,
): OccurrenceDecision {
    val qualification = RecurrenceEngine.qualification(
        OccurrenceContext(task.startDate, anchor, task.stoppedFrom, exception, completed),
        rule, date, today, calendar?.classification,
    )
    val stamp = decisionHash("occurrence-2d", task.id, date, zone.id, task.startDate, task.stoppedFrom,
        task.stateRevision, task.updatedAt, task.title, task.note, task.scheduledMinute, task.priority,
        titleOverride, noteOverride, minuteOverride, timeOverridden, priorityOverride,
        anchor, rule?.frequency, rule?.interval, rule?.weekdays?.map { it.value }?.sorted(),
        rule?.untilDate, exception, exceptionPresent, completed, qualification,
        calendar?.officialGeneration, calendar?.personalGeneration, calendar?.classification?.type,
        calendar?.classification?.yearConfirmed, calendar?.classification?.inHolidayPeriod,
        calendar?.classification?.personalWorkStatus)
    val versionedStamp = if (rule?.frequency?.isMonthly == true) {
        decisionHash("monthly-occurrence", stamp, rule.monthDay)
    } else stamp
    return OccurrenceDecision(qualification, versionedStamp)
}

internal fun decisionHash(vararg values: Any?): String {
    val digest = MessageDigest.getInstance("SHA-256")
    for (value in values) {
        val bytes = value?.toString()?.toByteArray(Charsets.UTF_8)
        digest.update(((bytes?.size ?: -1).toString() + ":").toByteArray(Charsets.US_ASCII))
        if (bytes != null) digest.update(bytes)
    }
    val hex = "0123456789abcdef"
    return buildString(64) {
        for (byte in digest.digest()) {
            append(hex[(byte.toInt() and 255) ushr 4])
            append(hex[byte.toInt() and 15])
        }
    }
}
