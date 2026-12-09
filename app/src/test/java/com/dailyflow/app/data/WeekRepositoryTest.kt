package com.dailyflow.app.data

import android.app.Application
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.calendar.CalendarClassification
import com.dailyflow.app.calendar.CalendarDateClassifier
import com.dailyflow.app.calendar.CalendarDayType
import com.dailyflow.app.calendar.CalendarIntegrityStatus
import com.dailyflow.app.calendar.CalendarRepository
import com.dailyflow.app.calendar.CalendarSourceConfirmation
import com.dailyflow.app.calendar.CalendarUserRepository
import com.dailyflow.app.calendar.CalendarVerification
import com.dailyflow.app.calendar.PersonalDayMode
import com.dailyflow.app.domain.EditScope
import com.dailyflow.app.domain.Frequency
import com.dailyflow.app.domain.OccurrenceOverride
import com.dailyflow.app.domain.OccurrenceQualification
import com.dailyflow.app.domain.RecurrenceRule
import com.dailyflow.app.domain.WeekDaySummary
import java.time.Clock
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class WeekRepositoryTest {
    private val monday = LocalDate.of(2026, 2, 9)
    private val clock = Clock.fixed(monday.atStartOfDay().toInstant(ZoneOffset.UTC), ZoneOffset.UTC)
    private val verification = CalendarVerification(CalendarSourceConfirmation.SYNTHETIC_TEST, CalendarIntegrityStatus.VERIFIED)
    private lateinit var database: DailyFlowDatabase
    private lateinit var repository: RoomTaskRepository

    @Before fun open() {
        database = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Application>(), DailyFlowDatabase::class.java).build()
        repository = RoomTaskRepository(database, clock, true) { date ->
            when (date) {
                monday.plusDays(5) -> CalendarClassification(date, CalendarDayType.MAKEUP_WORKDAY, statutoryHoliday = false, inHolidayPeriod = false, verification = verification)
                monday.plusDays(6) -> CalendarClassification(date, CalendarDayType.LEGAL_HOLIDAY,
                    statutoryHoliday = true, inHolidayPeriod = true, verification = verification)
                monday.plusDays(4) -> CalendarDateClassifier.unknown(date)
                else -> CalendarClassification(date, CalendarDayType.NORMAL_WORKDAY, statutoryHoliday = false, inHolidayPeriod = false, verification = verification)
            }
        }
    }

    @After fun close() { database.close() }

    private suspend fun reconcile(first: LocalDate): List<WeekDaySummary> {
        val week = withTimeout(20_000) { repository.observeWeek(first).first() }
        assertEquals((0L..6L).map(first::plusDays), week.map { it.date })
        for (day in week) {
            val daily = repository.observePlannedDay(day.date).first()
            val matches = daily.filter { it.qualification == OccurrenceQualification.MATCH }
            assertEquals("total " + day.date, matches.size, day.total)
            assertEquals("completed " + day.date, matches.count { it.completed }, day.completed)
            assertEquals("pending " + day.date, daily.count { it.qualification == OccurrenceQualification.PENDING }, day.pending)
            assertEquals("classification " + day.date, repository.observeDecisionDay(day.date).first().calendar, day.calendar)
        }
        return week
    }

    @Test fun countsOneTimeDailyWeeklyCalendarExceptionsAndPendingForEveryDay() = runBlocking {
        val daily = repository.create("Daily", "", monday, RecurrenceRule(Frequency.DAILY))
        repository.create("Weekly", "", monday, RecurrenceRule(Frequency.WEEKLY, weekdays = setOf(DayOfWeek.MONDAY, DayOfWeek.THURSDAY)))
        repository.create("One time", "", monday.plusDays(2))
        repository.create("Work", "", monday, RecurrenceRule(Frequency.WORKDAY))
        repository.create("Rest", "", monday, RecurrenceRule(Frequency.REST_DAY))
        repository.create("Holiday", "", monday, RecurrenceRule(Frequency.HOLIDAY_PERIOD))
        repository.setCompleted(daily, monday, true)
        assertTrue(repository.setOccurrenceOverride(daily, monday.plusDays(2), OccurrenceOverride.SKIP))
        val week = reconcile(monday)
        assertEquals(listOf(3, 2, 2, 3, 1, 2, 3), week.map { it.total })
        assertEquals(listOf(1, 0, 0, 0, 0, 0, 0), week.map { it.completed })
        assertEquals(listOf(0, 0, 0, 0, 3, 0, 0), week.map { it.pending })
        assertEquals(CalendarDayType.MAKEUP_WORKDAY, week[5].calendar?.type)
        assertEquals(true, week[6].calendar?.statutoryHoliday)
        assertEquals(true, week[6].calendar?.inHolidayPeriod)
    }

    @Test fun handlesEmptyAndFullDaysWithoutWritesOrTruncation() = runBlocking {
        val counts = listOf(0, 1, 5, 500, 0, 0, 0)
        val ids = database.withTransaction {
            counts.flatMapIndexed { day, count ->
                List(count) { repository.create("Task " + it, "", monday.plusDays(day.toLong())) }
            }
        }
        repository.setCompleted(ids.last(), monday.plusDays(3), true)
        val start = System.nanoTime()
        val actual = repository.observeWeek(monday).first()
        println("Synthetic 506-task week first summary: " + (System.nanoTime() - start) / 1_000_000 + " ms")
        assertEquals(counts, actual.map { it.total })
        assertEquals(1, actual[3].completed)
        assertEquals(actual, reconcile(monday))
        assertEquals(506, database.taskDao().taskCount())
        assertEquals(1, database.taskDao().dayStateCount())
    }

    @Test fun crossYearLeapDayAndPastCompletedHistoryKeepTheirDate() = runBlocking {
        val old = LocalDate.of(2025, 12, 29)
        val task = repository.create("Historical title", "Original note", old, RecurrenceRule(Frequency.DAILY))
        val january = LocalDate.of(2026, 1, 1)
        repository.setCompleted(task, january, true)
        repository.updateContent(task, january, "New title", "New note", EditScope.SERIES)
        val history = reconcile(old)
        assertEquals(january, history.single { it.completed == 1 }.date)
        val historical = repository.observeDay(january).first().single()
        assertEquals("Historical title", historical.title)
        assertEquals("Original note", historical.note)
        assertNotNull(historical.completedAt)
        val leapWeek = LocalDate.of(2028, 2, 28)
        val leapDay = leapWeek.plusDays(1)
        repository.create("Leap only", "", leapDay)
        val leap = reconcile(leapWeek)
        assertEquals(listOf(1, 2, 1, 1, 1, 1, 1), leap.map { it.total })
        assertEquals(LocalDate.of(2028, 3, 5), leap.last().date)
    }

    @Test fun officialActivationUpdatesAnOpenWeekAndKeepsOverlappingFlags() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val calendar = CalendarRepository(database, clock)
        repository = RoomTaskRepository(database, clock, true)
        repository.create("Work", "", monday, RecurrenceRule(Frequency.WORKDAY))
        repository.create("Rest", "", monday, RecurrenceRule(Frequency.REST_DAY))
        repository.create("Holiday period", "", monday, RecurrenceRule(Frequency.HOLIDAY_PERIOD))
        val holidayMonday = LocalDate.of(2026, 2, 16)
        val updates = Channel<List<WeekDaySummary>>(Channel.UNLIMITED)
        val collector = launch { repository.observeWeek(holidayMonday).collect { updates.send(it) } }
        try {
            val before = withTimeout(10_000) { updates.receive() }
            assertTrue(before.all { it.total == 0 && it.pending == 3 })
            val preview = calendar.previewBuiltIn(2026) { app.assets.open(it) }
            assertTrue(calendar.import(preview.token, false).changed)
            val after = withTimeout(10_000) { updates.receive() }
            assertEquals(after, reconcile(holidayMonday))
            val statutory = after.single { it.date == LocalDate.of(2026, 2, 17) }
            assertEquals(true, statutory.calendar?.statutoryHoliday)
            assertEquals(true, statutory.calendar?.inHolidayPeriod)
            val saturday = after.single { it.date == LocalDate.of(2026, 2, 21) }
            assertEquals(false, saturday.calendar?.statutoryHoliday)
            assertEquals(true, saturday.calendar?.inHolidayPeriod)
            assertEquals(2, saturday.total)
            assertEquals(0, saturday.pending)
            val makeup = reconcile(monday).single { it.date == LocalDate.of(2026, 2, 14) }
            assertEquals(CalendarDayType.MAKEUP_WORKDAY, makeup.calendar?.type)
            assertEquals(1, makeup.total)
        } finally {
            collector.cancel()
        }
    }

    @Test fun observesPersonalOverrideUpdateEvenWhenRowCountStaysTheSame() = runBlocking {
        val user = CalendarUserRepository(database, clock)
        val target = monday.plusDays(5)
        repository.create("Rest", "", monday, RecurrenceRule(Frequency.REST_DAY))
        user.setDay(target, PersonalDayMode.AS_WORKDAY)
        val updates = Channel<List<WeekDaySummary>>(Channel.UNLIMITED)
        val collector = launch { repository.observeWeek(monday).collect { updates.send(it) } }
        try {
            assertEquals(0, withTimeout(10_000) { updates.receive()[5].total })
            assertTrue(user.setDay(target, PersonalDayMode.AS_REST_DAY))
            assertEquals(1, withTimeout(10_000) { updates.receive()[5].total })
            assertTrue(user.setDay(target, PersonalDayMode.CLEAR))
            assertEquals(0, withTimeout(10_000) { updates.receive()[5].total })
        } finally {
            collector.cancel()
        }
    }
}
