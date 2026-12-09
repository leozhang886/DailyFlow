package com.dailyflow.app.widget

import android.appwidget.*
import android.content.*
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.DailyFlowApplication
import com.dailyflow.app.backup.*
import com.dailyflow.app.data.RoomTaskRepository
import com.dailyflow.app.domain.*
import com.dailyflow.app.reminders.*
import java.io.File
import java.io.RandomAccessFile
import java.time.*
import java.util.TimeZone
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

/** Production shared stream, real Room invalidations and actual update entry points. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(ExperimentalCoroutinesApi::class)
class WidgetEnhancementRefreshTest {
    private var replacement:DailyFlowApplication?=null
    private val app get()=replacement?:ApplicationProvider.getApplicationContext<DailyFlowApplication>()
    private val day get()=LocalDate.now()
    private var job:Job?=null
    private val frames=Channel<WidgetSnapshot>(Channel.UNLIMITED)
    private val oldZone=TimeZone.getDefault()
    @Before fun main(){Dispatchers.setMain(UnconfinedTestDispatcher());if(runCatching{androidx.work.WorkManager.getInstance(app)}.isFailure)androidx.work.WorkManager.initialize(app,androidx.work.Configuration.Builder().build())}
    @After fun cleanup()=runBlocking{job?.cancelAndJoin();TimeZone.setDefault(oldZone);if(app.databaseWasInitialized)runCatching{app.database.close()};Dispatchers.resetMain()}
    private fun start(){job=CoroutineScope(Dispatchers.Default).launch{app.widgetStates.states.collect{frames.send(it)}}}
    private suspend fun frame(test:(WidgetSnapshot)->Boolean={ !it.loading }):WidgetSnapshot=withTimeout(8000){while(true){val x=frames.receive();if(test(x))return@withTimeout x};error("unreachable")}
    private suspend fun create(title:String="new task",repeat:Boolean=false)=app.repository.create(title,"",day,if(repeat)RecurrenceRule(Frequency.DAILY) else null)
    private fun bind(id:Int){val info=AppWidgetProviderInfo().apply{provider=ComponentName(app,DailyTaskWidgetReceiver::class.java);initialLayout=com.dailyflow.app.R.layout.widget_loading};shadowOf(AppWidgetManager.getInstance(app)).addInstalledProvider(info);shadowOf(AppWidgetManager.getInstance(app)).addBoundWidget(id,info)}
    @Test fun createAndDeletePropagateThroughSharedProductionState()=runBlocking{start();assertTrue(frame().tasks.isEmpty());val id=create();assertEquals(id,frame{it.tasks.size==1}.tasks.single().taskId);app.repository.delete(id,day,EditScope.SERIES);assertTrue(frame{!it.loading&&it.tasks.isEmpty()}.tasks.isEmpty())}
    @Test fun editPriorityAndTimeRefreshWithoutReenteringApp()=runBlocking{val id=create();start();frame{it.tasks.size==1};app.repository.updateTask(id,day,TaskDraft("edited",date=day,scheduledMinute=600,priority=Priority.HIGH),EditScope.SINGLE);val state=frame{it.tasks.firstOrNull()?.title=="edited"};assertEquals(Priority.HIGH,state.tasks.single().priority);assertEquals(600,state.tasks.single().scheduledMinute)}
    @Test fun completeAndUndoUpdateCountsFromRoom()=runBlocking{val id=create();start();frame{it.tasks.size==1};app.repository.setCompleted(id,day,true);assertEquals(1,frame{it.completedCount==1}.completedCount);app.repository.setCompleted(id,day,false);assertEquals(0,frame{it.tasks.size==1&&it.completedCount==0}.completedCount)}
    @Test fun manualReorderUsesSameStableDomainOrderingWithoutRewrite()=runBlocking{val a=create("A");val b=create("B");start();val first=frame{it.tasks.size==2};assertEquals(listOf(a,b),first.tasks.map{it.taskId});app.repository.moveTask(b,a,first.tasks[1].sortOrder,first.tasks[0].sortOrder);val changed=frame{it.tasks.firstOrNull()?.taskId==b};assertEquals(listOf(b,a),changed.tasks.map{it.taskId});assertEquals(organizeTasks(app.repository.observeDay(day).first(),TaskListOptions()),changed.tasks)}
    @Test fun dailyExceptionIsDisplayedAndDeletionDoesNotHideNextDay()=runBlocking{val id=create(repeat=true);start();frame{it.tasks.size==1};app.repository.updateContent(id,day,"single exception","",EditScope.SINGLE);assertTrue(frame{it.tasks.firstOrNull()?.title=="single exception"}.tasks.single().overridden);app.repository.delete(id,day,EditScope.SINGLE);frame{!it.loading&&it.tasks.isEmpty()};assertEquals(id,app.repository.observeDay(day.plusDays(1)).first().single().taskId)}
    @Test fun recurrenceChangeRecomputesTodayViaExistingEngine()=runBlocking{val id=create(repeat=true);start();val before=frame{it.tasks.size==1}.tasks.single();val weekday=day.plusDays(1).dayOfWeek;app.repository.changeRecurrence(id,day,RecurrenceRule(Frequency.WEEKLY,weekdays=setOf(weekday)),before.stateRevision){day};assertTrue(frame{!it.loading&&it.tasks.isEmpty()}.tasks.isEmpty())}
    @Test fun existingErrorAppearsOnFirstSubscriptionAndClearsOnlyAfterDurableChange()=runBlocking{create();val marker=ReminderAlarmEntity(taskId="audit",date=day,dueAt=1,token="err",state="ERROR",detail="not task content");app.database.reminderDao().saveAlarm(marker);start();assertEquals(WidgetAttention.SYNC_ERROR,frame().attention);assertEquals(marker,app.database.reminderDao().alarm());app.database.reminderDao().clearAlarm();assertEquals(1,frame{it.attention==null&&!it.loading&&it.tasks.size==1}.tasks.size)}
    @Test fun validRestorePendingExposesWaitingRatherThanCompleted()=runBlocking{create();val m=app.reminders.restoreSync.create(true);app.database.reminderDao().saveAlarm(m);SyncProgress.write(File(app.filesDir,"backup-sync"),m.token,"QUEUED");start();val pending=frame();assertEquals(WidgetAttention.RESTORE_PENDING,pending.attention);assertTrue(pending.tasks.isEmpty());assertFalse(pending.allCompleted);assertEquals(m,app.database.reminderDao().alarm())}
    @Test fun invalidRestoreJournalRequiresInterventionWithoutChangingMarker()=runBlocking{create();val m=app.reminders.restoreSync.create(true);app.database.reminderDao().saveAlarm(m);val dir=File(app.filesDir,"backup-sync");dir.listFiles()!!.first{it.name=="sync-"+m.token.substringBefore('.')+".json"}.appendText("tamper");start();assertEquals(WidgetAttention.RECOVERY_REQUIRED,frame().attention);assertEquals(m,app.database.reminderDao().alarm())}
    @Test fun acknowledgedRestoreReloadsCommittedDataWithoutDatabaseReplacement()=runBlocking{val id=create();val m=app.reminders.restoreSync.create(true);app.database.reminderDao().saveAlarm(m);SyncProgress.write(File(app.filesDir,"backup-sync"),m.token,"QUEUED");start();assertEquals(WidgetAttention.RESTORE_PENDING,frame().attention);RestoreSynchronizer.acknowledgeWidgets(File(app.filesDir,"backup-sync"),m.token,true);app.reminders.refresh();val s=frame{!it.loading&&it.attention==null&&it.tasks.size==1};assertEquals(id,s.tasks.single().taskId);assertNull(app.database.reminderDao().alarm())}
    @Test fun twoSubscribersReceiveSameSnapshotAndResubscribeReadsFreshRoom()=runBlocking{create();start();val a=frame{it.tasks.size==1};val b=withTimeout(5000){app.widgetStates.states.first{!it.loading&&it.tasks.size==1}};assertEquals(a,b);job!!.cancelAndJoin();val id=create("second");start();assertTrue(frame{it.tasks.size==2}.tasks.any{it.taskId==id})}
    @Test fun multipleWidgetRefreshResolvesOwnIdsAndContinuesPastOneFailure()=runBlocking{bind(501);bind(502);val manager=GlanceAppWidgetManager(app);val seen=mutableListOf<Int>();try{WidgetUpdates.refreshAll(app){val id=manager.getAppWidgetId(it);seen+=id;if(id==501)error("synthetic renderer unavailable")};fail("must retain failure")}catch(_:IllegalStateException){};assertEquals(listOf(501,502),seen)}
    @Test fun widgetRemovalDoesNotCancelRemainingInstance()=runBlocking{bind(502);DailyTaskWidgetReceiver().onDeleted(app,intArrayOf(501));val manager=GlanceAppWidgetManager(app);assertEquals(listOf(502),WidgetUpdates.placedIds(app).map{manager.getAppWidgetId(it)});val seen=mutableListOf<Int>();WidgetUpdates.refreshAll(app){seen+=manager.getAppWidgetId(it)};assertEquals(listOf(502),seen)}
    @Test fun timezoneBroadcastRestartsLiveDateSource()=runBlocking{TimeZone.setDefault(TimeZone.getTimeZone("GMT-12:00"));create(repeat=true);start();val old=frame{it.tasks.size==1};bind(501);TimeZone.setDefault(TimeZone.getTimeZone("GMT+14:00"));WidgetClockReceiver().onReceive(app,Intent(Intent.ACTION_TIMEZONE_CHANGED));val new=frame{!it.loading&&it.date!=old.date&&it.tasks.size==1};assertEquals(LocalDate.now(),new.date);assertFalse(new.tasks.single().completed)}
    @Test fun bootUpgradeAndTimeEventsInvalidateActiveSourceAndUseOneBoundaryAlarm()=runBlocking{create();start();frame{it.tasks.size==1};bind(501);for(action in listOf(Intent.ACTION_BOOT_COMPLETED,Intent.ACTION_MY_PACKAGE_REPLACED,Intent.ACTION_TIME_CHANGED,Intent.ACTION_DATE_CHANGED,WidgetUpdates.MIDNIGHT)){WidgetClockReceiver().onReceive(app,Intent(action));frame{it.loading};frame{!it.loading&&it.tasks.size==1}};val alarm=app.getSystemService(android.app.AlarmManager::class.java);assertEquals(1,shadowOf(alarm).scheduledAlarms.count{shadowOf(it.operation).savedIntent.action==WidgetUpdates.MIDNIGHT})}
    @Test fun noWidgetsMeansNoPlacedUpdatesOrBoundaryScheduling()=runBlocking{assertFalse(WidgetUpdates.hasWidgets(app));WidgetClockReceiver().onReceive(app,Intent(Intent.ACTION_BOOT_COMPLETED));WidgetUpdates.schedule(app);assertTrue(WidgetUpdates.placedIds(app).isEmpty());assertTrue(shadowOf(app.getSystemService(android.app.AlarmManager::class.java)).scheduledAlarms.isEmpty())}
    @Test fun corruptWalBecomesSafeStateAndKeepsAllOriginalBytes()=runBlocking{val main=app.getDatabasePath("dailyflow.db");Round2AuditSupport.seedWal(app,main);val wal=File(main.path+"-wal");RandomAccessFile(wal,"rw").use{it.seek(24);val b=it.readByte().toInt();it.seek(24);it.writeByte(b xor 1)};val before=Round2AuditSupport.hashes(main);start();assertEquals(WidgetAttention.RECOVERY_REQUIRED,frame().attention);assertEquals(before,Round2AuditSupport.hashes(main));assertTrue(File(app.filesDir,"data-rescue").walkTopDown().any{it.name=="seal-manifest.json"})}
    @Test fun blockedDatabaseCannotBeBypassedByRetainedWidgetCommand()=runBlocking{val id=create();val t=app.repository.observeDay(day).first().single();DatabaseOpenSafety.block(app,"dailyflow.db",null,"HOST_SYNTHETIC_BLOCK");performWidgetCommand(app,WidgetActions.command(WidgetActions.parameters(t)));assertTrue(DatabaseOpenSafety.currentBlocked(app));val markerFiles=File(app.filesDir,"database-safety").listFiles()!!.map{it.name};assertTrue(markerFiles.isNotEmpty());start();assertEquals(WidgetAttention.RECOVERY_REQUIRED,frame().attention)}
    @Test fun largeDataUsesBoundedRowsAndSharedSnapshotHasAllRealCounts()=runBlocking{val repo=RoomTaskRepository(app.database);repeat(1000){repo.create("synthetic-$it","",day)};start();val snapshot=frame{it.tasks.size==1000};assertEquals(0,snapshot.completedCount);assertEquals(3,widgetLayoutPolicy(240f,280f,1f).visibleRows);assertEquals(1000,app.database.taskDao().taskCount())}
    @Test fun actualBackupRestoreReplacesOldWidgetTasksAndKeepsPreRestoreSnapshot()=runBlocking {
        replacement=freshMergeApplication(isolatedMergeContext(app,"widget-restore"))
        val source=app.database
        val manager=BackupManager(app,{app.database},{app.reminders.engine},{app.reminders.restoreSync},availableBytes={Long.MAX_VALUE})
        val original=create("backed-up task");val file=File(app.cacheDir,"widget-roundtrip.dfbackup");val uri=android.net.Uri.fromFile(file)
        manager.export(uri);app.repository.delete(original,day,EditScope.SERIES);val current=create("current task retained")
        start();frame{it.tasks.firstOrNull()?.taskId==current}
        val preview=manager.preview(uri);val result=manager.restore(preview.token,true)
        assertEquals(0L,result.failed);assertTrue(result.activationPending)
        job?.cancelAndJoin();while(frames.tryReceive().isSuccess){}
        replacement=restartMergedApplication(app,source,manager,result)
        start();val restored=frame{!it.loading&&it.attention==null&&it.tasks.map{t->t.taskId}.toSet()==setOf(original,current)}
        assertEquals("backed-up task",restored.tasks.single{it.taskId==original}.title)
        assertEquals("current task retained",restored.tasks.single{it.taskId==current}.title)
        assertEquals(1,app.backups.recentSnapshots().size);assertEquals(2,restored.tasks.size)
    }

    @Test fun safetyBlockNotifiesAlreadyVisibleWidgetWithoutPolling()=runBlocking{create();start();frame{it.tasks.size==1};DatabaseOpenSafety.block(app,"dailyflow.db",null,"HOST_SYNTHETIC_LIVE_BLOCK");assertEquals(WidgetAttention.RECOVERY_REQUIRED,frame{it.attention!=null}.attention)}
    @Test fun burstOfRefreshRequestsCoalescesIntoOneUnfinishedWork()=runBlocking{bind(501);repeat(100){WidgetUpdates.request(app)};val infos=withContext(Dispatchers.IO){androidx.work.WorkManager.getInstance(app).getWorkInfosForUniqueWork(WidgetUpdates.REFRESH_WORK).get(10,java.util.concurrent.TimeUnit.SECONDS)};assertEquals(1,infos.count{!it.state.isFinished})}
}
