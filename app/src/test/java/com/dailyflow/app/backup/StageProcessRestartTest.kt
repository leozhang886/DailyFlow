package com.dailyflow.app.backup

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.data.TaskEntity
import com.dailyflow.app.reminders.RecordingNotifier
import com.dailyflow.app.reminders.RecordingScheduler
import com.dailyflow.app.reminders.ReminderEngine
import java.io.File
import java.io.FileOutputStream
import java.time.Clock
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

private val restartRoot get() = File("build/stage-process-restart").absoluteFile
private fun restartContext(): Context = object : ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
    private val databases get() = File(restartRoot, "db").apply { mkdirs() }
    override fun getApplicationContext(): Context = this
    override fun getFilesDir() = File(restartRoot, "files").apply { mkdirs() }
    override fun getCacheDir() = File(restartRoot, "cache").apply { mkdirs() }
    override fun getDatabasePath(name: String) = File(databases, name)
    override fun databaseList(): Array<String> = databases.list() ?: emptyArray()
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class StageProcessRestartTest {
    @Test fun killedWorkerLeavesManagedReadyGroupAndCommittedWal() = runBlocking {
        // The opt-in is supplied only to the dedicated, disposable test worker.
        assumeTrue(System.getenv("DAILYFLOW_HALT_STAGE_TEST") == "86")
        assertFalse(File(restartRoot, "before.json").exists())
        val context = restartContext()
        val db = DailyFlowDatabase.open(context)
        db.taskDao().insertTask(TaskEntity("live", "nonempty live", "", LocalDate.of(2030,1,1), createdAt = 1, updatedAt = 1))
        db.close()
        val input = File(restartRoot, "import.dfbackup")
        val scheduler = RecordingScheduler()
        val notifier = RecordingNotifier()
        val live = DailyFlowDatabase.open(context)
        val sync = RestoreSynchronizer(live, File(context.filesDir,"sync"), scheduler, notifier)
        val engine = ReminderEngine(live, scheduler, notifier, Clock.systemUTC(), recoverRestore = sync::ready)
        var haltOnReady = false
        val manager = BackupManager(context, { live }, { engine }, { sync }, availableBytes = { Long.MAX_VALUE }) { step ->
            if (haltOnReady && step == "stage-ready") {
                val stages = File(context.filesDir, "database-lifecycle/stages").listFiles()!!.map {
                    JSONObject(File(it, "state.json").readText())
                }
                val record = stages.single { it.getString("state") == "READY" }
                val stage = context.getDatabasePath(record.getString("database"))
                val wal = File(stage.path + "-wal")
                assertTrue(wal.length() > 32L)
                assertFalse(record.has("closedDatabaseSha256"))
                // The worker intentionally still owns the staging connection and operation lock.
                val proof = JSONObject().put("pid", Round2AuditSupport.pid)
                    .put("name", stage.name).put("phase", "READY")
                    .put("group", JSONObject(Round2AuditSupport.hashes(stage)))
                    .put("inputSha256", BackupFormat.sha(input))
                FileOutputStream(File(restartRoot, "before.json")).use {
                    it.write(proof.toString().toByteArray()); it.fd.sync()
                }
                Runtime.getRuntime().halt(86)
            }
        }
        manager.export(Uri.fromFile(input))
        live.close()
        haltOnReady = true
        manager.preview(Uri.fromFile(input))
        fail("the isolated worker must terminate at the fault point")
    }

    @Test fun freshWorkerScansWithoutOpeningTheAbandonedGroup() = runBlocking<Unit> {
        assumeTrue(System.getenv("DAILYFLOW_VERIFY_STAGE_TEST") == "1")
        val context = restartContext()
        val before = JSONObject(File(restartRoot, "before.json").readText())
        val name = before.getString("name")
        val stage = context.getDatabasePath(name)
        assertNotEquals(before.getString("pid"), Round2AuditSupport.pid)
        val main = DailyFlowDatabase.open(context)
        try { assertEquals("nonempty live", main.taskDao().task("live")?.title) } finally { main.close() }
        val expected = before.getJSONObject("group")
        val after = Round2AuditSupport.hashes(stage)
        assertEquals(expected.keys().asSequence().associateWith { expected.getString(it) }, after)
        assertEquals(before.getString("inputSha256"), BackupFormat.sha(File(restartRoot, "import.dfbackup")))
        val quarantine = File(context.filesDir,"database-lifecycle/quarantine/$name.json")
        val record = JSONObject(quarantine.readText())
        assertEquals("QUARANTINED", record.getString("state"))
        assertEquals("RELATED_FILES_PRESENT", record.getString("reason"))
        File("build/file-lifecycle/process-restart.json").apply {
            parentFile!!.mkdirs()
            writeText(JSONObject().put("before", before).put("nextPid", Round2AuditSupport.pid)
                .put("after", JSONObject(after)).put("inventory", record).toString())
        }
    }
}
