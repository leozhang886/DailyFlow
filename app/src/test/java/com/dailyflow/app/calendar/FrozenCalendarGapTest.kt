package com.dailyflow.app.calendar

import android.app.Application
import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.data.RoomTaskRepository
import com.dailyflow.app.domain.EditScope
import com.dailyflow.app.domain.Frequency
import com.dailyflow.app.domain.OccurrenceQualification
import com.dailyflow.app.domain.OccurrenceOverride
import com.dailyflow.app.domain.RecurrenceRule
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class FrozenCalendarGapTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val now = LocalDate.of(2026, 3, 7)
    private val clock = Clock.fixed(Instant.parse("2026-03-07T09:00:00Z"), ZoneOffset.UTC)
    private suspend fun inRoom(block: suspend (DailyFlowDatabase) -> Unit) {
        val db = Room.inMemoryDatabaseBuilder(app, DailyFlowDatabase::class.java).build()
        try { block(db) } finally { db.close() }
    }

    @Test fun EX05_EX06_ordinaryDatesKeepOfficialTypesThroughPersonalChanges() = runBlocking<Unit> {
        inRoom { db ->
            val calendars = CalendarRepository(db, clock)
            val builtIn = calendars.previewBuiltIn(2026) { app.assets.open(it) }
            calendars.import(builtIn.token, false)
            val tasks = RoomTaskRepository(db, clock, true)
            val work = tasks.create("synthetic work", "", now, RecurrenceRule(Frequency.WORKDAY))
            val rest = tasks.create("synthetic rest", "", now, RecurrenceRule(Frequency.REST_DAY))
            val saturday = now
            val monday = now.plusDays(2)
            val oldSaturday = calendars.classify(saturday)
            val oldMonday = calendars.classify(monday)
            assertEquals(CalendarDayType.NORMAL_REST_DAY, oldSaturday.type)
            assertEquals(CalendarDayType.NORMAL_WORKDAY, oldMonday.type)
            assertEquals(rest, tasks.observeDay(saturday).first().single().taskId)
            assertEquals(work, tasks.observeDay(monday).first().single().taskId)
            assertTrue(calendars.personal.setDay(saturday, PersonalDayMode.AS_WORKDAY))
            assertTrue(calendars.personal.setDay(monday, PersonalDayMode.AS_REST_DAY))
            assertEquals(work, tasks.observeDay(saturday).first().single().taskId)
            assertEquals(rest, tasks.observeDay(monday).first().single().taskId)
            assertEquals(oldSaturday, calendars.classify(saturday))
            assertEquals(oldMonday, calendars.classify(monday))
        }
    }

    @Test fun EX11_FB04_annualUpdateAndRejectedOverridesKeepOriginalCompletionAfterStop() = runBlocking<Unit> {
        inRoom { db ->
            val past = now.minusDays(1)
            val task = RoomTaskRepository(db, clock, true)
            val id = task.create("synthetic original title", "synthetic original note", past, RecurrenceRule(Frequency.DAILY))
            task.setCompleted(id, past, true)
            val saved = requireNotNull(db.calendarDao().completed(id, past))
            val state = requireNotNull(db.taskDao().dayState(id, past))
            val events = db.calendarUserDao().events(past)
            val calendars = CalendarRepository(db, clock)
            val installed = calendars.previewBuiltIn(2026) { app.assets.open(it) }
            calendars.import(installed.token, false)
            for (mode in listOf(OccurrenceOverride.FORCE, OccurrenceOverride.SKIP)) {
                try {
                    task.setOccurrenceOverride(id, past, mode, confirmPast = true)
                    fail("Completed history accepted "+mode)
                } catch (_: IllegalArgumentException) { }
                assertNull(db.taskDao().exception(id, past))
                assertEquals(state, db.taskDao().dayState(id, past))
            }
            task.delete(id, now, EditScope.SERIES)
            assertEquals(saved, db.calendarDao().completed(id, past))
            assertEquals(events, db.calendarUserDao().events(past))
            val historical = task.observeHistory(past, past).first().single()
            assertEquals(past, historical.date)
            assertEquals("synthetic original title", historical.title)
            assertEquals("synthetic original note", historical.note)
            assertEquals(saved.completedAt, historical.completedAt)
            assertTrue(task.observeDay(now.plusDays(1)).first().isEmpty())
        }
    }

    @Test fun FB02_unknownDayKeepsOrdinaryPendingAndForcedTasksSeparate() = runBlocking<Unit> {
        inRoom { db ->
            val tasks = RoomTaskRepository(db, clock, true)
            val id = tasks.create("synthetic work", "", now, RecurrenceRule(Frequency.WORKDAY))
            val rest = tasks.create("synthetic rest", "", now, RecurrenceRule(Frequency.REST_DAY))
            val single = tasks.create("synthetic once", "", now)
            val daily = tasks.create("synthetic daily", "", now, RecurrenceRule(Frequency.DAILY))
            val weekly = tasks.create("synthetic weekly", "", now, RecurrenceRule(Frequency.WEEKLY, weekdays = setOf(now.dayOfWeek)))
            assertTrue(tasks.setOccurrenceOverride(id, now, OccurrenceOverride.FORCE))
            val decision = tasks.observePlannedDay(now).first().associateBy { it.taskId }
            assertEquals(setOf(id, rest, single, daily, weekly), decision.keys)
            assertEquals(OccurrenceQualification.PENDING, decision[rest]?.qualification)
            for (eligible in listOf(id, single, daily, weekly)) assertEquals(OccurrenceQualification.MATCH, decision[eligible]?.qualification)
            assertFalse(tasks.observeDay(now.plusDays(1)).first().any { it.taskId == id })
        }
    }

    @Test fun FB05_FB06_onlyConfirmedHistoricalAndAfterEndOverrideAreVisible() = runBlocking<Unit> {
        inRoom { db ->
            val begin = now.minusDays(5)
            val past = now.minusDays(2)
            val afterEnd = now.plusDays(1)
            val stop = now.plusDays(3)
            val tasks = RoomTaskRepository(db, clock, true)
            val initial = RecurrenceRule(Frequency.WORKDAY, untilDate = now)
            val id = tasks.create("synthetic work", "", begin, initial)
            assertTrue(tasks.observeDay(past).first().isEmpty())
            assertTrue(tasks.setOccurrenceOverride(id, past, OccurrenceOverride.FORCE, confirmPast = true))
            assertEquals(id, tasks.observeDay(past).first().single().taskId)
            assertTrue(tasks.observeDay(past.minusDays(1)).first().isEmpty())
            assertTrue(tasks.observeDay(past.plusDays(1)).first().isEmpty())
            assertEquals("FORCE_TASK_DAY", db.calendarUserDao().events(past).single().action)
            assertNull(db.calendarDao().completed(id, past))
            assertTrue(tasks.setOccurrenceOverride(id, afterEnd, OccurrenceOverride.FORCE))
            assertEquals(id, tasks.observeDay(afterEnd).first().single().taskId)
            assertTrue(tasks.observeDay(afterEnd.plusDays(1)).first().isEmpty())
            val onStopDay = Clock.fixed(stop.atStartOfDay().toInstant(ZoneOffset.UTC), ZoneOffset.UTC)
            RoomTaskRepository(db, onStopDay, true).delete(id, stop, EditScope.SERIES)
            assertEquals(stop, db.taskDao().task(id)?.stoppedFrom)
            assertEquals(initial.untilDate, db.taskDao().rule(id)?.untilDate)
            assertEquals(Frequency.WORKDAY, db.taskDao().rule(id)?.frequency)
            assertEquals(id, tasks.observeDay(afterEnd).first().single().taskId)
            try {
                tasks.setOccurrenceOverride(id, stop, OccurrenceOverride.FORCE)
                fail("Stopped series accepted FORCE")
            } catch (_: IllegalArgumentException) { }
            assertNull(db.taskDao().exception(id, stop))
        }
    }

    @Test fun FA08_legacyAnnualVersionChangesOnlyAfterExplicitApproval() = runBlocking<Unit> {
        inRoom { db ->
            val repo = CalendarRepository(db, clock, allowSynthetic = true)
            val legacy = repo.preview(CalendarFormat.encode(syntheticCalendar(2026, periods = null)).inputStream())
            repo.import(legacy.token, true)
            val oldPointer = requireNotNull(db.calendarDao().year(2026))
            val oldRows = db.calendarDao().days(legacy.datasetId)
            val newer = repo.preview(app.assets.open("annual-calendars/cn-mainland-2026.dailyflow-calendar.json"))
            assertTrue(newer.changedDays > 0)
            assertNotEquals(legacy.datasetId, newer.datasetId)
            assertEquals(oldPointer, db.calendarDao().year(2026))
            try {
                repo.import(newer.token, false)
                fail("Unapproved source activated")
            } catch (_: CalendarFailure) { }
            assertEquals(oldPointer, db.calendarDao().year(2026))
            assertTrue(repo.import(newer.token, true).changed)
            val final = requireNotNull(db.calendarDao().year(2026))
            assertEquals(newer.datasetId, final.activeDatasetId)
            assertEquals(oldPointer.revision + 1, final.revision)
            assertEquals(365, db.calendarDao().days(newer.datasetId).size)
            assertEquals(oldRows, db.calendarDao().days(legacy.datasetId))
        }
    }

    @Test fun FC11_failedHistoryWriteIsAtomicAcrossNativeReopen() = runBlocking<Unit> {
        val day = now.minusDays(1)
        val dbName = "synthetic-fc11.db"
        val first = DailyFlowDatabase.open(app, dbName)
        val id: String
        val originalEvents: List<HistoryAdjustmentEvent>
        try {
            val tasks = RoomTaskRepository(first, clock)
            id = tasks.create("synthetic completed history", "protected", day)
            tasks.setCompleted(id, day, true)
            originalEvents = first.calendarUserDao().events(day)
            val sql = first.openHelper.writableDatabase
            sql.execSQL("CREATE TEMP TRIGGER fc11_fail BEFORE INSERT ON history_adjustment_events BEGIN SELECT RAISE(ABORT,'synthetic failure'); END")
            try {
                try { tasks.setCompleted(id, day, false); fail("History failure did not roll back completion") }
                catch (_: SQLiteConstraintException) { }
                try { CalendarUserRepository(first, clock).setDay(day, PersonalDayMode.AS_WORKDAY, true); fail("History failure did not roll back personal data") }
                catch (_: SQLiteConstraintException) { }
            } finally { sql.execSQL("DROP TRIGGER fc11_fail") }
        } finally { first.close() }
        val reopened = DailyFlowDatabase.open(app, dbName)
        try {
            assertTrue(reopened.taskDao().dayState(id, day)?.completed == true)
            assertEquals("protected", reopened.calendarDao().completed(id, day)?.note)
            assertEquals(originalEvents, reopened.calendarUserDao().events(day))
            assertNull(reopened.calendarUserDao().day(day))
            com.dailyflow.app.backup.BackupSchema.checkDatabase(reopened.openHelper.readableDatabase)
        } finally { reopened.close() }
    }
}

