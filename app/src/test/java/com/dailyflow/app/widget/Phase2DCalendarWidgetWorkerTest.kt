package com.dailyflow.app.widget

import android.Manifest
import android.os.Looper
import androidx.work.WorkInfo
import com.dailyflow.app.calendar.*
import com.dailyflow.app.data.RoomTaskRepository
import com.dailyflow.app.domain.*
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadows.ShadowStatFs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class Phase2DCalendarWidgetWorkerTest : Round3PressureAudit() {
    @Test fun realWorkerAcknowledgesV2AndPersonalGenerationAfterExecution() = runBlocking {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ShadowStatFs.registerStats(app.filesDir, 65_536, 49_152, 32_768)
        ClockWorkFixture(app).use { work ->
            val day = LocalDate.now()
            val preview = app.calendars.previewBuiltIn(2027)
            assertEquals(CalendarActivationStatus.INACTIVE, preview.verification.activation)
            assertTrue(app.calendars.import(preview.token, false).changed)
            assertTrue(app.calendars.personal.setDay(day, PersonalDayMode.AS_REST_DAY))
            work.awaitStartupQueued()
            val jobs = work.infos("dailyflow-calendar-sync")
            assertTrue(jobs.isNotEmpty() && jobs.none { it.state.isFinished })
            assertNotNull(app.database.calendarDao().year(2027)?.pendingSyncRevision)
            assertNotNull(app.database.calendarUserDao().day(day)?.pendingSyncRevision)
            work.releaseWorkers()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            var finished: List<WorkInfo>
            do {
                shadowOf(Looper.getMainLooper()).idle()
                finished = work.infos("dailyflow-calendar-sync")
                check(System.nanoTime() < deadline) { "Calendar synchronization did not finish: ${finished.map { it.state }}" }
                Thread.yield()
            } while (finished.isEmpty() || finished.any { !it.state.isFinished })
            assertTrue(finished.all { it.state == WorkInfo.State.SUCCEEDED })
            assertNull(app.database.calendarDao().year(2027)?.pendingSyncRevision)
            assertNull(app.database.calendarUserDao().day(day)?.pendingSyncRevision)
            assertEquals(PersonalDayMode.AS_REST_DAY.name, app.database.calendarUserDao().day(day)?.mode)
            assertEquals(365, app.database.calendarDao().days(preview.datasetId).size)
        }
    }

    @Test fun unknownAndKnownTasksRenderWithoutFalseAllCompleteAt300Percent() = runBlocking {
        val day = LocalDate.now()
        val raw = RoomTaskRepository(app.database, com.dailyflow.app.reminders.ReminderDeviceClock(), true)
        val personal = raw.create("合成每日", "", day, RecurrenceRule(Frequency.DAILY))
        raw.setCompleted(personal, day, true)
        val pending = raw.create("合成工作日", "", day, RecurrenceRule(Frequency.WORKDAY))
        val planned = raw.observePlannedDay(day).first()
        assertEquals(OccurrenceQualification.PENDING, planned.single { it.taskId == pending }.qualification)
        val frame = app.widgetStates.observeDate(day).first { !it.loading }
        assertEquals(listOf(personal), frame.tasks.map { it.taskId })
        assertEquals(1, frame.pendingCalendarCount)
        assertFalse(frame.allCompleted)
        val rendered = render(frame, "2d-pending-300-percent", 160, 3f)
        assertTrue(rendered.text.any { it.contains("待确认") })
        assertFalse(rendered.text.any { it.contains("全部完成") })
        assertTrue(rendered.text.any { it.startsWith("打开") })
    }
}
