package com.dailyflow.app.widget

import androidx.test.core.app.ApplicationProvider
import androidx.work.*
import androidx.work.impl.utils.taskexecutor.SerialExecutor
import androidx.work.impl.utils.taskexecutor.TaskExecutor
import com.dailyflow.app.DailyFlowApplication
import com.dailyflow.app.backup.*
import com.google.common.util.concurrent.SettableFuture
import java.io.File
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.Executor
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class WidgetEnhancementWorkerTest {
    private val app get()=ApplicationProvider.getApplicationContext<DailyFlowApplication>()
    @After fun close(){if(app.databaseWasInitialized)runCatching{app.database.close()}}
    private fun params(token:String?,attempt:Int=0):WorkerParameters{
        val direct=Executor{it.run()};val serial=object:SerialExecutor{override fun execute(task:Runnable)=task.run();override fun hasPendingTasks()=false}
        val tasks=object:TaskExecutor{override fun getMainThreadExecutor()=direct;override fun getSerialTaskExecutor()=serial}
        val progress=ProgressUpdater{_,_,_->SettableFuture.create<Void>().apply{set(null)}};val foreground=ForegroundUpdater{_,_,_->SettableFuture.create<Void>().apply{set(null)}}
        return WorkerParameters(UUID.randomUUID(),if(token==null)Data.EMPTY else workDataOf(WidgetUpdates.RESTORE_TOKEN to token),emptyList(),WorkerParameters.RuntimeExtras(),attempt,0,direct,tasks,WorkerFactory.getDefaultWorkerFactory(),progress,foreground)
    }
    @Test fun obsoleteRestoreWorkerCannotClearNewErrorOrAcknowledgeOldJournal()=runBlocking{app.repository.create("task","",LocalDate.now());val marker=app.reminders.restoreSync.create(true);val directory=File(app.filesDir,"backup-sync");SyncProgress.write(directory,marker.token,"QUEUED");val error=marker.copy(state="ERROR",token="new-error",detail="synthetic newer error");app.database.reminderDao().saveAlarm(error);val result=WidgetRefreshWorker(app,params(marker.token)).doWork();assertEquals(ListenableWorker.Result.success().javaClass,result.javaClass);assertEquals(error,app.database.reminderDao().alarm());assertEquals("QUEUED",SyncProgress.read(directory,marker.token))}
    @Test fun blockedDatabaseCannotBeAcknowledgedByRestoreWorker()=runBlocking{app.repository.create("task","",LocalDate.now());val m=app.reminders.restoreSync.create(true);app.database.reminderDao().saveAlarm(m);val directory=File(app.filesDir,"backup-sync");SyncProgress.write(directory,m.token,"QUEUED");DatabaseOpenSafety.block(app,"dailyflow.db",null,"HOST_WORKER_BLOCK");val result=WidgetRefreshWorker(app,params(m.token)).doWork();assertEquals(ListenableWorker.Result.retry().javaClass,result.javaClass);assertEquals("QUEUED",SyncProgress.read(directory,m.token));assertTrue(DatabaseOpenSafety.currentBlocked(app))}
    @Test fun exhaustedRetryRetainsFailureAndReturnsFailure()=runBlocking{val marker=app.reminders.restoreSync.create(true);app.database.reminderDao().saveAlarm(marker);val directory=File(app.filesDir,"backup-sync");val journal=File(directory,"sync-${marker.token.substringBefore('.')}.json");val before=journal.readBytes().toList();val result=WidgetRefreshWorker(app,params("malformed",3)).doWork();assertEquals(ListenableWorker.Result.failure().javaClass,result.javaClass);assertEquals(marker,app.database.reminderDao().alarm());assertEquals(before,journal.readBytes().toList())}
    @Test fun validOldWorkerDoesNotAcknowledgeDifferentPendingRestore()=runBlocking{val old=app.reminders.restoreSync.create(true);val current=app.reminders.restoreSync.create(true);app.database.reminderDao().saveAlarm(current);val directory=File(app.filesDir,"backup-sync");SyncProgress.write(directory,old.token,"QUEUED");SyncProgress.write(directory,current.token,"QUEUED");WidgetRefreshWorker(app,params(old.token)).doWork();assertEquals(current,app.database.reminderDao().alarm());assertEquals("QUEUED",SyncProgress.read(directory,old.token));assertEquals("QUEUED",SyncProgress.read(directory,current.token))}
}
