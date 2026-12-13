package com.dailyflow.app.backup

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.data.useTestDatabase
import com.dailyflow.app.data.RoomTaskRepository
import com.dailyflow.app.data.SchemaContracts
import com.dailyflow.app.reminders.*
import java.io.File
import java.time.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class MonthlyInteroperabilityTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val fixtures get() = File(checkNotNull(System.getenv("DAILYFLOW_MONTHLY_FIXTURES")))
    private val day = LocalDate.of(2027, 1, 15)
    private val clock = Clock.fixed(day.atStartOfDay().toInstant(ZoneOffset.UTC), ZoneOffset.UTC)

    private fun manager(db: () -> DailyFlowDatabase): BackupManager {
        val scheduler = RecordingScheduler()
        val notifier = RecordingNotifier()
        val sync by lazy { RestoreSynchronizer(db(), File(context.filesDir, "backup-sync"), scheduler, notifier, {}, clock) }
        val engine by lazy { ReminderEngine(db(), scheduler, notifier, clock, { ZoneOffset.UTC }, recoverRestore = sync::ready) }
        return BackupManager(context, db, { engine }, { sync }, clock = clock, availableBytes = { Long.MAX_VALUE })
    }

    @Test fun exportRealFormatsAndCreatePendingPlan(): Unit = runBlocking {
        val version = SchemaContracts.currentVersion
        val ordinary = File(fixtures, "ordinary-v" + version + ".dfbackup")
        val extended = File(fixtures, "conflicts-v" + version + ".dfbackup")
        assumeTrue(!ordinary.isFile || !extended.isFile)
        DailyFlowDatabase.open(context).useTestDatabase { db ->
            val repository = RoomTaskRepository(db, clock)
            val id = repository.create("Example before conflict", "", day)
            if (version == 8) db.openHelper.writableDatabase.execSQL(
                "INSERT INTO recurrence_rules(taskId, frequency, interval, weekdayMask, monthDay) VALUES(?, 'MONTHLY', 1, 0, 15)",
                arrayOf(id))
            repository.setCompleted(id, day, true)
            val backups = manager { db }
            backups.export(Uri.fromFile(ordinary))
            repository.updateContent(id, day, "Example current", "", com.dailyflow.app.domain.EditScope.SERIES)
            val preview = backups.preview(Uri.fromFile(ordinary))
            assertTrue(backups.restore(preview.token, true).activationPending)
            backups.discardPreview()
        }
        if (version == 7) {
            val pending = File(fixtures, "pending-v7")
            context.filesDir.copyRecursively(File(pending, "files"), overwrite = true)
            context.getDatabasePath("dailyflow.db").parentFile!!.copyRecursively(File(pending, "databases"), overwrite = true)
        }
        val rescued = DamageRescue.perform(context, true, freeBytes = { Long.MAX_VALUE }, clock = clock)
        DailyFlowDatabase.open(context).useTestDatabase { db ->
            val backups = manager { db }
            assertTrue(backups.retrySynchronization())
            backups.export(Uri.fromFile(extended))
            val preview = backups.preview(Uri.fromFile(extended))
            assertEquals(if (version == 7) 5 else 7, preview.manifest.backupFormatVersion)
            backups.discardPreview()
        }
        if (version == 8) {
            context.getDatabasePath(rescued.activatedDatabase).copyTo(File(fixtures, "synthetic-v8.db"), overwrite = true)
        }
    }

    @Test fun archivedOneOneARejectsBothNewProtocolsAndLeavesPersistentGuard(): Unit = runBlocking {
        assumeTrue(SchemaContracts.currentVersion == 7)
        assumeTrue(File(fixtures, "synthetic-v8.db").isFile)
        val local = context.getDatabasePath("dailyflow.db")
        local.parentFile!!.mkdirs()
        File(fixtures, "synthetic-v8.db").copyTo(local, overwrite = false)
        val before = BackupFormat.sha(local)
        val refusal = runCatching { DailyFlowDatabase.open(context).useTestDatabase { it.openHelper.readableDatabase } }.exceptionOrNull()
        assertTrue(refusal is BackupFailure)
        assertTrue(DatabaseOpenSafety.currentBlocked(context))
        assertEquals(before, BackupFormat.sha(local))
        for (name in listOf("ordinary-v8.dfbackup", "conflicts-v8.dfbackup")) {
            val archive = File(fixtures, name)
            val originalHash = BackupFormat.sha(archive)
            val failed = runCatching { manager { error("Preview cannot open the live database") }.preview(Uri.fromFile(archive)) }
            assertTrue(failed.exceptionOrNull() is BackupFailure)
            assertEquals(originalHash, BackupFormat.sha(archive))
            assertEquals(before, BackupFormat.sha(local))
        }
        val output = File(fixtures, "old-guard")
        context.filesDir.copyRecursively(File(output, "files"), overwrite = true)
        local.parentFile!!.copyRecursively(File(output, "databases"), overwrite = true)
    }

    @Test fun newVersionRetainsOldPendingPlanWithoutPublishingAcrossSchemas(): Unit = runBlocking {
        assumeTrue(SchemaContracts.currentVersion == 8)
        val pending = File(fixtures, "pending-v7")
        assumeTrue(pending.isDirectory)
        File(pending, "files").copyRecursively(context.filesDir, overwrite = true)
        val local = context.getDatabasePath("dailyflow.db")
        File(pending, "databases").copyRecursively(local.parentFile!!, overwrite = true)
        val req = File(context.filesDir, "data-rescue/request.json")
        val before = BackupFormat.sha(local)
        val requestHash = BackupFormat.sha(req)
        assertTrue(ActiveDatabase.rescuePending(context))
        assertTrue(runCatching { DamageRescue.perform(context, true, freeBytes = { Long.MAX_VALUE }, clock = clock) }.isFailure)
        assertEquals(requestHash, BackupFormat.sha(req))
        assertEquals(before, BackupFormat.sha(local))
        assertEquals("dailyflow.db", ActiveDatabase.readSelection(context).name)
    }

    @Test fun newVersionAcceptsOldFormatsAndRecoversAfterTheOldGuard(): Unit = runBlocking {
        assumeTrue(SchemaContracts.currentVersion == 8)
        val guarded = File(fixtures, "old-guard")
        assumeTrue(guarded.isDirectory && File(fixtures, "conflicts-v7.dfbackup").isFile)
        File(guarded, "files").copyRecursively(context.filesDir, overwrite = true)
        val oldDb = context.getDatabasePath("dailyflow.db")
        File(guarded, "databases").copyRecursively(oldDb.parentFile!!, overwrite = true)
        val before = BackupFormat.sha(oldDb)
        val inspection = oldDb.copyTo(File(context.cacheDir, "synthetic-guard-copy.db"), overwrite = false)
        val originalId = android.database.sqlite.SQLiteDatabase.openDatabase(inspection.path, null,
            android.database.sqlite.SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT taskId FROM recurrence_rules", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                cursor.getString(0)
            }
        }
        // Robolectric roots differ between processes; retain the exact blocker contents under the new test root key.
        val safety = File(context.filesDir, "database-safety")
        val oldMarker = requireNotNull(safety.listFiles()?.singleOrNull { it.name.startsWith("blocked-") && it.name.endsWith(".json") })
        val localMarker = File(safety, "blocked-" + DatabaseLease.key(context, "dailyflow.db") + ".json")
        if (oldMarker != localMarker) oldMarker.copyTo(localMarker, overwrite = false)
        assertTrue(DatabaseOpenSafety.currentBlocked(context))
        val backups = manager { error("Active database is guarded") }
        for (format in listOf("ordinary-v7.dfbackup" to 4, "conflicts-v7.dfbackup" to 5)) {
            assertEquals(format.second, backups.preview(Uri.fromFile(File(fixtures, format.first))).manifest.backupFormatVersion)
            backups.discardPreview()
        }
        val v8 = File(fixtures, "conflicts-v8.dfbackup")
        val validated = backups.preview(Uri.fromFile(v8))
        DamageRescue.queue(context, v8, validated)
        backups.discardPreview()
        val rescued = DamageRescue.perform(context, true, freeBytes = { Long.MAX_VALUE }, clock = clock)
        assertNotEquals("dailyflow.db", rescued.activatedDatabase)
        assertEquals(before, BackupFormat.sha(oldDb))
        DailyFlowDatabase.open(context).useTestDatabase {
            val sql = it.openHelper.readableDatabase
            assertEquals(8, sql.version)
            sql.query("SELECT taskId,monthDay FROM recurrence_rules").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(originalId, c.getString(0))
                assertEquals(15, c.getInt(1))
            }
            assertTrue(it.taskDao().dayState(originalId, day)?.completed == true)
        }
    }
}
