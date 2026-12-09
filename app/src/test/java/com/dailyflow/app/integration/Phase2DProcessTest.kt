package com.dailyflow.app.integration

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.backup.Round2AuditSupport
import com.dailyflow.app.calendar.CalendarRepository
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.data.RoomTaskRepository
import com.dailyflow.app.domain.*
import com.dailyflow.app.reminders.*
import java.io.File
import java.io.FileOutputStream
import java.time.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class Phase2DProcessTest {
    private val day = LocalDate.of(2026, 2, 14)
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val root get() = File(checkNotNull(System.getenv("DAILYFLOW_RESTART_2D_ROOT"))).absoluteFile

    private fun open(): DailyFlowDatabase {
        val scoped = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getDatabasePath(name: String) = File(root, name)
        }
        return Room.databaseBuilder(scoped, DailyFlowDatabase::class.java, "2d-synthetic.db")
            .setJournalMode(androidx.room.RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING).build()
    }
    private fun clock(hour: Int) = Clock.fixed(day.atTime(hour, 0).toInstant(ZoneOffset.UTC), ZoneOffset.UTC)
    private fun write(name: String, proof: JSONObject) = FileOutputStream(File(root, name)).use { output ->
        output.write(proof.toString(2).toByteArray(Charsets.UTF_8))
        output.fd.sync()
    }

    @Test fun killedAfterPersonalCommitBeforeEnqueue() = runBlocking {
        assumeTrue(System.getenv("DAILYFLOW_RESTART_2D_STAGE") == "halt")
        assertFalse(File(root, "before.json").exists())
        val db = open()
        val engine = ReminderEngine(db, RecordingScheduler(), RecordingNotifier(), clock(7), { ZoneOffset.UTC })
        val calendars = CalendarRepository(db, clock(7))
        val source = calendars.previewBuiltIn(2026) { context.assets.open(it) }
        calendars.import(source.token, false)
        val tasks = ReminderAwareRepository(RoomTaskRepository(db, clock(7), true), engine)
        val id = tasks.createTask(TaskDraft("SYNTHETIC 2D restart", date = day, rule = RecurrenceRule(Frequency.WORKDAY),
            reminder = ReminderSetting(true, 480)))
        val cursor = requireNotNull(db.reminderDao().alarm())
        assertEquals(id, cursor.taskId)
        val user = CalendarRepository(db, clock(7), reminderCoordinator = engine, afterCommit = {
            val row = requireNotNull(db.calendarUserDao().day(day))
            write("before.json", JSONObject().put("pid", Round2AuditSupport.pid).put("task", id)
                .put("token", cursor.token).put("due", cursor.dueAt).put("stamp", cursor.decisionStamp)
                .put("pendingRevision", row.pendingSyncRevision))
            Runtime.getRuntime().halt(86)
        }).personal
        user.setDay(day, com.dailyflow.app.calendar.PersonalDayMode.AS_WORKDAY)
        fail("Controlled process stop was not reached")
    }

    @Test fun freshProcessReplansAndDoesNotReplayOldAlarm() = runBlocking<Unit> {
        assumeTrue(System.getenv("DAILYFLOW_RESTART_2D_STAGE") == "resume")
        val before = JSONObject(File(root, "before.json").readText(Charsets.UTF_8))
        assertNotEquals(before.getString("pid"), Round2AuditSupport.pid)
        val db = open()
        try {
            val notifier = RecordingNotifier()
            val engine = ReminderEngine(db, RecordingScheduler(), notifier, clock(8), { ZoneOffset.UTC })
            val id = before.getString("task")
            assertEquals(before.getLong("pendingRevision"), db.calendarUserDao().day(day)?.pendingSyncRevision)
            assertEquals(before.getString("stamp"), db.reminderDao().alarm()?.decisionStamp)
            engine.fire(id, day, before.getString("token"))
            assertTrue(notifier.posted.isEmpty())
            val new = requireNotNull(db.reminderDao().alarm())
            assertNotEquals(before.getString("token"), new.token)
            assertNotEquals(before.getString("stamp"), new.decisionStamp)
            assertEquals(id, new.taskId)
            repeat(2) { engine.fire(new.taskId, new.date, new.token) }
            assertEquals(listOf(ReminderKey(id, day)), notifier.posted.map { it.key })
            assertEquals("DELIVERED", db.reminderDao().deliveries().single().status)
            write("after.json", JSONObject().put("pid", Round2AuditSupport.pid).put("task", id)
                .put("newToken", new.token).put("newStamp", new.decisionStamp)
                .put("oldPostCount", 0).put("currentPostCount", notifier.posted.size))
        } finally { db.close() }
    }
}
