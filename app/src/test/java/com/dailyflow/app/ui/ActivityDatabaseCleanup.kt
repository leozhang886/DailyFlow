package com.dailyflow.app.ui

import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import com.dailyflow.app.DailyFlowApplication
import com.dailyflow.app.MainActivity
import com.dailyflow.app.backup.ActiveDatabase
import com.dailyflow.app.backup.DatabaseOpenSafety
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import org.junit.rules.ExternalResource
import org.robolectric.Shadows.shadowOf

/** Outer to the Activity rule: close only the healthy database after the host owners finish. */
class ActivityDatabaseCleanup : ExternalResource() {
    private var app: DailyFlowApplication? = null
    private var jobs: List<Job> = emptyList()

    fun track(activity: MainActivity) {
        val application = activity.application as DailyFlowApplication
        app = application
        val models = ViewModelProvider(activity)
        jobs = listOfNotNull(activity.lifecycleScope.coroutineContext[Job],
            models[DailyViewModel::class.java].viewModelScope.coroutineContext[Job],
            models[PlanningViewModel::class.java].viewModelScope.coroutineContext[Job])
    }

    override fun after() {
        val application = app ?: return
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (jobs.any { !it.isCompleted }) {
            check(System.nanoTime() < deadline) { "Host activity owners did not finish before database cleanup" }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(1)
        }
        if (application.databaseWasInitialized && !ActiveDatabase.rescuePending(application) &&
            !DatabaseOpenSafety.currentBlocked(application)) {
            application.database.close()
        }
    }
}
