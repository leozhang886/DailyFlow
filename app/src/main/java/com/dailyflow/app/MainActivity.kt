package com.dailyflow.app

import android.os.Bundle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.*
import com.dailyflow.app.reminders.ReminderIntents
import android.content.Intent
import com.dailyflow.app.widget.WidgetNavigation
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
import com.dailyflow.app.ui.ColdRescueScreen

class MainActivity : ComponentActivity() {
    private var recoveryMode = false
    private var reminderRefresh: Job? = null
    private lateinit var model: DailyViewModel
    private lateinit var planner: PlanningViewModel
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as DailyFlowApplication
        val issue = if (ActiveDatabase.rescuePending(app)) null else runCatching { ActiveDatabase.selectedName(app) }.exceptionOrNull()
        if (ActiveDatabase.rescuePending(app) || issue != null) {
            recoveryMode = true
            setContent { FlowTheme { ColdRescueScreen(app, !app.databaseWasInitialized, (issue as? BackupFailure)?.explanation, { recreate() }, { finishAndRemoveTask() }) } }
            return
        }
        val repository = (application as DailyFlowApplication).repository
        model = ViewModelProvider(this, DailyViewModel.Factory(repository))[DailyViewModel::class.java]
        planner=ViewModelProvider(this,PlanningViewModel.Factory(repository))[PlanningViewModel::class.java]
        if (savedInstanceState == null || intent.action == ReminderIntents.OPEN) handleWidgetIntent(intent)
        setContent { FlowTheme { DailyFlowApp(model,planner) } }
    }
    override fun onResume() {
        super.onResume()
        if (recoveryMode || ActiveDatabase.rescuePending(this)) return
        reminderRefresh = lifecycleScope.launch { runCatching { (application as DailyFlowApplication).reminders.refresh() } }
    }
    override fun onPause() { reminderRefresh?.cancel(); super.onPause() }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent); setIntent(intent); if (!recoveryMode) handleWidgetIntent(intent)
    }
    private fun handleWidgetIntent(intent: Intent) {
        if(intent.data?.scheme=="dailyflow" && !planner.canNavigateAway())return
        ReminderIntents.destination(intent)?.let { model.openReminderTask(it.taskId, it.date) }
        WidgetNavigation.destination(intent)?.let { (id, date) -> model.openWidgetTask(id, date) }
        if (intent.dataString == "dailyflow://widget/today") model.openWidgetHome()
    }
}
