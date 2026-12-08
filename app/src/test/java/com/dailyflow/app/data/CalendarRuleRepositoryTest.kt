package com.dailyflow.app.data

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.calendar.CalendarDateClassifier
import com.dailyflow.app.calendar.CalendarFormat
import com.dailyflow.app.calendar.CalendarPackageImports
import com.dailyflow.app.calendar.CalendarRepository
import com.dailyflow.app.domain.*
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class CalendarRuleRepositoryTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private fun day(value: String) = LocalDate.parse(value)
    private val start = day("2026-01-01")
    private fun fixed(date: LocalDate) = Clock.fixed(date.atStartOfDay().toInstant(ZoneOffset.UTC), ZoneOffset.UTC)
    private fun openYear(year: Int) = requireNotNull(CalendarPackageImports.previewBuiltIn(year) { app.assets.open(it) }).candidate
    private fun engine() = CalendarDateClassifier(listOf(openYear(2026), openYear(2027)))
    private fun fixture(db: DailyFlowDatabase, today: LocalDate = start, classifier: CalendarDateClassifier? = engine()) =
        RoomTaskRepository(db, fixed(today), allowCalendarRuleWrites = true, calendarFixture = classifier?.let { it::classify })

    private suspend fun withRoom(block: suspend (DailyFlowDatabase) -> Unit) {
        val db = Room.inMemoryDatabaseBuilder(app, DailyFlowDatabase::class.java).build()
        try { block(db) } finally { db.close() }
    }

    @Test fun officialMakeupWeekendsAndClosedHolidayRangesProjectOneIdentityPerTask() = runBlocking {
        withRoom { db ->
            val repo = fixture(db)
            val work = repo.create("工作", "", start, RecurrenceRule(Frequency.WORKDAY))
            val rest = repo.create("休息", "", start, RecurrenceRule(Frequency.REST_DAY))
            val holiday = repo.create("连休", "", start, RecurrenceRule(Frequency.HOLIDAY_PERIOD))
            suspend fun check(input: String, vararg ids: String) {
                val date = day(input)
                val matches = repo.observeDay(date).first()
                assertEquals(input, ids.toList(), matches.map { it.taskId })
                assertEquals(matches, repo.observePlannedDay(date).first())
                assertEquals(matches.size, matches.map { it.taskId to it.date }.toSet().size)
            }
            check("2026-02-14", work)
            check("2026-02-15", rest, holiday)
            check("2026-02-16", rest, holiday)
            check("2026-02-23", rest, holiday)
            check("2026-02-24", work)
            check("2026-01-10", rest)
            check("2026-10-01", rest, holiday)
            check("2026-10-07", rest, holiday)
            check("2026-10-08", work)
            check("2026-12-31", work)
            check("2027-01-01", rest, holiday)
            assertEquals(0, db.taskDao().dayStateCount())
        }
    }

    @Test fun missingYearKeepsCalendarRowsPendingAndLegacyTasksMatched() = runBlocking {
        withRoom { db ->
            val repo = fixture(db)
            val leap = day("2028-02-29")
            val daily = repo.create("每日", "", leap, RecurrenceRule(Frequency.DAILY))
            val weekly = repo.create("每周", "", leap, RecurrenceRule(Frequency.WEEKLY, weekdays = setOf(leap.dayOfWeek)))
            val once = repo.create("单次", "", leap)
            val pending = Frequency.entries.filter { it.usesCalendar }.map { repo.create(it.name, "", leap, RecurrenceRule(it)) }
            assertEquals(listOf(daily, weekly, once), repo.observeDay(leap).first().map { it.taskId })
            assertEquals(pending, repo.observePlannedDay(leap).first()
                .filter { it.qualification == OccurrenceQualification.PENDING }.map { it.taskId })
            try {
                repo.setCompleted(pending.first(), leap, true)
                fail("pending cannot be marked complete")
            } catch (_: IllegalArgumentException) {
                assertEquals(0, db.taskDao().dayStateCount())
            }
        }
    }

    @Test fun versionProjectionSelectsOneRowIncludingNullEndAndRegion() = runBlocking {
        withRoom { db ->
            val repo = fixture(db)
            val id = repo.create("版本", "", start, RecurrenceRule(Frequency.REST_DAY, untilDate = day("2026-01-03")))
            suspend fun version(d: String, f: Frequency) {
                repo.changeRecurrence(id, day(d), RecurrenceRule(f), requireNotNull(db.taskDao().task(id)).stateRevision) { start }
            }
            version("2026-01-04", Frequency.DAILY)
            version("2026-01-10", Frequency.REST_DAY)
            version("2026-01-20", Frequency.WORKDAY)
            val base = db.taskDao().getDayCandidates(day("2026-01-03")).single().rule!!
            assertEquals("CN-MAINLAND", base.calendarRegion)
            assertEquals(day("2026-01-03"), base.untilDate)
            val ordinary = db.taskDao().getDayCandidates(day("2026-01-05")).single().rule!!
            assertNull(ordinary.calendarRegion)
            assertNull(ordinary.untilDate)
            assertEquals(Frequency.DAILY, repo.observeDay(day("2026-01-05")).first().single().recurrence!!.frequency)
            assertEquals(Frequency.REST_DAY, repo.observeDay(day("2026-01-10")).first().single().recurrence!!.frequency)
            assertEquals(Frequency.WORKDAY, repo.observeDay(day("2026-01-20")).first().single().recurrence!!.frequency)
            assertEquals(id, repo.observeDay(day("2026-01-20")).first().single().taskId)
            assertEquals(3, db.taskDao().versions(id).size)
        }
    }

    @Test fun legacyExceptionsForceAndSkipOnlyOneDateAndKeepCompletionFactsAfterStopping() = runBlocking {
        withRoom { db ->
            val repo = fixture(db)
            val id = repo.create("完成原文", "原备注", start, RecurrenceRule(Frequency.REST_DAY, untilDate = start))
            repo.setCompleted(id, start, true)
            val fact = repo.observeDay(start).first().single()
            repo.updateContent(id, start, "新标题", "", EditScope.SERIES)
            val forced = day("2026-01-05")
            db.taskDao().saveException(TaskExceptionEntity(id, forced, deleted = true, updatedAt = 0))
            assertTrue(repo.observeDay(forced).first().isEmpty())
            repo.recoverException(id, forced, restoreDeleted = true)
            assertEquals(id, repo.observeDay(forced).first().single().taskId)
            assertTrue(repo.observeDay(forced.plusDays(1)).first().isEmpty())
            repo.delete(id, forced, EditScope.SINGLE)
            assertTrue(repo.observeDay(forced).first().isEmpty())
            repo.recoverException(id, forced, restoreDeleted = true)
            repo.delete(id, start, EditScope.SERIES)
            val after = repo.observeDay(start).first().single()
            assertEquals(fact.title, after.title)
            assertEquals(fact.note, after.note)
            assertEquals(fact.completedAt, after.completedAt)
            assertEquals(fact.date, after.date)
            assertTrue(after.completed)
            assertTrue(repo.observeDay(forced).first().isEmpty())
            assertNotNull(db.calendarDao().completed(id, start))
        }
    }

    @Test fun annualImportRefreshesTodayButDoesNotMaterializePastPlans() = runBlocking {
        withRoom { db ->
            val today = day("2026-01-07")
            val repo = fixture(db, today, classifier = null)
            val id = repo.create("工作", "", start, RecurrenceRule(Frequency.WORKDAY))
            val past = today.minusDays(1)
            assertEquals(OccurrenceQualification.PENDING, repo.observePlannedDay(today).first().single().qualification)
            assertTrue(repo.observePlannedDay(past).first().isEmpty())
            val initialObserved = CompletableDeferred<Unit>()
            val observed = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(10_000) { repo.observePlannedDay(today).onEach { initialObserved.complete(Unit) }.take(2).toList() }
            }
            withTimeout(10_000) { initialObserved.await() }
            val pack = openYear(2026).value
            val v1 = pack.copy(formatVersion = 1, periods = null, days = pack.days.map { it.copy(statutoryHoliday = null) })
            val calendar = CalendarRepository(db)
            val preview = calendar.preview(CalendarFormat.encode(v1).inputStream())
            calendar.import(preview.token, true)
            assertEquals(listOf(OccurrenceQualification.PENDING, OccurrenceQualification.MATCH), observed.await().map { it.single().qualification })
            assertTrue(repo.observeHistory(past, past).first().isEmpty())
            db.taskDao().saveException(TaskExceptionEntity(id, past, deleted = true, updatedAt = 0))
            repo.recoverException(id, past, restoreDeleted = true)
            assertEquals(past, repo.observeHistory(past, past).first().single().date)
            assertTrue(repo.observeHistory(past.minusDays(1), past.minusDays(1)).first().isEmpty())
        }
    }

    @Test fun fixtureRuleAndCompletionSurvivePhysicalDatabaseReopen() = runBlocking {
        val name = "r2b-${UUID.randomUUID()}.db"
        val date = day("2026-10-03")
        try {
            val first = Room.databaseBuilder(app, DailyFlowDatabase::class.java, name).build()
            val id: String
            try {
                val repo = fixture(first)
                id = repo.create("跨进程夹具", "", start, RecurrenceRule(Frequency.HOLIDAY_PERIOD))
                repo.setCompleted(id, date, true)
            } finally { first.close() }
            val reopened = Room.databaseBuilder(app, DailyFlowDatabase::class.java, name).build()
            try {
                val repo = fixture(reopened)
                val row = repo.observeDay(date).first().single()
                assertEquals(id, row.taskId)
                assertTrue(row.completed)
                assertEquals("CN-MAINLAND", reopened.taskDao().rule(id)!!.calendarRegion)
                assertEquals(Frequency.HOLIDAY_PERIOD, row.recurrence!!.frequency)
                assertEquals(6, reopened.openHelper.writableDatabase.version)
            } finally { reopened.close() }
        } finally { app.deleteDatabase(name) }
    }

    @Test fun productionConstructorRejectsNewRuleWritesBeforeMutatingV6() = runBlocking {
        withRoom { db ->
            val publicRepo = RoomTaskRepository(db, fixed(start))
            assertFalse(publicRepo.calendarRuleEditingEnabled)
            try {
                publicRepo.create("试写", "", start, RecurrenceRule(Frequency.WORKDAY))
                fail("calendar writes require isolated fixture")
            } catch (_: IllegalArgumentException) { assertEquals(0, db.taskDao().taskCount()) }
            val id = publicRepo.create("旧定义", "", start, RecurrenceRule(Frequency.DAILY))
            try {
                publicRepo.changeRecurrence(id, start, RecurrenceRule(Frequency.HOLIDAY_PERIOD), 0) { start }
                fail("calendar version writes require isolated fixture")
            } catch (_: IllegalArgumentException) {
                assertTrue(db.taskDao().versions(id).isEmpty())
                assertEquals(Frequency.DAILY, db.taskDao().rule(id)!!.frequency)
            }
        }
    }
}
