package com.dailyflow.app.backup

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.data.*
import com.dailyflow.app.domain.*
import com.dailyflow.app.reminders.*
import java.io.File
import java.io.IOException
import java.time.*
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28],application=Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ReminderSyncResultTest {
    private val ctx get()=ApplicationProvider.getApplicationContext<Context>()
    private val day=LocalDate.of(2030,1,1);private val clock=MutableReminderClock(Instant.parse("2030-01-01T07:00:00Z"))
    private lateinit var db:DailyFlowDatabase;private lateinit var engine:ReminderEngine;private lateinit var sync:RestoreSynchronizer;private lateinit var manager:BackupManager
    private var failSchedule=false;private var queuedSchedule=false;private var allowed=true;private val failPost=mutableSetOf<String>();private val posted=mutableListOf<ReminderKey>();private val jobs=mutableSetOf<String>();private var queueWidgets=false
    private val scheduler=object:ReminderScheduler {override fun schedule(alarm:ReminderAlarmEntity,atMillis:Long):String{if(failSchedule)throw IOException("synthetic scheduler failure");return if(queuedSchedule)"PLANNED" else "EXACT"};override fun cancel(alarm:ReminderAlarmEntity){}}
    private val notifier=object:ReminderNotifier {override fun allowed()=allowed;override fun post(plan:ReminderPlan){if(plan.key.taskId in failPost)throw IOException("synthetic post failure");posted.add(plan.key)};override fun cancel(key:ReminderKey){}}
    @Before fun setup()=runBlocking {db=DailyFlowDatabase.open(ctx);wire();add("a");add("b");engine.reconcile()}
    private fun wire(){sync=RestoreSynchronizer(db,File(ctx.filesDir,"backup-sync"),scheduler,notifier,{},clock,queueWidgets=if(queueWidgets){token->jobs.add(token);Unit}else null)
        engine=ReminderEngine(db,scheduler,notifier,clock,{ZoneOffset.UTC},recoverRestore=sync::ready)
        manager=BackupManager(ctx,{db},{engine},{sync},clock=clock,availableBytes={Long.MAX_VALUE})}
    // New restore contract: observe the activated file only after a real close and cold-start switch.
    private suspend fun complete(result:ImportResult)=completeMergedFixture(ctx,db,manager,result,clock,
        reopened={db=it;wire()},finish={engine.retrySynchronizationReport(sync::pendingState)})
    private suspend fun restore(token:String,confirmed:Boolean)=complete(manager.restore(token,confirmed))
    private suspend fun merge(token:String)=complete(manager.merge(token))
    @After fun close(){runBlocking{manager.discardPreview()};db.close()}
    private suspend fun add(id:String){db.taskDao().insertTask(TaskEntity(id,id,"fixture",day,createdAt=1,updatedAt=1));db.reminderDao().saveRule(ReminderRuleEntity(id,true,600,0))}
    private suspend fun failedBatch(){failPost.addAll(listOf("a","b"));clock.now=Instant.parse("2030-01-01T10:05:00Z");val alarm=db.reminderDao().alarm()!!;engine.fire(alarm.taskId,alarm.date,alarm.token);assertEquals(setOf("FAILED"),db.reminderDao().deliveries().map{it.status}.toSet())}
    private suspend fun backup():ImportPreview {val uri=Uri.fromFile(File(ctx.cacheDir,"sync.dfbackup"));manager.export(uri);return manager.preview(uri)}
    @Test fun acceptedRequestIsNeverDescribedAsUserDelivery()=runBlocking {val result=manager.retrySynchronizationResult();assertEquals(ReminderSyncStatus.ACCEPTED,result.status);assertTrue(result.completed);assertTrue(result.message.contains("不代表通知已送达"));assertTrue(posted.isEmpty())}
    @Test fun allSchedulerAttemptsFailAndBooleanAlsoStaysFalse()=runBlocking {failSchedule=true;val result=manager.retrySynchronizationResult();assertEquals(ReminderSyncStatus.FAILED,result.status);assertEquals(1,result.failed);assertFalse(result.completed);assertFalse(manager.retrySynchronization());assertEquals("ERROR",db.reminderDao().alarm()!!.state)}
    @Test fun queuedSchedulerIsPendingNotCompleted()=runBlocking {queuedSchedule=true;val result=manager.retrySynchronizationResult();assertEquals(ReminderSyncStatus.QUEUED,result.status);assertEquals(1,result.pending);assertFalse(result.completed);assertFalse(manager.retrySynchronization())}
    @Test fun oneNotificationFailureCannotBeHiddenByTheOtherSuccess()=runBlocking {failedBatch();failPost.remove("a");val result=manager.retrySynchronizationResult();assertEquals(ReminderSyncStatus.PARTIAL,result.status);assertEquals(1,result.accepted);assertEquals(1,result.failed);assertFalse(result.completed);assertEquals(listOf("a"),posted.map{it.taskId})}
    @Test fun allNotificationFailuresRemainFailed()=runBlocking {failedBatch();val result=manager.retrySynchronizationResult();assertEquals(ReminderSyncStatus.FAILED,result.status);assertEquals(2,result.failed);assertEquals(0,result.accepted);assertEquals("NOTIFY_ERROR",db.reminderDao().alarm()!!.state)}
    @Test fun successfulRetryOfWholeBatchPersistsBothDeliveries()=runBlocking {failedBatch();failPost.clear();val result=manager.retrySynchronizationResult();assertTrue(result.completed);assertEquals(0,result.failed);assertEquals(2,posted.size);assertEquals(setOf("DELIVERED"),db.reminderDao().deliveries().map{it.status}.toSet())}
    @Test fun persistedConfirmationFailureNeverReturnsTrue()=runBlocking {db.openHelper.writableDatabase.execSQL("CREATE TRIGGER audit_ack_failure BEFORE INSERT ON reminder_alarm BEGIN SELECT RAISE(ABORT,'synthetic'); END");val result=manager.retrySynchronizationResult();assertEquals(ReminderSyncStatus.FAILED,result.status);assertFalse(result.completed);assertFalse(manager.retrySynchronization())}
    @Test fun deletedTasksDoNotReappearDuringRetry()=runBlocking {db.taskDao().deleteTask("a");db.taskDao().deleteTask("b");val result=manager.retrySynchronizationResult();assertTrue(result.completed);assertNull(db.reminderDao().alarm());assertEquals(0,db.taskDao().taskCount());assertTrue(posted.isEmpty())}
    @Test fun concurrentCancellationAndRetryEndWithNoOrphanAlarm()=runBlocking {awaitAll(async(Dispatchers.Default){manager.retrySynchronizationResult()},async(Dispatchers.Default){engine.mutate{db.taskDao().deleteTask("a");db.taskDao().deleteTask("b")};Unit});val result=manager.retrySynchronizationResult();assertEquals(ReminderSyncStatus.NOT_NEEDED,result.status);assertNull(db.reminderDao().alarm());assertTrue(posted.isEmpty())}
    @Test fun duplicateRetriesDoNotDuplicateAcceptedNotifications()=runBlocking {failedBatch();failPost.clear();awaitAll(async(Dispatchers.Default){manager.retrySynchronizationResult()},async(Dispatchers.Default){manager.retrySynchronizationResult()});assertEquals(2,posted.size);assertEquals(2,posted.distinct().size)}
    @Test fun completedTaskIsNotRetriedAsAnActiveInstance()=runBlocking {failedBatch();db.taskDao().saveDayState(TaskDayStateEntity("a",day,true,clock.millis()));failPost.clear();manager.retrySynchronizationResult();assertEquals(listOf("b"),posted.map{it.taskId});assertEquals("CANCELED",db.reminderDao().deliveries().single{it.taskId=="a"}.status)}
    @Test fun singleRecurrenceOverrideRemainsDisabledDuringRetry()=runBlocking {db.taskDao().insertRule(RecurrenceRuleEntity("a",Frequency.DAILY,1,0,null));db.reminderDao().saveOverride(ReminderOverrideEntity("a",day,false,600,0));clock.now=Instant.parse("2030-01-01T10:05:00Z");val old=db.reminderDao().alarm()!!;engine.fire(old.taskId,old.date,old.token);manager.retrySynchronizationResult();assertTrue(posted.none{it.taskId=="a"});assertFalse(db.reminderDao().override("a",day)!!.enabled)}
    @Test fun restoredDatabaseAndSchedulerFailureHaveSeparateOutcomes()=runBlocking {val p=backup();db.openHelper.writableDatabase.execSQL("UPDATE tasks SET title='current'");failSchedule=true;val result=restore(p.token,true);assertEquals("current",db.taskDao().task("a")!!.title);assertTrue(manager.preservedConflicts().isNotEmpty());assertTrue(result.synchronizationPending);assertEquals(ReminderSyncStatus.FAILED,result.syncOutcome!!.status);assertEquals("ERROR",db.reminderDao().alarm()!!.state)}
    @Test fun queuedWidgetWorkKeepsDurableMarkerUntilAcknowledgement()=runBlocking {queueWidgets=true;wire();val p=backup();val result=restore(p.token,true);assertTrue(result.synchronizationPending);assertEquals(ReminderSyncStatus.QUEUED,result.syncOutcome!!.status);assertEquals("RESTORE_PENDING",db.reminderDao().alarm()!!.state);val token=jobs.single();assertFalse(manager.retrySynchronization());assertEquals(1,jobs.size);RestoreSynchronizer.acknowledgeWidgets(File(ctx.filesDir,"backup-sync"),token,true);assertTrue(manager.retrySynchronization());assertNotEquals("RESTORE_PENDING",db.reminderDao().alarm()!!.state)}
    @Test fun widgetQueueStateSurvivesDatabaseReopen()=runBlocking {queueWidgets=true;wire();engine.reconcile();val p=backup();restore(p.token,true);val token=jobs.single();manager.discardPreview();db.close();db=DailyFlowDatabase.open(ctx);wire();assertEquals(ReminderSyncStatus.QUEUED,manager.retrySynchronizationResult().status);RestoreSynchronizer.acknowledgeWidgets(File(ctx.filesDir,"backup-sync"),token,true);assertTrue(manager.retrySynchronization())}
    @Test fun notificationPermissionFailureDoesNotClaimCompletion()=runBlocking {allowed=false;val result=manager.retrySynchronizationResult();assertFalse(result.completed);assertEquals(ReminderSyncStatus.FAILED,result.status);assertEquals("NOTIFICATIONS_BLOCKED",db.reminderDao().alarm()!!.state)}
}
