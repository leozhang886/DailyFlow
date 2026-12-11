package com.dailyflow.app

import android.app.Application
import com.dailyflow.app.reminders.*
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.data.RoomTaskRepository
import com.dailyflow.app.data.UpdatingTaskRepository
import com.dailyflow.app.data.WeekBrowsePreference
import com.dailyflow.app.data.weekClockChanges
import com.dailyflow.app.widget.WidgetUpdates
import com.dailyflow.app.domain.TaskRepository
import com.dailyflow.app.backup.BackupManager
import com.dailyflow.app.backup.ActiveDatabase

class DailyFlowApplication : Application() {
    private val databaseIssueMutable = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val databaseIssue: kotlinx.coroutines.flow.StateFlow<String?> = databaseIssueMutable
    internal fun reportDatabaseIssue(message:String) { databaseIssueMutable.value=message }
    internal suspend fun retryDatabaseOpen() = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        com.dailyflow.app.backup.FirstDatabaseInitialization.explicitlyRetry { database.openHelper.readableDatabase }
        databaseIssueMutable.compareAndSet(com.dailyflow.app.backup.FirstDatabaseInitialization.MESSAGE, null)
        databaseIssueMutable.compareAndSet(com.dailyflow.app.backup.BackupDiskSpace.OPEN_MESSAGE, null)
    }
    private val databaseHandle = lazy { DailyFlowDatabase.open(this) }
    val database: DailyFlowDatabase get() { check(!ActiveDatabase.rescuePending(this)) { "数据库已进入安全救援流程" }; return databaseHandle.value }
    val databaseWasInitialized: Boolean get() = databaseHandle.isInitialized()
    val reminders: ReminderRuntime by lazy { ReminderRuntime(this, database) }
    private val repositoryHandle = lazy {
        val runtime = reminders
        val calendarRuleWrites = com.dailyflow.app.backup.BackupFormat.supportsCalendarRuleWrites(
            com.dailyflow.app.data.SchemaContracts.currentVersion,
        ) && com.dailyflow.app.widget.WidgetActions.DECISION_PROTOCOL >= 3
        val tasks = RoomTaskRepository(database, ReminderDeviceClock(), calendarRuleWrites, weekClockChanges(this))
        UpdatingTaskRepository(ReminderAwareRepository(tasks, runtime.engine) {
            check(!ActiveDatabase.rescuePending(this) && !com.dailyflow.app.backup.DatabaseOpenSafety.currentBlocked(this))
            check(database.reminderDao().alarm()?.state !in com.dailyflow.app.widget.widgetBlockedAlarmStates) {
                "请先在数据管理中处理未完成的系统同步"
            }
        }) { WidgetUpdates.request(this) }
    }
    val repository: TaskRepository get() { check(!ActiveDatabase.rescuePending(this)) { "数据库已进入安全救援流程" }; return repositoryHandle.value }
    val backups: BackupManager by lazy { BackupManager(this, { database }, { reminders.engine }, { reminders.restoreSync }) }
    val calendars by lazy {
        com.dailyflow.app.calendar.CalendarRepository(database, ReminderDeviceClock(), context = this,
            afterCommit = { com.dailyflow.app.calendar.CalendarSync.request(this) }, reminderCoordinator = reminders.engine)
    }
    val taskOrder by lazy { com.dailyflow.app.data.TaskOrderPreference(this) { WidgetUpdates.request(this) } }
    val weekBrowse by lazy { WeekBrowsePreference(this) }
    val widgetStates by lazy { com.dailyflow.app.widget.WidgetStateStore(this) }
}
