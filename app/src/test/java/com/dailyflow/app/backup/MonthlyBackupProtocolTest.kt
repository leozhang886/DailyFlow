package com.dailyflow.app.backup

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.data.useTestDatabase
import com.dailyflow.app.data.RoomTaskRepository
import com.dailyflow.app.domain.*
import com.dailyflow.app.reminders.*
import java.io.File
import java.time.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class MonthlyBackupProtocolTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val day = LocalDate.of(2027, 1, 15)
    private val clock = MutableReminderClock(day.atStartOfDay().toInstant(ZoneOffset.UTC))
    private fun manager(db: DailyFlowDatabase): BackupManager {
        val scheduler = RecordingScheduler()
        val notifier = RecordingNotifier()
        val sync = RestoreSynchronizer(db, File(context.filesDir, "backup-sync"), scheduler, notifier, {}, clock)
        val engine = ReminderEngine(db, scheduler, notifier, clock, { ZoneOffset.UTC }, recoverRestore = sync::ready)
        return BackupManager(context, { db }, { engine }, { sync }, clock = clock, availableBytes = { Long.MAX_VALUE })
    }

    @Test fun monthlyBackupThroughStageAndInterruptedColdPublicationPreservesHistory(): Unit = runBlocking {
        val zipped = File(context.cacheDir, "synthetic-monthly.dfbackup")
        val source = ActiveDatabase.selectedName(context)
        val id = DailyFlowDatabase.open(context).useTestDatabase { db ->
            val tasks = RoomTaskRepository(db, clock)
            val id = tasks.create("Synthetic expense", "Example", day, RecurrenceRule(Frequency.MONTHLY, monthDay = 15))
            tasks.setCompleted(id, day, true)
            clock.now = clock.now.plusSeconds(86400 * 5)
            assertTrue(tasks.setMonthlyPaused(id, true, 1))
            val backups = manager(db)
            backups.export(Uri.fromFile(zipped))
            val preview = backups.preview(Uri.fromFile(zipped))
            assertEquals(6, preview.manifest.backupFormatVersion)
            assertEquals(8, preview.manifest.databaseSchemaVersion)
            assertTrue(backups.restore(preview.token, true).activationPending)
            backups.discardPreview()
            id
        }
        val current = context.getDatabasePath(source)
        val before = BackupFormat.sha(current)
        val interrupted = runCatching {
            DamageRescue.perform(context, true, freeBytes = { Long.MAX_VALUE }, clock = clock) {
                if (it == "ready-to-publish") error("Synthetic termination before publication")
            }
        }
        assertTrue(interrupted.isFailure)
        assertEquals(source, ActiveDatabase.selectedName(context))
        assertEquals(before, BackupFormat.sha(current))
        val result = DamageRescue.perform(context, true, freeBytes = { Long.MAX_VALUE }, clock = clock)
        assertNotEquals(source, result.activatedDatabase)
        assertEquals(before, BackupFormat.sha(current))
        DailyFlowDatabase.open(context).useTestDatabase { restored ->
            assertEquals(15, restored.taskDao().rule(id)?.monthDay)
            val version = restored.taskDao().versions(id).single()
            assertEquals(Frequency.MONTHLY_PAUSED, version.frequency)
            assertEquals(15, version.monthDay)
            assertTrue(restored.taskDao().dayState(id, day)?.completed == true)
            assertEquals("Synthetic expense", restored.calendarDao().completed(id, day)?.title)
        }
    }

    @Test fun newValidatorAcceptsMonthParametersOnlyInNewContractsAndPauseOnlyInVersions() {
        fun monthlyRow(versioned: Boolean, kind: String, day: Long?) =
            (if (versioned) listOf("synthetic", 20833L) else listOf("synthetic")) +
                listOf(kind, 1L, 0L, null, day, null, "SKIP", null)
        val initial = BackupSchema.table("recurrence_rules")
        val versions = BackupSchema.table("recurrence_versions")
        initial.validate(monthlyRow(false, "MONTHLY", 31L))
        versions.validate(monthlyRow(true, "MONTHLY_PAUSED", 29L))
        assertThrows(BackupFailure::class.java) { initial.validate(monthlyRow(false, "MONTHLY_PAUSED", 31L)) }
        assertThrows(BackupFailure::class.java) { initial.validate(monthlyRow(false, "MONTHLY", 32L)) }
        assertThrows(BackupFailure::class.java) {
            BackupSchema.tablesFor(7).single { it.name == initial.name }.validate(monthlyRow(false, "MONTHLY", 31L))
        }
    }

    @Test fun unknownProtocolAndMismatchedSchemaAreRejectedBeforeStage() {
        val file = File(context.cacheDir, "synthetic-manifest.json")
        val counts = org.json.JSONObject()
        BackupSchema.tablesFor(8).forEach { counts.put(it.name, 0) }
        val manifest = org.json.JSONObject().put("backupFormatVersion", 6)
            .put("databaseSchemaVersion", 8).put("appVersion", "synthetic").put("versionCode", 15)
            .put("createdAt", "2027-01-15T00:00:00Z").put("description", "DailyFlow backup")
            .put("dataSha256", "0".repeat(64)).put("recordCounts", counts)
        file.writeText(manifest.toString())
        assertEquals(6, BackupFormat.readManifest(file).backupFormatVersion)
        for ((format, schema) in listOf(8 to 8, 6 to 9, 6 to 7, 4 to 8)) {
            file.writeText(manifest.put("backupFormatVersion", format).put("databaseSchemaVersion", schema).toString())
            assertThrows(BackupFailure::class.java) { BackupFormat.readManifest(file) }
        }
    }
}
