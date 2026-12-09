package com.dailyflow.app.calendar

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.data.RoomTaskRepository
import com.dailyflow.app.domain.*
import com.dailyflow.app.reminders.ReminderKey
import com.dailyflow.app.reminders.ReminderRuleEntity
import com.dailyflow.app.reminders.snapshot
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class Phase2CPersonalCalendarTest {
    private val date = LocalDate.of(2026, 2, 14)
    private val clock = Clock.fixed(date.atStartOfDay().toInstant(ZoneOffset.UTC), ZoneOffset.UTC)

    private suspend fun isolated(check: suspend (DailyFlowDatabase) -> Unit) {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Application>(), DailyFlowDatabase::class.java).build()
        try { check(db) } finally { db.close() }
    }

    @Test fun personalWorkRestClearAndTaskPrecedenceKeepOfficialFacts() = runBlocking {
        isolated { db ->
            val verified = CalendarVerification(CalendarSourceConfirmation.SYNTHETIC_TEST, CalendarIntegrityStatus.VERIFIED)
            val official = CalendarClassification(date, CalendarDayType.MAKEUP_WORKDAY, statutoryHoliday = false,
                inHolidayPeriod = false, verification = verified)
            val holiday = date.plusDays(1)
            val holidayOfficial = CalendarClassification(holiday, CalendarDayType.LEGAL_HOLIDAY,
                statutoryHoliday = true, inHolidayPeriod = true, verification = verified)
            val task = RoomTaskRepository(db, clock, true) {
                when (it) { date -> official; holiday -> holidayOfficial; else -> CalendarDateClassifier.unknown(it) }
            }
            val user = CalendarUserRepository(db, clock)
            val work = task.create("工作", "", date, RecurrenceRule(Frequency.WORKDAY))
            val rest = task.create("休息", "", date, RecurrenceRule(Frequency.REST_DAY))
            val period = task.create("假期", "", date, RecurrenceRule(Frequency.HOLIDAY_PERIOD))
            assertEquals(listOf(work), task.observeDay(date).first().map { it.taskId })
            assertTrue(user.setDay(date, PersonalDayMode.AS_REST_DAY))
            val original = requireNotNull(db.calendarUserDao().day(date))
            assertFalse(user.setDay(date, PersonalDayMode.AS_REST_DAY))
            assertEquals(original, db.calendarUserDao().day(date))
            assertEquals(listOf(rest), task.observeDay(date).first().map { it.taskId })
            assertTrue(task.setOccurrenceOverride(work, date, OccurrenceOverride.FORCE))
            assertTrue(task.setOccurrenceOverride(rest, date, OccurrenceOverride.SKIP))
            assertEquals(listOf(work), task.observeDay(date).first().map { it.taskId })
            assertTrue(user.setDay(date, PersonalDayMode.CLEAR))
            assertFalse(user.setDay(date, PersonalDayMode.CLEAR))
            assertEquals("CLEAR", db.calendarUserDao().day(date)?.mode)
            assertEquals(2L, db.calendarUserDao().day(date)?.revision)
            assertTrue(user.setDay(holiday, PersonalDayMode.AS_WORKDAY))
            assertEquals(setOf(work, period), task.observeDay(holiday).first().map { it.taskId }.toSet())
            assertTrue(holidayOfficial.statutoryHoliday == true)
            val unknown = date.plusDays(2)
            assertTrue(user.setDay(unknown, PersonalDayMode.AS_REST_DAY))
            assertEquals(listOf(rest), task.observeDay(unknown).first().map { it.taskId })
            assertEquals(OccurrenceQualification.PENDING,
                task.observePlannedDay(unknown).first().single { it.taskId == period }.qualification)
        }
    }

    @Test fun clearingForceKeepsContentButFollowsRuleAgain() = runBlocking {
        isolated { db ->
            val task = RoomTaskRepository(db, clock)
            val id = task.create("原内容", "", date, RecurrenceRule(Frequency.WEEKLY, weekdays = setOf(date.dayOfWeek)))
            val off = date.plusDays(1)
            assertTrue(task.setOccurrenceOverride(id, off, OccurrenceOverride.FORCE))
            task.updateContent(id, off, "覆盖", "安排", EditScope.SINGLE)
            assertEquals("覆盖", task.observeDay(off).first().single().title)
            assertTrue(task.setOccurrenceOverride(id, off, OccurrenceOverride.FOLLOW_RULE))
            assertFalse(task.setOccurrenceOverride(id, off, OccurrenceOverride.FOLLOW_RULE))
            assertEquals("覆盖", db.taskDao().exception(id, off)?.titleOverride)
            assertEquals("FOLLOW_RULE", db.taskDao().exception(id, off)?.occurrenceMode)
            assertTrue(task.observeDay(off).first().isEmpty())
        }
    }

    @Test fun restoredFrequencyCanBeReadWhileLegacyCallbacksStayClosed() = runBlocking {
        isolated { db ->
            val prepared = RoomTaskRepository(db, clock, true)
            val id = prepared.create("SYNTHETIC restored work", "", date, RecurrenceRule(Frequency.WORKDAY))
            val prod = RoomTaskRepository(db, clock)
            assertFalse(prod.calendarRuleEditingEnabled)
            val subscribed = CompletableDeferred<Unit>()
            val reader = async {
                kotlinx.coroutines.withTimeout(10_000) {
                    prod.observePlannedDay(date).onEach { subscribed.complete(Unit) }.take(2).toList()
                }
            }
            kotlinx.coroutines.withTimeout(10_000) { subscribed.await() }
            assertTrue(CalendarUserRepository(db, clock).setDay(date, PersonalDayMode.AS_WORKDAY))
            val states = reader.await()
            assertEquals(OccurrenceQualification.PENDING, states[0].single().qualification)
            val active = states[1].single()
            assertEquals(OccurrenceQualification.MATCH, active.qualification)
            assertEquals(CompletionResult.STALE, prod.completeFromSnapshot(id, date, false, active.stateRevision, true) { date })
            assertNull(db.taskDao().dayState(id, date))
            assertTrue(prepared.setOccurrenceOverride(id, date, OccurrenceOverride.FORCE))
            db.reminderDao().saveRule(ReminderRuleEntity(id, true, 480, 0))
            assertNull(db.reminderDao().snapshot().plan(ReminderKey(id, date), ZoneOffset.UTC))
        }
    }

    @Test fun activatingOfficialYearKeepsThePersonalRevisionAndForcingCannotEscapeSeriesBounds() = runBlocking {
        isolated { db ->
            val app = ApplicationProvider.getApplicationContext<Application>()
            val calendars = CalendarRepository(db, clock)
            val tasks = RoomTaskRepository(db, clock, true)
            tasks.create("工作", "", date, RecurrenceRule(Frequency.WORKDAY))
            val rest = tasks.create("休息", "", date, RecurrenceRule(Frequency.REST_DAY))
            assertFalse(calendars.classify(date).yearConfirmed)
            assertTrue(calendars.personal.setDay(date, PersonalDayMode.AS_REST_DAY))
            val before = requireNotNull(db.calendarUserDao().day(date))
            assertEquals(rest, tasks.observeDay(date).first().single().taskId)

            val preview = calendars.previewBuiltIn(2026) { path -> app.assets.open(path) }
            assertTrue(calendars.import(preview.token, false).changed)
            assertEquals(CalendarDayType.MAKEUP_WORKDAY, calendars.classify(date).type)
            assertEquals(before, db.calendarUserDao().day(date))
            assertEquals(rest, tasks.observeDay(date).first().single().taskId)

            val beforeStart = date.minusDays(1)
            try {
                tasks.setOccurrenceOverride(rest, beforeStart, OccurrenceOverride.FORCE, confirmPast = true)
                fail("Series was forced before its start")
            } catch (_: IllegalArgumentException) { }
            tasks.delete(rest, date, EditScope.SERIES)
            val afterStop = date.plusDays(1)
            try {
                tasks.setOccurrenceOverride(rest, afterStop, OccurrenceOverride.FORCE)
                fail("Stopped series was forced")
            } catch (_: IllegalArgumentException) { }
            assertNull(db.taskDao().exception(rest, beforeStart))
            assertNull(db.taskDao().exception(rest, afterStop))
        }
    }

    @Test fun historicalTaskAndPersonalWritesAreAtomicAndKeepOriginalCompletion() = runBlocking {
        isolated { db ->
            val today = RoomTaskRepository(db, clock)
            val past = date.minusDays(1)
            val id = today.create("原完成标题", "原完成备注", past, RecurrenceRule(Frequency.DAILY))
            today.setCompleted(id, past, true)
            val fact = db.calendarDao().completed(id, past)
            assertNotNull(fact)
            assertEquals(1, db.calendarUserDao().events(past).size)
            val user = CalendarUserRepository(db, clock)
            try { user.setDay(past, PersonalDayMode.AS_REST_DAY); fail("Past write passed without confirmation") }
            catch (_: IllegalArgumentException) { }
            assertNull(db.calendarUserDao().day(past))
            db.openHelper.writableDatabase.execSQL("CREATE TEMP TRIGGER deny_history BEFORE INSERT ON history_adjustment_events BEGIN SELECT RAISE(ABORT,'SYNTHETIC journal failure'); END")
            try {
                try { today.setCompleted(id, past, false); fail("Task write committed without history") }
                catch (_: android.database.sqlite.SQLiteConstraintException) { }
                try { user.setDay(past, PersonalDayMode.AS_REST_DAY, true); fail("Personal write committed without history") }
                catch (_: android.database.sqlite.SQLiteConstraintException) { }
            } finally {
                db.openHelper.writableDatabase.execSQL("DROP TRIGGER deny_history")
            }
            assertTrue(db.taskDao().dayState(id, past)?.completed == true)
            assertNull(db.calendarUserDao().day(past))
            assertEquals(1, db.calendarUserDao().events(past).size)
            today.setCompleted(id, past, false)
            assertNull(db.taskDao().dayState(id, past))
            assertEquals(fact, db.calendarDao().completed(id, past))
            assertTrue(user.setDay(past, PersonalDayMode.AS_REST_DAY, true))
            val events = db.calendarUserDao().events(past)
            assertEquals(setOf("COMPLETE_TASK_DAY", "UNDO_TASK_DAY", "SET_PERSONAL_ROLE"), events.map { it.action }.toSet())
            val undo = events.single { it.action == "UNDO_TASK_DAY" }
            val before = JSONObject(undo.beforeJson).getJSONObject("value")
            assertEquals("原完成备注", before.getString("note"))
            assertEquals(requireNotNull(fact).completedAt, before.getLong("completedAt"))
        }
    }
}
