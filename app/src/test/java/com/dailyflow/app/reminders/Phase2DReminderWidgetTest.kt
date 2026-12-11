package com.dailyflow.app.reminders

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.calendar.*
import com.dailyflow.app.data.*
import com.dailyflow.app.domain.*
import com.dailyflow.app.widget.*
import java.time.*
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class Phase2DReminderWidgetTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val day = LocalDate.of(2026, 2, 14) // Audited built-in makeup day.
    private val holiday = LocalDate.of(2026, 2, 21) // Audited holiday period and ordinary weekend.
    private val clock = MutableReminderClock(day.atTime(7, 0).toInstant(ZoneOffset.UTC))
    private var zone: ZoneId = ZoneOffset.UTC
    private val scheduler = RecordingScheduler()
    private val notifier = RecordingNotifier()
    private lateinit var db: DailyFlowDatabase
    private lateinit var engine: ReminderEngine
    private lateinit var raw: RoomTaskRepository
    private lateinit var tasks: TaskRepository
    private lateinit var calendars: CalendarRepository

    @Before fun setup() {
        db = Room.inMemoryDatabaseBuilder(app, DailyFlowDatabase::class.java).build()
        engine = ReminderEngine(db, scheduler, notifier, clock, { zone })
        raw = RoomTaskRepository(db, clock, true)
        tasks = ReminderAwareRepository(raw, engine)
        calendars = CalendarRepository(db, clock, reminderCoordinator = engine)
    }

    @After fun close() = db.close()

    private fun time(date: LocalDate, hour: Int) {
        clock.now = date.atTime(hour, 0).toInstant(ZoneOffset.UTC)
    }

    private suspend fun install(year: Int = 2026) {
        val preview = calendars.previewBuiltIn(year) { app.assets.open(it) }
        assertTrue(calendars.import(preview.token, false).changed)
    }

    private suspend fun add(rule: Frequency?, start: LocalDate = day, minute: Int = 480, offset: Int = 0) =
        tasks.createTask(TaskDraft(rule?.name ?: "单次", date = start, rule = rule?.let {
            RecurrenceRule(it, weekdays = if (it == Frequency.WEEKLY) setOf(start.dayOfWeek) else emptySet())
        }, reminder = ReminderSetting(true, minute, offset)))

    private suspend fun fire() = fire(requireNotNull(db.reminderDao().alarm()))
    private suspend fun fire(alarm: ReminderAlarmEntity) =
        engine.fire(alarm.taskId, alarm.date, alarm.token)

    private suspend fun snapshot(): WidgetSnapshot {
        val date = LocalDate.now(clock)
        return widgetSnapshot(date, tasks.observeDecisionDay(date).first())
    }

    @Test fun makeupDayAppearsInListWidgetAndActualNotification() = runBlocking {
        install()
        val work = add(Frequency.WORKDAY)
        add(Frequency.REST_DAY)
        add(Frequency.HOLIDAY_PERIOD)
        val alarmSurface = AndroidReminderScheduler(app)
        val realNotifier = AndroidReminderNotifier(app)
        val runtime = ReminderEngine(db, alarmSurface, realNotifier, clock, { zone })
        runtime.reconcile()
        val alarm = requireNotNull(db.reminderDao().alarm())
        assertEquals(work, alarm.taskId)
        assertEquals(setOf(work), tasks.observeDay(day).first().map { it.taskId }.toSet())
        assertEquals(setOf(work), snapshot().tasks.map { it.taskId }.toSet())
        time(day, 8)
        runtime.fire(alarm.taskId, alarm.date, alarm.token)
        runtime.fire(alarm.taskId, alarm.date, alarm.token)
        val manager = shadowOf(app.getSystemService(NotificationManager::class.java))
        val notification = requireNotNull(manager.getNotification(ReminderKey(work, day).tag, 0))
        assertEquals(1, manager.size())
        assertEquals("WORKDAY", notification.extras.getString(Notification.EXTRA_TITLE))
        assertEquals(ReminderKey(work, day), ReminderIntents.destination(shadowOf(notification.contentIntent).savedIntent))
        assertEquals("DELIVERED", db.reminderDao().deliveries().single().status)
    }

    @Test fun holidayWeekendProducesOneDeliveryPerSeriesAndKeepsWorkOut() = runBlocking {
        time(holiday, 7)
        install()
        val rest = add(Frequency.REST_DAY)
        val period = add(Frequency.HOLIDAY_PERIOD)
        add(Frequency.WORKDAY)
        assertEquals(false, calendars.classify(holiday).statutoryHoliday)
        assertEquals(true, calendars.classify(holiday).inHolidayPeriod)
        assertEquals(setOf(rest, period), snapshot().tasks.map { it.taskId }.toSet())
        time(holiday, 8)
        val alarm = requireNotNull(db.reminderDao().alarm())
        fire(alarm); fire(alarm)
        assertEquals(setOf(ReminderKey(rest, holiday), ReminderKey(period, holiday)), notifier.posted.map { it.key }.toSet())
        assertEquals(2, notifier.posted.size)
        assertEquals(2, db.reminderDao().deliveries().size)
    }

    @Test fun unknownYearRetainsOrdinaryTasksAndShowsThreePendingWithoutAlertingThem() = runBlocking {
        val pending = listOf(Frequency.WORKDAY, Frequency.REST_DAY, Frequency.HOLIDAY_PERIOD).map { add(it) }
        val ordinary = listOf(null, Frequency.DAILY, Frequency.WEEKLY).map { add(it) }
        val preview = calendars.preview(app.assets.open("annual-calendars/cn-mainland-2026.dailyflow-calendar.json"))
        assertEquals(CalendarSourceConfirmation.PENDING, preview.verification.source)
        for (id in ordinary) assertEquals(OccurrenceQualification.MATCH, tasks.observePlannedDay(day).first().single { it.taskId == id }.qualification)
        for (id in pending) assertEquals(OccurrenceQualification.PENDING, tasks.observePlannedDay(day).first().single { it.taskId == id }.qualification)
        assertEquals(3, snapshot().pendingCalendarCount)
        time(day, 8); fire()
        assertEquals(ordinary.toSet(), notifier.posted.map { it.key.taskId }.toSet())
        assertEquals(3, db.reminderDao().deliveries().size)
    }

    @Test fun personalGenerationAndClearRejectOldAlarmAndOldButtonEvenWhenClassificationIsSame() = runBlocking {
        install()
        val id = add(Frequency.WORKDAY)
        val stale = requireNotNull(db.reminderDao().alarm())
        val command = snapshot().tasks.single().widgetCommand()
        assertTrue(calendars.personal.setDay(day, PersonalDayMode.AS_WORKDAY))
        assertTrue(calendars.personal.setDay(day, PersonalDayMode.CLEAR))
        assertEquals(2L, db.calendarUserDao().day(day)?.revision)
        assertEquals(WidgetActionResult.STALE, WidgetController(tasks, clock).execute(command))
        time(day, 8)
        fire(stale)
        assertTrue(notifier.posted.isEmpty())
        assertNull(db.taskDao().dayState(id, day))
        val current = requireNotNull(db.reminderDao().alarm())
        assertNotEquals(stale.token, current.token)
        assertNotEquals(stale.decisionStamp, current.decisionStamp)
        fire(current)
        assertEquals(ReminderKey(id, day), notifier.posted.single().key)
    }

    @Test fun changedAnnualRevisionRejectsSameRoleAndReissuesWithoutLosingOccurrence() = runBlocking {
        install()
        val id = add(Frequency.WORKDAY)
        val stale = requireNotNull(db.reminderDao().alarm())
        val command = snapshot().tasks.single().widgetCommand()
        val sameCalendar = CalendarFormat.decode(app.assets.open("annual-calendars/cn-mainland-2026.dailyflow-calendar.json")).value
        val update = calendars.preview(CalendarFormat.encode(sameCalendar.copy(dataVersion = "2D-test-same-dates")).inputStream())
        assertTrue(calendars.import(update.token, true).changed)
        assertEquals(WidgetActionResult.STALE, WidgetController(tasks, clock).execute(command))
        time(day, 8); fire(stale)
        assertTrue(notifier.posted.isEmpty())
        val fresh = requireNotNull(db.reminderDao().alarm())
        assertEquals(id, fresh.taskId)
        assertNotEquals(stale.decisionStamp, fresh.decisionStamp)
        fire(fresh)
        assertEquals(1, notifier.posted.size)
    }

    @Test fun widgetCompletionUndoAndOldButtonsAreIdempotent() = runBlocking {
        install()
        val id = add(Frequency.WORKDAY)
        val command = snapshot().tasks.single().widgetCommand()
        val controller = WidgetController(tasks, clock)
        val results = listOf(async { controller.execute(command) }, async { controller.execute(command) }).map { it.await() }
        assertEquals(setOf(WidgetActionResult.APPLIED, WidgetActionResult.STALE), results.toSet())
        val completion = requireNotNull(db.calendarDao().completed(id, day))
        assertEquals("WORKDAY", completion.title)
        assertEquals(db.calendarDao().year(day.year)?.activeDatasetId, completion.calendarDatasetId)
        assertNotEquals(id to day, db.reminderDao().alarm()?.let { it.taskId to it.date })
        val undo = snapshot().tasks.single().widgetCommand()
        assertEquals(WidgetActionResult.APPLIED, controller.execute(undo))
        assertEquals(WidgetActionResult.STALE, controller.execute(undo))
        assertEquals(id, db.reminderDao().alarm()?.taskId)
        assertNull(db.taskDao().dayState(id, day))
    }

    @Test fun skipAndForceRespectOccurrenceDateAcrossReminderOffset() = runBlocking {
        install()
        val id = add(Frequency.WORKDAY, minute = 1200)
        val target = day.plusDays(1)
        assertTrue(raw.setOccurrenceOverride(id, day, OccurrenceOverride.SKIP))
        assertTrue(raw.setOccurrenceOverride(id, target, OccurrenceOverride.FORCE))
        val original = requireNotNull(tasks.loadDraft(id, target, EditScope.SINGLE))
        tasks.updateTask(id, target, original.copy(reminder = ReminderSetting(true, 600, -1), reminderEdited = true), EditScope.SINGLE)
        assertEquals(CalendarWorkStatus.REST, calendars.classify(target).workStatus)
        assertEquals(target, db.reminderDao().alarm()?.date)
        time(day, 10); fire()
        assertEquals(ReminderKey(id, target), notifier.posted.single().key)
    }

    @Test fun obsoleteRuleAndUnstampedAlarmCannotPostAfterRestart() = runBlocking {
        install()
        val id = add(Frequency.WORKDAY)
        val original = requireNotNull(db.reminderDao().alarm())
        tasks.changeRecurrence(id, day, RecurrenceRule(Frequency.REST_DAY), 0) { day }
        time(day, 8); fire(original)
        assertTrue(notifier.posted.isEmpty())
        assertTrue(snapshot().tasks.isEmpty())
        val pending = requireNotNull(db.reminderDao().alarm())
        db.reminderDao().saveAlarm(pending.copy(taskId = id, date = day, dueAt = clock.millis(), decisionStamp = null))
        val restarted = ReminderEngine(db, scheduler, notifier, clock, { zone })
        restarted.fire(id, day, pending.token)
        assertTrue(notifier.posted.isEmpty())
        assertNotEquals(pending.token, db.reminderDao().alarm()?.token)
    }

    @Test fun timeZoneAndMidnightInvalidateOldProofWhilePreservingFutureReminder() = runBlocking {
        install()
        val id = add(Frequency.WORKDAY)
        val old = requireNotNull(db.reminderDao().alarm())
        val cmd = snapshot().tasks.single().widgetCommand()
        zone = ZoneId.of("Asia/Shanghai")
        val shanghaiClock = clock.withZone(zone)
        val result = WidgetController(RoomTaskRepository(db, shanghaiClock, true), shanghaiClock).execute(cmd)
        assertEquals(WidgetActionResult.STALE, result)
        time(day, 8); fire(old)
        assertTrue(notifier.posted.isEmpty())
        assertTrue(db.reminderDao().alarm()!!.dueAt > clock.millis())
        time(holiday, 8)
        assertEquals(WidgetActionResult.EXPIRED, WidgetController(tasks, clock).execute(cmd))
        assertNull(db.taskDao().dayState(id, day))
    }

    @Test fun delayedSyncCannotAcknowledgeNewerPersonalOrAnnualGeneration() = runBlocking {
        install(2026)
        assertTrue(calendars.personal.setDay(day, PersonalDayMode.AS_WORKDAY))
        val previous = CalendarGenerations.pending(db)
        val year = requireNotNull(db.calendarDao().year(2026))
        db.calendarDao().saveYear(year.copy(revision = year.revision + 1, pendingSyncRevision = year.revision + 1))
        assertTrue(calendars.personal.setDay(day, PersonalDayMode.AS_REST_DAY))
        previous.acknowledge(db)
        assertEquals(2L, db.calendarDao().year(2026)?.pendingSyncRevision)
        assertEquals(2L, db.calendarUserDao().day(day)?.pendingSyncRevision)
        CalendarGenerations.pending(db).acknowledge(db)
        assertFalse(CalendarGenerations.pending(db).isNotEmpty)
        assertEquals(PersonalDayMode.AS_REST_DAY.name, db.calendarUserDao().day(day)?.mode)
    }
}
