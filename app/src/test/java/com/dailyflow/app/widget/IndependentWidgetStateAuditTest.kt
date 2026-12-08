package com.dailyflow.app.widget

import android.appwidget.*
import android.content.*
import android.database.sqlite.SQLiteDatabase
import androidx.glance.GlanceId
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.test.core.app.ApplicationProvider
import androidx.room.withTransaction
import com.dailyflow.app.DailyFlowApplication
import com.dailyflow.app.backup.*
import com.dailyflow.app.data.*
import com.dailyflow.app.domain.*
import com.dailyflow.app.reminders.ReminderAlarmEntity
import java.io.File
import java.io.RandomAccessFile
import java.time.*
import java.util.TimeZone
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(ExperimentalCoroutinesApi::class)
class IndependentWidgetStateAuditTest {
    private val app get()=ApplicationProvider.getApplicationContext<DailyFlowApplication>()
    private val today get()=LocalDate.now()
    private val id=object:GlanceId{}
    @get:Rule val testName=org.junit.rules.TestName()
    @Before fun setup(){Dispatchers.setMain(UnconfinedTestDispatcher());if(runCatching{androidx.work.WorkManager.getInstance(app)}.isFailure)androidx.work.WorkManager.initialize(app,androidx.work.Configuration.Builder().build())}
    @After fun close(){if(app.databaseWasInitialized)runCatching{app.database.close()};Dispatchers.resetMain()}
    private suspend fun add(title:String="独立审计任务",repeat:Boolean=false):TaskOccurrence{val task=app.repository.create(title,"synthetic audit data",today,if(repeat)RecurrenceRule(Frequency.DAILY) else null);return app.repository.observeDay(today).first().first{it.taskId==task}}
    private suspend fun row(task:String,date:LocalDate=today)=app.repository.observeDay(date).first().firstOrNull{it.taskId==task}
    private suspend fun click(t:TaskOccurrence){CompleteWidgetAction().onAction(app,id,WidgetActions.parameters(t))}
    private suspend fun state(predicate:(WidgetSnapshot)->Boolean={ !it.loading })=withTimeout(10000){app.widgetStates.states.first(predicate)}
    private fun record(value:JSONObject){val f=File(System.getProperty("user.dir"),"build/independent-widget-audit/state/${testName.methodName}.json");f.parentFile!!.mkdirs();f.writeText(value.toString(),Charsets.UTF_8)}
    private fun bind(n:Int){val info=AppWidgetProviderInfo().apply{provider=ComponentName(app,DailyTaskWidgetReceiver::class.java);initialLayout=com.dailyflow.app.R.layout.widget_loading};shadowOf(AppWidgetManager.getInstance(app)).addInstalledProvider(info);shadowOf(AppWidgetManager.getInstance(app)).addBoundWidget(n,info)}
    @Test fun fortyConcurrentActualCallbacksWriteOnlyOneCompletionAndCannotTouchOtherTask()=runBlocking{val a=add("A");val b=add("B");withContext(Dispatchers.Default){(1..40).map{async{click(a)}}.awaitAll()};assertTrue(row(a.taskId)!!.completed);assertFalse(row(b.taskId)!!.completed);assertEquals(1,app.database.taskDao().dayStateCount());assertEquals(a.stateRevision+1,row(a.taskId)!!.stateRevision);record(JSONObject().put("callbacks",40).put("completedRows",1).put("otherTaskCompleted",false))}
    @Test fun dailyCompletionUndoAndReplayedSnapshotsLeaveTomorrowUntouched()=runBlocking{val t=add(repeat=true);click(t);val done=row(t.taskId)!!;click(done);click(t);click(done);assertFalse(row(t.taskId)!!.completed);assertFalse(row(t.taskId,today.plusDays(1))!!.completed);assertEquals(0,app.database.taskDao().dayStateCount())}
    @Test fun deletedSingleOccurrenceCannotBeResurrectedByOldCallback()=runBlocking{val t=add(repeat=true);app.repository.delete(t.taskId,today,EditScope.SINGLE);click(t);assertNull(row(t.taskId));assertNotNull(row(t.taskId,today.plusDays(1)));assertEquals(0,app.database.taskDao().dayStateCount())}
    @Test fun changingOtherDateInvalidatesOldTodayCommandWithoutPropagation()=runBlocking{val t=add(repeat=true);app.repository.setCompleted(t.taskId,today.plusDays(1),true);click(t);assertFalse(row(t.taskId)!!.completed);assertTrue(row(t.taskId,today.plusDays(1))!!.completed);assertEquals(1,app.database.taskDao().dayStateCount())}
    @Test fun completionWaitingForCoordinatorCannotClearNewRestorePending()=runBlocking{val t=add();val marker=app.reminders.restoreSync.create(true);val dir=File(app.filesDir,"backup-sync");SyncProgress.write(dir,marker.token,"QUEUED");val before=dir.listFiles()!!.filter{it.isFile}.associate{it.name to BackupFormat.sha(it)};val held=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>();val owner=async(Dispatchers.IO){app.reminders.engine.exclusive{held.complete(Unit);release.await();app.database.reminderDao().saveAlarm(marker)}};held.await();val clicks=(1..2).map{async(Dispatchers.Default){click(t)}};delay(100);release.complete(Unit);owner.await();clicks.awaitAll();assertEquals(marker,app.database.reminderDao().alarm());assertFalse(row(t.taskId)!!.completed);assertEquals(before,dir.listFiles()!!.filter{it.isFile}.associate{it.name to BackupFormat.sha(it)});assertEquals(WidgetAttention.RESTORE_PENDING,state().attention)}
    @Test fun existingErrorIsReadFromRoomAndActualCallbackPreservesIt()=runBlocking{val t=add();val marker=ReminderAlarmEntity(taskId=t.taskId,date=today,dueAt=System.currentTimeMillis()+3600000,token="independent-error",state="ERROR",detail="synthetic scheduler error");app.database.reminderDao().saveAlarm(marker);assertEquals(WidgetAttention.SYNC_ERROR,state().attention);click(t);assertEquals(marker,app.database.reminderDao().alarm());assertFalse(row(t.taskId)!!.completed);assertEquals(0,app.database.taskDao().dayStateCount())}
    @Test fun tamperedPendingJournalAndOldClickRemainBlockedWithEvidenceIntact()=runBlocking{val t=add();val m=app.reminders.restoreSync.create(true);app.database.reminderDao().saveAlarm(m);val dir=File(app.filesDir,"backup-sync");val journal=File(dir,"sync-${m.token.substringBefore('.')}.json");journal.appendText("independent corruption");val before=BackupFormat.sha(journal);assertEquals(WidgetAttention.RECOVERY_REQUIRED,state().attention);click(t);assertEquals(before,BackupFormat.sha(journal));assertEquals(m,app.database.reminderDao().alarm());assertFalse(row(t.taskId)!!.completed)}
    @Test fun restoreRejectsOldSnapshot()=runBlocking {
        val t=add();val events=mutableListOf<String>()
        val event:(String)->Unit={step->events.add(step);record(JSONObject().put("events",org.json.JSONArray(events)).put("filesDir",app.filesDir.absolutePath).put("cacheDir",app.cacheDir.absolutePath).put("stageDatabasePathLength",app.getDatabasePath("dfbackup-stage-"+"0".repeat(32)+".db").absolutePath.length))}
        val manager=BackupManager(app,{app.database},{app.reminders.engine},{app.reminders.restoreSync},availableBytes={app.filesDir.usableSpace},fault={event("fault:"+it)})
        val uri=android.net.Uri.fromFile(File(app.cacheDir,"independent.dfbackup"));event("export-start");manager.export(uri){event("export:"+it.stage)};event("export-finished")
        app.repository.updateContent(t.taskId,today,"SYNTHETIC pending edit","changed",EditScope.SINGLE);event("preview-start");val preview=manager.preview(uri){event("preview:"+it.stage)};event("restore-start");manager.restore(preview.token,true){event("restore:"+it.stage)};event("restore-finished")
        val restored=row(t.taskId)!!;assertFalse(restored.completed);assertEquals(t.title,restored.title);assertTrue(restored.stateRevision>t.stateRevision)
        val snapshots=manager.recentSnapshots().associate{it.name to BackupFormat.sha(it)};click(t);assertFalse(row(t.taskId)!!.completed);assertEquals(snapshots,manager.recentSnapshots().associate{it.name to BackupFormat.sha(it)})
        val shown=state{!it.loading&&it.attention==null&&it.tasks.size==1};assertFalse(shown.tasks.single().completed);assertEquals(restored.stateRevision,shown.tasks.single().stateRevision);event("assertions-passed")
    }
    @Test fun nativeSqlAbortFromActualCallbackDoesNotCompleteOrClaimSuccess()=runBlocking{val t=add();app.database.openHelper.writableDatabase.execSQL("CREATE TRIGGER independent_write_failure BEFORE INSERT ON task_day_states BEGIN SELECT RAISE(ABORT,'independent synthetic write failure'); END");click(t);shadowOf(android.os.Looper.getMainLooper()).idle();assertFalse(row(t.taskId)!!.completed);assertEquals(0,app.database.taskDao().dayStateCount());assertTrue(org.robolectric.shadows.ShadowToast.getTextOfLatestToast().orEmpty().contains("未能确认保存"));assertEquals(0,state{!it.loading&&it.attention==null}.completedCount)}
    @Test fun nativeReadFailureBecomesSafetyStateInsteadOfSuccessfulEmptyList()=runBlocking{add();app.database.openHelper.writableDatabase.execSQL("DROP TABLE tasks");val result=state();assertEquals(WidgetAttention.RECOVERY_REQUIRED,result.attention);assertTrue(result.error);assertFalse(result.allCompleted);assertTrue(result.tasks.isEmpty())}
    @Test fun malformedAndSqlStyledIdsCannotModifyAnotherTask()=runBlocking{val a=add("A");val b=add("B");val controller=WidgetController(app.repository);val c=WidgetCommand("' OR 1=1 --",today,false,0,true);val intent=WidgetClickIntents.intent(app,0,c);assertEquals(c,WidgetClickIntents.decode(app,intent)!!.second);assertEquals(WidgetActionResult.MISSING,controller.execute(c));assertFalse(row(a.taskId)!!.completed);assertFalse(row(b.taskId)!!.completed);assertNull(WidgetClickIntents.decode(app,Intent(intent).setData(intent.data!!.buildUpon().fragment("override").build())));assertEquals(0,app.database.taskDao().dayStateCount())}
    @Test fun dateChangesBetweenControllerCheckAndRoomTransactionCannotWriteYesterday()=runBlocking{val t=add(repeat=true);val clock=object:Clock(){var now=today.atTime(23,59,59).atZone(ZoneId.systemDefault()).toInstant();override fun instant()=now;override fun getZone()=ZoneId.systemDefault();override fun withZone(z:ZoneId)=Clock.fixed(now,z)};val real=app.repository;val crossing=object:TaskRepository by real{override suspend fun completeFromSnapshot(taskId:String,date:LocalDate,expectedCompleted:Boolean,expectedRevision:Long,target:Boolean,today:()->LocalDate):CompletionResult{clock.now=clock.now.plusSeconds(2);return real.completeFromSnapshot(taskId,date,expectedCompleted,expectedRevision,target,today)}};assertEquals(WidgetActionResult.EXPIRED,WidgetController(crossing,clock).execute(WidgetCommand(t.taskId,t.date,false,t.stateRevision,true)));assertFalse(row(t.taskId)!!.completed);assertFalse(row(t.taskId,today.plusDays(1))!!.completed);assertEquals(0,app.database.taskDao().dayStateCount())}
    @Test fun timezoneBroadcastRebuildsDateAndRejectsPreviousLocalDay()=runBlocking{val original=TimeZone.getDefault();try{TimeZone.setDefault(TimeZone.getTimeZone("GMT-12:00"));val t=add(repeat=true);bind(601);val old=state{!it.loading&&it.tasks.size==1};TimeZone.setDefault(TimeZone.getTimeZone("GMT+14:00"));WidgetClockReceiver().onReceive(app,Intent(Intent.ACTION_TIMEZONE_CHANGED));val updated=state{!it.loading&&it.date!=old.date&&it.tasks.size==1};assertEquals(LocalDate.now(),updated.date);click(t);assertFalse(row(t.taskId,old.date)!!.completed);assertFalse(updated.tasks.single().completed)}finally{TimeZone.setDefault(original)}}
    @Test fun twoRealProviderIdsShareFiveThousandRowsAndOneCommittedSnapshot()=runBlocking{val start=System.nanoTime();app.database.withTransaction{repeat(5000){app.database.taskDao().insertTask(TaskEntity("bulk-$it","独立审计 $it","synthetic",today,sortOrder=it.toLong(),createdAt=it.toLong(),updatedAt=1))}};bind(601);bind(602);val a=CompletableDeferred<WidgetSnapshot>();val b=CompletableDeferred<WidgetSnapshot>();val one=launch(Dispatchers.Default){app.widgetStates.states.collect{if(!it.loading&&it.tasks.size==5000)a.complete(it)}};val two=launch(Dispatchers.Default){app.widgetStates.states.collect{if(!it.loading&&it.tasks.size==5000)b.complete(it)}};try{val av=withTimeout(20000){a.await()};val bv=withTimeout(20000){b.await()};assertSame(av,bv);val gm=GlanceAppWidgetManager(app);assertEquals(setOf(601,602),WidgetUpdates.placedIds(app).map{gm.getAppWidgetId(it)}.toSet());assertEquals(0,av.completedCount);record(JSONObject().put("rows",5000).put("widgets",2).put("sharedSameSnapshot",true).put("elapsedMillis",(System.nanoTime()-start)/1000000).put("scope","host native SQLite and shared production flow; not battery or Launcher timing"))}finally{one.cancelAndJoin();two.cancelAndJoin()}}
    @Test fun invalidWalIsBlockedBeforeWidgetReadAndAllRawBytesStayUnchanged()=runBlocking{val source=app.getDatabasePath("independent-seed.db");val seed=DailyFlowDatabase.open(app,"independent-seed.db");seed.taskDao().insertTask(TaskEntity("base","synthetic base","audit fixture",today,createdAt=1,updatedAt=1));seed.close();val writer=SQLiteDatabase.openDatabase(source.path,null,SQLiteDatabase.OPEN_READWRITE);writer.enableWriteAheadLogging();writer.rawQuery("PRAGMA wal_autocheckpoint=0",null).use{while(it.moveToNext()){}};writer.execSQL("INSERT INTO tasks(id,title,note,startDate,sortOrder,createdAt,updatedAt,priority,stateRevision) VALUES('only-wal','synthetic WAL','audit fixture',?,0,1,1,0,0)",arrayOf(today.toEpochDay()));val main=app.getDatabasePath("dailyflow.db");main.parentFile!!.mkdirs();for(suffix in listOf("","-wal","-shm")){val file=File(source.path+suffix);if(file.isFile)file.copyTo(File(main.path+suffix))};writer.close();RandomAccessFile(File(main.path+"-wal"),"rw").use{it.seek(24);val value=it.readByte().toInt();it.seek(24);it.writeByte(value xor 1)};val hashes={listOf("","-wal","-shm").associate{it to BackupFormat.sha(File(main.path+it))}};val before=hashes();assertEquals(WidgetAttention.RECOVERY_REQUIRED,state().attention);assertEquals(before,hashes());val seals=File(app.filesDir,"data-rescue").walkTopDown().filter{it.name=="seal-manifest.json"}.toList();assertEquals(1,seals.size);record(JSONObject().put("rawBefore",JSONObject(before)).put("rawAfter",JSONObject(hashes())).put("seals",seals.size).put("refused",true))}
}
