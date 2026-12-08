package com.dailyflow.app

import android.app.Application
import com.dailyflow.app.reminders.*
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.data.RoomTaskRepository
import com.dailyflow.app.data.UpdatingTaskRepository
import com.dailyflow.app.widget.WidgetUpdates
import com.dailyflow.app.domain.TaskRepository
import com.dailyflow.app.backup.BackupManager
import com.dailyflow.app.backup.ActiveDatabase

class DailyFlowApplication : Application() {
    private val databaseIssueMutable = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val databaseIssue: kotlinx.coroutines.flow.StateFlow<String?> = databaseIssueMutable
    internal fun reportDatabaseIssue(message:String) { databaseIssueMutable.value=message }
    private val databaseHandle = lazy { DailyFlowDatabase.open(this) }
    val database: DailyFlowDatabase get() { check(!ActiveDatabase.rescuePending(this)) { "数据库已进入安全救援流程" }; return databaseHandle.value }
    val databaseWasInitialized: Boolean get() = databaseHandle.isInitialized()
    val reminders: ReminderRuntime by lazy { ReminderRuntime(this, database) }
    private val repositoryHandle = lazy { UpdatingTaskRepository(ReminderAwareRepository(RoomTaskRepository(database), reminders.engine)) { WidgetUpdates.request(this) } }
    val repository: TaskRepository get() { check(!ActiveDatabase.rescuePending(this)) { "数据库已进入安全救援流程" }; return repositoryHandle.value }
    val backups: BackupManager by lazy { BackupManager(this, { database }, { reminders.engine }, { reminders.restoreSync }) }
}
