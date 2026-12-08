package com.dailyflow.app.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.dailyflow.app.domain.TaskOccurrence
import com.dailyflow.app.domain.TaskRepository
import java.time.Clock
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

data class DayUiState(val date: LocalDate, val tasks: List<TaskOccurrence> = emptyList(), val error: String? = null)

@OptIn(ExperimentalCoroutinesApi::class)
class DailyViewModel(private val repository: TaskRepository, private val clock: Clock = Clock.systemDefaultZone()) : ViewModel() {
    private val selected = MutableStateFlow(LocalDate.now(clock))
    private val actionError = MutableStateFlow<String?>(null)
    private val dayData = selected.flatMapLatest { date ->
        repository.observeDay(date).map { DayUiState(date, it) }
            .catch { emit(DayUiState(date, error = "无法读取本地任务")) }
    }
    val state: StateFlow<DayUiState> = combine(dayData, actionError) { data, error -> data.copy(error = error ?: data.error) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), DayUiState(selected.value))

    fun selectDate(date: LocalDate) { actionError.value = null; selected.value = date }
    fun today() = selectDate(LocalDate.now(clock))
    fun previousDay() = selectDate(selected.value.minusDays(1))
    fun nextDay() = selectDate(selected.value.plusDays(1))
    fun setCompleted(task: TaskOccurrence, completed: Boolean) {
        viewModelScope.launch {
            try { repository.setCompleted(task.taskId, task.date, completed); actionError.value = null }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { actionError.value = "保存失败，请重试" }
        }
    }
    class Factory(private val repository: TaskRepository) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(DailyViewModel::class.java))
            return DailyViewModel(repository) as T
        }
    }
}
