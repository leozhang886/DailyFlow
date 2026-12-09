package com.dailyflow.app.ui

import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.room.Room
import com.dailyflow.app.*
import com.dailyflow.app.backup.*
import com.dailyflow.app.data.*
import com.dailyflow.app.reminders.*
import java.io.File
import java.io.IOException
import java.time.*
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28],qualifiers="w411dp-h891dp")
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class SyncResultUiTest {
    @get:Rule val compose=createAndroidComposeRule<MainActivity>()
    private val app get()=compose.activity.application as DailyFlowApplication
    private lateinit var db:DailyFlowDatabase;private lateinit var manager:BackupManager;private lateinit var model:BackupViewModel
    private lateinit var coordinator:ReminderEngine;private lateinit var restoreSync:RestoreSynchronizer
    private var fail=false;private var queued=false;private val jobs=mutableSetOf<String>()
    private val day=LocalDate.of(2030,1,1);private val clock=Clock.fixed(Instant.parse("2030-01-01T07:00:00Z"),ZoneOffset.UTC)
    @Before fun setup()=runBlocking {
        // Let MainActivity finish opening the default database before starting this fixture.
        app.database.taskDao().taskCount()
        db=Room.inMemoryDatabaseBuilder(app,DailyFlowDatabase::class.java).build()
        db.taskDao().insertTask(TaskEntity("a","a","fixture",day,createdAt=1,updatedAt=1));db.reminderDao().saveRule(ReminderRuleEntity("a",true,600,0))
        val scheduler=object:ReminderScheduler{override fun cancel(alarm:ReminderAlarmEntity){};override fun schedule(alarm:ReminderAlarmEntity,atMillis:Long):String{if(fail)throw IOException("synthetic");return "EXACT"}}
        val notifier=RecordingNotifier();val sync=RestoreSynchronizer(db,File(app.filesDir,"ui-sync"),scheduler,notifier,{},clock,queueWidgets={jobs.add(it)},widgetsNeeded={queued})
        val engine=ReminderEngine(db,scheduler,notifier,clock,{ZoneOffset.UTC},recoverRestore=sync::ready);engine.reconcile()
        coordinator=engine;restoreSync=sync
        manager=BackupManager(app,{db},{engine},{sync},clock=clock,availableBytes={Long.MAX_VALUE});model=BackupViewModel(manager)
        compose.runOnUiThread{compose.activity.setContent{val state by model.state.collectAsState();FlowTheme{BackupPanel(state,model,{})}}}
    }
    @After fun close(){runBlocking{manager.discardPreview()};db.close()}
    private fun finished(){
        try{compose.waitUntil(15000){org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();!model.state.value.busy&&(model.state.value.syncOutcome!=null||model.state.value.error!=null||model.state.value.message!=null)}}
        catch(e:Exception){throw AssertionError("Actual UI state: ${model.state.value}",e)}
        assertNotNull("Actual UI state: ${model.state.value}",model.state.value.syncOutcome)
    }
    private fun retry(){compose.runOnUiThread{model.retrySync()};finished()}
    @Test fun persistentErrorIsShownAsFailureAndRetryUpdatesActualState(){
        fail=true;retry();compose.onNodeWithText("系统调度失败，请重试").assertExists();compose.onNodeWithText("系统同步完成").assertDoesNotExist();compose.onNodeWithTag("backupSyncOutcome").assertTextContains("失败 1",substring=true)
        assertEquals("ERROR",runBlocking{db.reminderDao().alarm()!!.state})
        fail=false;compose.onNodeWithTag("backupSyncRetry").performScrollTo().performClick();finished();assertTrue(model.state.value.syncOutcome!!.completed)
        compose.onNodeWithText("系统已接受调度请求；不代表通知已送达").assertExists();assertEquals("EXACT",runBlocking{db.reminderDao().alarm()!!.state})
    }
    @Test fun queuedWorkIsNeverDisplayedAsComplete(){
        val uri=android.net.Uri.fromFile(File(app.cacheDir,"ui.dfbackup"));runBlocking{manager.export(uri);val p=manager.preview(uri);queued=true;db.reminderDao().saveAlarm(restoreSync.create(true));assertFalse(manager.retrySynchronizationResult().completed)}
        retry();compose.onNodeWithText("桌面刷新已排队，等待系统执行").assertExists();compose.onNodeWithText("系统同步完成").assertDoesNotExist();compose.onNodeWithTag("backupSyncOutcome").assertTextContains("待处理 1",substring=true)
        assertEquals("RESTORE_PENDING",runBlocking{db.reminderDao().alarm()!!.state});assertEquals(1,jobs.size)
        runBlocking{RestoreSynchronizer.acknowledgeWidgets(File(app.filesDir,"ui-sync"),jobs.single(),true);coordinator.reconcile()}
        compose.waitUntil(15000){org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();model.state.value.syncOutcome?.completed==true}
        compose.onNodeWithText("系统已接受调度请求；不代表通知已送达").assertExists()
    }
    @Test fun repeatedClicksCannotCreateConcurrentRetryOperations(){
        fail=true;compose.runOnUiThread{repeat(10){model.retrySync()}};finished()
        assertFalse(model.state.value.syncOutcome!!.completed);assertEquals(1,runBlocking{db.taskDao().taskCount()});compose.onNodeWithText("系统同步完成").assertDoesNotExist()
    }
}
