package com.dailyflow.app.data

import android.app.Application
import android.content.Intent
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.calendar.CalendarRepository
import com.dailyflow.app.domain.Frequency
import com.dailyflow.app.domain.OccurrenceQualification
import com.dailyflow.app.domain.RecurrenceRule
import com.dailyflow.app.domain.WeekDaySummary
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 31, 35], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class WeekMidnightRoomFixTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var db: DailyFlowDatabase
    private val hongKong = ZoneId.of("Asia/Hong_Kong")
    private val instant = AtomicReference(Instant.parse("2026-02-21T15:59:59Z"))
    private val zone = AtomicReference(hongKong)
    private val clock = object : Clock() {
        override fun getZone(): ZoneId = this@WeekMidnightRoomFixTest.zone.get()
        override fun instant(): Instant = instant.get()
        override fun withZone(zone: ZoneId): Clock = Clock.fixed(instant(), zone)
    }

    @Before fun setup() { db = Room.inMemoryDatabaseBuilder(app, DailyFlowDatabase::class.java).build() }
    @After fun close() { db.close() }

    private suspend fun reconcile(repo: RoomTaskRepository, week: List<WeekDaySummary>) {
        for (summary in week) {
            val daily = repo.observePlannedDay(summary.date).first()
            assertEquals(daily.count { it.qualification == OccurrenceQualification.MATCH }, summary.total)
            assertEquals(daily.count { it.completed && it.qualification == OccurrenceQualification.MATCH }, summary.completed)
            assertEquals(daily.count { it.qualification == OccurrenceQualification.PENDING }, summary.pending)
        }
    }

    @Test fun firstAuditOneToZeroAfterHongKongMidnightWithoutRoomInvalidation() = runBlocking {
        val monday = LocalDate.of(2026, 2, 16)
        val saturday = monday.plusDays(5)
        val repository = RoomTaskRepository(db, clock, true, weekClockChanges(app))
        val calendar = CalendarRepository(db, clock)
        val preview = calendar.previewBuiltIn(2026) { app.assets.open(it) }
        assertTrue(calendar.import(preview.token, false).changed)
        repository.create("holiday", "", saturday, RecurrenceRule(Frequency.HOLIDAY_PERIOD))

        val weeks = Channel<List<WeekDaySummary>>(Channel.UNLIMITED)
        val collect = launch { repository.observeWeek(monday).collect { weeks.send(it) } }
        try {
            val before = withTimeout(10_000) { weeks.receive() }
            assertEquals(1, before[5].total)
            instant.set(Instant.parse("2026-02-21T16:00:01Z"))
            assertEquals(saturday.plusDays(1), LocalDate.now(clock))
            // Keep the original subscription. Drive the fake Clock across the boundary
            // and let the scheduled midnight wake-up run without a Room write or broadcast.
            val after = withTimeout(10_000) { weeks.receive() }
            assertEquals(0, after[5].total)
            assertEquals(1, after[6].total)
            assertEquals(monday, after.first().date)
            reconcile(repository, after)
            assertEquals(1, db.taskDao().taskCount())
            assertEquals(0, db.taskDao().dayStateCount())
        } finally {
            collect.cancelAndJoin()
        }
    }

    @Test fun timezoneAndDateAdjustmentRefreshPendingButPreserveCompletedHistory() = runBlocking {
        instant.set(Instant.parse("2027-12-31T16:01:00Z"))
        val monday = LocalDate.of(2027, 12, 27)
        val jan1 = LocalDate.of(2028, 1, 1)
        val repository = RoomTaskRepository(db, clock, true, weekClockChanges(app))
        val completed = repository.create("preserve", "original", jan1)
        repository.setCompleted(completed, jan1, true)
        repository.create("pending", "", jan1, RecurrenceRule(Frequency.WORKDAY))
        val persisted = db.taskDao().dayState(completed, jan1)
        assertNotNull(persisted)

        val weeks = Channel<List<WeekDaySummary>>(Channel.UNLIMITED)
        val collect = launch { repository.observeWeek(monday).collect { weeks.send(it) } }
        try {
            val before = withTimeout(10_000) { weeks.receive() }
            assertEquals(1, before[5].completed)
            assertEquals(1, before[5].pending)

            zone.set(ZoneId.of("Pacific/Honolulu"))
            app.sendBroadcast(Intent(Intent.ACTION_TIMEZONE_CHANGED))
            ShadowLooper.idleMainLooper()
            val adjustedZone = withTimeout(10_000) { weeks.receive() }
            assertEquals(1, adjustedZone[5].pending)
            assertEquals(1, adjustedZone[5].completed)

            instant.set(Instant.parse("2028-01-03T16:01:00Z"))
            app.sendBroadcast(Intent(Intent.ACTION_TIME_CHANGED))
            ShadowLooper.idleMainLooper()
            val adjustedDate = withTimeout(10_000) { weeks.receive() }
            assertEquals(0, adjustedDate[5].pending)
            assertEquals(1, adjustedDate[5].completed)
            assertEquals(1, adjustedDate[5].total)
            assertEquals(0, adjustedDate[6].pending)
            reconcile(repository, adjustedDate)
            assertEquals(persisted, db.taskDao().dayState(completed, jan1))
            assertEquals("original", repository.observeDay(jan1).first().single().note)
            assertEquals(2, db.taskDao().taskCount())
        } finally {
            collect.cancelAndJoin()
        }
    }
}
