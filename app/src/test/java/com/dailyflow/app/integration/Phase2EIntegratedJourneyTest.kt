package com.dailyflow.app.integration

import android.app.AlarmManager
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.backup.*
import com.dailyflow.app.calendar.*
import com.dailyflow.app.data.*
import com.dailyflow.app.domain.*
import com.dailyflow.app.reminders.*
import com.dailyflow.app.ui.DailyViewModel
import com.dailyflow.app.ui.TaskPage
import com.dailyflow.app.widget.*
import java.io.File
import java.time.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class Phase2EIntegratedJourneyTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val zone = ZoneId.of("Asia/Hong_Kong")
    private val notifier get() = AndroidReminderNotifier(context)
    private fun now(date: LocalDate, hour: Int) = date.atTime(hour, 0).atZone(zone).toInstant()

    @Before fun mainDispatcher() = Dispatchers.setMain(Dispatchers.Unconfined)
    @After fun restoreDispatcher() = Dispatchers.resetMain()

    private suspend fun install(repo: CalendarRepository, year: Int) {
        val preview = repo.previewBuiltIn(year) { context.assets.open(it) }
        assertTrue(repo.import(preview.token, false).changed)
        assertEquals(CalendarActivationStatus.ACTIVE, repo.classify(LocalDate.of(year, 1, 1)).verification.activation)
    }

    private suspend fun frame(repo: TaskRepository, day: LocalDate) =
        widgetSnapshot(day, repo.observeDecisionDay(day).first())

    private suspend fun visible(vm: DailyViewModel, filter: (List<TaskOccurrence>) -> Boolean) =
        withTimeout(10_000) { vm.state.first { !it.loading && filter(it.visibleTasks) }.visibleTasks }

    @Test fun editorCalendarWidgetAndSystemNotificationUseTheSameOccurrence() = runBlocking<Unit> {
        val day = LocalDate.of(2026, 2, 14)
        val mutable = MutableReminderClock(now(day, 7), zone)
        val db = DailyFlowDatabase.open(context, "SYNTHETIC-2e-journey.db")
        val store = ViewModelStore()
        try {
            val scheduler = AndroidReminderScheduler(context)
            val actual = notifier
            val engine = ReminderEngine(db, scheduler, actual, mutable, { zone })
            val raw = RoomTaskRepository(db, mutable, true)
            val repo = ReminderAwareRepository(raw, engine)
            val calendars = CalendarRepository(db, mutable, reminderCoordinator = engine)
            install(calendars, 2026)
            assertEquals(CalendarWorkStatus.WORK, calendars.classify(day).workStatus)
            val vm = DailyViewModel(repo, mutable)
            store.put("2e", vm)
            vm.newTask()
            vm.setTitle("2E synthetic makeup duty")
            vm.setNote("first editor note")
            vm.setNewRepeat(Frequency.WORKDAY)
            vm.setReminderMinute(480)
            vm.saveEditor()
            withTimeout(10_000) { vm.interaction.first { it.message == "已创建任务" } }
            val initial = visible(vm) { it.size == 1 }.single()
            assertEquals(initial.taskId to day, frame(repo, day).tasks.single().let { it.taskId to it.date })
            val firstAlarm = requireNotNull(db.reminderDao().alarm())
            assertEquals(initial.taskId to day, firstAlarm.taskId to firstAlarm.date)
            val systemAlarms = shadowOf(context.getSystemService(AlarmManager::class.java))
            assertTrue(systemAlarms.scheduledAlarms.any { alarm ->
                alarm.operation?.let { ReminderIntents.alarmKey(shadowOf(it).savedIntent) } == ReminderKey(initial.taskId, day)
            })

            assertTrue(calendars.personal.setDay(day, PersonalDayMode.AS_REST_DAY))
            visible(vm) { it.isEmpty() }
            assertTrue(frame(repo, day).tasks.isEmpty())
            val controller = WidgetController(repo, mutable)
            assertEquals(WidgetActionResult.STALE, controller.execute(initial.widgetCommand()))
            assertNull(db.taskDao().dayState(initial.taskId, day))
            assertTrue(calendars.personal.setDay(day, PersonalDayMode.CLEAR))
            val current = visible(vm) { it.size == 1 }.single()
            assertEquals(initial.taskId, current.taskId)
            val route = WidgetNavigation.detailIntent(context, current.taskId, day)
            val (taskId, occurrence) = requireNotNull(WidgetNavigation.destination(route))
            vm.openWidgetTask(taskId, occurrence)
            val detail = withTimeout(10_000) { vm.interaction.first { it.page == TaskPage.DETAILS } }
            assertEquals("first editor note", detail.detail?.note)
            vm.requestEdit(requireNotNull(detail.detail))
            vm.confirmEditScope()
            withTimeout(10_000) { vm.interaction.first { it.page == TaskPage.EDITOR && !it.busy } }
            vm.setNote("edited from detail")
            vm.saveEditor()
            withTimeout(10_000) { vm.interaction.first { it.message == "已保存修改" } }
            val edited = frame(repo, day).tasks.single()
            assertEquals("edited from detail", edited.note)
            assertEquals(WidgetActionResult.APPLIED, controller.execute(edited.widgetCommand()))
            assertTrue(visible(vm) { it.singleOrNull()?.completed == true }.single().completed)
            assertEquals(1, frame(repo, day).completedCount)
            assertNotEquals(taskId to day, db.reminderDao().alarm()?.let { it.taskId to it.date })
            val done = frame(repo, day).tasks.single()
            assertEquals(WidgetActionResult.APPLIED, controller.execute(done.widgetCommand()))
            visible(vm) { it.singleOrNull()?.completed == false }
            assertNull(db.taskDao().dayState(taskId, day))
            val currentAlarm = requireNotNull(db.reminderDao().alarm())
            assertEquals(taskId to day, currentAlarm.taskId to currentAlarm.date)
            assertNotEquals(firstAlarm.token, currentAlarm.token)
            mutable.now = now(day, 8)
            engine.fire(firstAlarm.taskId, firstAlarm.date, firstAlarm.token)
            val notifications = shadowOf(context.getSystemService(NotificationManager::class.java))
            assertEquals(0, notifications.size())
            repeat(2) { engine.fire(taskId, day, currentAlarm.token) }
            assertEquals(1, notifications.size())
            val notification = requireNotNull(notifications.getNotification(ReminderKey(taskId, day).tag, 0))
            assertEquals("edited from detail", notification.extras.getString(Notification.EXTRA_TEXT))
            assertEquals(ReminderKey(taskId, day), ReminderIntents.destination(shadowOf(notification.contentIntent).savedIntent))
            assertEquals("DELIVERED", db.reminderDao().deliveries().single().status)
            assertEquals(1, frame(repo, day).tasks.count { it.taskId == taskId })
            println("PHASE2E_JOURNEY calendar=makeup activeAlarm=true stalePosts=0 currentPosts=1 roomStateExact=true")
        } finally {
            store.clear()
            db.close()
            assertFalse(db.isOpen)
        }
    }

    @Test fun restoreV7RetainsCrossYearHistoryAndReplansFromOneReopenedDatabase() = runBlocking<Unit> {
        val day = LocalDate.of(2027, 1, 1)
        val yesterday = day.minusDays(1)
        val clock = Clock.fixed(now(day, 7), zone)
        var database = DailyFlowDatabase.open(context)
        val scheduler = AndroidReminderScheduler(context)
        val actual = notifier
        var widgetSyncs = 0
        fun runtime(db: DailyFlowDatabase): Pair<BackupManager, ReminderEngine> {
            val sync = RestoreSynchronizer(db, File(context.filesDir, "backup-sync"), scheduler, actual,
                refreshWidgets = { widgetSyncs++ }, clock = clock)
            val engine = ReminderEngine(db, scheduler, actual, clock, { zone }, recoverRestore = sync::ready)
            return BackupManager(context, { db }, { engine }, { sync }, clock = clock, availableBytes = { Long.MAX_VALUE }) to engine
        }
        try {
            val calendars = CalendarRepository(database, clock)
            install(calendars, 2026)
            install(calendars, 2027)
            assertEquals(true, calendars.classify(day).statutoryHoliday)
            val personal = calendars.personal
            assertTrue(personal.setDay(yesterday, PersonalDayMode.AS_WORKDAY, true))
            val rows = RoomTaskRepository(database, clock, true)
            val historic = rows.create("2E historic", "frozen on December 31", yesterday, RecurrenceRule(Frequency.DAILY))
            rows.setCompleted(historic, yesterday, true)
            val history = requireNotNull(database.calendarDao().completed(historic, yesterday))
            val events = database.calendarUserDao().events(yesterday)
            assertEquals(2, events.size)
            assertEquals(setOf(null, historic), events.map { it.taskId }.toSet())
            assertTrue(events.any { it.taskId == historic && it.action == HistoryAction.COMPLETE_TASK_DAY.name })
            assertTrue(events.any { it.taskId == null && it.afterJson.contains(PersonalDayMode.AS_WORKDAY.name) })
            val alert = rows.createTask(TaskDraft("2E restored alert", date = day,
                reminder = ReminderSetting(true, 480, 0)))
            val (manager, _) = runtime(database)
            val input = File(context.cacheDir, "SYNTHETIC-2e-v7.dfbackup")
            manager.export(Uri.fromFile(input))
            val inputHash = BackupFormat.sha(input)
            assertTrue(personal.setDay(day, PersonalDayMode.AS_REST_DAY))
            val chosen = ActiveDatabase.selectedName(context)
            val preview = manager.preview(Uri.fromFile(input))
            assertEquals(7, preview.manifest.databaseSchemaVersion)
            assertTrue(manager.restore(preview.token, true).activationPending)
            manager.discardPreview()
            database.close()
            val preserved = DatabaseFileLifecycle.group(context.getDatabasePath(chosen)).associate { it.name to BackupFormat.sha(it) }
            try {
                DamageRescue.perform(context, true, freeBytes = { Long.MAX_VALUE }, clock = clock) {
                    if (it == "ready-to-publish") error("SYNTHETIC integrated restore interruption")
                }
                fail("The controlled fault must interrupt publication")
            } catch (_: BackupFailure) {
                assertTrue(ActiveDatabase.rescuePending(context))
                assertEquals(chosen, ActiveDatabase.selectedName(context))
                assertEquals(preserved, DatabaseFileLifecycle.group(context.getDatabasePath(chosen)).associate { it.name to BackupFormat.sha(it) })
            }
            val activated = DamageRescue.perform(context, true, freeBytes = { Long.MAX_VALUE }, clock = clock)
            assertNotEquals(chosen, activated.activatedDatabase)
            assertEquals(inputHash, BackupFormat.sha(input))
            database = DailyFlowDatabase.open(context)
            BackupSchema.checkDatabase(database.openHelper.readableDatabase)
            assertEquals(history, database.calendarDao().completed(historic, yesterday))
            assertEquals(events, database.calendarUserDao().events(yesterday))
            assertEquals(PersonalDayMode.AS_REST_DAY.name, database.calendarUserDao().day(day)?.mode)
            val after = RoomTaskRepository(database, clock, true)
            val range = after.observeHistory(yesterday, day).first()
            assertEquals(history.completedAt, range.single { it.taskId == historic && it.date == yesterday }.completedAt)
            val (_, newEngine) = runtime(database)
            newEngine.reconcile()
            assertEquals(1, widgetSyncs)
            val alarm = requireNotNull(database.reminderDao().alarm())
            assertEquals(alert to day, alarm.taskId to alarm.date)
            assertEquals(after.observeDay(day).first().map { it.taskId }.toSet(), frame(after, day).tasks.map { it.taskId }.toSet())
            assertEquals(2, frame(after, day).tasks.size)
            assertFalse(ActiveDatabase.rescuePending(context))
            println("PHASE2E_RESTORE storedSchema=7 decemberHistory=true januaryPersonal=true protectedPending=true rebuiltAlarm=true")
        } finally {
            database.close()
        }
    }

    @Test fun measureHostFileBackedOpenAndCompleteWidgetSnapshotAtSeveralTaskCounts() = runBlocking<Unit> {
        val day = LocalDate.of(2026, 2, 14)
        val clock = Clock.fixed(now(day, 7), zone)
        for (count in listOf(64, 256, 1024)) {
            val name = "SYNTHETIC-2e-size-$count.db"
            val before = System.nanoTime()
            val db = DailyFlowDatabase.open(context, name)
            try {
                val setup = db.openHelper.writableDatabase
                val opened = System.nanoTime()
                assertEquals(7, setup.version)
                val repo = RoomTaskRepository(db, clock, true)
                install(CalendarRepository(db, clock), 2026)
                val title = "2E synthetic long title ".repeat(5)
                val beforeWrite = System.nanoTime()
                db.withTransaction {
                    for (i in 0 until count) {
                        val id = "sized-$i"
                        db.taskDao().insertTask(TaskEntity(id, "$title $i", "", day, sortOrder = i.toLong(),
                            createdAt = i.toLong(), updatedAt = i.toLong()))
                    }
                }
                val seeded = System.nanoTime()
                val plannedTask = "sized-" + (count - 1)
                db.reminderDao().saveRule(ReminderRuleEntity(plannedTask, true, 480, 0))
                val remind = ReminderEngine(db, AndroidReminderScheduler(context), notifier, clock, { zone })
                val beforePlan = System.nanoTime()
                remind.reconcile()
                val plannedAt = System.nanoTime()
                assertEquals(plannedTask, db.reminderDao().alarm()?.taskId)
                val times = (1..5).map {
                    val start = System.nanoTime()
                    val frame = frame(repo, day)
                    assertEquals(count, frame.tasks.size)
                    assertEquals(count, frame.tasks.map { row -> row.taskId }.toSet().size)
                    assertEquals("sized-${count - 1}", frame.tasks.last().taskId)
                    (System.nanoTime() - start) / 1_000_000.0
                }
                val beforeClose = System.nanoTime()
                db.close()
                assertFalse(db.isOpen)
                val closed = System.nanoTime()
                println("PHASE2E_PERF tasks=$count openMs=${(opened-before)/1_000_000.0} insertMs=${(seeded-beforeWrite)/1_000_000.0} reminderMs=${(plannedAt-beforePlan)/1_000_000.0} snapshotMs=$times closeMs=${(closed-beforeClose)/1_000_000.0}")
            } finally { db.close() }
        }
    }
}
