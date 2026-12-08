package com.dailyflow.app.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Intent
import android.os.Looper
import androidx.work.WorkInfo
import java.io.File
import java.time.LocalDate
import java.util.TimeZone
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35])
@LooperMode(LooperMode.Mode.PAUSED)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ClockFixtureLifecycleTest : Round3PressureAudit() {
    private fun bind() {
        val info = AppWidgetProviderInfo().apply {
            provider = ComponentName(app, DailyTaskWidgetReceiver::class.java)
            initialLayout = com.dailyflow.app.R.layout.widget_loading
        }
        shadowOf(AppWidgetManager.getInstance(app)).apply {
            addInstalledProvider(info)
            addBoundWidget(641, info)
        }
    }
    private fun send(action: String) {
        app.sendBroadcast(Intent(action).setComponent(ComponentName(app, WidgetClockReceiver::class.java)))
        shadowOf(Looper.getMainLooper()).idle()
    }
    private fun json(infos: List<WorkInfo>) = JSONArray().apply {
        infos.forEach { put(JSONObject().put("id", it.id.toString()).put("state", it.state.name)
            .put("attempts", it.runAttemptCount)) }
    }
    private fun record(name: String, row: JSONObject) {
        val folder = File("build/fix5-clock/${method.methodName}").apply { mkdirs() }
        File(folder, "$name.json").writeText(row.toString(2), Charsets.UTF_8)
    }

    @Test fun pendingPhaseThenRealWorkerSucceedsWithCorrectTimezoneRoomData() = runBlocking {
        val zone = TimeZone.getDefault()
        try {
            ClockWorkFixture(app).use { fixture ->
                bind()
                TimeZone.setDefault(TimeZone.getTimeZone("GMT-12:00"))
                val oldDate = LocalDate.now()
                val old = app.repository.create("旧日期时钟夹具样本", "", oldDate)
                send(Intent.ACTION_BOOT_COMPLETED)
                TimeZone.setDefault(TimeZone.getTimeZone("GMT+14:00"))
                val newDate = LocalDate.now()
                val current = app.repository.create("新日期时钟夹具样本", "", newDate)
                app.repository.setCompleted(current, newDate, true)
                send(Intent.ACTION_TIMEZONE_CHANGED)
                val before = withTimeout(10000) { app.widgetStates.states.first {
                    !it.loading && it.date == newDate && it.tasks.any { task -> task.taskId == current }
                } }
                assertEquals(current, before.tasks.single().taskId)
                assertEquals(1, before.completedCount)
                val pending = fixture.infos(WidgetUpdates.REFRESH_WORK)
                assertEquals(1, pending.count { !it.state.isFinished })
                fixture.awaitStartupQueued()
                assertTrue(fixture.queuedMainTasks > 0)
                fixture.releaseWorkers()
                val done = fixture.awaitRefreshSuccess()
                assertEquals(WorkInfo.State.SUCCEEDED, done.single().state)
                assertEquals(0, done.count { !it.state.isFinished })
                val after = withTimeout(10000) { app.widgetStates.states.first {
                    !it.loading && it.date == newDate && it.tasks.any { task -> task.taskId == current }
                } }
                assertEquals(current, after.tasks.single().taskId)
                assertEquals(newDate, after.date)
                assertEquals(1, after.completedCount)
                assertFalse(after.tasks.any { it.taskId == old })
                assertNotNull(app.database.taskDao().task(old))
                val rawTaskCount = app.database.taskDao().taskCount()
                assertEquals(2, rawTaskCount)
                assertEquals(5, app.database.openHelper.readableDatabase.version)
                record("real-worker", JSONObject().put("oldDate", oldDate.toString()).put("newDate", newDate.toString())
                    .put("pending", json(pending)).put("completed", json(done)).put("rawTasks", rawTaskCount)
                    .put("completedTasksInCurrentDate", after.completedCount))
            }
        } finally { TimeZone.setDefault(zone) }
    }

    @Test fun cancellingHeldWorkPreservesExistingDataAndClosesOwnedAsyncTasks() = runBlocking {
        ClockWorkFixture(app).use { fixture ->
            val date = LocalDate.now()
            val id = app.repository.create("取消清理保护样本", "", date)
            app.repository.setCompleted(id, date, true)
            val original = app.database.taskDao().task(id)
            assertNotNull(original)
            val originalDay = app.repository.observeDay(date).first().single()
            assertTrue(originalDay.completed)
            bind()
            send(Intent.ACTION_BOOT_COMPLETED)
            val before = fixture.infos(WidgetUpdates.REFRESH_WORK)
            assertEquals(1, before.count { !it.state.isFinished })
            fixture.awaitStartupQueued()
            assertTrue(fixture.queuedMainTasks > 0)
            fixture.close()
            assertTrue(fixture.closedCleanly)
            assertTrue(fixture.ownedExecutorsTerminated)
            assertTrue(fixture.delegateRestored)
            assertEquals(0, fixture.queuedMainTasks)
            assertTrue(fixture.statesAfterCancel.values.flatten().isNotEmpty())
            assertTrue(fixture.statesAfterCancel.values.flatten().all { it.state == WorkInfo.State.CANCELLED })
            assertEquals(original, app.database.taskDao().task(id))
            assertEquals(originalDay, app.repository.observeDay(date).first().single())
            assertEquals(1, app.database.taskDao().taskCount())
            assertEquals(5, app.database.openHelper.readableDatabase.version)
            record("cancelled", JSONObject().put("before", json(before))
                .put("refreshAfter", json(fixture.statesAfterCancel.getValue(WidgetUpdates.REFRESH_WORK)))
                .put("periodicAfter", json(fixture.statesAfterCancel.getValue(WidgetUpdates.PERIODIC_WORK)))
                .put("mainQueued", fixture.queuedMainTasks).put("executorsTerminated", fixture.ownedExecutorsTerminated)
                .put("delegateRestored", fixture.delegateRestored).put("existingTaskAndCompletionPreserved", true)
                .put("rawTaskCount", app.database.taskDao().taskCount()))
        }
    }
}
