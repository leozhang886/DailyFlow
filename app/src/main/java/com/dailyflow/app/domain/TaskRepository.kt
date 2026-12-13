package com.dailyflow.app.domain

import java.time.LocalDate
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map

interface TaskRepository {
    /** Swap two global task positions only when both persisted snapshot positions still match. */
    suspend fun moveTask(taskId: String, neighbourId: String, expectedOrder: Long, expectedNeighbourOrder: Long): Boolean =
        throw UnsupportedOperationException("Task ordering unavailable")
    fun observeSeries(): Flow<List<SeriesSummary>> = kotlinx.coroutines.flow.flowOf(emptyList())
    fun observeExceptions(taskId: String): Flow<List<TaskException>> = kotlinx.coroutines.flow.flowOf(emptyList())
    fun observeHistory(from: LocalDate, to: LocalDate): Flow<List<TaskOccurrence>> = kotlinx.coroutines.flow.flowOf(emptyList())
    suspend fun changeRecurrence(taskId: String, effectiveFrom: LocalDate, rule: RecurrenceRule, expectedRevision: Long,
        today: () -> LocalDate = { LocalDate.now() }): Unit = throw UnsupportedOperationException()
    suspend fun rescheduleRecurrence(taskId: String, previous: RuleChange, effectiveFrom: LocalDate, rule: RecurrenceRule,
        expectedRevision: Long, today: () -> LocalDate): Unit = throw UnsupportedOperationException()
    suspend fun setMonthlyPaused(taskId: String, paused: Boolean, expectedRevision: Long): Boolean =
        throw UnsupportedOperationException()
    suspend fun endMonthlySeries(taskId: String, expectedRevision: Long): Unit = throw UnsupportedOperationException()
    suspend fun recoverException(taskId: String, date: LocalDate, restoreDeleted: Boolean): Unit = throw UnsupportedOperationException()
    val calendarRuleEditingEnabled: Boolean get() = false
    fun observeDay(date: LocalDate): Flow<List<TaskOccurrence>>
    fun observePlannedDay(date: LocalDate): Flow<List<TaskOccurrence>> = observeDay(date)
    fun observeDecisionDay(date: LocalDate): Flow<DecisionDay> =
        observePlannedDay(date).map { tasks -> DecisionDay(tasks) }
    fun observeWeek(monday: LocalDate): Flow<List<WeekDaySummary>> =
        combine((0L..6L).map { offset ->
            val date = monday.plusDays(offset)
            observeDecisionDay(date).map { it.weekSummary(date) }
        }) { it.toList() }
    suspend fun create(title: String, note: String, date: LocalDate, rule: RecurrenceRule? = null): String
    suspend fun updateContent(taskId: String, date: LocalDate, title: String, note: String, scope: EditScope)
    suspend fun delete(taskId: String, date: LocalDate, scope: EditScope)
    suspend fun loadDraft(taskId: String, date: LocalDate, scope: EditScope): TaskDraft? = null
    suspend fun createTask(draft: TaskDraft): String = throw UnsupportedOperationException("Draft creation unavailable")
    suspend fun updateTask(taskId: String, occurrenceDate: LocalDate, draft: TaskDraft, scope: EditScope): Unit = throw UnsupportedOperationException("Draft editing unavailable")
    suspend fun completeFromSnapshot(taskId: String, date: LocalDate, expectedCompleted: Boolean, expectedRevision: Long, target: Boolean, today: () -> LocalDate = { LocalDate.now() }): CompletionResult = throw UnsupportedOperationException("Snapshot completion unavailable")
    suspend fun completeFromDecision(taskId: String, date: LocalDate, expectedCompleted: Boolean, expectedRevision: Long,
        target: Boolean, stamp: String, today: () -> LocalDate): CompletionResult = CompletionResult.STALE
    suspend fun setCompleted(taskId: String, date: LocalDate, completed: Boolean)
}
