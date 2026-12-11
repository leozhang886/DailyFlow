package com.dailyflow.app

import android.os.Bundle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.*
import com.dailyflow.app.reminders.ReminderIntents
import android.content.Intent
import com.dailyflow.app.widget.WidgetNavigation
import com.dailyflow.app.widget.WidgetUpdates
import com.dailyflow.app.widget.usesK80NativeWidget
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.dailyflow.app.ui.FlowTheme
import androidx.lifecycle.ViewModelProvider
import com.dailyflow.app.ui.DailyFlowApp
import com.dailyflow.app.ui.DailyViewModel
import com.dailyflow.app.ui.PlanningViewModel
import com.dailyflow.app.backup.ActiveDatabase
import com.dailyflow.app.backup.BackupFailure
import com.dailyflow.app.backup.BackupDiskSpace
import com.dailyflow.app.backup.FirstDatabaseInitialization
import com.dailyflow.app.ui.LowSpaceDatabaseScreen
import com.dailyflow.app.ui.ColdRescueScreen
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue

class MainActivity : ComponentActivity() {
    private var recoveryMode = false
    private var reminderRefresh: Job? = null
    private lateinit var model: DailyViewModel
    private lateinit var planner: PlanningViewModel
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as DailyFlowApplication
        val selection = if (ActiveDatabase.rescuePending(app)) null else runCatching { ActiveDatabase.selectedName(app) }
        val issue = selection?.exceptionOrNull()
        val firstRetry = selection?.getOrNull()?.let { FirstDatabaseInitialization.retryPending(app, it) } == true
        if (ActiveDatabase.rescuePending(app) || issue != null || firstRetry) {
            recoveryMode = true
            setContent {
                val currentIssue by app.databaseIssue.collectAsState()
                FlowTheme {
                    val message = (issue as? BackupFailure)?.explanation ?: currentIssue
                    when {
                        firstRetry && (message == null || message == FirstDatabaseInitialization.MESSAGE) ->
                            firstInitializationRetry(app)
                        message == BackupDiskSpace.CLOSE_MESSAGE -> LowSpaceDatabaseScreen(message)
                        else -> ColdRescueScreen(app, !app.databaseWasInitialized, message, { recreate() }, { finishAndRemoveTask() })
                    }
                }
            }
            return
        }
        val repository = (application as DailyFlowApplication).repository
        model = ViewModelProvider(this, DailyViewModel.Factory(repository, app.taskOrder, app.weekBrowse))[DailyViewModel::class.java]
        planner=ViewModelProvider(this,PlanningViewModel.Factory(repository))[PlanningViewModel::class.java]
        if (savedInstanceState == null || intent.action == ReminderIntents.OPEN) handleWidgetIntent(intent)
        setContent {
            val issue by app.databaseIssue.collectAsState()
            FlowTheme {
                when {
                    issue == BackupDiskSpace.CLOSE_MESSAGE -> LowSpaceDatabaseScreen(BackupDiskSpace.CLOSE_MESSAGE)
                    issue == FirstDatabaseInitialization.MESSAGE -> firstInitializationRetry(app)
                    issue == BackupDiskSpace.OPEN_MESSAGE -> LowSpaceDatabaseScreen {
                        app.retryDatabaseOpen()
                        recreate()
                    }
                    issue != null -> ColdRescueScreen(app, !app.databaseWasInitialized, issue, { recreate() }, { finishAndRemoveTask() })
                    else -> DailyFlowApp(model, planner)
                }
            }
        }
    }
    @androidx.compose.runtime.Composable
    private fun firstInitializationRetry(app: DailyFlowApplication) {
        LowSpaceDatabaseScreen(
            message = FirstDatabaseInitialization.MESSAGE,
            title = FirstDatabaseInitialization.TITLE,
            retryLabel = "重新尝试",
            onLater = { finishAndRemoveTask() },
        ) {
            app.retryDatabaseOpen()
            recreate()
        }
    }

    override fun onResume() {
        super.onResume()
        if (recoveryMode || ActiveDatabase.rescuePending(this) || (application as DailyFlowApplication).databaseIssue.value!=null) return
        if (usesK80NativeWidget()) runCatching { WidgetUpdates.request(this) }
        reminderRefresh = lifecycleScope.launch { runCatching {
            val app=application as DailyFlowApplication
            app.reminders.refresh()
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                com.dailyflow.app.calendar.CalendarSync.requestPending(app)
            }
        } }
    }
    override fun onPause() { reminderRefresh?.cancel(); super.onPause() }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent); setIntent(intent); if (!recoveryMode && (application as DailyFlowApplication).databaseIssue.value==null) handleWidgetIntent(intent)
    }
    private fun handleWidgetIntent(intent: Intent) {
        if(intent.data?.scheme=="dailyflow" && !planner.canNavigateAway())return
        ReminderIntents.destination(intent)?.let { model.openReminderTask(it.taskId, it.date) }
        WidgetNavigation.destination(intent)?.let { (id, date) -> model.openWidgetTask(id, date) }
        if (intent.dataString == "dailyflow://widget/today") model.openWidgetHome()
    }
}
