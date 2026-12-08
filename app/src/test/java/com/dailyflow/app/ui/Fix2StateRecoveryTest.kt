package com.dailyflow.app.ui

import androidx.activity.compose.setContent
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.dailyflow.app.*
import com.dailyflow.app.backup.*
import com.dailyflow.app.data.*
import com.dailyflow.app.reminders.*
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.time.*
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.json.JSONObject
import org.json.JSONArray
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28],qualifiers="w411dp-h891dp")
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class Fix2StateRecoveryTest {
 @get:Rule(order=0) val resources=ActivityDatabaseCleanup()
 @get:Rule(order=1) val compose=createAndroidComposeRule<MainActivity>()
 @get:Rule val testName=org.junit.rules.TestName()
 private val app get()=compose.activity.application as DailyFlowApplication
 private val fixture get()=isolatedMergeContext(app,"fix2-state")
 private var faultSeen=false
 private lateinit var db:DailyFlowDatabase;private lateinit var manager:BackupManager;private lateinit var engine:ReminderEngine;private lateinit var sync:RestoreSynchronizer;private lateinit var model:BackupViewModel
 private val store=ViewModelStore();private val visible=mutableStateOf(true)
 @Volatile private var failSchedule=false
 @Volatile private var queued=false
 @Volatile private var failAt:String?=null
 @Volatile private var gate=false
 private val entered=CountDownLatch(1);private val release=CountDownLatch(1)
 private val calls=AtomicInteger();private val active=AtomicInteger();private val maximum=AtomicInteger()
 private val jobs=java.util.Collections.synchronizedSet(mutableSetOf<String>())
 private val work=CoroutineScope(SupervisorJob()+Dispatchers.IO)
 private val day=LocalDate.of(2030,1,1);private val clock=Clock.fixed(Instant.parse("2030-01-01T07:00:00Z"),ZoneOffset.UTC)
 private val syncDir get()=File(fixture.filesDir,"fix2-sync")
 private fun wire(){
  val scheduler=object:ReminderScheduler {
   override fun cancel(alarm:ReminderAlarmEntity){}
   override fun schedule(alarm:ReminderAlarmEntity,atMillis:Long):String {
    calls.incrementAndGet();val n=active.incrementAndGet();maximum.updateAndGet{maxOf(it,n)}
    try{if(gate){entered.countDown();check(release.await(15,TimeUnit.SECONDS))};if(failSchedule)throw IOException("synthetic private task text must never be displayed");return "EXACT"}finally{active.decrementAndGet()}
   }
  }
  val notifier=RecordingNotifier();sync=RestoreSynchronizer(db,syncDir,scheduler,notifier,{},clock,queueWidgets={jobs.add(it)},widgetsNeeded={queued})
  engine=ReminderEngine(db,scheduler,notifier,clock,{ZoneOffset.UTC},recoverRestore=sync::ready)
  manager=BackupManager(fixture,{db},{engine},{sync},clock=clock,availableBytes={Long.MAX_VALUE},fault={if(it==failAt){faultSeen=true;throw IOException("synthetic private restore failure")}})
 }
 @Before fun setup(){compose.runOnUiThread{resources.track(compose.activity)};runBlocking{
  // Let MainActivity finish opening the default database before starting this fixture.
  app.database.taskDao().taskCount()
  db=DailyFlowDatabase.open(fixture);db.taskDao().insertTask(TaskEntity("a","synthetic original task","sensitive fixture note",day,createdAt=1,updatedAt=1));db.reminderDao().saveRule(ReminderRuleEntity("a",true,600,0));wire();engine.reconcile();calls.set(0)
 }}
 private fun render(){compose.runOnUiThread{
  model=ViewModelProvider(store,BackupViewModel.Factory(manager))[BackupViewModel::class.java]
  compose.activity.setContent{if(visible.value){val state by model.state.collectAsState();FlowTheme{BackupPanel(state,model,{})}}else Text("页面已离开")}
 }}
 private fun await(condition:()->Boolean){compose.waitUntil(15000){org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();condition()};compose.waitForIdle()}
 private fun ready(){await{!model.state.value.busy&&model.state.value.syncOutcome!=null}}
 private fun status(status:ReminderSyncStatus){await{!model.state.value.busy&&model.state.value.syncOutcome?.status==status}}
 private fun click(){compose.onNodeWithTag("backupSyncRetry").performScrollTo().performClick()}
 private fun error(){failSchedule=true;runBlocking{engine.reconcile();assertEquals("ERROR",db.reminderDao().alarm()!!.state)}}
 private fun backup():android.net.Uri {val uri=android.net.Uri.fromFile(File(app.cacheDir,"fix2-${UUID.randomUUID()}.dfbackup"));runBlocking{manager.export(uri)};return uri}
 private fun pending(){queued=true;val uri=backup();runBlocking{val p=manager.preview(uri);db.reminderDao().saveAlarm(sync.create(true));assertFalse(manager.retrySynchronizationResult().completed);manager.discardPreview();assertEquals("RESTORE_PENDING",db.reminderDao().alarm()!!.state)};assertEquals(1,jobs.size)}
 private fun snapshots()=manager.recentSnapshots().associate{it.name to BackupFormat.sha(it)}
 private fun rows():String=runBlocking{val all=JSONObject();for(table in BackupSchema.tables.filter{it.name!="reminder_alarm"}){val rows=JSONArray();db.openHelper.readableDatabase.query(table.selectSql).use{c->while(c.moveToNext()){val row=JSONArray();for(i in 0 until c.columnCount)row.put(if(c.isNull(i))JSONObject.NULL else c.getString(i));rows.put(row)}};all.put(table.name,rows)};all.toString()}
 private fun record(){
  val root=File(System.getProperty("user.dir"),"build/fix2-state-evidence/${testName.methodName}").apply{mkdirs()}
  val s=if(::model.isInitialized)model.state.value else null
  File(root,"state.json").writeText(JSONObject().put("test",testName.methodName).put("uiStatus",s?.syncOutcome?.status?.name?:JSONObject.NULL).put("busy",s?.busy?:false).put("restorePending",s?.restoreSyncPending?:false).put("recoveryRequired",s?.syncRecoveryRequired?:false).put("error",s?.error?:JSONObject.NULL).put("message",s?.message?:JSONObject.NULL).put("schedulerCalls",calls.get()).put("maximumConcurrentScheduler",maximum.get()).put("widgetTokens",jobs.size).toString(),Charsets.UTF_8)
  File(root,"semantics.txt").writeText(compose.onRoot(useUnmergedTree=true).printToString(),Charsets.UTF_8)
 }
 @After fun close(){
  release.countDown();record()
  val modelJob=if(::model.isInitialized) model.viewModelScope.coroutineContext[Job] else null
  compose.runOnUiThread{store.clear()};work.cancel()
  compose.waitUntil(10_000){
   org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
   modelJob?.isCompleted!=false && work.coroutineContext[Job]?.isCompleted!=false
  }
  runBlocking{manager.discardPreview()}
  try{db.close()}catch(_:BackupFailure){/* Known blocked synthetic connection is retained until this test JVM exits. */}
 }

 @Test fun firstErrorPageReadsDurableFailureWithoutScheduling(){error();val before=calls.get();render();status(ReminderSyncStatus.FAILED);assertEquals(before,calls.get());compose.onNodeWithText("系统调度失败，请重试").assertExists();compose.onNodeWithTag("backupSyncRetry").assertIsEnabled()}
 @Test fun firstPendingPageExplainsCommittedDataWithoutReplayingRestore(){pending();val before=rows();val saved=snapshots();val scheduled=calls.get();render();status(ReminderSyncStatus.QUEUED);assertTrue(model.state.value.restoreSyncPending);assertEquals(before,rows());assertEquals(saved,snapshots());assertEquals(scheduled,calls.get());compose.onNodeWithText("继续系统同步").assertExists()}
 @Test fun backgroundErrorToAcceptedUpdatesPageWithoutAnotherClick(){error();render();status(ReminderSyncStatus.FAILED);failSchedule=false;runBlocking{engine.reconcile()};status(ReminderSyncStatus.ACCEPTED);compose.onNodeWithTag("backupSyncRetry").assertDoesNotExist();compose.onNodeWithText("系统已接受调度请求；不代表通知已送达").assertExists()}
 @Test fun completedWidgetWorkRefreshesPendingPageFromDurableAcknowledgement(){pending();render();status(ReminderSyncStatus.QUEUED);runBlocking{RestoreSynchronizer.acknowledgeWidgets(syncDir,jobs.single(),true);engine.reconcile()};status(ReminderSyncStatus.ACCEPTED);assertFalse(model.state.value.restoreSyncPending);assertNotEquals("RESTORE_PENDING",runBlocking{db.reminderDao().alarm()!!.state})}
 @Test fun leavingAndReturningToPageKeepsPersistentError(){error();render();status(ReminderSyncStatus.FAILED);compose.runOnUiThread{visible.value=false};compose.onNodeWithText("页面已离开").assertExists();compose.runOnUiThread{visible.value=true};status(ReminderSyncStatus.FAILED);compose.onNodeWithTag("backupSyncRetry").assertIsEnabled();assertEquals("ERROR",runBlocking{db.reminderDao().alarm()!!.state})}
 @Test fun recreatedViewModelLoadsTheSameErrorFromRoom(){error();render();status(ReminderSyncStatus.FAILED);val old=model;compose.runOnUiThread{store.clear()};render();status(ReminderSyncStatus.FAILED);assertNotSame(old,model);compose.onNodeWithTag("backupSyncRetry").assertIsEnabled()}
 @Test fun databaseReopenAndNewViewModelKeepPendingWork(){pending();val saved=snapshots();render();status(ReminderSyncStatus.QUEUED);compose.runOnUiThread{store.clear()};runBlocking{manager.discardPreview()};db.close();db=DailyFlowDatabase.open(fixture);wire();render();status(ReminderSyncStatus.QUEUED);assertEquals(saved,snapshots());assertTrue(model.state.value.restoreSyncPending)}
 @Test fun retrySucceedsOnlyAfterDurableExactState(){error();render();status(ReminderSyncStatus.FAILED);failSchedule=false;click();status(ReminderSyncStatus.ACCEPTED);assertEquals("EXACT",runBlocking{db.reminderDao().alarm()!!.state});compose.onNodeWithTag("backupSyncRetry").assertDoesNotExist()}
 @Test fun failedRetryKeepsFailureAndDoesNotLeakExceptionText(){error();render();status(ReminderSyncStatus.FAILED);val before=calls.get();click();await{!model.state.value.busy&&calls.get()>before};assertFalse(model.state.value.syncOutcome!!.completed);assertEquals("ERROR",runBlocking{db.reminderDao().alarm()!!.state});compose.onNodeWithText("系统调度失败，请重试").assertExists();compose.onNodeWithText("synthetic private task text must never be displayed").assertDoesNotExist();compose.onNodeWithText("sensitive fixture note").assertDoesNotExist()}
 @Test fun restoreFailureRollsBackDataAndShowsOperationError(){val uri=backup();runBlocking{db.openHelper.writableDatabase.execSQL("UPDATE tasks SET title='current data'")};render();ready();compose.runOnUiThread{model.preview(uri)};await{!model.state.value.busy&&model.state.value.preview!=null};val before=rows();failAt="before-commit";compose.runOnUiThread{model.restore(true)};await{!model.state.value.busy&&model.state.value.error!=null};assertTrue(faultSeen);assertEquals(before,rows());assertNull(model.state.value.result);assertFalse(model.state.value.rescueRequested);compose.onNodeWithText("数据库已恢复，恢复前快照已验证保留。").assertDoesNotExist()}
 @Test fun unverifiedWalDisablesRetryAndPreservesAllOriginalBytes(){
  db.close();val name="dailyflow-restored-${UUID.randomUUID().toString().replace("-","")}.db";val main=fixture.getDatabasePath(name);runBlocking{Round2AuditSupport.seedWal(fixture,main)}
  RandomAccessFile(File(main.path+"-wal"),"rw").use{it.seek(24);val value=it.readByte();it.seek(24);it.writeByte(value.toInt() xor 1)}
  val before=Round2AuditSupport.hashes(main);val kept=File(System.getProperty("user.dir"),"build/fix2-state-evidence/${testName.methodName}/raw-before");Round2AuditSupport.copyGroup(main,kept)
  db=DailyFlowDatabase.open(fixture,name);wire();calls.set(0);render();await{model.state.value.syncRecoveryRequired};compose.onNodeWithTag("backupSyncRetry").assertIsNotEnabled();compose.runOnUiThread{repeat(5){model.retrySync()}};runBlocking{assertFalse(manager.retrySynchronizationResult().completed)};assertEquals(0,calls.get());assertEquals(before,Round2AuditSupport.hashes(main));assertTrue(DatabaseOpenSafety.blocked(fixture,name));assertTrue(File(fixture.filesDir,"data-rescue").listFiles()!!.any{it.name.startsWith("preflight-")})
 }
 @Test fun rapidClicksStartOneRetryAndKeepTheButtonDisabledWhileBusy(){error();render();status(ReminderSyncStatus.FAILED);failSchedule=false;gate=true;val before=calls.get();compose.runOnUiThread{repeat(20){model.retrySync()}};await{entered.count==0L};assertTrue(model.state.value.busy);compose.onNodeWithTag("backupSyncRetry").assertIsNotEnabled();release.countDown();status(ReminderSyncStatus.ACCEPTED);assertEquals(1,calls.get()-before);assertEquals(1,maximum.get())}
 @Test fun retryRacingWithTaskDeletionCannotPublishAnOldSuccess(){
  error();render();status(ReminderSyncStatus.FAILED);failSchedule=false;gate=true;compose.runOnUiThread{model.retrySync()};await{entered.count==0L}
  val deletion=work.async{engine.mutate{db.taskDao().deleteTask("a")}};release.countDown();runBlocking{withTimeout(15000){deletion.await()}};status(ReminderSyncStatus.NOT_NEEDED);assertEquals(0,runBlocking{db.taskDao().taskCount()});assertNull(runBlocking{db.reminderDao().alarm()});compose.onNodeWithText("无需同步提醒").assertExists();assertEquals(1,maximum.get())
 }
 @Test fun retryFinishesWhilePanelIsNotVisibleAndReturnReadsTheResult(){error();render();status(ReminderSyncStatus.FAILED);failSchedule=false;gate=true;compose.runOnUiThread{model.retrySync()};await{entered.count==0L};compose.runOnUiThread{visible.value=false};release.countDown();status(ReminderSyncStatus.ACCEPTED);compose.onNodeWithText("页面已离开").assertExists();compose.runOnUiThread{visible.value=true};compose.onNodeWithText("系统已接受调度请求；不代表通知已送达").assertExists()}
 @Test fun queuedRetryRemainsPendingUntilWorkerActuallyConfirms(){pending();render();status(ReminderSyncStatus.QUEUED);val token=jobs.single();click();ready();assertFalse(model.state.value.syncOutcome!!.completed);assertTrue(model.state.value.restoreSyncPending);assertEquals(token,jobs.single());compose.onNodeWithText("系统同步完成").assertDoesNotExist();compose.onNodeWithTag("backupSyncRetry").assertIsEnabled()}
 @Test fun continuingSyncNeverReplacesCommittedEditsOrExistingSnapshots(){pending();runBlocking{db.openHelper.writableDatabase.execSQL("UPDATE tasks SET title='edited after committed restore'")};val before=rows();val saved=snapshots();render();status(ReminderSyncStatus.QUEUED);runBlocking{RestoreSynchronizer.acknowledgeWidgets(syncDir,jobs.single(),true)};click();status(ReminderSyncStatus.ACCEPTED);compose.runOnUiThread{repeat(5){model.retrySync()}};ready();assertEquals(before,rows());assertEquals(saved,snapshots());assertEquals("edited after committed restore",runBlocking{db.taskDao().task("a")!!.title});assertEquals(1,jobs.size)}
 @Test fun missingSynchronizationJournalKeepsCommittedDataAndReportsFailure(){pending();val token=jobs.single();File(syncDir,"sync-${token.substringBefore('.')}.json").delete();val before=rows();val saved=snapshots();render();await{model.state.value.syncRecoveryRequired};assertFalse(model.state.value.syncOutcome!!.completed);assertEquals(ReminderSyncStatus.FAILED,model.state.value.syncOutcome!!.status);compose.onNodeWithTag("backupSyncRetry").assertIsNotEnabled();runBlocking{assertFalse(manager.retrySynchronizationResult().completed)};assertEquals("RESTORE_PENDING",runBlocking{db.reminderDao().alarm()!!.state});assertEquals(before,rows());assertEquals(saved,snapshots());assertTrue(model.state.value.restoreSyncPending)}
 @Test fun workerFailureWithSameAlarmTokenUpdatesPendingState(){pending();render();status(ReminderSyncStatus.QUEUED);runBlocking{RestoreSynchronizer.acknowledgeWidgets(syncDir,jobs.single(),false);val alarm=db.reminderDao().alarm()!!;db.reminderDao().saveAlarm(alarm.copy(detail="桌面刷新失败，等待重试"))};status(ReminderSyncStatus.FAILED);assertTrue(model.state.value.restoreSyncPending);assertFalse(model.state.value.syncOutcome!!.completed);compose.onNodeWithText("继续系统同步").assertExists()}
 @Test fun failedPreRestoreSnapshotPreservesThreeExistingSnapshots(){val uri=backup();runBlocking{repeat(3){index->val file=File(manager.directory,"DailyFlow-pre-restore-${index+1}-${UUID.randomUUID().toString().replace("-","")}.dfbackup");manager.export(android.net.Uri.fromFile(file))};manager.discardPreview()};val before=snapshots();assertEquals(3,before.size);render();ready();compose.runOnUiThread{model.preview(uri)};await{!model.state.value.busy&&model.state.value.preview!=null};failAt="snapshot-start";compose.runOnUiThread{model.restore(true)};await{!model.state.value.busy&&model.state.value.error!=null};assertTrue(faultSeen);assertEquals(before,snapshots());assertNull(model.state.value.result)}
 @Test fun normalEmptyReminderStateIsReadableAndHasNoRetryAction(){runBlocking{engine.mutate{db.taskDao().deleteTask("a")}};render();status(ReminderSyncStatus.NOT_NEEDED);compose.onNodeWithText("无需同步提醒").assertExists();compose.onNodeWithTag("backupSyncRetry").assertDoesNotExist()}
 @Test fun unknownPersistedStateIsNotACompletionOrSensitiveLog(){runBlocking{val alarm=db.reminderDao().alarm()!!;db.reminderDao().saveAlarm(alarm.copy(state="FUTURE_UNKNOWN",detail="private task detail must not leak"))};render();status(ReminderSyncStatus.FAILED);compose.onNodeWithText("调度状态无法确认").assertExists();compose.onNodeWithText("private task detail must not leak").assertDoesNotExist();compose.onNodeWithTag("backupSyncRetry").assertIsEnabled()}
 @Test fun notificationPermissionFailureHasAnActionableReason(){runBlocking{val alarm=db.reminderDao().alarm()!!;db.reminderDao().saveAlarm(alarm.copy(state="NOTIFICATIONS_BLOCKED"))};render();status(ReminderSyncStatus.FAILED);compose.onNodeWithText("通知或渠道未授权，调度未完成").assertExists();compose.onNodeWithTag("backupSyncRetry").assertIsEnabled();assertFalse(model.state.value.syncOutcome!!.completed)}
 @Test fun pendingStateDisablesAnotherFullRestoreEvenAfterValidPreview(){val uri=backup();pending();render();status(ReminderSyncStatus.QUEUED);compose.runOnUiThread{model.preview(uri)};await{!model.state.value.busy&&model.state.value.preview!=null};compose.onNodeWithTag("backupMerge").assertIsNotEnabled();compose.onNodeWithTag("backupRestore").assertIsNotEnabled();compose.onNodeWithTag("backupExport").assertIsNotEnabled();compose.onNodeWithTag("backupSyncRetry").assertIsEnabled()}
 @Test fun invalidJournalOffersConfirmedSealedRescueInsteadOfNormalReplacement(){val uri=backup();pending();File(syncDir,"sync-${jobs.single().substringBefore('.')}.json").delete();val before=rows();render();await{model.state.value.syncRecoveryRequired};compose.runOnUiThread{model.preview(uri)};await{!model.state.value.busy&&model.state.value.preview!=null};compose.onNodeWithTag("backupMerge").assertIsNotEnabled();compose.onNodeWithTag("backupRestore").performScrollTo().performClick();compose.onNodeWithTag("backupRestoreNext").performClick();compose.onNodeWithText("保存救援计划").assertExists();compose.onNodeWithText("确认完整恢复").assertDoesNotExist();compose.onNodeWithText("取消").performClick();assertEquals(before,rows());assertFalse(ActiveDatabase.rescuePending(app))}
 @Test fun preparedRestoreUiWaitsForColdActivationInsteadOfClaimingSuccess(){
  val uri=backup();render();ready();compose.runOnUiThread{model.preview(uri)}
  await{!model.state.value.busy&&model.state.value.preview!=null}
  compose.runOnUiThread{model.restore(true)};await{!model.state.value.busy&&model.state.value.result!=null}
  assertTrue(model.state.value.result!!.activationPending);assertTrue(model.state.value.rescueRequested)
  assertFalse(model.state.value.syncOutcome!!.completed);assertEquals(ReminderSyncStatus.QUEUED,model.state.value.syncOutcome!!.status)
  assertTrue(ActiveDatabase.rescuePending(fixture));compose.onNodeWithTag("backupRescueRestart").assertExists()
  compose.onNodeWithTag("backupExport").assertIsNotEnabled()
 }
 @Test fun reconstructedViewModelFindsDurableActivationPlanAndRestartEntry(){
  val uri=backup();runBlocking{val preview=manager.preview(uri);assertTrue(manager.restore(preview.token,true).activationPending)}
  render();ready();assertTrue(model.state.value.rescueRequested);assertFalse(model.state.value.syncOutcome!!.completed)
  compose.runOnUiThread{store.clear()};render();ready()
  assertTrue(model.state.value.rescueRequested);assertNull(model.state.value.result)
  compose.onNodeWithTag("backupRescueRestart").assertExists();compose.onNodeWithTag("backupExport").assertIsNotEnabled()
 }

}
