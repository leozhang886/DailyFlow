package com.dailyflow.app.reminders

import com.dailyflow.app.calendar.CalendarDecisionSnapshot
import com.dailyflow.app.data.*
import com.dailyflow.app.domain.*
import java.time.*

data class ReminderKey(val taskId: String, val date: LocalDate) {
    val tag: String get() = "dailyflow-reminder:$taskId:$date"
}
data class ReminderPlan(val key: ReminderKey, val dueAt: Long, val title: String, val note: String, val decisionStamp: String? = null)

class ReminderSnapshot(
    val tasks: List<TaskEntity>, rules: List<RecurrenceRuleEntity>, versions: List<RecurrenceVersionEntity>,
    exceptions: List<TaskExceptionEntity>, states: List<TaskDayStateEntity>,
    val configurations: List<ReminderRuleEntity>, val overrides: List<ReminderOverrideEntity>, val deliveries: List<ReminderDeliveryEntity>,
) {
    private val rulesById = rules.associateBy { it.taskId }
    private val versionsById = versions.groupBy { it.taskId }.mapValues { (_, versions) ->
        versions.sortedBy { it.effectiveFrom }
    }
    private val exceptionsByKey = exceptions.associateBy { ReminderKey(it.taskId, it.date) }
    private val statesByKey = states.associateBy { ReminderKey(it.taskId, it.date) }
    private val configById = configurations.associateBy { it.taskId }
    private val overrideByKey = overrides.associateBy { ReminderKey(it.taskId, it.date) }
    private val taskById = tasks.associateBy { it.id }
    private val sent = deliveries.filter { it.status != "FAILED" }.map { ReminderKey(it.taskId, it.date) }.toSet()
    val hasEnabled get() = configurations.any { it.enabled } || overrides.any { it.enabled }
    internal var calendarDecision: ((LocalDate) -> CalendarDecisionSnapshot)? = null
    internal val usesCalendar get() = (rulesById.values.any { it.frequency.usesCalendar } ||
        versionsById.values.any { versions -> versions.any { it.frequency.usesCalendar } })

    private fun versionAt(taskId: String, date: LocalDate): RecurrenceVersionEntity? =
        versionsById[taskId]?.let { versions ->
            val index = versions.binarySearchBy(date) { it.effectiveFrom }
            versions.getOrNull(if (index >= 0) index else -index - 2)
        }

    fun plan(key: ReminderKey, zone: ZoneId, excludeSent: Boolean = true, today: LocalDate = key.date): ReminderPlan? =
        plan(key, zone, excludeSent, today) { true }

    private fun plan(key: ReminderKey, zone: ZoneId, excludeSent: Boolean, today: LocalDate,
        eligibleTime: (Long) -> Boolean): ReminderPlan? {
        val task = taskById[key.taskId] ?: return null
        if (excludeSent && key in sent) return null
        val ex = exceptionsByKey[key]
        val completed = statesByKey[key]?.completed == true
        if (completed) return null
        val version = versionAt(task.id, key.date)
        val rule = version?.toDomain() ?: rulesById[task.id]?.toDomain()
        val setting = overrideByKey[key]?.setting() ?: configById[task.id]?.setting() ?: return null
        if (!setting.enabled || setting.minute !in 0..1439) return null
        val calendar = if (rule?.frequency?.usesCalendar == true) {
            calendarDecision?.invoke(key.date) ?: return null
        } else null
        val decision = occurrenceDecision(task, key.date, today, zone, rule, version?.effectiveFrom ?: task.startDate,
            occurrenceOverride(ex != null, ex?.deleted, ex?.occurrenceMode), ex != null, completed, calendar,
            ex?.titleOverride, ex?.noteOverride, ex?.scheduledMinuteOverride, ex?.timeOverridden, ex?.priorityOverride)
        if (decision.qualification != OccurrenceQualification.MATCH) return null
        val instant = reminderTime(key.date, setting, zone)
        val dueAt = instant.toEpochMilli()
        if (!eligibleTime(dueAt)) return null
        if (rule?.frequency?.isMonthly == true) {
            val reminderDate = instant.atZone(zone).toLocalDate()
            if (versionAt(task.id, today)?.frequency == Frequency.MONTHLY_PAUSED ||
                versionAt(task.id, reminderDate)?.frequency == Frequency.MONTHLY_PAUSED) return null
            // A newly edited or resumed series never acquires an already-past reminder.
            if (dueAt <= maxOf(task.updatedAt, ex?.updatedAt ?: Long.MIN_VALUE)) return null
        }
        val stamp = decisionHash("alarm-2d", decision.stamp, dueAt, setting.minute, setting.offsetDays)
        return ReminderPlan(key, dueAt, ex?.titleOverride ?: task.title, ex?.noteOverride ?: task.note, stamp)
    }
    private fun sequence(now: Instant, zone: ZoneId, from: LocalDate? = null, monthlyDueWindow: LongRange? = null,
        eligibleTime: (Long) -> Boolean = { true }): Sequence<ReminderPlan> = sequence {
        val today = now.atZone(zone).toLocalDate()
        val first = from?.coerceAtMost(today)?.coerceAtLeast(today.minusDays(1)) ?: today
        for (task in tasks) {
            val dates = mutableSetOf<LocalDate>()
            if (rulesById[task.id] == null) dates.add(task.startDate)
            else {
                var date = first.coerceAtLeast(task.startDate)
                val last = today.plusDays(366)
                while (date <= last) { dates.add(date); date = date.plusDays(1) }
            }
            val series = configById[task.id]
            if (monthlyDueWindow != null && !monthlyDueWindow.isEmpty() && series?.enabled == true && series.offsetDays != 0 &&
                (rulesById[task.id]?.frequency?.isMonthly == true || versionsById[task.id]?.any { it.frequency.isMonthly } == true)) {
                val shift = series.offsetDays.toLong()
                val firstCandidate = Instant.ofEpochMilli(monthlyDueWindow.first).atOffset(ZoneOffset.MIN).toLocalDate().minusDays(shift)
                val lastCandidate = Instant.ofEpochMilli(monthlyDueWindow.last).atOffset(ZoneOffset.MAX).toLocalDate().minusDays(shift)
                var candidate = maxOf(firstCandidate, task.startDate, LocalDate.of(1, 1, 1))
                val end = minOf(lastCandidate, LocalDate.of(9999, 12, 31))
                while (candidate <= end) {
                    val frequency = versionAt(task.id, candidate)?.frequency ?: rulesById[task.id]?.frequency
                    if (frequency == Frequency.MONTHLY) dates.add(candidate)
                    candidate = candidate.plusDays(1)
                }
            }
            overrides.filter { it.taskId == task.id }.forEach { dates.add(it.date) }
            for (date in dates) plan(ReminderKey(task.id, date), zone, true, today, eligibleTime)?.let { yield(it) }
        }
    }
    private val order = compareBy<ReminderPlan> { it.dueAt }.thenBy { it.key.taskId }.thenBy { it.key.date }
    fun candidates(now: Instant, zone: ZoneId, from: LocalDate? = null): List<ReminderPlan> = sequence(now, zone, from).sortedWith(order).toList()
    fun hasDue(now: Instant, zone: ZoneId, from: LocalDate, earliest: Long): Boolean =
        duePlans(now, zone, from, earliest).any()

    fun due(now: Instant, zone: ZoneId, from: LocalDate, earliest: Long): List<ReminderPlan> =
        duePlans(now, zone, from, earliest).sortedWith(order).toList()

    private fun duePlans(now: Instant, zone: ZoneId, from: LocalDate, earliest: Long): Sequence<ReminderPlan> {
        val nowMillis = now.toEpochMilli()
        val window = maxOf(earliest, nowMillis - ReminderEngine.LATE_WINDOW)..nowMillis
        return sequence(now, zone, from, monthlyDueWindow = window) { it in earliest..nowMillis }
    }

    fun next(now: Instant, zone: ZoneId, through: Long? = null): ReminderPlan? {
        val nowMillis = now.toEpochMilli()
        val window = through?.let { nowMillis + 1..it }
        var best: ReminderPlan? = null
        for (plan in sequence(now, zone, monthlyDueWindow = window) {
            it > nowMillis && it <= (best?.dueAt ?: through ?: Long.MAX_VALUE)
        }) {
            if (best == null || order.compare(plan, best) < 0) best = plan
        }
        return best
    }
}

fun reminderTime(date: LocalDate, setting: ReminderSetting, zone: ZoneId): Instant =
    date.plusDays(setting.offsetDays.toLong()).atTime(setting.minute / 60, setting.minute % 60).atZone(zone).toInstant()
