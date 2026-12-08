package com.dailyflow.app.widget

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.data.*
import com.dailyflow.app.domain.*
import com.dailyflow.app.reminders.*
import java.time.*
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28],application=Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class WidgetEnhancementReminderTest {
    private val day=LocalDate.of(2026,11,6)
    private val clock=Clock.fixed(Instant.parse("2026-11-06T09:00:00Z"),ZoneOffset.UTC)
    private lateinit var db:DailyFlowDatabase
    private lateinit var repo:TaskRepository
    private lateinit var engine:ReminderEngine
    private val scheduler=RecordingScheduler()
    private val notifier=RecordingNotifier()
    @Before fun setup(){db=Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(),DailyFlowDatabase::class.java).build();engine=ReminderEngine(db,scheduler,notifier,clock,{ZoneOffset.UTC});repo=ReminderAwareRepository(RoomTaskRepository(db,clock),engine){check(db.reminderDao().alarm()?.state !in widgetBlockedAlarmStates)}}
    @After fun close(){db.close()}
    private suspend fun add(repeat:Boolean=false)=repo.createTask(TaskDraft("host reminder task",date=day,rule=if(repeat)RecurrenceRule(Frequency.DAILY) else null,reminder=ReminderSetting(true,600)))
    private suspend fun execute():WidgetActionResult{val t=WidgetController(repo,clock).snapshot().tasks.single();return WidgetController(repo,clock).execute(WidgetCommand(t.taskId,t.date,t.completed,t.stateRevision,!t.completed))}
    @Test fun widgetCompletionCancelsTodayFutureReminderAndUndoRestoresIt()=runBlocking{val id=add();assertTrue(scheduler.active.containsKey(ReminderKey(id,day)));assertEquals(WidgetActionResult.APPLIED,execute());assertFalse("completed occurrence must not retain its reminder",scheduler.active.containsKey(ReminderKey(id,day)));assertEquals("existing maintenance cursor is retained",ReminderEngine.MAINTENANCE,db.reminderDao().alarm()!!.taskId);assertEquals(WidgetActionResult.APPLIED,execute());assertTrue(scheduler.active.containsKey(ReminderKey(id,day)));assertEquals(id,db.reminderDao().alarm()!!.taskId);assertEquals("EXACT",db.reminderDao().alarm()!!.state)}
    @Test fun recurringCompletionOnlyMovesSchedulingToNextOccurrence()=runBlocking{val id=add(true);execute();assertFalse(scheduler.active.containsKey(ReminderKey(id,day)));assertEquals(day.plusDays(1),db.reminderDao().alarm()!!.date);assertTrue(WidgetController(repo,clock).snapshot().tasks.single().completed);execute();assertEquals(day,db.reminderDao().alarm()!!.date);assertEquals(0,db.taskDao().dayStateCount())}
    @Test fun schedulerFailureAfterUndoKeepsCommitButNeverReportsSynchronized()=runBlocking{add();execute();scheduler.fail=true;assertEquals(WidgetActionResult.APPLIED,execute());assertFalse(WidgetController(repo,clock).snapshot().tasks.single().completed);assertEquals("ERROR",db.reminderDao().alarm()!!.state);val outcome=engine.retrySynchronizationReport(performRetry=false);assertFalse(outcome.completed);assertTrue(outcome.failed>0)}
    @Test fun snapshotGuardRunsBeforeReconciliationAndPreservesError()=runBlocking{add();val old=WidgetController(repo,clock).snapshot().tasks.single();val error=db.reminderDao().alarm()!!.copy(state="ERROR",detail="synthetic scheduling error");db.reminderDao().saveAlarm(error);val result=WidgetController(repo,clock).execute(WidgetCommand(old.taskId,day,false,old.stateRevision,true));assertEquals(WidgetActionResult.FAILED,result);assertEquals(error,db.reminderDao().alarm());assertEquals(0,db.taskDao().dayStateCount())}
}
