package com.dailyflow.app.widget

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.*
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.work.*
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*

object WidgetUpdates {
    const val REFRESH_WORK = "dailyflow-widget-refresh"
    const val PERIODIC_WORK = "dailyflow-widget-periodic"
    const val MIDNIGHT = "com.dailyflow.app.WIDGET_MIDNIGHT"
    const val RESTORE_TOKEN = "dailyflow.restore.token"
    fun requestRestore(context:Context,token:String) {
        require(token.matches(Regex("[0-9a-f]{32}\\.[0-9a-f]{64}")))
        WorkManager.getInstance(context).enqueueUniqueWork("dailyflow-restore-widget-${token.substringBefore('.')}",ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<WidgetRefreshWorker>().setInputData(workDataOf(RESTORE_TOKEN to token)).build())
    }
    fun hasWidgets(context: Context): Boolean = AppWidgetManager.getInstance(context)
        .getAppWidgetIds(ComponentName(context, DailyTaskWidgetReceiver::class.java)).isNotEmpty()
    fun request(context: Context) {
        (context.applicationContext as? com.dailyflow.app.DailyFlowApplication)?.widgetStates?.invalidate()
        if (!hasWidgets(context)) return
        // The native renderer reads a snapshot per publication, so preserve a newer request
        // that arrives while a publication is already running.
        val policy = if (usesK80NativeWidget()) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP
        WorkManager.getInstance(context).enqueueUniqueWork(REFRESH_WORK, policy,
            OneTimeWorkRequestBuilder<WidgetRefreshWorker>().build())
        K80RefreshTrace.record(context, "已请求后台刷新")
    }
    fun schedule(context: Context) {
        if (!hasWidgets(context)) return
        (context.applicationContext as? com.dailyflow.app.DailyFlowApplication)?.widgetStates?.invalidate()
        scheduleBoundary(context)
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(PERIODIC_WORK, ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<WidgetRefreshWorker>(1, TimeUnit.HOURS).build())
        request(context)
    }
    fun placedIds(context: Context): List<androidx.glance.GlanceId> {
        val glance = GlanceAppWidgetManager(context)
        return AppWidgetManager.getInstance(context).getAppWidgetIds(ComponentName(context, DailyTaskWidgetReceiver::class.java))
            .map { glance.getGlanceIdBy(it) }
    }
    suspend fun refreshAll(
        context: Context,
        update: suspend (androidx.glance.GlanceId) -> Unit = { id ->
            if (usesK80NativeWidget()) {
                K80NativeWidget.update(context, GlanceAppWidgetManager(context).getAppWidgetId(id))
            } else DailyTaskWidget().update(context, id)
        },
    ) {
        (context.applicationContext as? com.dailyflow.app.DailyFlowApplication)?.widgetStates?.invalidate()
        // Resolve bound receiver IDs directly; do not depend on Glance's provider-name cache.
        val ids = placedIds(context)
        K80RefreshTrace.record(context, "已找到正式组件", detail = "数量 ${ids.size}")
        refreshWidgetInstances(ids) { id ->
            update(id)
            if (!usesK80NativeWidget()) WidgetTaskCollection.invalidate(context, glanceId = id)
        }
        if (ids.isNotEmpty()) scheduleBoundary(context)
    }
    private fun boundaryIntent(context: Context) = PendingIntent.getBroadcast(context, 7301,
        Intent(context, WidgetClockReceiver::class.java).setAction(MIDNIGHT),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    fun scheduleBoundary(context: Context) {
        val alarm = context.getSystemService(AlarmManager::class.java)
        // Inexact alarm: no exact-alarm permission. OS/Doze may delay rendering after midnight.
        alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextWidgetMidnight(), boundaryIntent(context))
    }
    fun cancel(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(REFRESH_WORK)
        WorkManager.getInstance(context).cancelUniqueWork(PERIODIC_WORK)
        context.getSystemService(AlarmManager::class.java).cancel(boundaryIntent(context))
    }
}
class WidgetRefreshWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = try {
        K80RefreshTrace.record(applicationContext, "后台刷新开始", detail = "尝试 ${runAttemptCount + 1}")
        val app = applicationContext as com.dailyflow.app.DailyFlowApplication
        check(!com.dailyflow.app.backup.ActiveDatabase.rescuePending(app) && !com.dailyflow.app.backup.DatabaseOpenSafety.currentBlocked(app))
        // Force the preserving helper's actual read preflight before acknowledging any restore.
        app.database.reminderDao().alarm()
        WidgetUpdates.refreshAll(applicationContext)
        inputData.getString(WidgetUpdates.RESTORE_TOKEN)?.let{token->
            require(token.matches(Regex("[0-9a-f]{32}\\.[0-9a-f]{64}")))
            app.reminders.engine.reconcile {
                val marker = app.database.reminderDao().alarm()
                if(marker?.state == "RESTORE_PENDING" && marker.token == token) {
                    check(app.reminders.restoreSync.journalVerified(marker))
                    com.dailyflow.app.backup.RestoreSynchronizer.acknowledgeWidgets(java.io.File(app.filesDir,"backup-sync"),token,true)
                    true
                } else false // An obsolete widget worker is never permission to retry a newer error.
            }
        }
        Result.success()
    } catch (e: CancellationException) { throw e }
    catch (error: Exception) {
        K80RefreshTrace.record(applicationContext, "后台刷新失败", detail = K80RefreshTrace.errorTypes(error))
        inputData.getString(WidgetUpdates.RESTORE_TOKEN)?.let{token->runCatching{
            val app=applicationContext as com.dailyflow.app.DailyFlowApplication
            app.reminders.engine.exclusive {val current=app.database.reminderDao().alarm();if(current?.state=="RESTORE_PENDING"&&current.token==token){
                com.dailyflow.app.backup.RestoreSynchronizer.acknowledgeWidgets(java.io.File(app.filesDir,"backup-sync"),token,false)
                app.database.reminderDao().saveAlarm(current.copy(detail="桌面刷新失败，等待重试"))
            }}
        }}
        if (runAttemptCount < 3) Result.retry() else Result.failure()
    }
}
class WidgetClockReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in setOf(Intent.ACTION_DATE_CHANGED, Intent.ACTION_TIME_CHANGED,
                Intent.ACTION_TIMEZONE_CHANGED, Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED, WidgetUpdates.MIDNIGHT)) return
        if (!WidgetUpdates.hasWidgets(context)) return
        // Only enqueue work during the broadcast window; Room/Glance rendering belongs to the worker.
        try { WidgetUpdates.schedule(context) }
        catch (_: Exception) { android.util.Log.w("DailyFlowWidget", "Clock refresh deferred") }
    }
}
