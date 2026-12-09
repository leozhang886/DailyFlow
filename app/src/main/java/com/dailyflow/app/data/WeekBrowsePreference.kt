package com.dailyflow.app.data

import android.content.Context
import java.time.DayOfWeek
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Persists the browsed week independently of an Activity's saved state. */
class WeekBrowsePreference(context: Context) {
    private val preferences = context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    internal fun read(): LocalDate? = runCatching {
        preferences.getString(KEY, null)?.let(LocalDate::parse)
    }.getOrNull()?.takeIf { it.year in 1..9999 && it.dayOfWeek == DayOfWeek.MONDAY }

    internal suspend fun save(monday: LocalDate): Boolean = withContext(Dispatchers.IO) {
        preferences.edit().putString(KEY, monday.toString()).commit()
    }

    internal companion object {
        const val FILE_NAME = "week-browse"
        const val KEY = "monday"
    }
}
