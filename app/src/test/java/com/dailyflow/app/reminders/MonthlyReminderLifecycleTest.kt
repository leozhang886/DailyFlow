package com.dailyflow.app.reminders

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.data.useTestDatabase
import com.dailyflow.app.data.RoomTaskRepository
import com.dailyflow.app.domain.*
import java.time.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class MonthlyReminderLifecycleTest {
    @Test fun largeEarlyOffsetUsesRealAlarmCursorAndRejectsAnOldBroadcast(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val day = LocalDate.of(2027, 3, 31)
        val dueDay = day.minusDays(400)
        val clock = MutableReminderClock(dueDay.atTime(7, 0).toInstant(ZoneOffset.UTC))
        val scheduler = RecordingScheduler()
        val notifier = RecordingNotifier()
        Room.inMemoryDatabaseBuilder(app, DailyFlowDatabase::class.java).build().useTestDatabase { db ->
            val engine = ReminderEngine(db, scheduler, notifier, clock, { ZoneOffset.UTC })
            val raw = RoomTaskRepository(db, clock)
            val tasks = ReminderAwareRepository(raw, engine)
            val id = raw.create("SYNTHETIC", "", dueDay, RecurrenceRule(Frequency.MONTHLY, monthDay = 31))
            db.reminderDao().saveRule(ReminderRuleEntity(id, true, 8 * 60, -400))
            engine.reconcile()
            val old = requireNotNull(db.reminderDao().alarm())
            assertEquals(day, old.date)
            assertEquals(dueDay.atTime(8, 0).toInstant(ZoneOffset.UTC).toEpochMilli(), old.dueAt)

            assertTrue(tasks.setMonthlyPaused(id, true, 0))
            clock.now = Instant.ofEpochMilli(old.dueAt)
            engine.fire(id, day, old.token)
            assertTrue(notifier.posted.isEmpty())
            assertTrue(tasks.setMonthlyPaused(id, false, 1))
            engine.fire(id, day, old.token)
            assertTrue(notifier.posted.isEmpty())

            val nextMonth = day.plusMonths(2)
            clock.now = nextMonth.minusDays(400).atTime(7, 0).toInstant(ZoneOffset.UTC)
            engine.reconcile()
            val next = requireNotNull(db.reminderDao().alarm())
            assertEquals(nextMonth, next.date)
            assertEquals(id, next.taskId)
            clock.now = Instant.ofEpochMilli(next.dueAt)
            engine.fire(id, nextMonth, next.token)
            engine.fire(id, nextMonth, next.token)
            assertEquals(listOf(ReminderKey(id, nextMonth)), notifier.posted.map { it.key })
            assertEquals("DELIVERED", db.reminderDao().deliveries().single().status)
        }
    }
}
