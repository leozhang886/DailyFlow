package com.dailyflow.app.data

import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WeekMidnightClockFixTest {
    @Test fun automaticHongKongMidnightCoversWeekendMonthAndYearWithoutPolling() = runTest {
        val zone = ZoneId.of("Asia/Hong_Kong")
        for (day in listOf(LocalDate.of(2026, 2, 21), LocalDate.of(2026, 2, 22),
            LocalDate.of(2026, 4, 30), LocalDate.of(2026, 12, 31))) {
            val start = day.atTime(23, 59, 59).atZone(zone).toInstant()
            val origin = testScheduler.currentTime
            val clock = object : Clock() {
                override fun getZone(): ZoneId = zone
                override fun instant(): Instant = start.plusMillis(testScheduler.currentTime - origin)
                override fun withZone(zone: ZoneId): Clock = Clock.fixed(instant(), zone)
            }
            val dates = mutableListOf<LocalDate>()
            val watch = backgroundScope.launch { weekLocalDates(clock, flowOf(Unit)).collect { dates.add(it) } }
            runCurrent()
            assertEquals(listOf(day), dates)
            advanceTimeBy(999)
            runCurrent()
            assertEquals(listOf(day), dates)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(listOf(day, day.plusDays(1)), dates)
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(listOf(day, day.plusDays(1)), dates)
            advanceTimeBy(12 * 60 * 60 * 1_000L)
            runCurrent()
            assertEquals(2, dates.size)
            watch.cancelAndJoin()
        }
    }

    @Test fun clockSignalsReplanTimeZoneAndDateAndAResubscribeChecksImmediately() = runTest {
        var activeZone = ZoneId.of("Asia/Hong_Kong")
        var instant = Instant.parse("2026-12-31T16:10:00Z")
        val clock = object : Clock() {
            override fun getZone(): ZoneId = activeZone
            override fun instant(): Instant = instant
            override fun withZone(zone: ZoneId): Clock = Clock.fixed(instant(), zone)
        }
        val changes = MutableSharedFlow<Unit>(replay = 1).apply { tryEmit(Unit) }
        val dates = mutableListOf<LocalDate>()
        val flow = weekLocalDates(clock, changes)
        val watch = backgroundScope.launch { flow.collect { dates.add(it) } }
        runCurrent()
        assertEquals(listOf(LocalDate.of(2027, 1, 1)), dates)

        changes.emit(Unit)
        runCurrent()
        assertEquals(1, dates.size)
        activeZone = ZoneId.of("Pacific/Honolulu")
        changes.emit(Unit)
        runCurrent()
        assertEquals(LocalDate.of(2026, 12, 31), dates.last())
        instant = instant.plusSeconds(3 * 86_400L)
        changes.emit(Unit)
        runCurrent()
        assertEquals(LocalDate.of(2027, 1, 3), dates.last())
        assertEquals(3, dates.size)
        watch.cancelAndJoin()

        instant = instant.plusSeconds(86_400)
        val reopened = backgroundScope.launch { flow.collect { dates.add(it) } }
        runCurrent()
        assertEquals(LocalDate.of(2027, 1, 4), dates.last())
        reopened.cancelAndJoin()
    }
}
