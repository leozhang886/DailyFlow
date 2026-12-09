package com.dailyflow.app.calendar

import android.content.Context
import androidx.room.withTransaction
import androidx.work.*
import com.dailyflow.app.DailyFlowApplication
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.widget.WidgetUpdates
import kotlinx.coroutines.CancellationException

object CalendarSync {
    fun request(context: Context) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            "dailyflow-calendar-sync", ExistingWorkPolicy.APPEND_OR_REPLACE,
            OneTimeWorkRequestBuilder<CalendarSyncWorker>().build(),
        )
    }

    suspend fun requestPending(app: DailyFlowApplication) {
        if (CalendarGenerations.pending(app.database).isNotEmpty) request(app)
    }
}

internal data class CalendarGenerations(
    val years: List<CalendarYearEntity>,
    val days: List<PersonalDayOverride>,
) {
    val isNotEmpty get() = years.isNotEmpty() || days.isNotEmpty()

    suspend fun acknowledge(database: DailyFlowDatabase) = database.withTransaction {
        val yearsDao = database.calendarDao()
        val daysDao = database.calendarUserDao()
        for (year in years) {
            val current = yearsDao.year(year.year, year.region)
            if (current == year && current.pendingSyncRevision == current.revision)
                yearsDao.saveYear(current.copy(pendingSyncRevision = null))
        }
        for (day in days) {
            val current = daysDao.day(day.date, day.region)
            if (current == day && current.pendingSyncRevision == current.revision)
                daysDao.saveDay(current.copy(pendingSyncRevision = null))
        }
    }

    companion object {
        suspend fun pending(database: DailyFlowDatabase) = database.withTransaction {
            CalendarGenerations(database.calendarDao().pendingYears(), database.calendarUserDao().pendingDays())
        }
    }
}

class CalendarSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result { return try {
        val app = applicationContext as DailyFlowApplication
        val requested = CalendarGenerations.pending(app.database)
        if (requested.isNotEmpty) {
            val reminders = app.reminders
            val result = reminders.engine.retrySynchronizationReport(reminders.restoreSync::pendingState)
            if (!result.completed) return Result.retry()
            WidgetUpdates.refreshAll(app)
            reminders.engine.exclusive { requested.acknowledge(app.database) }
        }
        if (CalendarGenerations.pending(app.database).isNotEmpty) Result.retry() else Result.success()
    } catch (e: CancellationException) { throw e }
    catch (_: Exception) { if (runAttemptCount < 3) Result.retry() else Result.failure() }
    }
}
