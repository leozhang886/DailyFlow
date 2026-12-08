package com.dailyflow.app.reminders

import com.dailyflow.app.data.*
import com.dailyflow.app.domain.*
import java.time.*

data class ReminderKey(val taskId: String, val date: LocalDate) {
    val tag: String get() = "dailyflow-reminder:$taskId:$date"
}
data class ReminderPlan(val key: ReminderKey, val dueAt: Long, val title: String, val note: String)

class ReminderSnapshot(
    val tasks: List<TaskEntity>, rules: List<RecurrenceRuleEntity>, versions: List<RecurrenceVersionEntity>,
    exceptions: List<TaskExceptionEntity>, states: List<TaskDayStateEntity>,
    val configurations: List<ReminderRuleEntity>, val overrides: List<ReminderOverrideEntity>, val deliveries: List<ReminderDeliveryEntity>,
) {
    private val rulesById = rules.associateBy { it.taskId }
    private val versionsById = versions.groupBy { it.taskId }
    private val exceptionsByKey = exceptions.associateBy { ReminderKey(it.taskId, it.date) }
    private val statesByKey = states.associateBy { ReminderKey(it.taskId, it.date) }
    private val configById = configurations.associateBy { it.taskId }
    private val overrideByKey = overrides.associateBy { ReminderKey(it.taskId, it.date) }
    private val taskById = tasks.associateBy { it.id }
    private val sent = deliveries.filter { it.status != "FAILED" }.map { ReminderKey(it.taskId, it.date) }.toSet()
    val hasEnabled get() = configurations.any { it.enabled } || overrides.any { it.enabled }
    fun plan(key: ReminderKey, zone: ZoneId, excludeSent: Boolean = true): ReminderPlan? {
        val task = taskById[key.taskId] ?: return null
        if ((task.stoppedFrom!=null && key.date>=task.stoppedFrom) || key.date < task.startDate || (excludeSent && key in sent)) return null
        val ex = exceptionsByKey[key]
        if (ex?.deleted == true || statesByKey[key]?.completed == true) return null
        val version = versionsById[task.id]?.filter { it.effectiveFrom <= key.date }?.maxByOrNull { it.effectiveFrom }
        val rule = version?.toDomain() ?: rulesById[task.id]?.toDomain()
        // The legacy alarm cannot prove which calendar generation selected an imported rule.
        if (rule?.frequency?.usesCalendar == true) return null
        val forced = ex != null && ex.occurrenceMode != OccurrenceOverride.FOLLOW_RULE.name
        if (!RecurrenceEngine.occursOn(version?.effectiveFrom ?: task.startDate, rule, key.date) && !forced) return null
        val setting = overrideByKey[key]?.setting() ?: configById[task.id]?.setting() ?: return null
        if (!setting.enabled || setting.minute !in 0..1439) return null
        val local = key.date.plusDays(setting.offsetDays.toLong()).atTime(setting.minute / 60, setting.minute % 60)
        // java.time shifts a DST gap forward and selects the earlier offset for an overlap.
        return ReminderPlan(key, local.atZone(zone).toInstant().toEpochMilli(), ex?.titleOverride ?: task.title, ex?.noteOverride ?: task.note)
    }
    private fun sequence(now: Instant, zone: ZoneId, from: LocalDate? = null): Sequence<ReminderPlan> = sequence {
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
            overrides.filter { it.taskId == task.id }.forEach { dates.add(it.date) }
            for (date in dates) plan(ReminderKey(task.id, date), zone)?.let { yield(it) }
        }
    }
    private val order = compareBy<ReminderPlan> { it.dueAt }.thenBy { it.key.taskId }.thenBy { it.key.date }
    fun candidates(now: Instant, zone: ZoneId, from: LocalDate? = null): List<ReminderPlan> = sequence(now, zone, from).sortedWith(order).toList()
    fun hasDue(now: Instant, zone: ZoneId, from: LocalDate, earliest: Long): Boolean = sequence(now, zone, from).any { it.dueAt >= earliest && it.dueAt <= now.toEpochMilli() }
    fun due(now: Instant, zone: ZoneId, from: LocalDate, earliest: Long): List<ReminderPlan> = sequence(now, zone, from).filter { it.dueAt >= earliest && it.dueAt <= now.toEpochMilli() }.sortedWith(order).toList()
    fun next(now: Instant, zone: ZoneId): ReminderPlan? = sequence(now, zone).filter { it.dueAt > now.toEpochMilli() }.minWithOrNull(order)
}

fun reminderTime(date: LocalDate, setting: ReminderSetting, zone: ZoneId): Instant =
    date.plusDays(setting.offsetDays.toLong()).atTime(setting.minute / 60, setting.minute % 60).atZone(zone).toInstant()
