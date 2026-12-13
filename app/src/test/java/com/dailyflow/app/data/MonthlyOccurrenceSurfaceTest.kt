package com.dailyflow.app.data

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.domain.*
import com.dailyflow.app.reminders.MutableReminderClock
import com.dailyflow.app.widget.widgetSnapshot
import java.time.*
import kotlinx.coroutines.flow.first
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
class MonthlyOccurrenceSurfaceTest {
    private val zone = ZoneId.of("Asia/Hong_Kong")
    private val jan = LocalDate.of(2027, 1, 15)
    private val apr = LocalDate.of(2027, 4, 15)
    private val clock = MutableReminderClock(jan.atStartOfDay(zone).toInstant(), zone)
    private fun date(date: LocalDate) { clock.now = date.atStartOfDay(zone).toInstant() }

    @Test fun completionHistoryAndExceptionsSurvivePauseAndResumeAcrossMonths(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        Room.inMemoryDatabaseBuilder(context, DailyFlowDatabase::class.java).build().useTestDatabase { db ->
            val repo = RoomTaskRepository(db, clock)
            val id = repo.create("Monthly", "Before pause", jan, RecurrenceRule(Frequency.MONTHLY, monthDay = 15))
            val first = repo.observeDay(jan).first().single()
            assertEquals(CompletionResult.STALE, repo.completeFromSnapshot(id, jan, false, first.stateRevision, true) { jan })
            assertEquals(CompletionResult.APPLIED, repo.completeFromDecision(id, jan, false, first.stateRevision, true,
                requireNotNull(first.decisionStamp)) { jan })
            val frozen = requireNotNull(db.calendarDao().completed(id, jan))
            val force = jan.plusMonths(1).plusDays(1)
            repo.setOccurrenceOverride(id, force, OccurrenceOverride.FORCE)
            val exception = db.taskDao().exception(id, force)
            date(jan.plusDays(5))
            assertTrue(repo.setMonthlyPaused(id, true, requireNotNull(db.taskDao().task(id)).stateRevision))
            assertTrue(repo.observeDay(force).first().isEmpty())
            assertTrue(repo.observeDay(jan.plusMonths(1)).first().isEmpty())
            assertEquals(exception, db.taskDao().exception(id, force))
            assertEquals(frozen, db.calendarDao().completed(id, jan))

            date(apr.minusDays(5))
            assertTrue(repo.setMonthlyPaused(id, false, requireNotNull(db.taskDao().task(id)).stateRevision))
            assertTrue(repo.observeDay(force).first().isEmpty())
            date(apr)
            val day = repo.observeDay(apr).first()
            val widget = widgetSnapshot(apr, repo.observeDecisionDay(apr).first())
            val monday = apr.minusDays((apr.dayOfWeek.value - 1).toLong())
            val week = repo.observeWeek(monday).first()
            assertEquals(listOf(id), day.map { it.taskId })
            assertEquals(listOf(id), widget.tasks.map { it.taskId })
            assertEquals(1, week.single { it.date == apr }.total)
            repo.setCompleted(id, apr, true)
            repo.setCompleted(id, apr, false)
            assertTrue(repo.observeDay(jan).first().single().completed)
            assertEquals(frozen, db.calendarDao().completed(id, jan))
        }
    }

    @Test fun reschedulingAPlannedVersionRemovesTheOldAppointmentAtomically(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        Room.inMemoryDatabaseBuilder(context, DailyFlowDatabase::class.java).build().useTestDatabase { db ->
            val repo = RoomTaskRepository(db, clock)
            val rule = RecurrenceRule(Frequency.MONTHLY, monthDay = 15)
            val id = repo.create("Monthly", "", jan, rule)
            val old = RuleChange(jan.plusMonths(1), rule.copy(monthDay = 20))
            repo.changeRecurrence(id, old.effectiveFrom, old.rule, 0) { jan }
            val blocked = runCatching { repo.setMonthlyPaused(id, true, 1) }.exceptionOrNull()
            assertTrue(blocked is IllegalArgumentException)
            val moved = old.effectiveFrom.plusDays(10)
            repo.rescheduleRecurrence(id, old, moved, old.rule, 1) { jan }
            assertEquals(listOf(moved), db.taskDao().versions(id).map { it.effectiveFrom })
            assertTrue(repo.observeDay(old.effectiveFrom).first().isNotEmpty())
            assertTrue(repo.observeDay(old.effectiveFrom.plusDays(5)).first().isEmpty())
            assertTrue(runCatching { repo.rescheduleRecurrence(id, old, moved, old.rule, 1) { jan } }.isFailure)
        }
    }

    @Test fun monthlyTaskAndTailAreReachableInFiveHundredTaskSnapshot(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        Room.inMemoryDatabaseBuilder(context, DailyFlowDatabase::class.java).build().useTestDatabase { db ->
            val repo = RoomTaskRepository(db, clock)
            repeat(499) { repo.create("Synthetic " + it, "", jan) }
            val monthly = repo.create("Monthly tail", "", jan, RecurrenceRule(Frequency.MONTHLY, monthDay = 15))
            val snapshot = widgetSnapshot(jan, repo.observeDecisionDay(jan).first())
            assertEquals(500, snapshot.tasks.size)
            assertEquals(monthly, snapshot.tasks.last().taskId)
            assertEquals(repo.observeDay(jan).first().map { it.taskId }, snapshot.tasks.map { it.taskId })
            assertEquals(1, repo.observeDay(jan.plusMonths(1)).first().size)
        }
    }

    @Test fun endingPausedSeriesKeepsTheCompletedOccurrence(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        Room.inMemoryDatabaseBuilder(context, DailyFlowDatabase::class.java).build().useTestDatabase { db ->
            val repo = RoomTaskRepository(db, clock)
            val id = repo.create("Synthetic", "", jan, RecurrenceRule(Frequency.MONTHLY, monthDay = 15))
            repo.setCompleted(id, jan, true)
            date(jan.plusDays(1))
            assertTrue(repo.setMonthlyPaused(id, true, 1))
            repo.endMonthlySeries(id, 2)
            assertTrue(repo.observeDay(apr).first().isEmpty())
            assertTrue(repo.observeDay(jan).first().single().completed)
            assertTrue(runCatching { repo.setMonthlyPaused(id, false, 3) }.isFailure)
        }
    }
}
