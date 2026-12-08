package com.dailyflow.app.backup

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.data.RoomTaskRepository
import com.dailyflow.app.domain.EditScope
import com.dailyflow.app.reminders.RecordingNotifier
import com.dailyflow.app.reminders.RecordingScheduler
import com.dailyflow.app.reminders.ReminderEngine
import java.io.File
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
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
class Round3PublicationAuditTest {
    private val day = LocalDate.of(2044, 3, 9)
    private val clock = Clock.fixed(Instant.parse("2044-03-09T08:00:00Z"), ZoneOffset.UTC)

    private data class Fixture(
        val ctx: Context, val folder: File, val task: String, val input: File, val snapshot: File,
        val request: File, val planId: String, val queued: File, val protected: Map<String, String>,
    )

    private fun snapshotHashes(ctx: Context, input: File, snapshot: File, queued: File): Map<String, String> =
        Round2AuditSupport.hashes(ctx.getDatabasePath("dailyflow.db")) +
            listOf(input, snapshot, queued).associate { it.name to BackupFormat.sha(it) }

    private suspend fun prepare(label: String): Fixture {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = File("build/round3-independent-evidence", "$label-${UUID.randomUUID().toString().take(8)}").absoluteFile
        val ctx = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = File(root, "f").apply { mkdirs() }
            override fun getCacheDir() = File(root, "c").apply { mkdirs() }
            override fun getDatabasePath(name: String) = File(root, "d/$name").also { it.parentFile!!.mkdirs() }
            override fun databaseList() = File(root, "d").list() ?: emptyArray()
        }
        val input = File(ctx.cacheDir, "audit-source.dfbackup")
        val db = DailyFlowDatabase.open(ctx)
        val scheduler = RecordingScheduler()
        val notifier = RecordingNotifier()
        val sync = RestoreSynchronizer(db, File(ctx.filesDir, "sync"), scheduler, notifier, {}, clock)
        val engine = ReminderEngine(db, scheduler, notifier, clock, { ZoneOffset.UTC }, recoverRestore = sync::ready)
        val manager = BackupManager(ctx, { db }, { engine }, { sync }, clock = clock, availableBytes = { Long.MAX_VALUE })
        val id: String
        val snapshot: File
        try {
            val repo = RoomTaskRepository(db, clock)
            id = repo.create("SYNTHETIC round 3", "incoming", day)
            repo.setCompleted(id, day, true)
            manager.export(Uri.fromFile(input))
            repo.updateContent(id, day, "SYNTHETIC round 3", "active", EditScope.SERIES)
            assertTrue(manager.restore(manager.preview(Uri.fromFile(input)).token, true).activationPending)
            snapshot = manager.recentSnapshots().single()
        } finally {
            manager.discardPreview()
            db.close()
        }
        val request = File(ctx.filesDir, "data-rescue/request.json")
        val pending = JSONObject(request.readText())
        val queued = File(request.parentFile, pending.getString("archive"))
        return Fixture(ctx, root, id, input, snapshot, request, pending.getString("id"), queued,
            snapshotHashes(ctx, input, snapshot, queued))
    }

    private fun plan(f: Fixture) = JSONObject(f.request.readText())
    private fun native(f: Fixture, hook: (String) -> Unit = {}) = runBlocking {
        DamageRescue.perform(f.ctx, true, freeBytes = { Long.MAX_VALUE }, clock = clock, fault = hook)
    }
    private fun receipt(f: Fixture) = File(f.request.parentFile, "completed-${f.planId}.json")

    private fun record(f: Fixture, name: String, target: String, error: Throwable?) {
        val actual = snapshotHashes(f.ctx, f.input, f.snapshot, f.queued)
        val pending = if (f.request.isFile) plan(f) else null
        File(f.folder, "$name.json").writeText(JSONObject()
            .put("pid", Round2AuditSupport.pid).put("originalPlan", f.planId)
            .put("currentPlan", pending?.getString("id") ?: JSONObject.NULL)
            .put("target", target).put("pointer", ActiveDatabase.readSelection(f.ctx).name)
            .put("verified", pending?.getJSONObject("publication")?.getBoolean("verified") ?: JSONObject.NULL)
            .put("retired", ActiveDatabase.retired(f.ctx, "dailyflow.db")).put("receipt", receipt(f).isFile)
            .put("error", error?.message ?: JSONObject.NULL).put("originalHashes", JSONObject(f.protected))
            .put("currentHashes", JSONObject(actual)).toString(2), Charsets.UTF_8)
    }

    private suspend fun finish(f: Fixture, target: String) {
        assertEquals(target, native(f).activatedDatabase)
        record(f, "completed", target, null)
        assertFalse(ActiveDatabase.rescuePending(f.ctx))
        assertTrue(ActiveDatabase.retired(f.ctx, "dailyflow.db"))
        assertTrue(receipt(f).isFile)
        assertEquals(target, ActiveDatabase.selectedName(f.ctx))
        val db = DailyFlowDatabase.open(f.ctx)
        try {
            BackupSchema.checkDatabase(db.openHelper.readableDatabase)
            assertEquals(1, db.taskDao().taskCount())
            assertEquals("active", db.taskDao().task(f.task)?.note)
            assertTrue(db.taskDao().dayState(f.task, day)!!.completed)
        } finally {
            db.close()
        }
        assertEquals(f.protected, snapshotHashes(f.ctx, f.input, f.snapshot, f.queued))
    }

    private fun assertPending(f: Fixture, pointer: String, verified: Boolean, retired: Boolean, received: Boolean) {
        val state = plan(f)
        assertEquals(f.planId, state.getString("id"))
        assertEquals(pointer, ActiveDatabase.readSelection(f.ctx).name)
        assertEquals(verified, state.getJSONObject("publication").getBoolean("verified"))
        assertEquals(retired, ActiveDatabase.retired(f.ctx, "dailyflow.db"))
        assertEquals(received, receipt(f).exists())
        assertEquals(f.protected, snapshotHashes(f.ctx, f.input, f.snapshot, f.queued))
    }

    @Test fun attachmentMovedAfterPublicationRemainsRecoverable() = runBlocking {
        val f = prepare("attachment-move")
        var target = ""
        val displaced = File(f.folder, "retained-original-attachment.zip")
        var originalHash = ""
        val failure = runCatching {
            native(f) { point ->
                if (point == "before-active-open") {
                    target = plan(f).getString("activationName")
                    val attachment = File(f.ctx.filesDir, "backup-conflicts/$target.zip")
                    originalHash = BackupFormat.sha(attachment)
                    assertTrue(attachment.renameTo(displaced))
                }
            }
        }.exceptionOrNull()
        record(f, "attachment-unavailable", target, failure)
        assertTrue(failure is BackupFailure)
        assertEquals(originalHash, BackupFormat.sha(displaced))
        assertPending(f, "dailyflow.db", verified = false, retired = false, received = false)
        val restored = File(f.ctx.filesDir, "backup-conflicts/$target.zip")
        assertFalse(restored.exists())
        displaced.copyTo(restored)
        assertEquals(originalHash, BackupFormat.sha(restored))
        finish(f, target)
    }

    @Test fun nativeOpenThenIntegrityFailureNeverCompletes() = runBlocking {
        val f = prepare("integrity")
        var target = ""
        var opened = false
        val valid = File(f.folder, "retained-valid-target.db")
        val failure = runCatching {
            native(f) { point ->
                if (point == "before-active-open") {
                    target = plan(f).getString("activationName")
                    val candidate = f.ctx.getDatabasePath(target)
                    candidate.copyTo(valid)
                    val invalid = File(f.folder, "standalone-index-fixture.db")
                    valid.copyTo(invalid)
                    // Build the negative fixture separately. The published path
                    // gets a complete main file without the fixture writer's WAL.
                    val writable = SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS
                    SQLiteDatabase.openDatabase(invalid.path, null, writable,
                        DatabaseErrorHandler {}).use { db ->
                        db.disableWriteAheadLogging()
                        db.rawQuery("PRAGMA journal_mode=DELETE", null).use {
                            assertTrue(it.moveToFirst())
                            assertEquals("delete", it.getString(0).lowercase())
                        }
                        db.execSQL("CREATE TABLE audit_integrity_fixture (value INTEGER)")
                        db.execSQL("INSERT INTO audit_integrity_fixture VALUES(1),(2)")
                        db.execSQL("CREATE INDEX audit_integrity_index ON audit_integrity_fixture(value) WHERE value > 1")
                        db.beginTransaction()
                        try {
                            // The isolated synthetic index lacks one entry by construction.
                            db.execSQL("PRAGMA writable_schema=ON")
                            db.execSQL("UPDATE sqlite_master SET sql='CREATE INDEX audit_integrity_index ON audit_integrity_fixture(value)' WHERE name='audit_integrity_index'")
                            db.execSQL("PRAGMA writable_schema=OFF")
                            db.setTransactionSuccessful()
                        } finally {
                            db.endTransaction()
                        }
                    }
                    assertEquals(listOf(invalid), DatabaseFileLifecycle.group(invalid))
                    val readable = SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
                    SQLiteDatabase.openDatabase(invalid.path, null, readable, DatabaseErrorHandler {}).use { db ->
                        db.rawQuery("PRAGMA integrity_check", null).use { control ->
                            assertTrue(control.moveToFirst())
                            val result = control.getString(0)
                            File(f.folder, "sqlite-control.json").writeText(JSONObject()
                                .put("result", result).put("pid", Round2AuditSupport.pid).toString(2))
                            assertTrue("The reopened control must independently detect the synthetic index error: $result",
                                result.contains("index audit_integrity_index", ignoreCase = true))
                        }
                    }
                    invalid.copyTo(candidate, overwrite = true)
                    assertEquals(BackupFormat.sha(invalid), BackupFormat.sha(candidate))
                    assertEquals(listOf(candidate), DatabaseFileLifecycle.group(candidate))
                }
                if (point == "active-opened") opened = true
            }
        }.exceptionOrNull()
        record(f, "native-integrity-rejected", target, failure)
        assertTrue("Native SQLite open must precede failure", opened)
        assertTrue(failure is BackupFailure)
        assertEquals("新活动数据库完整性检查失败", failure?.message)
        assertPending(f, "dailyflow.db", verified = false, retired = false, received = false)
        val candidate = f.ctx.getDatabasePath(target)
        assertTrue(candidate.renameTo(File(f.folder, "retained-check-violation.db")))
        valid.copyTo(candidate)
        assertEquals(plan(f).getString("activationSha256"), BackupFormat.sha(candidate))
        finish(f, target)
    }

    @Test fun publicationExceptionsKeepEachDurablePhase() = runBlocking {
        val phases = listOf("before-pointer-write", "after-activation", "before-retirement", "before-request-cleanup")
        for (phase in phases) {
            val f = prepare(phase)
            var target = ""
            val failure = runCatching {
                native(f) { point ->
                    if (point == phase) {
                        target = plan(f).getString("activationName")
                        throw IOException("SYNTHETIC audit interruption $phase")
                    }
                }
            }.exceptionOrNull()
            record(f, "interrupted", target, failure)
            assertTrue(failure is BackupFailure)
            assertTrue(failure?.cause is IOException)
            assertPending(f, if (phase == "before-pointer-write") "dailyflow.db" else target,
                verified = phase in listOf("before-retirement","before-request-cleanup"),
                retired = phase == "before-request-cleanup", received = phase == "before-request-cleanup")
            finish(f, target)
        }
    }
}
