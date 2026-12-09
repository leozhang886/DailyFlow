package com.dailyflow.app.ui
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.dailyflow.app.*
import com.dailyflow.app.backup.*
import com.dailyflow.app.data.*
import com.dailyflow.app.reminders.*
import android.database.sqlite.SQLiteDatabase
import java.io.*
import java.time.*
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28],qualifiers="w411dp-h891dp")
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class Round3PendingSafetyAuditTest {
 @get:Rule val compose=createAndroidComposeRule<MainActivity>()
 @get:Rule val name=org.junit.rules.TestName()
 private val app get()=compose.activity.application as DailyFlowApplication
 private lateinit var db:DailyFlowDatabase;private lateinit var manager:BackupManager;private lateinit var engine:ReminderEngine;private lateinit var sync:RestoreSynchronizer;private lateinit var model:BackupViewModel
 private val store=ViewModelStore();private val calls=AtomicInteger();private val queues=AtomicInteger();private val jobs=java.util.Collections.synchronizedSet(mutableSetOf<String>())
 @Volatile private var failSchedule=false
 @Volatile private var failQueue=false
 @Volatile private var gate=false
 private val entered=CountDownLatch(1);private val release=CountDownLatch(1)
 private val clock=Clock.fixed(Instant.parse("2030-01-01T07:00:00Z"),ZoneOffset.UTC)
 private val syncDir get()=File(app.filesDir,"round3-sync")
 private val out get()=File(System.getProperty("user.dir"),"build/round3-audit-evidence/${name.methodName}").apply{mkdirs()}
 private fun wire(){
  val scheduler=object:ReminderScheduler{override fun cancel(alarm:ReminderAlarmEntity){};override fun schedule(alarm:ReminderAlarmEntity,atMillis:Long):String{calls.incrementAndGet();if(failSchedule)throw IOException("synthetic scheduler failure");return "EXACT"}}
  val notifier=RecordingNotifier();sync=RestoreSynchronizer(db,syncDir,scheduler,notifier,{},clock,queueWidgets={queues.incrementAndGet();if(gate){entered.countDown();check(release.await(15,TimeUnit.SECONDS))};if(failQueue)throw IOException("synthetic widget retry failure");jobs.add(it)},widgetsNeeded={true})
  engine=ReminderEngine(db,scheduler,notifier,clock,{ZoneOffset.UTC},recoverRestore=sync::ready)
  manager=BackupManager(app,{db},{engine},{sync},clock=clock,availableBytes={Long.MAX_VALUE})
 }
 @Before fun setup(){runBlocking{
  db=DailyFlowDatabase.open(app,"round3-source.db");db.taskDao().insertTask(TaskEntity("a","synthetic audit task","fixture",LocalDate.of(2030,1,1),createdAt=1,updatedAt=1));db.reminderDao().saveRule(ReminderRuleEntity("a",true,600,0));wire();engine.reconcile()
  val uri=android.net.Uri.fromFile(File(app.cacheDir,"round3.dfbackup"));manager.export(uri);val p=manager.preview(uri);db.reminderDao().saveAlarm(sync.create(true));assertFalse(manager.retrySynchronizationResult().completed);manager.discardPreview();assertEquals("RESTORE_PENDING",db.reminderDao().alarm()!!.state)
  db.openHelper.writableDatabase.execSQL("UPDATE tasks SET title='edited after commit'")
 }}
 private fun render(){compose.runOnUiThread{model=ViewModelProvider(store,BackupViewModel.Factory(manager))[BackupViewModel::class.java];compose.activity.setContent{val state by model.state.collectAsState();FlowTheme{BackupPanel(state,model,{})}}}}
 private fun await(condition:()->Boolean){compose.waitUntil(15000){org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();condition()};compose.waitForIdle()}
 private fun ready(){await{!model.state.value.busy&&model.state.value.syncOutcome!=null}}
 private fun click(){compose.onNodeWithTag("backupSyncRetry").performScrollTo().performClick()}
 private fun snapshots()=manager.recentSnapshots().associate{it.name to BackupFormat.sha(it)}
 private fun userRows():String=runBlocking{val all=JSONObject();for(table in BackupSchema.tables.filter{it.name!="reminder_alarm"}){val rows=JSONArray();db.openHelper.readableDatabase.query(table.selectSql).use{c->while(c.moveToNext()){val row=JSONArray();for(i in 0 until c.columnCount)row.put(if(c.isNull(i))JSONObject.NULL else c.getString(i));rows.put(row)}};all.put(table.name,rows)};all.toString()}
 private fun record(actual:JSONObject){File(out,"observation.json").writeText(actual.put("case",name.methodName).put("schedulerCalls",calls.get()).put("queueCalls",queues.get()).toString(),Charsets.UTF_8)}
 @After fun close(){release.countDown();if(::model.isInitialized){val state=model.state.value;File(out,"ui-state.json").writeText(JSONObject().put("outcome",state.syncOutcome?.status?.name?:JSONObject.NULL).put("completed",state.syncOutcome?.completed?:false).put("restorePending",state.restoreSyncPending).put("requiresRecovery",state.syncRecoveryRequired).put("message",state.message?:JSONObject.NULL).toString(),Charsets.UTF_8);File(out,"semantics.txt").writeText(compose.onRoot(useUnmergedTree=true).printToString(),Charsets.UTF_8)};compose.runOnUiThread{store.clear()};runBlocking{manager.discardPreview()};try{db.close()}catch(_:BackupFailure){}}

 @Test fun pendingMarkerWithUnknownWalBlocksBeforeAnyContinuation(){
  val source=app.getDatabasePath("round3-source.db");db.close();val writer=SQLiteDatabase.openDatabase(source.path,null,SQLiteDatabase.OPEN_READWRITE);writer.enableWriteAheadLogging();writer.rawQuery("PRAGMA wal_autocheckpoint=0",null).use{while(it.moveToNext()){}}
  writer.execSQL("INSERT INTO tasks(id,title,note,startDate,sortOrder,createdAt,updatedAt,priority,stateRevision) VALUES('wal','synthetic WAL task','fixture',0,0,1,1,0,0)")
  val targetName="dailyflow-restored-${UUID.randomUUID().toString().replace("-","")}.db";val target=app.getDatabasePath(targetName);Round2AuditSupport.copyGroup(source,File(out,"capture"));for(f in Round2AuditSupport.files(source))f.copyTo(File(target.path+f.name.removePrefix(source.name)));writer.close()
  val control=Round2AuditSupport.copyGroup(target,File(out,"control"));val native=SQLiteDatabase.openDatabase(control.path,null,SQLiteDatabase.OPEN_READWRITE)
  val count=native.rawQuery("SELECT count(*) FROM tasks",null).use{it.moveToFirst();it.getInt(0)};val marker=native.rawQuery("SELECT state FROM reminder_alarm WHERE slot=0",null).use{it.moveToFirst();it.getString(0)};native.close();assertEquals(2,count);assertEquals("RESTORE_PENDING",marker)
  RandomAccessFile(File(target.path+"-wal"),"rw").use{it.seek(24);val b=it.readByte();it.seek(24);it.writeByte(b.toInt() xor 1)}
  val before=Round2AuditSupport.hashes(target);Round2AuditSupport.copyGroup(target,File(out,"raw-before"));db=DailyFlowDatabase.open(app,targetName);wire();calls.set(0);queues.set(0);render();await{model.state.value.syncRecoveryRequired};compose.onNodeWithTag("backupSyncRetry").assertIsNotEnabled();compose.runOnUiThread{repeat(5){model.retrySync()}};runBlocking{assertFalse(manager.retrySynchronizationResult().completed)}
  val after=Round2AuditSupport.hashes(target);record(JSONObject().put("purpose","Combined committed pending marker and damaged WAL through production open/VM/UI").put("controlTasks",count).put("controlMarker",marker).put("before",JSONObject(before)).put("after",JSONObject(after)).put("blocked",DatabaseOpenSafety.blocked(app,targetName)));assertEquals(before,after);assertEquals(0,calls.get());assertEquals(0,queues.get());assertTrue(DatabaseOpenSafety.blocked(app,targetName))
 }
 @Test fun committedRestoreThenSchedulerErrorIsVisibleWithoutReplacingData(){val before=userRows();val saved=snapshots();failSchedule=true;runBlocking{RestoreSynchronizer.acknowledgeWidgets(syncDir,jobs.single(),true)};render();ready();click();await{!model.state.value.busy&&model.state.value.syncOutcome?.status==ReminderSyncStatus.FAILED};val alarm=runBlocking{db.reminderDao().alarm()!!.state};record(JSONObject().put("purpose","RESTORE_PENDING continuation completes marker but subsequent scheduler fails").put("alarm",alarm).put("dataUnchanged",before==userRows()).put("snapshotsUnchanged",saved==snapshots()));assertEquals("ERROR",alarm);assertFalse(model.state.value.syncOutcome!!.completed);assertFalse(model.state.value.restoreSyncPending);assertEquals(before,userRows());assertEquals(saved,snapshots());compose.onNodeWithText("系统调度失败，请重试").assertExists();compose.onNodeWithTag("backupSyncRetry").assertIsEnabled()}
 @Test fun pendingRapidClicksRunOneContinuationAndPreserveCommittedState(){val before=userRows();val saved=snapshots();val initial=queues.get();render();ready();gate=true;compose.runOnUiThread{repeat(20){model.retrySync()}};await{entered.count==0L};assertTrue(model.state.value.busy);compose.onNodeWithTag("backupSyncRetry").assertIsNotEnabled();release.countDown();ready();record(JSONObject().put("purpose","RESTORE_PENDING plus repeated user actions").put("newQueueCalls",queues.get()-initial).put("dataUnchanged",before==userRows()).put("snapshotsUnchanged",saved==snapshots()));assertEquals(1,queues.get()-initial);assertEquals(1,jobs.size);assertEquals("RESTORE_PENDING",runBlocking{db.reminderDao().alarm()!!.state});assertFalse(model.state.value.syncOutcome!!.completed);assertEquals(before,userRows());assertEquals(saved,snapshots())}
 @Test fun pendingRetryExceptionKeepsFailureAndRecoveryEvidence(){val before=userRows();val saved=snapshots();val marker=runBlocking{db.reminderDao().alarm()!!};val journal=File(syncDir,"sync-${marker.token.substringBefore('.')}.json");val sha=BackupFormat.sha(journal);failQueue=true;render();ready();click();await{!model.state.value.busy&&model.state.value.syncOutcome?.status==ReminderSyncStatus.FAILED};record(JSONObject().put("purpose","RESTORE_PENDING plus real production retry side-effect exception").put("dataUnchanged",before==userRows()).put("snapshotsUnchanged",saved==snapshots()).put("journalUnchanged",sha==BackupFormat.sha(journal)));assertEquals("RESTORE_PENDING",runBlocking{db.reminderDao().alarm()!!.state});assertTrue(model.state.value.restoreSyncPending);assertFalse(model.state.value.syncOutcome!!.completed);assertEquals(before,userRows());assertEquals(saved,snapshots());assertEquals(sha,BackupFormat.sha(journal));compose.onNodeWithTag("backupSyncRetry").assertIsEnabled()}
 @Test fun journalChangingAfterPageReadIsRejectedAtTheActualRetryEntry(){val before=userRows();val saved=snapshots();render();ready();val marker=runBlocking{db.reminderDao().alarm()!!};val journal=File(syncDir,"sync-${marker.token.substringBefore('.')}.json");journal.copyTo(File(out,"journal-before.json"));journal.appendText("synthetic tamper");val tampered=BackupFormat.sha(journal);val previous=queues.get();click();await{!model.state.value.busy&&model.state.value.syncRecoveryRequired};record(JSONObject().put("purpose","TOCTOU between page observation and retry").put("newQueueCalls",queues.get()-previous).put("dataUnchanged",before==userRows()).put("snapshotsUnchanged",saved==snapshots()).put("tamperedJournalPreserved",tampered==BackupFormat.sha(journal)));assertFalse(model.state.value.syncOutcome!!.completed);assertEquals(previous,queues.get());assertEquals(before,userRows());assertEquals(saved,snapshots());assertEquals(tampered,BackupFormat.sha(journal));compose.onNodeWithTag("backupSyncRetry").assertIsNotEnabled()}
}
