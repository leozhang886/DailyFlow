package com.dailyflow.app.widget

import android.app.AlarmManager
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Intent
import android.os.Looper
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadows.ShadowAlarmManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class Round4ClockAuditTest : Round3PressureAudit() {
    private fun write(name: String, row: JSONObject) {
        val target = File(System.getProperty("user.dir"), "build/round4-independent/clock/${method.methodName}")
        target.mkdirs()
        File(target, name + ".json").writeText(row.toString(2), Charsets.UTF_8)
    }

    @Test fun productionBoundaryUsesLocalMidnightAcrossDstAndYearEnd() {
        val cases = listOf(
            Triple("America/New_York", "2026-03-08T05:30:00Z", "2026-03-09T04:00:00Z"),
            Triple("America/New_York", "2026-11-01T04:30:00Z", "2026-11-02T05:00:00Z"),
            Triple("Asia/Tokyo", "2026-12-31T14:55:00Z", "2026-12-31T15:00:00Z"),
            Triple("Asia/Hong_Kong", "2026-11-30T15:59:00Z", "2026-11-30T16:00:00Z"),
        )
        for ((i, row) in cases.withIndex()) {
            val (zone, at, expected) = row
            val clock = Clock.fixed(Instant.parse(at), ZoneId.of(zone))
            val actual = Instant.ofEpochMilli(nextWidgetMidnight(clock)).toString()
            write("boundary-$i", JSONObject().put("zone", zone).put("instant", at).put("expected", expected).put("actual", actual))
            assertEquals(expected, actual)
        }
    }

    @Test fun declaredReceiverRearmsRealPendingIntentAndRebuildsWorkAfterClockChanges() = runBlocking {
        val defaultZone = TimeZone.getDefault()
        val receiver = ComponentName(app, WidgetClockReceiver::class.java)
        val manager = shadowOf(AppWidgetManager.getInstance(app))
        val alarms = shadowOf(app.getSystemService(AlarmManager::class.java))
        val fixture = ClockWorkFixture(app)
        val work = fixture.work
        val info = AppWidgetProviderInfo().apply {
            provider = ComponentName(app, DailyTaskWidgetReceiver::class.java)
            initialLayout = com.dailyflow.app.R.layout.widget_loading
        }
        manager.addInstalledProvider(info)
        manager.addBoundWidget(641, info)
        fun sendDeclared(action: String) {
            app.sendBroadcast(Intent(action).setComponent(receiver))
            shadowOf(Looper.getMainLooper()).idle()
        }
        fun boundary(): ShadowAlarmManager.ScheduledAlarm = alarms.scheduledAlarms.single {
            it.operation?.let { pending -> shadowOf(pending).savedIntent.action == WidgetUpdates.MIDNIGHT } == true
        }
        fun record(label: String, alarm: ShadowAlarmManager.ScheduledAlarm) {
            val expected = LocalDate.now().plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
            val pending = requireNotNull(alarm.operation)
            val saved = shadowOf(pending).savedIntent
            write(label, JSONObject().put("zone", ZoneId.systemDefault().id).put("date", LocalDate.now().toString())
                .put("scheduled", alarm.triggerAtTime).put("expected", expected).put("window", alarm.windowLengthMs)
                .put("whileIdle", alarm.allowWhileIdle).put("alarmType", alarm.type).put("pendingAction", saved.action)
                .put("component", saved.component?.flattenToString()))
            assertEquals(expected, alarm.triggerAtTime)
            assertEquals(AlarmManager.RTC_WAKEUP, alarm.type)
            assertTrue(alarm.allowWhileIdle)
            assertEquals(ShadowAlarmManager.WINDOW_HEURISTIC, alarm.windowLengthMs)
            assertEquals(receiver, saved.component)
        }
        try {
            @Suppress("DEPRECATION")
            assertFalse(app.packageManager.getReceiverInfo(receiver, 0).exported)
            TimeZone.setDefault(TimeZone.getTimeZone("GMT-12:00"))
            val oldDay = LocalDate.now()
            sendDeclared(Intent.ACTION_BOOT_COMPLETED)
            val first = boundary()
            record("boot-registration", first)
            val oldId = app.repository.create("旧日期审计样本", "", oldDay)
            val before = withTimeout(10000) { app.widgetStates.states.first { !it.loading && it.tasks.any { task -> task.taskId == oldId } } }
            assertEquals(oldDay, before.date)
            TimeZone.setDefault(TimeZone.getTimeZone("GMT+14:00"))
            val now = LocalDate.now()
            val newId = app.repository.create("新日期审计样本", "", now)
            app.repository.setCompleted(newId, now, true)
            sendDeclared(Intent.ACTION_TIMEZONE_CHANGED)
            val shifted = boundary()
            record("timezone-registration", shifted)
            assertNotEquals(first.triggerAtTime, shifted.triggerAtTime)
            alarms.fireAlarm(shifted)
            shadowOf(Looper.getMainLooper()).idle()
            record("after-pending-intent-delivery", boundary())
            val frame = withTimeout(10000) { app.widgetStates.states.first { !it.loading && it.tasks.any { task -> task.taskId == newId } } }
            val workCounts = withContext(Dispatchers.IO) {
                listOf(WidgetUpdates.REFRESH_WORK, WidgetUpdates.PERIODIC_WORK).associateWith { name ->
                    work.getWorkInfosForUniqueWork(name).get(10, TimeUnit.SECONDS).count { !it.state.isFinished }
                }
            }
            write("fresh-room-work", JSONObject().put("oldDate", before.date.toString()).put("newDate", frame.date.toString())
                .put("total", frame.tasks.size).put("completed", frame.completedCount).put("oldTaskPresent", frame.tasks.any { it.taskId == oldId })
                .put("unfinishedWork", JSONObject(workCounts)))
            assertEquals(now, frame.date)
            assertEquals(1, frame.completedCount)
            assertEquals(newId, frame.tasks.single().taskId)
            assertEquals(setOf(1), workCounts.values.toSet())
        } finally {
            try { fixture.close() } finally { TimeZone.setDefault(defaultZone) }
        }
    }

    @Config(sdk = [28])
    @Test fun sdk28DeclaredReceiverCompatibility() {
        declaredReceiverRearmsRealPendingIntentAndRebuildsWorkAfterClockChanges()
    }

}
