package com.dailyflow.app.backup

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.data.RoomTaskRepository
import com.dailyflow.app.domain.EditScope
import com.dailyflow.app.reminders.RecordingNotifier
import com.dailyflow.app.reminders.RecordingScheduler
import com.dailyflow.app.reminders.ReminderEngine
import java.io.File
import java.io.RandomAccessFile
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
class PublicationConsistencyTest {
    private val day = LocalDate.of(2044, 7, 9)
    private val clock = Clock.fixed(Instant.parse("2044-07-09T08:00:00Z"), ZoneOffset.UTC)
    private fun folder(name: String) = File("build/fix3-publication", name).absoluteFile
    private fun fresh() = folder(UUID.randomUUID().toString().take(10))
    private fun context(root: File) = object : ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir() = File(root, "f").apply { mkdirs() }
        override fun getCacheDir() = File(root, "c").apply { mkdirs() }
        override fun getDatabasePath(name: String) = File(root, "d/$name").also { it.parentFile!!.mkdirs() }
        override fun databaseList() = File(root, "d").list() ?: emptyArray()
    }
    private fun manager(ctx: Context, db: DailyFlowDatabase): BackupManager {
        val scheduler = RecordingScheduler()
        val notifications = RecordingNotifier()
        val sync = RestoreSynchronizer(db, File(ctx.filesDir, "backup-sync"), scheduler, notifications, {}, clock)
        val engine = ReminderEngine(db, scheduler, notifications, clock, { ZoneOffset.UTC }, recoverRestore = sync::ready)
        return BackupManager(ctx, { db }, { engine }, { sync }, clock = clock, availableBytes = { Long.MAX_VALUE })
    }
    private fun request(ctx: Context) = File(ctx.filesDir, "data-rescue/request.json")
    private fun plan(ctx: Context) = JSONObject(request(ctx).readText())
    private fun target(ctx: Context) = plan(ctx).getString("activationName")
    private fun originals(ctx: Context) = DatabaseFileLifecycle.group(ctx.getDatabasePath("dailyflow.db"))
        .associate { it.name to BackupFormat.sha(it) }
    private fun store(ctx: Context) = File(ctx.filesDir, "backup-conflicts")
    private fun accessory(ctx: Context) = File(store(ctx), target(ctx) + ".zip")
    private fun queued(ctx: Context) = File(request(ctx).parentFile, plan(ctx).getString("archive"))
    private fun receipt(ctx: Context, planId: String) = File(request(ctx).parentFile, "completed-$planId.json")
    private fun native(ctx: Context, fault: (String) -> Unit = {}) = runBlocking {
        DamageRescue.perform(ctx, true, freeBytes = { Long.MAX_VALUE }, clock = clock, fault = fault)
    }
    private fun write(file: File, data: JSONObject) {
        assertFalse(file.exists())
        file.parentFile!!.mkdirs()
        file.outputStream().use { out -> out.write(data.toString(2).toByteArray()); out.fd.sync() }
    }
    private fun change(file: File, offset: Long = file.length() - 1) {
        assertTrue(file.isFile && offset in 0 until file.length())
        RandomAccessFile(file, "rw").use { binary ->
            binary.seek(offset)
            val value = binary.readUnsignedByte()
            binary.seek(offset); binary.write(value xor 1); binary.fd.sync()
        }
    }

    private data class Fixture(val ctx: Context, val id: String, val input: File, val snapshot: File)
    private suspend fun prepare(root: File, afterPreview: (File) -> Unit = {}): Fixture {
        val ctx = context(root)
        val db = DailyFlowDatabase.open(ctx)
        val m = manager(ctx, db)
        try {
            val repo = RoomTaskRepository(db, clock)
            val id = repo.create("SYNTHETIC publication", "incoming", day)
            repo.setCompleted(id, day, true)
            val input = File(ctx.cacheDir, "source.dfbackup")
            m.export(Uri.fromFile(input))
            repo.updateContent(id, day, "SYNTHETIC publication", "active", EditScope.SERIES)
            val preview = m.preview(Uri.fromFile(input))
            assertEquals(preview.sha256, BackupFormat.sha(m.retainedInputs().single()))
            afterPreview(input)
            assertTrue(m.restore(preview.token, true).activationPending)
            return Fixture(ctx, id, input, m.recentSnapshots().single())
        } finally { m.discardPreview(); db.close() }
    }

    private suspend fun completed(ctx: Context, id: String, selected: String) {
        assertFalse(ActiveDatabase.rescuePending(ctx))
        assertEquals(selected, ActiveDatabase.selectedName(ctx))
        assertTrue(ActiveDatabase.retired(ctx, "dailyflow.db"))
        val db = DailyFlowDatabase.open(ctx)
        try {
            BackupSchema.checkDatabase(db.openHelper.readableDatabase)
            assertEquals("active", db.taskDao().task(id)!!.note)
            val history = db.taskDao().dayState(id, day)!!
            assertTrue(history.completed)
            assertEquals(clock.millis(), history.updatedAt)
            assertEquals(1, db.taskDao().taskCount())
            val preserved = ConflictPreservation.active(ctx, db.openHelper.databaseName)!!
            val records = ConflictPreservation.validate(preserved)
            assertEquals(1, records.length())
            assertTrue(manager(ctx, db).retrySynchronizationResult().completed)
        } finally { db.close() }
    }

    @Test fun changedExternalInputDoesNotReplaceVerifiedPrivateBytes() = runBlocking {
        var approvedHash = ""
        val p = prepare(fresh()) { file -> approvedHash = BackupFormat.sha(file); change(file) }
        assertNotEquals(approvedHash, BackupFormat.sha(p.input))
        val before = originals(p.ctx)
        val archived = File(p.ctx.filesDir, "data-backups/recovery-inputs/$approvedHash.dfbackup")
        assertEquals(approvedHash, BackupFormat.sha(archived))
        val changedHash = BackupFormat.sha(p.input)
        val selected = native(p.ctx).activatedDatabase
        assertEquals(changedHash, BackupFormat.sha(p.input))
        assertEquals(approvedHash, BackupFormat.sha(archived))
        assertEquals(before, originals(p.ctx))
        completed(p.ctx, p.id, selected)
    }

    @Test fun mutatedExtractedPreviewAttachmentCannotQueue() = runBlocking {
        val p = prepare(fresh())
        completed(p.ctx, p.id, native(p.ctx).activatedDatabase)
        val db = DailyFlowDatabase.open(p.ctx)
        val m = manager(p.ctx, db)
        try {
            val backup = File(p.ctx.cacheDir, "with-conflict.dfbackup")
            m.export(Uri.fromFile(backup))
            val preview = m.preview(Uri.fromFile(backup))
            assertNotNull(preview.manifest.conflictBundleSha256)
            val extracted = File(p.ctx.filesDir, "database-lifecycle/stages/" + preview.token + "/input/conflicts.zip")
            assertEquals(preview.manifest.conflictBundleSha256, BackupFormat.sha(extracted))
            change(extracted)
            assertTrue(runCatching { m.restore(preview.token, true) }.exceptionOrNull() is BackupFailure)
            assertFalse(ActiveDatabase.rescuePending(p.ctx))
            assertEquals(preview.sha256, BackupFormat.sha(backup))
            assertEquals(preview.sha256, BackupFormat.sha(m.retainedInputs().single { it.nameWithoutExtension == preview.sha256 }))
        } finally { m.discardPreview(); db.close() }
    }

    @Test fun mutationOfSyncedPrivateCopyBlocksAndRetryKeepsPartial() = runBlocking {
        val p = prepare(fresh())
        val before = originals(p.ctx)
        var damaged: File? = null
        val failure = runCatching {
            native(p.ctx) { point ->
                if (point == "attachment-staging-verified") {
                    damaged = store(p.ctx).listFiles().orEmpty().single { it.extension == "partial" }
                    change(requireNotNull(damaged))
                }
            }
        }.exceptionOrNull()
        val altered = requireNotNull(damaged)
        val sha = BackupFormat.sha(altered)
        val id = plan(p.ctx).getString("id")
        assertTrue(failure is BackupFailure)
        assertEquals("dailyflow.db", ActiveDatabase.selectedName(p.ctx))
        assertFalse(accessory(p.ctx).exists())
        assertFalse(ActiveDatabase.retired(p.ctx, "dailyflow.db"))
        assertFalse(receipt(p.ctx, id).exists())
        assertEquals(before, originals(p.ctx))
        completed(p.ctx, p.id, native(p.ctx).activatedDatabase)
        assertEquals(sha, BackupFormat.sha(altered))
        assertTrue(receipt(p.ctx, id).isFile)
    }

    @Test fun activeOpenFailureRollsBackButRetainsThePlan() = runBlocking {
        val root = fresh()
        val p = prepare(root)
        val original = originals(p.ctx)
        val queuedSha = BackupFormat.sha(queued(p.ctx))
        val snapshot = BackupFormat.sha(p.snapshot)
        val preserved = File(root, "candidate-before-fault.db")
        val attempt = runCatching {
            native(p.ctx) { point ->
                if (point == "before-active-open") {
                    val file = p.ctx.getDatabasePath(target(p.ctx))
                    file.copyTo(preserved)
                    change(file, 0)
                }
            }
        }
        assertTrue(attempt.exceptionOrNull() is BackupFailure)
        assertTrue(preserved.isFile)
        val previous = plan(p.ctx)
        assertFalse(previous.getJSONObject("publication").getBoolean("verified"))
        assertEquals(original, originals(p.ctx))
        assertEquals("dailyflow.db", ActiveDatabase.selectedName(p.ctx))
        assertFalse(ActiveDatabase.retired(p.ctx, "dailyflow.db"))
        assertFalse(receipt(p.ctx, previous.getString("id")).exists())
        assertEquals(queuedSha, BackupFormat.sha(queued(p.ctx)))
        assertEquals(snapshot, BackupFormat.sha(p.snapshot))
        restoreFixtureCandidate(p.ctx, root)
        val selected = native(p.ctx).activatedDatabase
        assertEquals(previous.getString("activationName"), selected)
        completed(p.ctx, p.id, selected)
    }

    @Test fun lateAttachmentChangeDoesNotClearCommittedPlan() = runBlocking {
        val root = fresh()
        val p = prepare(root)
        val before = originals(p.ctx)
        val copy = File(root, "valid-before-cleanup.zip")
        val failure = runCatching {
            native(p.ctx) { point ->
                if (point == "before-request-cleanup") {
                    accessory(p.ctx).copyTo(copy)
                    change(accessory(p.ctx))
                }
            }
        }.exceptionOrNull()
        assertTrue(failure is BackupFailure)
        assertTrue(ActiveDatabase.rescuePending(p.ctx))
        assertTrue(plan(p.ctx).getJSONObject("publication").getBoolean("verified"))
        assertTrue(ActiveDatabase.retired(p.ctx, "dailyflow.db"))
        val ptr = File(p.ctx.filesDir, "active-data.json")
        val pointer = BackupFormat.sha(ptr)
        val changed = accessory(p.ctx)
        val changedSha = BackupFormat.sha(changed)
        val retained = File(root, "blocked-copy.zip")
        assertTrue(changed.renameTo(retained))
        copy.copyTo(changed)
        assertEquals(changedSha, BackupFormat.sha(retained))
        val result = native(p.ctx)
        assertEquals(pointer, BackupFormat.sha(ptr))
        assertEquals(before, originals(p.ctx))
        completed(p.ctx, p.id, result.activatedDatabase)
    }

    @Test fun concurrentActivationAndManagedOpenWaitForCommittedProof() = runBlocking {
        val p = prepare(fresh())
        var tested = false
        val result = native(p.ctx) { point ->
            if (point == "before-active-open") {
                val name = target(p.ctx)
                assertTrue(ActiveDatabase.rescuePending(p.ctx))
                assertFalse(ActiveDatabase.retired(p.ctx, "dailyflow.db"))
                assertTrue(runCatching { native(p.ctx) }.exceptionOrNull() is BackupFailure)
                val app = DailyFlowDatabase.open(p.ctx, name)
                try { assertTrue(runCatching { app.openHelper.readableDatabase }.exceptionOrNull() is BackupFailure) }
                finally { app.close() }
                tested = true
            }
        }
        assertTrue(tested)
        val ptr = File(p.ctx.filesDir, "active-data.json")
        val sha = BackupFormat.sha(ptr)
        assertTrue(runCatching { native(p.ctx) }.exceptionOrNull() is BackupFailure)
        assertEquals(sha, BackupFormat.sha(ptr))
        completed(p.ctx, p.id, result.activatedDatabase)
    }

    @Test fun stopAtPublicationBoundary() = runBlocking {
        val boundary = checkNotNull(System.getenv("DAILYFLOW_PUBLICATION_HALT"))
        val root = folder(boundary)
        assertFalse(root.exists())
        val p = prepare(root)
        val original = originals(p.ctx)
        val planId = plan(p.ctx).getString("id")
        val queuedSha = BackupFormat.sha(queued(p.ctx))
        val snapshotSha = BackupFormat.sha(p.snapshot)
        var cleanupPlan: JSONObject? = null
        fun stop(current: JSONObject = plan(p.ctx)) {
            val store = store(p.ctx)
            val staged = store.listFiles().orEmpty().associate { it.name to BackupFormat.sha(it) }
            write(File(root, "publication.json"), JSONObject().put("pid", Round2AuditSupport.pid)
                .put("point", boundary).put("id", p.id).put("planId", planId)
                .put("target", current.getString("activationName"))
                .put("published", ActiveDatabase.readSelection(p.ctx).name)
                .put("verified", current.getJSONObject("publication").getBoolean("verified"))
                .put("retired", ActiveDatabase.retired(p.ctx, "dailyflow.db"))
                .put("hasReceipt", receipt(p.ctx, planId).isFile).put("pending", ActiveDatabase.rescuePending(p.ctx))
                .put("originals", JSONObject(original)).put("staged", JSONObject(staged))
                .put("queued", queuedSha).put("input", BackupFormat.sha(p.input))
                .put("snapshot", p.snapshot.path).put("snapshotSha", snapshotSha))
            Runtime.getRuntime().halt(86)
        }
        val execution = runCatching {
            native(p.ctx) { hook ->
                if (boundary == "active-open-failed" && hook == "before-active-open") {
                    val candidate = p.ctx.getDatabasePath(target(p.ctx))
                    candidate.copyTo(File(root, "candidate-before-fault.db"))
                    change(candidate, 0)
                } else if (boundary == "after-cleanup" && hook == "before-request-cleanup") {
                    cleanupPlan = plan(p.ctx)
                } else if (hook == boundary) {
                    if (hook == "attachment-staging-started") {
                        val partial = store(p.ctx).listFiles().orEmpty().single { it.extension == "partial" }
                        partial.outputStream().use { out -> out.write(byteArrayOf(1, 2, 3)); out.fd.sync() }
                    }
                    stop()
                }
            }
        }
        if (boundary == "after-cleanup") {
            assertTrue(execution.isSuccess)
            assertFalse(ActiveDatabase.rescuePending(p.ctx))
            stop(requireNotNull(cleanupPlan))
        }
        assertEquals("active-open-failed", boundary)
        assertTrue(execution.exceptionOrNull() is BackupFailure)
        assertEquals("dailyflow.db", ActiveDatabase.selectedName(p.ctx))
        assertFalse(ActiveDatabase.retired(p.ctx, "dailyflow.db"))
        stop()
    }

    private fun restoreFixtureCandidate(ctx: Context, root: File) {
        val before = File(root, "candidate-before-fault.db")
        val target = ctx.getDatabasePath(target(ctx))
        assertEquals(plan(ctx).getString("activationSha256"), BackupFormat.sha(before))
        val corrupted = File(root, "candidate-after-fault.db")
        val previous = BackupFormat.sha(target)
        assertTrue(target.renameTo(corrupted))
        assertEquals(previous, BackupFormat.sha(corrupted))
        before.copyTo(target)
    }

    @Test fun reopenAfterPublicationBoundary() = runBlocking {
        val boundary = checkNotNull(System.getenv("DAILYFLOW_PUBLICATION_RESUME"))
        val root = folder(boundary)
        val witness = JSONObject(File(root, "publication.json").readText())
        val ctx = context(root)
        assertNotEquals(witness.getString("pid"), Round2AuditSupport.pid)
        val id = witness.getString("planId")
        assertEquals(witness.getBoolean("pending"), ActiveDatabase.rescuePending(ctx))
        if (witness.getBoolean("pending")) {
            val pending = plan(ctx)
            assertEquals(id, pending.getString("id"))
            assertEquals(witness.getString("target"), pending.getString("activationName"))
            assertEquals(witness.getBoolean("verified"), pending.getJSONObject("publication").getBoolean("verified"))
        }
        assertEquals(witness.getString("published"), ActiveDatabase.readSelection(ctx).name)
        assertEquals(witness.getBoolean("retired"), ActiveDatabase.retired(ctx, "dailyflow.db"))
        assertEquals(witness.getBoolean("hasReceipt"), receipt(ctx, id).isFile)
        val original = witness.getJSONObject("originals")
        val expected = original.keys().asSequence().associateWith(original::getString)
        val stages = witness.getJSONObject("staged")
        val expectedArtifacts = stages.keys().asSequence().associateWith(stages::getString)
        assertEquals(expected, originals(ctx))
        val archive = File(request(ctx).parentFile, "incoming-" + id + ".dfbackup")
        assertEquals(witness.getString("queued"), BackupFormat.sha(archive))
        val snapshot = File(witness.getString("snapshot"))
        assertEquals(witness.getString("snapshotSha"), BackupFormat.sha(snapshot))
        val input = File(ctx.cacheDir, "source.dfbackup")
        assertEquals(witness.getString("input"), BackupFormat.sha(input))
        for ((name, digest) in expectedArtifacts) assertEquals(digest, BackupFormat.sha(File(store(ctx), name)))
        if (boundary == "active-open-failed") restoreFixtureCandidate(ctx, root)
        val selected = if (witness.getBoolean("pending")) {
            native(ctx) { point ->
                if (witness.getString("published") == witness.getString("target"))
                    assertNotEquals("after-activation", point) // already published, do not republish
            }.activatedDatabase
        } else {
            val original = ActiveDatabase.readSelection(ctx)
            assertTrue(runCatching { native(ctx) }.exceptionOrNull() is BackupFailure)
            assertEquals(original, ActiveDatabase.readSelection(ctx))
            original.name
        }
        assertEquals(witness.getString("target"), selected)
        assertEquals(expected, originals(ctx))
        assertEquals(witness.getString("queued"), BackupFormat.sha(archive))
        assertEquals(witness.getString("input"), BackupFormat.sha(input))
        assertEquals(witness.getString("snapshotSha"), BackupFormat.sha(snapshot))
        for ((name, digest) in expectedArtifacts) assertEquals(digest, BackupFormat.sha(File(store(ctx), name)))
        assertTrue(receipt(ctx, id).isFile)
        completed(ctx, witness.getString("id"), selected)
        write(File(root, "resume.json"), JSONObject().put("pid", Round2AuditSupport.pid)
            .put("priorPid", witness.getString("pid")).put("planId", id).put("selected", selected)
            .put("originals", JSONObject(expected)).put("staged", JSONObject(expectedArtifacts))
            .put("queued", BackupFormat.sha(archive)).put("snapshotHash", BackupFormat.sha(snapshot)))
    }
}
