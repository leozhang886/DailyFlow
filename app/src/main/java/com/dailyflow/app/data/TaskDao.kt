package com.dailyflow.app.data

import androidx.room.*
import java.time.LocalDate
import kotlinx.coroutines.flow.Flow

const val DAILY_QUERY = """
SELECT t.*, r.taskId AS rule_taskId, r.frequency AS rule_frequency,
       r.interval AS rule_interval, r.weekdayMask AS rule_weekdayMask,
       r.untilDate AS rule_untilDate, s.completed AS dayCompleted,
       e.taskId AS exceptionId, e.titleOverride, e.noteOverride,
       e.scheduledMinuteOverride, e.timeOverridden, e.priorityOverride
FROM tasks t
LEFT JOIN recurrence_rules r ON r.taskId = t.id
LEFT JOIN task_day_states s ON s.taskId = t.id AND s.date = :date
LEFT JOIN task_exceptions e ON e.taskId = t.id AND e.date = :date
WHERE t.startDate <= :date AND (t.startDate = :date OR r.taskId IS NOT NULL)
  AND (r.untilDate IS NULL OR r.untilDate >= :date)
  AND COALESCE(e.deleted, 0) = 0
ORDER BY t.sortOrder, t.createdAt, t.id
"""

@Dao
interface TaskDao {
    @Query(DAILY_QUERY) fun observeDayCandidates(date: LocalDate): Flow<List<DailyTaskRow>>
    @Query(DAILY_QUERY) suspend fun getDayCandidates(date: LocalDate): List<DailyTaskRow>
    @Query("SELECT * FROM tasks WHERE id = :id") suspend fun task(id: String): TaskEntity?
    @Query("SELECT * FROM recurrence_rules WHERE taskId = :id") suspend fun rule(id: String): RecurrenceRuleEntity?
    @Query("SELECT * FROM task_exceptions WHERE taskId = :id AND date = :date") suspend fun exception(id: String, date: LocalDate): TaskExceptionEntity?
    @Query("SELECT * FROM task_day_states WHERE taskId = :id AND date = :date") suspend fun dayState(id: String, date: LocalDate): TaskDayStateEntity?
    @Insert suspend fun insertTask(task: TaskEntity)
    @Update suspend fun updateTask(task: TaskEntity)
    @Insert suspend fun insertRule(rule: RecurrenceRuleEntity)
    @Upsert suspend fun saveDayState(state: TaskDayStateEntity)
    @Upsert suspend fun saveException(exception: TaskExceptionEntity)
    @Query("DELETE FROM tasks WHERE id = :id") suspend fun deleteTask(id: String)
    @Query("DELETE FROM task_day_states WHERE taskId = :id AND date = :date") suspend fun deleteDayState(id: String, date: LocalDate)
    @Insert suspend fun insertCategory(category: CategoryEntity)
    @Query("DELETE FROM categories WHERE id = :id") suspend fun deleteCategory(id: String)
    @Query("SELECT count(*) FROM tasks") suspend fun taskCount(): Int
    @Query("SELECT count(*) FROM task_day_states") suspend fun dayStateCount(): Int
    @Query("SELECT count(*) FROM task_exceptions") suspend fun exceptionCount(): Int
    @Query("SELECT count(*) FROM recurrence_rules") suspend fun ruleCount(): Int
}
