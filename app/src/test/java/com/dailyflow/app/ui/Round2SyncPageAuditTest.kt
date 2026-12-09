package com.dailyflow.app.ui

import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelProvider
import com.dailyflow.app.*
import com.dailyflow.app.backup.*
import com.dailyflow.app.data.*
import com.dailyflow.app.reminders.*
import java.io.File
import java.io.IOException
import java.time.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28],qualifiers="w411dp-h891dp")
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class Round2SyncPageAuditTest {
 @get:Rule val compose=createAndroidComposeRule<MainActivity>()
 private val app get()=compose.activity.application as DailyFlowApplication
 private lateinit var db:DailyFlowDatabase;private lateinit var manager:BackupManager;private lateinit var engine:ReminderEngine;private lateinit var sync:RestoreSynchronizer;private lateinit var model:BackupViewModel
 private val store=ViewModelStore();private var fail=false;private var queued=false;private val jobs=mutableSetOf<String>()
 private val clock=Clock.fixed(Instant.parse("2030-01-01T07:00:00Z"),ZoneOffset.UTC)
 private fun wire(){
  val scheduler=object:ReminderScheduler{override fun cancel(alarm:ReminderAlarmEntity){};override fun schedule(alarm:ReminderAlarmEntity,atMillis:Long):String{if(fail)throw IOException("independent scheduler failure");return "EXACT"}}
  val notifier=RecordingNotifier();sync=RestoreSynchronizer(db,File(app.filesDir,"round2-page-sync"),scheduler,notifier,{},clock,queueWidgets={jobs.add(it)},widgetsNeeded={queued})
  engine=ReminderEngine(db,scheduler,notifier,clock,{ZoneOffset.UTC},recoverRestore=sync::ready)
  manager=BackupManager(app,{db},{engine},{sync},clock=clock,availableBytes={Long.MAX_VALUE})
 }
 @Before fun setUp(){runBlocking{
  db=DailyFlowDatabase.open(app,"round2-page.db");db.taskDao().insertTask(TaskEntity("a","synthetic page task","",LocalDate.of(2030,1,1),createdAt=1,updatedAt=1));db.reminderDao().saveRule(ReminderRuleEntity("a",true,600,0));wire();engine.reconcile()
 }}
 private fun render(){
  compose.runOnUiThread{model=ViewModelProvider(store,BackupViewModel.Factory(manager))[BackupViewModel::class.java];compose.activity.setContent{val state by model.state.collectAsState();FlowTheme{BackupPanel(state,model,{})}}}
 }
 private fun settle(){
  val end=System.nanoTime()+2_000_000_000L
  while(System.nanoTime()<end){org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();Thread.sleep(10)}
  compose.waitForIdle()
 }
 private fun record(id:String,expected:String){
  val actual=JSONObject().put("durableAlarm",runBlocking{db.reminderDao().alarm()?.state}?:JSONObject.NULL).put("uiOutcome",model.state.value.syncOutcome?.status?.name?:JSONObject.NULL).put("uiMessage",model.state.value.message?:JSONObject.NULL).put("uiError",model.state.value.error?:JSONObject.NULL).put("uiBusy",model.state.value.busy)
  Round2AuditSupport.record(id,"Fresh page and live synchronization state must agree with persistent Room state","Real file-backed Room, production BackupViewModel and BackupPanel",expected,actual)
  File(Round2AuditSupport.root(id),"semantics.txt").writeText(compose.onRoot(useUnmergedTree=true).printToString(),Charsets.UTF_8)
 }
 @After fun tearDown(){compose.runOnUiThread{store.clear()};runBlocking{manager.discardPreview()};db.close()}
 @Test fun freshPageAfterReopeningErrorDatabaseMustExposeFailureAndRetry(){
  fail=true;runBlocking{engine.reconcile();assertEquals("ERROR",db.reminderDao().alarm()!!.state)};db.close();db=DailyFlowDatabase.open(app,"round2-page.db");wire();render();settle()
  record("P1-fresh-error-page","Persisted ERROR appears as failure, with a retry action, without first clicking retry")
  assertNotNull("Persisted ERROR disappeared from fresh BackupPanel; a new page must expose unresolved synchronization",model.state.value.syncOutcome)
  assertFalse(model.state.value.syncOutcome!!.completed);assertTrue(model.state.value.syncOutcome!!.failed>0);compose.onNodeWithTag("backupSyncRetry").assertExists()
 }
 @Test fun freshPageAfterReopeningQueuedRestoreMustExposePendingWork(){
  queued=true;runBlocking{val uri=android.net.Uri.fromFile(File(app.cacheDir,"round2-page.dfbackup"));manager.export(uri);val p=manager.preview(uri);db.reminderDao().saveAlarm(sync.create(true));val result=manager.retrySynchronizationResult();assertFalse(result.completed);assertEquals("RESTORE_PENDING",db.reminderDao().alarm()!!.state);assertEquals(1,jobs.size);manager.discardPreview()}
  db.close();db=DailyFlowDatabase.open(app,"round2-page.db");wire();render();settle()
  record("P1-fresh-queued-page","Persisted RESTORE_PENDING/QUEUED remains visible and retryable on a newly created page")
  assertNotNull("Pending restore synchronization disappeared after reopening Room and creating a new BackupPanel",model.state.value.syncOutcome)
  assertFalse(model.state.value.syncOutcome!!.completed);assertTrue(model.state.value.syncOutcome!!.pending>0);compose.onNodeWithTag("backupSyncRetry").assertExists()
 }
 @Test fun backgroundFailureMustReplacePreviouslyAcceptedUiState(){
  render();compose.runOnUiThread{model.retrySync()};compose.waitUntil(15000){org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();!model.state.value.busy&&model.state.value.syncOutcome!=null};assertTrue(model.state.value.syncOutcome!!.completed)
  fail=true;runBlocking{engine.reconcile()};compose.waitUntil(15000){org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();(model.state.value.syncOutcome?.failed?:0)>0}
  record("P1-background-failure-page","Background durable ERROR replaces the old accepted UI outcome without another click")
  assertEquals("ERROR",runBlocking{db.reminderDao().alarm()!!.state});assertFalse(model.state.value.syncOutcome!!.completed);compose.onNodeWithTag("backupSyncRetry").assertExists();compose.onNodeWithText("系统同步完成").assertDoesNotExist()
 }
}
