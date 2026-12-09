package com.dailyflow.app.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Intent
import android.os.Looper
import com.dailyflow.app.R
import com.dailyflow.app.backup.Round2AuditSupport
import com.dailyflow.app.domain.TaskOccurrence
import java.io.File
import java.io.FileOutputStream
import java.time.LocalDate
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class CombinedWidgetProcessAudit : Round3PressureAudit() {
    private val root get()=File(requireNotNull(System.getenv("DAILYFLOW_AUDIT_WIDGET_RESTART")))
    private val today get()=LocalDate.now()
    private val widgetId=4620

    private suspend fun task(id:String):TaskOccurrence =
        app.repository.observeDecisionDay(today).first().tasks.single { it.taskId==id }

    private fun store(name:String,value:JSONObject) {
        FileOutputStream(File(root,name)).use { it.write(value.toString(2).toByteArray(Charsets.UTF_8)); it.fd.sync() }
    }

    @Test fun exitAfterCommitWithOldLauncherRequestRetained() = runBlocking {
        assumeTrue(System.getenv("DAILYFLOW_AUDIT_WIDGET_PROCESS_MODE")=="halt")
        val id=app.repository.create("合成 Widget 重开任务","审计历史备注",today)
        val unrelated=app.repository.create("合成未操作的任务","",today)
        val old=WidgetClickIntents.rowFillIn(app,widgetId,task(id)).toUri(Intent.URI_INTENT_SCHEME)
        app.repository.setCompleted(id,today,true)
        val done=task(id)
        assertTrue(done.completed)
        val db=app.getDatabasePath("dailyflow.db")
        app.database.close()
        // Export the synthetic app sandbox. A different worker has a different sandbox path.
        assertTrue(db.isFile)
        assertFalse(File(db.path+"-wal").exists())
        db.copyTo(File(root,"dailyflow.db"),overwrite=false)
        store("before.json", JSONObject().put("pid",Round2AuditSupport.pid).put("date",today.toString())
            .put("id",id).put("unrelated",unrelated).put("old",old).put("revision",done.stateRevision)
            .put("databaseSha256",com.dailyflow.app.backup.BackupFormat.sha(File(root,"dailyflow.db"))))
        Runtime.getRuntime().halt(87)
    }

    @Test fun freshProcessRejectsOldClickAndCanUndoUsingNewRow() = runBlocking<Unit> {
        assumeTrue(System.getenv("DAILYFLOW_AUDIT_WIDGET_PROCESS_MODE")=="resume")
        val before=JSONObject(File(root,"before.json").readText(Charsets.UTF_8))
        assertNotEquals(before.getString("pid"),Round2AuditSupport.pid)
        assertEquals(before.getString("date"),today.toString())
        val db=app.getDatabasePath("dailyflow.db")
        db.parentFile!!.mkdirs()
        File(root,"dailyflow.db").copyTo(db,overwrite=false)
        assertEquals(before.getString("databaseSha256"),com.dailyflow.app.backup.BackupFormat.sha(db))
        val info=AppWidgetProviderInfo().apply { provider=ComponentName(app,DailyTaskWidgetReceiver::class.java);initialLayout=R.layout.widget_loading }
        val manager=shadowOf(AppWidgetManager.getInstance(app))
        manager.addInstalledProvider(info); manager.addBoundWidget(widgetId,info)
        val id=before.getString("id")
        ClockWorkFixture(app).use {
            WidgetTaskCollection.views(app,widgetId,false)
            val pending=requireNotNull(PendingIntent.getBroadcast(app,0,WidgetClickIntents.rowTemplate(app,widgetId),
                PendingIntent.FLAG_NO_CREATE))
            val old=Intent.parseUri(before.getString("old"),Intent.URI_INTENT_SCHEME)
            pending.send(app,0,old)
            withTimeout(8_000) {
                while (!org.robolectric.shadows.ShadowToast.getTextOfLatestToast().orEmpty().contains("状态已更新")) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(15)
                }
            }
            val completed=task(id)
            assertTrue(completed.completed)
            assertEquals(before.getLong("revision"),completed.stateRevision)
            assertEquals("审计历史备注",completed.note)
            pending.send(app,0,WidgetClickIntents.rowFillIn(app,widgetId,completed))
            withTimeout(8_000) {
                while (task(id).completed) { shadowOf(Looper.getMainLooper()).idle(); delay(15) }
            }
            assertEquals(completed.stateRevision+1,task(id).stateRevision)
            assertNull(app.database.taskDao().dayState(before.getString("unrelated"),today))
            store("after.json",JSONObject().put("pid",Round2AuditSupport.pid).put("oldPid",before.getString("pid"))
                .put("oldRejected",true).put("currentUndoApplied",true).put("unrelatedUntouched",true))
        }
    }
}
