package com.dailyflow.app.data

import androidx.room.withTransaction
import com.dailyflow.app.domain.*
import java.time.Clock
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

class RoomTaskRepository(private val database: DailyFlowDatabase, private val clock: Clock = Clock.systemUTC()) : TaskRepository {
    private val dao = database.taskDao()

    override fun observeDay(date: LocalDate): Flow<List<TaskOccurrence>> = dao.observeDayCandidates(date)
        .map { rows -> rows.filter { RecurrenceEngine.occursOn(it.task.startDate, it.rule?.toDomain(), date) }
            .map { row -> TaskOccurrence(row.task.id, date, row.titleOverride ?: row.task.title,
                row.noteOverride ?: row.task.note, row.dayCompleted ?: false, row.rule != null, row.exceptionId != null,
                if (row.timeOverridden == true) row.scheduledMinuteOverride else row.task.scheduledMinute,
                row.priorityOverride ?: row.task.priority, row.rule?.toDomain(), row.task.stateRevision) } }
        .distinctUntilChanged()

    override suspend fun create(title: String, note: String, date: LocalDate, rule: RecurrenceRule?): String =
        createTask(TaskDraft(title, note, date, rule = rule))

    override suspend fun createTask(draft: TaskDraft): String {
        draft.validate()
        val id = UUID.randomUUID().toString()
        database.withTransaction {
            val now = clock.millis()
            dao.insertTask(TaskEntity(id, draft.title.trim(), draft.note, draft.date, createdAt = now, updatedAt = now,
                scheduledMinute = draft.scheduledMinute, priority = draft.priority))
            draft.rule?.let { dao.insertRule(RecurrenceRuleEntity.from(id, it)) }
        }
        return id
    }

    override suspend fun loadDraft(taskId: String, date: LocalDate, scope: EditScope): TaskDraft? = database.withTransaction {
        val task = dao.task(taskId) ?: return@withTransaction null
        requireOccurrence(taskId, date)
        val rule = dao.rule(taskId)?.toDomain()
        val single = scope == EditScope.SINGLE && rule != null
        val exception = if (single) dao.exception(taskId, date) else null
        TaskDraft(exception?.titleOverride ?: task.title, exception?.noteOverride ?: task.note,
            if (single) date else task.startDate,
            if (exception?.timeOverridden == true) exception.scheduledMinuteOverride else task.scheduledMinute,
            exception?.priorityOverride ?: task.priority, rule)
    }

    override suspend fun updateTask(taskId: String, occurrenceDate: LocalDate, draft: TaskDraft, scope: EditScope) = database.withTransaction {
        draft.validate()
        requireOccurrence(taskId, occurrenceDate)
        val task = requireNotNull(dao.task(taskId))
        val rule = dao.rule(taskId)?.toDomain()
        require(draft.rule == rule) { "本阶段不修改既有重复规则" }
        if (rule != null) require(draft.date == if (scope == EditScope.SINGLE) occurrenceDate else task.startDate) { "重复任务日期在本阶段保持固定" }
        if (rule != null && scope == EditScope.SINGLE) {
            dao.saveException(TaskExceptionEntity(taskId, occurrenceDate, titleOverride = draft.title.trim(), noteOverride = draft.note,
                updatedAt = clock.millis(), scheduledMinuteOverride = draft.scheduledMinute, timeOverridden = true, priorityOverride = draft.priority))
        } else {
            val oldState = if (rule == null && draft.date != task.startDate) dao.dayState(taskId, task.startDate) else null
            dao.updateTask(task.copy(title = draft.title.trim(), note = draft.note, startDate = draft.date,
                scheduledMinute = draft.scheduledMinute, priority = draft.priority, updatedAt = clock.millis()))
            if (oldState != null) {
                dao.deleteDayState(taskId, task.startDate)
                dao.saveDayState(oldState.copy(date = draft.date, updatedAt = clock.millis()))
            }
        }
    }

    private suspend fun requireOccurrence(id: String, date: LocalDate) {
        val task = requireNotNull(dao.task(id)) { "任务不存在" }
        require(RecurrenceEngine.occursOn(task.startDate, dao.rule(id)?.toDomain(), date) &&
            dao.exception(id, date)?.deleted != true) { "该日期没有有效任务" }
    }

    override suspend fun setCompleted(taskId: String, date: LocalDate, completed: Boolean) = database.withTransaction {
        requireOccurrence(taskId, date)
        writeCompletion(taskId, date, completed)
    }

    override suspend fun completeFromSnapshot(taskId: String, date: LocalDate, expectedCompleted: Boolean,
        expectedRevision: Long, target: Boolean, today: () -> LocalDate): CompletionResult = database.withTransaction {
        if (date != today()) return@withTransaction CompletionResult.EXPIRED
        val task = dao.task(taskId) ?: return@withTransaction CompletionResult.MISSING
        if (!RecurrenceEngine.occursOn(task.startDate, dao.rule(taskId)?.toDomain(), date) ||
            dao.exception(taskId, date)?.deleted == true) return@withTransaction CompletionResult.MISSING
        val actual = dao.dayState(taskId, date)?.completed ?: false
        if (task.stateRevision != expectedRevision || actual != expectedCompleted || target == expectedCompleted)
            return@withTransaction CompletionResult.STALE
        writeCompletion(taskId, date, target)
        CompletionResult.APPLIED
    }

    private suspend fun writeCompletion(taskId: String, date: LocalDate, completed: Boolean) {
        val actual = dao.dayState(taskId, date)?.completed ?: false
        if (actual == completed) return
        val task = requireNotNull(dao.task(taskId))
        check(task.stateRevision < Long.MAX_VALUE) { "State revision exhausted" }
        if (completed) dao.saveDayState(TaskDayStateEntity(taskId, date, true, clock.millis()))
        else dao.deleteDayState(taskId, date)
        dao.updateTask(task.copy(stateRevision = task.stateRevision + 1))
    }

    override suspend fun updateContent(taskId: String, date: LocalDate, title: String, note: String, scope: EditScope) = database.withTransaction {
        val cleanTitle = title.trim()
        validateContent(cleanTitle, note)
        val task = requireNotNull(dao.task(taskId)) { "任务不存在" }
        if (scope == EditScope.SINGLE) requireOccurrence(taskId, date)
        if (scope == EditScope.SERIES || dao.rule(taskId) == null) {
            dao.updateTask(task.copy(title = cleanTitle, note = note, updatedAt = clock.millis()))
        } else {
            val previous = dao.exception(taskId, date)
            dao.saveException((previous ?: TaskExceptionEntity(taskId, date, updatedAt = clock.millis())).copy(
                titleOverride = cleanTitle, noteOverride = note, updatedAt = clock.millis()))
        }
    }

    override suspend fun delete(taskId: String, date: LocalDate, scope: EditScope) = database.withTransaction {
        requireNotNull(dao.task(taskId)) { "任务不存在" }
        if (scope == EditScope.SERIES || dao.rule(taskId) == null) {
            if (scope == EditScope.SINGLE) requireOccurrence(taskId, date)
            dao.deleteTask(taskId)
        } else {
            requireOccurrence(taskId, date)
            dao.saveException(TaskExceptionEntity(taskId, date, deleted = true, updatedAt = clock.millis()))
            dao.deleteDayState(taskId, date)
        }
    }
}
