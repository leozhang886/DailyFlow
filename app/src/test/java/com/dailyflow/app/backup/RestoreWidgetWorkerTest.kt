package com.dailyflow.app.backup

import androidx.test.core.app.ApplicationProvider
import androidx.work.*
import androidx.work.impl.utils.taskexecutor.SerialExecutor
import androidx.work.impl.utils.taskexecutor.TaskExecutor
import com.dailyflow.app.DailyFlowApplication
import com.dailyflow.app.reminders.ReminderAlarmEntity
import com.dailyflow.app.widget.*
import com.google.common.util.concurrent.SettableFuture
import java.io.File
import java.util.UUID
import java.util.concurrent.Executor
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28],application=DailyFlowApplication::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class RestoreWidgetWorkerTest {
    private val app get()=ApplicationProvider.getApplicationContext<DailyFlowApplication>()
    private lateinit var marker:ReminderAlarmEntity
    @Before fun setup()=runBlocking {marker=app.reminders.restoreSync.create(true);app.database.reminderDao().saveAlarm(marker);SyncProgress.write(File(app.filesDir,"backup-sync"),marker.token,"QUEUED")}
    @After fun close(){app.database.close()}
    private fun parameters(token:String?):WorkerParameters {
        val direct=Executor{it.run()};val serial=object:SerialExecutor{override fun execute(task:Runnable)=task.run();override fun hasPendingTasks()=false}
        val tasks=object:TaskExecutor{override fun getMainThreadExecutor()=direct;override fun getSerialTaskExecutor()=serial}
        val progress=ProgressUpdater{_,_,_->SettableFuture.create<Void>().apply{set(null)}};val foreground=ForegroundUpdater{_,_,_->SettableFuture.create<Void>().apply{set(null)}}
        val data=if(token==null)Data.EMPTY else workDataOf(WidgetUpdates.RESTORE_TOKEN to token)
        return WorkerParameters(UUID.randomUUID(),data,emptyList(),WorkerParameters.RuntimeExtras(),0,0,direct,tasks,WorkerFactory.getDefaultWorkerFactory(),progress,foreground)
    }
    @Test fun realWorkerAcknowledgesItsTokenThenRunsReconciliation()=runBlocking {val result=WidgetRefreshWorker(app,parameters(marker.token)).doWork();assertEquals(ListenableWorker.Result.success().javaClass,result.javaClass);assertNull(app.database.reminderDao().alarm());assertEquals("COMPLETE",SyncProgress.read(File(app.filesDir,"backup-sync"),marker.token))}
    @Test fun malformedWorkerTokenCannotAcknowledgeCurrentRecovery()=runBlocking {val result=WidgetRefreshWorker(app,parameters("../invalid")).doWork();assertEquals(ListenableWorker.Result.retry().javaClass,result.javaClass);assertEquals(marker,app.database.reminderDao().alarm());assertEquals("QUEUED",SyncProgress.read(File(app.filesDir,"backup-sync"),marker.token))}
    @Test fun genericRefreshIsNotAnAcknowledgementForQueuedRestore()=runBlocking {val result=WidgetRefreshWorker(app,parameters(null)).doWork();assertEquals(ListenableWorker.Result.success().javaClass,result.javaClass);assertEquals(marker,app.database.reminderDao().alarm());assertEquals("QUEUED",SyncProgress.read(File(app.filesDir,"backup-sync"),marker.token))}
}
