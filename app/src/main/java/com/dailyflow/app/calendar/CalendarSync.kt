package com.dailyflow.app.calendar

import android.content.Context
import androidx.work.*
import com.dailyflow.app.DailyFlowApplication
import com.dailyflow.app.widget.WidgetUpdates
import kotlinx.coroutines.CancellationException

object CalendarSync {
    fun request(context:Context) {
        WorkManager.getInstance(context).enqueueUniqueWork("dailyflow-calendar-sync",ExistingWorkPolicy.APPEND_OR_REPLACE,
            OneTimeWorkRequestBuilder<CalendarSyncWorker>().build())
    }
}
class CalendarSyncWorker(context:Context,params:WorkerParameters):CoroutineWorker(context,params) {
    override suspend fun doWork():Result { return try {
        val app=applicationContext as DailyFlowApplication
        // This legacy worker has no 2D generation proof for v2 or personal dates.
        val pending=app.database.calendarDao().pendingLegacyYears()
        if(pending.isNotEmpty()) {
            val result=app.reminders.engine.retrySynchronizationReport(app.reminders.restoreSync::pendingState)
            if(!result.completed)return Result.retry()
            WidgetUpdates.refreshAll(app)
            for(year in pending)app.calendars.acknowledge(year.year,year.revision,year.activeDatasetId)
        }
        if(app.database.calendarDao().pendingLegacyYears().isEmpty())Result.success() else Result.retry()
    } catch(e:CancellationException){throw e}catch(_:Exception){if(runAttemptCount<3)Result.retry() else Result.failure()}
}
}
