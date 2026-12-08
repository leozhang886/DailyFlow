package com.dailyflow.app.domain

import java.time.LocalDate
import kotlinx.coroutines.flow.Flow

interface TaskRepository {
    fun observeDay(date: LocalDate): Flow<List<TaskOccurrence>>
    suspend fun create(title: String, note: String, date: LocalDate, rule: RecurrenceRule? = null): String
    suspend fun updateContent(taskId: String, date: LocalDate, title: String, note: String, scope: EditScope)
    suspend fun delete(taskId: String, date: LocalDate, scope: EditScope)
    suspend fun setCompleted(taskId: String, date: LocalDate, completed: Boolean)
}
