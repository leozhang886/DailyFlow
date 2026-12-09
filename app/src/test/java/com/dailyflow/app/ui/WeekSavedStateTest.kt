package com.dailyflow.app.ui

import androidx.lifecycle.SavedStateHandle
import com.dailyflow.app.domain.*
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WeekSavedStateTest {
    private val dispatcher = StandardTestDispatcher()
    private val today = LocalDate.of(2026, 12, 31)
    private val clock = Clock.fixed(today.atStartOfDay().toInstant(ZoneOffset.UTC), ZoneOffset.UTC)

    @Before fun main() { Dispatchers.setMain(dispatcher) }
    @After fun stop() { Dispatchers.resetMain() }

    private open class Reader : TaskRepository {
        override fun observeDay(date: LocalDate) = flowOf(emptyList<TaskOccurrence>())
        override suspend fun create(title: String, note: String, date: LocalDate, rule: RecurrenceRule?): String = error("Unexpected write")
        override suspend fun updateContent(taskId: String, date: LocalDate, title: String, note: String, scope: EditScope): Unit = error("Unexpected write")
        override suspend fun delete(taskId: String, date: LocalDate, scope: EditScope): Unit = error("Unexpected write")
        override suspend fun setCompleted(taskId: String, date: LocalDate, completed: Boolean): Unit = error("Unexpected write")
    }

    @Test fun freshModelRestoresSavedWeekAndDayAndKeepsThemIndependent() = runTest(dispatcher) {
        val handle = SavedStateHandle()
        val model = DailyViewModel(Reader(), clock, handle)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.weekState.collect { } }
        model.openWeek()
        model.nextWeek()
        runCurrent()
        val browsed = LocalDate.of(2027, 1, 4)
        assertEquals(browsed, model.weekState.value.monday)
        assertEquals(today, model.weekState.value.selected)
        val saved = handle.keys().associateWith { handle.get<Any?>(it) }
        val recreated = DailyViewModel(Reader(), clock, SavedStateHandle(saved))
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { recreated.weekState.collect { } }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { recreated.state.collect { } }
        runCurrent()
        assertTrue(recreated.weekVisible.value)
        assertEquals(browsed, recreated.weekState.value.monday)
        recreated.openWeekDay(browsed.plusDays(6))
        runCurrent()
        assertFalse(recreated.weekVisible.value)
        assertEquals(browsed.plusDays(6), recreated.state.value.date)
        recreated.openWeek()
        runCurrent()
        assertEquals(browsed, recreated.weekState.value.monday)
        assertEquals(recreated.state.value.date, recreated.weekState.value.selected)
        recreated.currentWeek()
        runCurrent()
        assertEquals(mondayOf(today), recreated.weekState.value.monday)
    }

    @Test fun staleWeekIsCancelledAndReadFailureCanBeRetried() = runTest(dispatcher) {
        var cancelled = false
        var fail = true
        val current = mondayOf(today)
        val repo = object : Reader() {
            override fun observeWeek(monday: LocalDate) = flow {
                when {
                    monday == current -> try { awaitCancellation() } finally { cancelled = true }
                    fail -> error("Synthetic read failure")
                    else -> emit((0L..6L).map { WeekDaySummary(monday.plusDays(it), 0, 0, 0, null) })
                }
            }
        }
        val model = DailyViewModel(repo, clock)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.weekState.collect { } }
        model.openWeek()
        runCurrent()
        assertTrue(model.weekState.value.loading)
        model.nextWeek()
        runCurrent()
        assertTrue(cancelled)
        assertTrue(model.weekState.value.readFailed)
        assertTrue(model.weekState.value.days.isEmpty())
        fail = false
        model.retryWeek()
        runCurrent()
        assertFalse(model.weekState.value.readFailed)
        assertEquals(current.plusWeeks(1), model.weekState.value.days.first().date)
        assertEquals(7, model.weekState.value.days.size)
    }
}
