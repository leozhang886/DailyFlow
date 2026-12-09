package com.dailyflow.app.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.widget.ListView
import android.widget.TextView
import androidx.room.withTransaction
import com.dailyflow.app.R
import com.dailyflow.app.backup.BackupFormat
import com.dailyflow.app.backup.Round2AuditSupport
import com.dailyflow.app.data.TaskEntity
import java.io.File
import java.io.FileOutputStream
import java.time.LocalDate
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class K80LargeRestartTest : Round3PressureAudit() {
    private val location get() = File(requireNotNull(System.getenv("DAILYFLOW_AUDIT_WIDGET_RESTART")))
    private val mode get() = System.getenv("DAILYFLOW_AUDIT_WIDGET_PROCESS_MODE")
    private val day get() = LocalDate.now()

    private fun write(name: String, data: JSONObject) {
        FileOutputStream(File(location, name)).use {
            it.write(data.toString(2).toByteArray(Charsets.UTF_8))
            it.fd.sync()
        }
    }

    @Test fun seed500AndExitAfterCommit() = runBlocking<Unit> {
        assumeTrue(mode == "halt")
        val db = app.database
        db.withTransaction {
            for (i in 1..500) db.taskDao().insertTask(TaskEntity(UUID(0L, i.toLong()).toString(),
                "Large restart %03d".format(Locale.ROOT, i), "", day, sortOrder = i.toLong(),
                createdAt = 0, updatedAt = 0))
        }
        db.close()
        val saved = app.getDatabasePath("dailyflow.db").copyTo(File(location, "dailyflow.db"), overwrite = false)
        write("before.json", JSONObject().put("pid", Round2AuditSupport.pid).put("date", day.toString())
            .put("sha256", BackupFormat.sha(saved)))
        Runtime.getRuntime().halt(87)
    }

    @Test fun freshProcessPublishes500InSameOrder() = runBlocking<Unit> {
        assumeTrue(mode == "resume")
        val before = JSONObject(File(location, "before.json").readText(Charsets.UTF_8))
        assertNotEquals(before.getString("pid"), Round2AuditSupport.pid)
        assertEquals(day.toString(), before.getString("date"))
        val db = app.getDatabasePath("dailyflow.db")
        db.parentFile!!.mkdirs()
        File(location, "dailyflow.db").copyTo(db, overwrite = false)
        assertEquals(before.getString("sha256"), BackupFormat.sha(db))
        val id = 9572
        val manager = shadowOf(AppWidgetManager.getInstance(app))
        manager.addBoundWidget(id, AppWidgetProviderInfo().apply {
            provider = ComponentName(app, DailyTaskWidgetReceiver::class.java)
            initialLayout = R.layout.widget_loading
        })
        K80NativeWidget.update(app, id)
        val list = manager.getViewFor(id).findViewById<ListView>(R.id.widget_task_list)
        assertEquals(500, list.adapter.count)
        assertFalse(list.adapter.hasStableIds())
        assertEquals("Large restart 500", list.adapter.getView(499, null, list)
            .findViewById<TextView>(R.id.widget_task_title).text.toString())
        assertEquals(0, app.database.taskDao().dayStateCount())
        write("after.json", JSONObject().put("pid", Round2AuditSupport.pid).put("count", list.adapter.count)
            .put("unchangedInput", before.getString("sha256")))
    }
}
