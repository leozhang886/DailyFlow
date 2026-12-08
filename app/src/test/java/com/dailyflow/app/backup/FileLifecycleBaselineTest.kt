package com.dailyflow.app.backup

import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.data.TaskEntity
import java.io.File
import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import kotlinx.coroutines.runBlocking

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class FileLifecycleBaselineTest {
    private val context = RuntimeEnvironment.getApplication()
    private val seals = File(context.filesDir, "data-rescue")
    private val name = "dailyflow.db"

    private inline fun <T> withDb(name: String, block: (DailyFlowDatabase) -> T): T {
        val db = DailyFlowDatabase.open(context, name)
        try { return block(db) } finally { db.close() }
    }

    private fun evidence(name: String, contents: String) {
        File("build/file-lifecycle", name).apply { parentFile!!.mkdirs(); writeText(contents) }
    }

    @Test fun repeatedHealthyPreflightKeepsFiveEquivalentSeals() = runBlocking {
        withDb(name) { db ->
            db.taskDao().insertTask(TaskEntity("seed","synthetic task","",LocalDate.of(2026,11,8),createdAt=1,updatedAt=1))
        }
        repeat(100) {
            withDb(name) { assertEquals(1, it.taskDao().taskCount()) }
        }
        val groups = seals.listFiles().orEmpty().filter { it.name.startsWith("preflight-") }
        evidence("repeat-100.txt", groups.sortedBy { it.name }.joinToString("\n") {
            val db = File(it, name)
            "${it.name} ${db.length()} ${BackupFormat.sha(db)}"
        })
        assertEquals(5, groups.size)
        val ledger = File(context.filesDir, "database-lifecycle/cleanup").listFiles().orEmpty()
            .filter { it.name.startsWith("preflight-") }.sortedBy { it.name }
            .map { org.json.JSONObject(it.readText()) }
        assertEquals(95, ledger.size)
        assertTrue(ledger.all { it.getString("state") == "DELETED" && it.getJSONArray("files").length() >= 4 })
        evidence("repeat-100-cleanup.json", org.json.JSONArray(ledger).toString())
    }

    @Test fun restartInventoriesUnownedNonemptyStagingWithoutChangingIt() = runBlocking {
        val stageName = "dfbackup-stage-${"c".repeat(32)}.db"
        withDb(stageName) { db ->
            db.taskDao().insertTask(TaskEntity("orphan","synthetic orphan","",LocalDate.of(2026,11,8),createdAt=1,updatedAt=1))
        }
        val stage = context.getDatabasePath(stageName)
        val hash = BackupFormat.sha(stage)
        withDb(name) { assertEquals(0, it.taskDao().taskCount()) }
        assertEquals(hash, BackupFormat.sha(stage))
        val record = File(context.filesDir, "database-lifecycle/quarantine/$stageName.json")
        evidence("legacy-orphan.txt", "DB hash $hash\nRecorded ${record.isFile}")
        assertTrue(record.isFile)
        assertTrue(record.readText().contains(hash))
    }
}
