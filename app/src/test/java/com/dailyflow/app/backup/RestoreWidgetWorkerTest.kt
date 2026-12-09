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
    @Config(sdk=[35])
    @Test fun nativeWidgetShowsCommittedRowsAfterAcknowledgingMatchingRestore()=runBlocking<Unit> {
        val sdk = android.os.Build.VERSION.SDK_INT
        val model = android.os.Build.MODEL
        val maker = android.os.Build.MANUFACTURER
        try {
            org.robolectric.shadows.ShadowBuild.setManufacturer("Xiaomi")
            org.robolectric.shadows.ShadowBuild.setModel("24122RKC7C")
            org.robolectric.util.ReflectionHelpers.setStaticField(android.os.Build.VERSION::class.java, "SDK_INT", 37)
            val id = 7631
            val manager = org.robolectric.Shadows.shadowOf(android.appwidget.AppWidgetManager.getInstance(app))
            val info = android.appwidget.AppWidgetProviderInfo().apply {
                provider = android.content.ComponentName(app, DailyTaskWidgetReceiver::class.java)
                initialLayout = com.dailyflow.app.R.layout.widget_loading
            }
            manager.addInstalledProvider(info)
            manager.addBoundWidget(id, info)
            val day = java.time.LocalDate.now()
            app.database.taskDao().insertTask(com.dailyflow.app.data.TaskEntity(
                "restored-row", "Committed restore row", "", day, sortOrder=0, createdAt=0, updatedAt=0,
            ))
            // Simulate interruption after the Room marker and journal were committed
            // and before the progress receipt exists. API 35 AtomicFile on the
            // Windows host cannot rename over the prior QUEUED fixture receipt.
            val directory = File(app.filesDir, "backup-sync")
            assertEquals("QUEUED", SyncProgress.read(directory, marker.token))
            val testReceipt = File(directory, "progress-${marker.token.substringBefore('.')}.json")
            assertTrue(testReceipt.delete())
            assertNull(SyncProgress.read(directory, marker.token))
            assertEquals(marker, app.database.reminderDao().alarm())
            K80NativeWidget.update(app, id)
            val prior = manager.getViewFor(id)
            assertEquals(WidgetAttention.RESTORE_PENDING.message,
                prior.findViewById<android.widget.TextView>(com.dailyflow.app.R.id.widget_k80_status).text.toString())
            assertEquals(android.view.View.GONE,
                prior.findViewById<android.widget.ListView>(com.dailyflow.app.R.id.widget_task_list).visibility)

            val result = WidgetRefreshWorker(app,parameters(marker.token)).doWork()
            assertEquals(ListenableWorker.Result.success().javaClass,result.javaClass)
            assertNull(app.database.reminderDao().alarm())
            assertEquals("COMPLETE",SyncProgress.read(File(app.filesDir,"backup-sync"),marker.token))
            val view = manager.getViewFor(id)
            assertTrue("Native desktop must show committed rows after the gate is cleared",
                view.findViewById<android.widget.TextView>(com.dailyflow.app.R.id.widget_k80_summary).text.endsWith(" / 1"))
            assertEquals(1,view.findViewById<android.widget.ListView>(com.dailyflow.app.R.id.widget_task_list).adapter.count)
        } finally {
            org.robolectric.util.ReflectionHelpers.setStaticField(android.os.Build.VERSION::class.java, "SDK_INT", sdk)
            org.robolectric.shadows.ShadowBuild.setModel(model)
            org.robolectric.shadows.ShadowBuild.setManufacturer(maker)
        }
    }
    @Test fun genericRefreshIsNotAnAcknowledgementForQueuedRestore()=runBlocking {val result=WidgetRefreshWorker(app,parameters(null)).doWork();assertEquals(ListenableWorker.Result.success().javaClass,result.javaClass);assertEquals(marker,app.database.reminderDao().alarm());assertEquals("QUEUED",SyncProgress.read(File(app.filesDir,"backup-sync"),marker.token))}
}
