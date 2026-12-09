package com.dailyflow.app.ui

import androidx.lifecycle.viewModelScope
import com.dailyflow.app.data.weekLocalDates
import com.dailyflow.app.domain.*
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WeekForegroundFixTest {
    @Test fun openWeekRefreshesTodayAndRetainsAnchorWhenResumingAfterAnotherMidnight() = runTest {
        val zone = ZoneId.of("Asia/Hong_Kong")
        val before = LocalDate.of(2026, 2, 22) // Sunday
        val start = before.atTime(23, 59, 59).atZone(zone).toInstant()
        val clock = object : Clock() {
            override fun getZone(): ZoneId = zone
            override fun instant(): Instant = start.plusMillis(testScheduler.currentTime)
            override fun withZone(zone: ZoneId): Clock = Clock.fixed(instant(), zone)
        }
        var openReads = 0
        var closedReads = 0
        val repository = object : TaskRepository {
            override fun observeDay(date: LocalDate) = flowOf(emptyList<TaskOccurrence>())
            override fun observeWeek(monday: LocalDate) = flow {
                ++openReads
                try {
                    weekLocalDates(clock, flowOf(Unit)).collect {
                        emit((0L..6L).map { day -> WeekDaySummary(monday.plusDays(day), 0, 0, 0, null) })
                    }
                } finally { ++closedReads }
            }
            override suspend fun create(title: String, note: String, date: LocalDate, rule: RecurrenceRule?): String = error("write")
            override suspend fun updateContent(taskId: String, date: LocalDate, title: String, note: String, scope: EditScope): Unit = error("write")
            override suspend fun delete(taskId: String, date: LocalDate, scope: EditScope): Unit = error("write")
            override suspend fun setCompleted(taskId: String, date: LocalDate, completed: Boolean): Unit = error("write")
        }
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val model = DailyViewModel(repository, clock)
        try {
            model.openWeek()
            val front = backgroundScope.launch { model.weekState.collect { } }
            runCurrent()
            assertEquals(before, model.weekState.value.today)
            val anchor = model.weekState.value.monday
            assertEquals(before.minusDays(6), anchor)

            advanceTimeBy(2_000)
            runCurrent()
            assertEquals(before.plusDays(1), model.weekState.value.today)
            assertEquals(anchor, model.weekState.value.monday)
            assertEquals(before, model.weekState.value.selected)
            assertEquals(1, openReads)

            // collectAsStateWithLifecycle cancels collection while the Activity is stopped.
            front.cancelAndJoin()
            runCurrent()
            assertEquals(1, closedReads)
            advanceTimeBy(86_400_000)
            runCurrent()
            assertEquals(1, openReads)

            val resumed = backgroundScope.launch { model.weekState.collect { } }
            runCurrent()
            assertEquals(before.plusDays(2), model.weekState.value.today)
            assertEquals(anchor, model.weekState.value.monday)
            assertEquals(2, openReads)
            resumed.cancelAndJoin()
        } finally {
            model.viewModelScope.cancel()
            runCurrent()
            Dispatchers.resetMain()
        }
    }
}
