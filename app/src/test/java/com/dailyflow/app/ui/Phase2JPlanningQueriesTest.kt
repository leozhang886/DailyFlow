package com.dailyflow.app.ui

import android.content.Context
import android.os.Looper
import androidx.activity.compose.setContent
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.MainActivity
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.data.RecurrenceRuleEntity
import com.dailyflow.app.data.RoomTaskRepository
import com.dailyflow.app.data.TaskEntity
import com.dailyflow.app.domain.Frequency
import com.dailyflow.app.domain.TaskRepository
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w411dp-h891dp")
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class Phase2JPlanningQueriesTest {
    @get:Rule(order = 0) val resources = ActivityDatabaseCleanup()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<MainActivity>()

    private fun await(condition: () -> Boolean) = compose.waitUntil(15_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    @Test fun repeatedTaskManagementDoesNotReadTheWholeHistoryMonth() {
        compose.runOnUiThread { resources.track(compose.activity) }
        val context = ApplicationProvider.getApplicationContext<Context>()
        val queries = AtomicInteger()
        val historyRequests = AtomicInteger()
        val db = Room.inMemoryDatabaseBuilder(context, DailyFlowDatabase::class.java)
            .setQueryCallback({ sql, _ -> if ("LEFT JOIN task_day_states" in sql) queries.incrementAndGet() }, Executor { it.run() }).build()
        val store = ViewModelStore()
        val clock = Clock.fixed(Instant.parse("2030-03-31T12:00:00Z"), ZoneOffset.UTC)
        val start = LocalDate.of(2030, 3, 1)
        val room = RoomTaskRepository(db, clock)
        val repo = object : TaskRepository by room {
            override fun observeHistory(from: LocalDate, to: LocalDate) = room.observeHistory(from, to).also { historyRequests.incrementAndGet() }
        }
        var planner: PlanningViewModel? = null
        try {
            runBlocking {
                db.withTransaction {
                    repeat(20) { n ->
                        val id = "planning-sample-$n"
                        db.taskDao().insertTask(TaskEntity(id, "合成系列 $n", "", start, createdAt = n.toLong(), updatedAt = n.toLong()))
                        db.taskDao().insertRule(RecurrenceRuleEntity(id, Frequency.DAILY, 1, 0, null))
                    }
                }
            }
            compose.runOnUiThread {
                val model = PlanningViewModel(repo, clock).also { store.put("planner", it); it.openManage() }
                planner = model
                compose.activity.setContent { FlowTheme { PlanningScreen(model) {} } }
            }
            val model = requireNotNull(planner)
            await { model.series.value.items.size == 20 }
            compose.waitForIdle()
            if (historyRequests.get() > 0) await { model.history.value.items.size == 600 }
            val managementQueries = queries.get()
            val managementRequests = historyRequests.get()
            compose.runOnUiThread { model.openHistory() }
            await { model.history.value.items.size == 600 }
            val allQueries = queries.get()
            val dir = File(System.getProperty("user.dir"), "build/phase2j-planning").apply { mkdirs() }
            File(dir, "query-counts.json").writeText(JSONObject().put("series", 20).put("days", 30).put("historyRows", 600)
                .put("historyRequestsInManagement", managementRequests).put("dailyQueriesInManagement", managementQueries)
                .put("dailyQueriesAfterOpeningHistory", allQueries).toString(), Charsets.UTF_8)
            assertEquals(0, managementRequests)
            assertEquals(0, managementQueries)
            assertEquals(30, allQueries)
        } finally {
            val job = planner?.viewModelScope?.coroutineContext?.get(Job)
            compose.runOnUiThread { store.clear() }
            try { await { job?.isCompleted != false } } finally { db.close() }
        }
    }
}
