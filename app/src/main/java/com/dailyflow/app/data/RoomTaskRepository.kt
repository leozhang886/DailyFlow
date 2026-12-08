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
                row.noteOverride ?: row.task.note, row.dayCompleted ?: false, row.rule != null, row.exceptionId != null) } }
        .distinctUntilChanged()

    override suspend fun create(title: String, note: String, date: LocalDate, rule: RecurrenceRule?): String {
        val cleanTitle = title.trim()
        validateContent(cleanTitle, note)
        require(rule?.untilDate == null || rule.untilDate >= date) { "结束日期不得早于开始日期" }
        val id = UUID.randomUUID().toString()
        database.withTransaction {
            val now = clock.millis()
            dao.insertTask(TaskEntity(id, cleanTitle, note, date, createdAt = now, updatedAt = now))
            if (rule != null) dao.insertRule(RecurrenceRuleEntity.from(id, rule))
        }
        return id
    }

    private suspend fun requireOccurrence(id: String, date: LocalDate) {
        val task = requireNotNull(dao.task(id)) { "任务不存在" }
        require(RecurrenceEngine.occursOn(task.startDate, dao.rule(id)?.toDomain(), date) &&
            dao.exception(id, date)?.deleted != true) { "该日期没有有效任务" }
    }

    override suspend fun setCompleted(taskId: String, date: LocalDate, completed: Boolean) = database.withTransaction {
        requireOccurrence(taskId, date)
        if (completed) dao.saveDayState(TaskDayStateEntity(taskId, date, true, clock.millis()))
        else dao.deleteDayState(taskId, date)
    }

    override suspend fun updateContent(taskId: String, date: LocalDate, title: String, note: String, scope: EditScope) = database.withTransaction {
        val cleanTitle = title.trim()
        validateContent(cleanTitle, note)
        val task = requireNotNull(dao.task(taskId)) { "任务不存在" }
        if (scope == EditScope.SINGLE) requireOccurrence(taskId, date)
        if (scope == EditScope.SERIES || dao.rule(taskId) == null) {
            dao.updateTask(task.copy(title = cleanTitle, note = note, updatedAt = clock.millis()))
        } else {
            dao.saveException(TaskExceptionEntity(taskId, date, titleOverride = cleanTitle, noteOverride = note, updatedAt = clock.millis()))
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
