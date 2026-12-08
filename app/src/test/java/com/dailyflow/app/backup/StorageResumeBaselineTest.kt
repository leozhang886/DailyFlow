package com.dailyflow.app.backup

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.data.TaskEntity
import java.io.File
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class StorageResumeBaselineTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val name = "dailyflow.db"
    private val rescue get() = File(context.filesDir, "data-rescue")
    private fun normal() = rescue.listFiles().orEmpty().filter { it.name.startsWith("preflight-") }.sortedBy { it.name }
    private fun reopen() {
        val db = DailyFlowDatabase.open(context, name)
        try { db.openHelper.readableDatabase.query("SELECT count(*) FROM tasks").use { assertTrue(it.moveToFirst()); assertEquals(1, it.getInt(0)) } }
        finally { db.close() }
    }

    @Test fun interruptedRetirementResumesWithoutLeavingKnownRedundantFileGroups() = runBlocking {
        val db = DailyFlowDatabase.open(context, name)
        try { db.taskDao().insertTask(TaskEntity("live", "synthetic live", "", LocalDate.of(2030,1,1), createdAt = 1, updatedAt = 1)) }
        finally { db.close() }
        repeat(5) { reopen() }
        val old = normal()[0]
        val retained = normal()[1]
        val status = DatabaseFileLifecycle.read(File(old, "status.json"))
        val receipt = File(DatabaseFileLifecycle.root(context), "cleanup/${old.name}.json")
        DatabaseFileLifecycle.write(receipt, JSONObject().put("type", "PREFLIGHT").put("source", name)
            .put("operationId", old.name.removePrefix("preflight-")).put("retained", retained.name)
            .put("imageSha256", status.getString("imageSha256")).put("files", DatabaseFileLifecycle.inventory(old.listFiles()!!.toList()))
            .put("state", "CLEANUP_PENDING"))
        val retired = File(rescue, "retired-${old.name}")
        assertTrue(old.renameTo(retired))
        assertTrue(File(retired, "seal.sha256").delete()) // Synthetic interruption after removal of one member.
        reopen()
        val outcome = JSONObject().put("retiredRemains", retired.exists()).put("retainedCount", normal().size)
            .put("record", DatabaseFileLifecycle.read(receipt))
        File("build/fix2-storage/retirement-restart.json").apply { parentFile!!.mkdirs(); writeText(outcome.toString()) }
        assertFalse(retired.exists())
        assertEquals("DELETED", DatabaseFileLifecycle.read(receipt).getString("state"))
        assertEquals(5, normal().size)
    }
}
