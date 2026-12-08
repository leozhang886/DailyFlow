package com.dailyflow.app.data

import android.content.Context
import com.dailyflow.app.domain.TaskSort
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Apply the same ordering to the main list and the unfiltered desktop list. */
class TaskOrderPreference(context: Context, private val afterChange: () -> Unit = {}) {
    private val preferences = context.getSharedPreferences("task-list", Context.MODE_PRIVATE)
    private val current = MutableStateFlow(TaskSort.entries.firstOrNull { it.name == preferences.getString("sort", null) })
    val sort = current.asStateFlow()

    fun set(sort: TaskSort) {
        if (current.value == sort) return
        preferences.edit().putString("sort", sort.name).apply()
        current.value = sort
        runCatching(afterChange)
    }
}
