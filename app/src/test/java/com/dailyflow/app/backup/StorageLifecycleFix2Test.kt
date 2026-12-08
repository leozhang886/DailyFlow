package com.dailyflow.app.backup

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.data.TaskEntity
import com.dailyflow.app.reminders.RecordingNotifier
import com.dailyflow.app.reminders.RecordingScheduler
import com.dailyflow.app.reminders.ReminderEngine
import java.io.File
import java.io.IOException
import java.time.Clock
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class StorageLifecycleFix2Test {
    private val context by lazy { isolatedMergeContext(ApplicationProvider.getApplicationContext<Context>(),"storage-life") }
    private val rescue get() = File(context.filesDir, "data-rescue")
    private val lifecycle get() = DatabaseFileLifecycle.root(context)
    private val backup get() = File(context.filesDir, "fixture.dfbackup")
    private val name = "dailyflow.db"
    private lateinit var db: DailyFlowDatabase
    private lateinit var manager: BackupManager
    private var fault: (String) -> Unit = {}

    @Before fun seed() = runBlocking<Unit> {
        db = DailyFlowDatabase.open(context)
        db.taskDao().insertTask(TaskEntity("original", "synthetic private title", "synthetic private note",
            LocalDate.of(2030,1,1), createdAt = 1, updatedAt = 1))
        wire()
        manager.export(Uri.fromFile(backup))
    }

    @After fun close() { db.close() }

    private fun wire() {
        val notifier = RecordingNotifier()
        val scheduler = RecordingScheduler()
        val sync = RestoreSynchronizer(db, File(context.filesDir, "test-sync"), scheduler, notifier)
        val engine = ReminderEngine(db, scheduler, notifier, Clock.systemUTC(), recoverRestore = sync::ready)
        manager = BackupManager(context, { db }, { engine }, { sync }, availableBytes = { Long.MAX_VALUE }) { fault(it) }
    }

    private fun reopen(injection: (String) -> Unit = {}) {
        db.close()
        db = Room.databaseBuilder(context, DailyFlowDatabase::class.java, name)
            .openHelperFactory(PreservingOpenHelper(fault = injection)).build()
        val sql = db.openHelper.readableDatabase
        sql.query("PRAGMA integrity_check").use { assertTrue(it.moveToFirst()); assertEquals("ok", it.getString(0)) }
        sql.query("SELECT count(*) FROM tasks").use { assertTrue(it.moveToFirst()); assertEquals(1, it.getInt(0)) }
        wire()
    }

    private fun seals() = rescue.listFiles().orEmpty().filter { it.name.startsWith("preflight-") }
    private fun record(name: String) = File(lifecycle, "cleanup/$name.json")
    private fun receipt(name: String) = DatabaseFileLifecycle.read(record(name))
    private fun retired() = rescue.listFiles().orEmpty().filter { it.name.startsWith("retired-preflight-") }
    private fun evidence(name: String, value: JSONObject) {
        File("build/fix2-storage", "$name.json").apply { parentFile!!.mkdirs(); writeText(value.toString()) }
    }

    @Test fun realInterruptionAfterOneMemberResumesOnNextRoomOpen() {
        repeat(5) { reopen() }
        reopen { if (it == "seal-after-member") throw IOException("injected unlink interruption") }
        val remaining = retired().single()
        val operation = remaining.name.removePrefix("retired-")
        val pending = receipt(operation)
        assertEquals("CLEANUP_PENDING", pending.getString("state"))
        val survivors = DatabaseFileLifecycle.inventory(remaining.listFiles()!!.toList())
        assertTrue(survivors.length() < pending.getJSONArray("files").length())
        reopen()
        assertTrue(retired().isEmpty())
        assertEquals(5, seals().size)
        val completed = receipt(operation)
        assertTrue(completed.getBoolean("resumed"))
        assertEquals("DELETED", completed.getString("state"))
        val hash = BackupFormat.sha(record(operation))
        reopen()
        assertEquals(hash, BackupFormat.sha(record(operation)))
        evidence("seal-member-interruption", JSONObject().put("pending", pending).put("remaining", survivors).put("complete", completed))
    }

    @Test fun changedRetiredMemberIsPreservedEvenWhenCompleteEquivalentSurvives() {
        repeat(5) { reopen() }
        reopen { if (it == "seal-after-retire") throw IOException("injected move boundary") }
        val remaining = retired().single()
        val operation = remaining.name.removePrefix("retired-")
        File(remaining, name).appendText("test changed retired data")
        val before = DatabaseFileLifecycle.inventory(remaining.listFiles()!!.toList()).toString()
        reopen()
        assertEquals(before, DatabaseFileLifecycle.inventory(remaining.listFiles()!!.toList()).toString())
        assertEquals("CLEANUP_PENDING", receipt(operation).getString("state"))
        assertEquals(5, seals().size)
    }

    @Test fun finishedUnlinkWithPendingReceiptIsReconciledWithoutRecreatingData() {
        repeat(5) { reopen() }
        reopen { if (it == "seal-before-final-record") throw IOException("simulated receipt write denied") }
        val interrupted = File(lifecycle, "cleanup").listFiles()!!.filter { it.name.startsWith("preflight-") }
            .single { DatabaseFileLifecycle.read(it).getString("state") == "CLEANUP_PENDING" }
        assertTrue(retired().isEmpty())
        reopen()
        val done = DatabaseFileLifecycle.read(interrupted)
        assertEquals("DELETED", done.getString("state"))
        assertTrue(done.getBoolean("resumed"))
        assertTrue(retired().isEmpty())
        evidence("seal-receipt-interruption", done)
    }

    @Test fun sameReplayHashWithDifferentCompanionInventoryCannotAuthorizeDeletion() {
        reopen()
        val distinct = seals().single()
        db.close()
        val original = File(distinct, name)
        val originalHash = BackupFormat.sha(original)
        val sidecar = File(distinct, "$name-wal").apply { writeBytes(byteArrayOf(0,2,3,4)) }
        val statusPath = File(distinct, "status.json")
        val status = DatabaseFileLifecycle.read(statusPath)
        val manifestPath = File(distinct, "seal-manifest.json")
        val manifest = DatabaseFileLifecycle.read(manifestPath)
        val sideHash = BackupFormat.sha(sidecar)
        manifest.getJSONArray("files").put(JSONObject().put("name", sidecar.name).put("originalBytes", sidecar.length())
            .put("sealedBytes", sidecar.length()).put("originalSha256", sideHash).put("sealedSha256", sideHash))
        DatabaseFileLifecycle.write(manifestPath, manifest)
        val manifestHash = BackupFormat.sha(manifestPath)
        File(distinct, "seal.sha256").writeText(manifestHash)
        DatabaseFileLifecycle.write(statusPath, status.put("manifestSha256", manifestHash))
        SealRetention.closed(distinct)
        db = DailyFlowDatabase.open(context)
        repeat(8) { reopen() }
        assertEquals(6, seals().size)
        assertEquals(originalHash, BackupFormat.sha(original))
        assertEquals(sideHash, BackupFormat.sha(sidecar))
        assertTrue(StorageInventory.read(context, Long.MAX_VALUE).groups.any {
            it.category == StorageClass.PROTECTED && it.reason == "DISTINCT_VERIFIED_HISTORY" && it.bytes > original.length()
        })
        assertTrue(seals().filter { it != distinct }.all {
            DatabaseFileLifecycle.read(File(it, "status.json")).getString("imageSha256") == status.getString("imageSha256")
        })
    }

    @Test fun restartFinishesStageReceiptAfterMainUnlinkAndKeepsIndependentInput() = runBlocking<Unit> {
        val preview = manager.preview(Uri.fromFile(backup))
        val stage = "dfbackup-stage-${preview.token}.db"
        val input = File(lifecycle, "stages/${preview.token}/input/data.json")
        val hash = BackupFormat.sha(input)
        fault = { if (it == "stage-after-unlink") throw IOException("interrupt after unlink") }
        manager.discardPreview()
        fault = {}
        assertFalse(context.getDatabasePath(stage).exists())
        assertEquals("CLEANUP_PENDING", receipt(stage).getString("state"))
        reopen()
        assertEquals("DELETED", receipt(stage).getString("state"))
        assertTrue(receipt(stage).getBoolean("resumed"))
        assertEquals(hash, BackupFormat.sha(input))
        evidence("stage-unlink-interruption", receipt(stage))
    }

    @Test fun uncertainCommitStaysProtectedWhileUnrelatedDuplicatesRemainBounded() = runBlocking<Unit> {
        val preview = manager.preview(Uri.fromFile(backup))
        val stage = context.getDatabasePath("dfbackup-stage-${preview.token}.db")
        val metadata = File(lifecycle, "stages/${preview.token}/state.json")
        // Legacy uncertain receipt is an upgrade input, not the new candidate commit.
        val prepared=BackupManager::class.java.getDeclaredField("prepared").apply{isAccessible=true}.get(manager) as PreparedImport
        val snapshot=File(manager.directory,"DailyFlow-pre-restore-00000000000000000001-00000000000000000000000000000001.dfbackup")
        manager.export(Uri.fromFile(snapshot))
        prepared.files.transition(StagePhase.COMMITTING,"legacy-uncertain",snapshot)
        fault = { if (it == "before-commit") throw IOException("test rollback at candidate commit boundary") }
        try { manager.restore(preview.token, true); fail("fault was not triggered") } catch (_: BackupFailure) { }
        fault = {}
        manager.discardPreview()
        val hash = BackupFormat.sha(stage)
        assertTrue(manager.recentSnapshots().contains(snapshot))
        val snapshotHash = BackupFormat.sha(snapshot)
        repeat(10) { reopen() }
        assertEquals(5, seals().size)
        assertEquals(hash, BackupFormat.sha(stage))
        assertEquals("COMMITTING", DatabaseFileLifecycle.read(metadata).getString("state"))
        assertEquals(snapshotHash, BackupFormat.sha(snapshot))
    }

    @Test fun repeatedFailuresRemainAccountedForAndDoNotAccumulateEqualSeals() = runBlocking<Unit> {
        val userHash = BackupFormat.sha(backup)
        val hashes = mutableMapOf<String, Map<String, String>>()
        val points = listOf("stage-created", "stage-first-row", "stage-written")
        repeat(18) { index ->
            val before = StageFileLifecycle.groupNames(context)
            fault = { if (it == points[index % points.size]) throw IOException("synthetic operation exit") }
            try { manager.preview(Uri.fromFile(backup)); fail("fault was not triggered") } catch (_: BackupFailure) { }
            fault = {}
            val added = (StageFileLifecycle.groupNames(context) - before).single()
            hashes[added] = Round2AuditSupport.hashes(context.getDatabasePath(added))
            reopen()
        }
        val report = manager.storageReport()
        assertTrue(report.complete)
        assertEquals(18, report.groups.count { it.category == StorageClass.ISOLATED && it.reason in setOf("CREATED", "WRITING", "VALIDATING") })
        assertEquals(5, report.groups.count { it.category == StorageClass.NORMAL_SEALS })
        assertTrue(report.groups.none { it.reason == "INTERRUPTED_PROOF_COPY" })
        assertTrue(report.groups.filter { it.category == StorageClass.ISOLATED }.sumOf { it.bytes } > 0)
        assertEquals(userHash, BackupFormat.sha(backup))
        hashes.forEach { (name, expected) -> assertEquals(expected, Round2AuditSupport.hashes(context.getDatabasePath(name))) }
        assertEquals("synthetic private title", db.taskDao().task("original")?.title)
        evidence("repeated-interruption-capacity", report.diagnostics())
    }

    @Test fun oneHundredHealthyPreflightsKeepUserBackupsAndFiveVerifiedGroups() = runBlocking<Unit> {
        val protected = File(manager.directory, "protected-user.dfbackup")
        backup.copyTo(protected)
        val userHash = BackupFormat.sha(backup)
        repeat(100) {
            val previous = seals().associateBy { it.name }
            reopen()
            // Model a process ending with the durable native-open proof, but without a close callback.
            for (seal in seals().filter { it.name !in previous }) {
                val marker = File(seal, "normal-close.json")
                assertEquals("OPENED", DatabaseFileLifecycle.read(marker).getString("state"))
            }
            for (seal in seals()) SealRetention.opened(seal)
        }
        val report = manager.storageReport()
        assertEquals(5, report.groups.count { it.category == StorageClass.NORMAL_SEALS })
        assertTrue(report.groups.none { it.reason == "INTERRUPTED_PROOF_COPY" })
        val ledger = File(lifecycle, "cleanup").listFiles().orEmpty().filter { it.name.startsWith("preflight-") }
        assertEquals(95, ledger.size)
        assertTrue(ledger.all { DatabaseFileLifecycle.read(it).getString("state") == "DELETED" })
        assertEquals(userHash, BackupFormat.sha(backup))
        assertEquals(userHash, BackupFormat.sha(protected))
        assertEquals("synthetic private title", db.taskDao().task("original")?.title)
        evidence("one-hundred-normal", report.diagnostics().put("verifiedRetirements", ledger.size)
            .put("protectedBackupSha256", userHash))
    }

    @Test fun insufficientSpaceLeavesExistingSealsAndLiveBytesIntact() {
        repeat(5) { reopen() }
        db.close()
        val database = context.getDatabasePath(name)
        val original = Round2AuditSupport.hashes(database)
        val before = seals().associateWith { group -> group.listFiles()!!.associate { it.name to BackupFormat.sha(it) } }
        db = Room.databaseBuilder(context, DailyFlowDatabase::class.java, name)
            .openHelperFactory(PreservingOpenHelper(availableBytes = { 0 })).build()
        try { db.openHelper.readableDatabase; fail("preflight must fail without space") } catch (_: BackupFailure) { }
        assertEquals(original, Round2AuditSupport.hashes(database))
        before.forEach { (group, files) -> assertEquals(files, group.listFiles()!!.associate { it.name to BackupFormat.sha(it) }) }
        assertTrue(DatabaseOpenSafety.currentBlocked(context))
        val report = StorageInventory.read(context, 0)
        assertTrue(report.lowSpace)
        assertTrue(report.groups.any { it.reason == "PINNED_OR_FAILED_SEAL" })
        evidence("low-space-preserved", report.diagnostics())
    }

    @Test fun externalProcessLeaseBlocksOperationAndCapacityReadUntilReleased() = runBlocking<Unit> {
        val operation = "dailyflow-backup-operation"
        val path = File(context.filesDir, "database-safety/locks/${DatabaseLease.key(context, operation)}.lock")
        assertTrue(path.isFile)
        val folder = File(context.cacheDir, "external-lock-fixture").apply { mkdirs() }
        val source = File(folder, "Holder.java").apply { writeText("""
            import java.io.RandomAccessFile;
            import java.nio.file.*;
            public class Holder {
                public static void main(String[] args) throws Exception {
                    try (var file = new RandomAccessFile(args[0], "rw"); var lock = file.getChannel().tryLock()) {
                        if (lock == null) throw new IllegalStateException();
                        Files.writeString(Path.of(args[1]), "locked");
                        for (int i = 0; i < 400 && !Files.exists(Path.of(args[2])); i++) Thread.sleep(50);
                    }
                }
            }
        """.trimIndent()) }
        val ready = File(folder, "ready")
        val stop = File(folder, "stop")
        val process = ProcessBuilder(File(System.getProperty("java.home"), "bin/java.exe").path,
            source.path, path.path, ready.path, stop.path)
            .redirectErrorStream(true).redirectOutput(File(folder, "process.log")).start()
        try {
            val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
            while (!ready.isFile && process.isAlive && System.nanoTime() < limit) Thread.sleep(50)
            assertTrue("independent JVM never acquired the operation lock", ready.isFile)
            assertTrue(manager.storageReport().operationLocked)
            try { manager.preview(Uri.fromFile(backup)); fail("parallel manager must refuse the operation") } catch (_: BackupFailure) { }
        } finally {
            stop.writeText("release")
            if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly()
        }
        assertEquals(0, process.exitValue())
        assertFalse(manager.storageReport().operationLocked)
        assertEquals(1L, manager.preview(Uri.fromFile(backup)).manifest.counts["tasks"])
        manager.discardPreview()
        evidence("external-process-lock", JSONObject().put("childExit", process.exitValue()).put("released", true))
    }

    @Test fun capacityAndDiagnosticReportProtectUserDataAndUseRealBytes() = runBlocking<Unit> {
        val protected = File(manager.directory, "user-copy.dfbackup")
        backup.copyTo(protected)
        val legacy = File(rescue, "unknown fixture").apply { parentFile!!.mkdirs(); writeText("SENSITIVE-FILENAME-AND-BYTES") }
        val preview = manager.preview(Uri.fromFile(backup))
        val stage = context.getDatabasePath("dfbackup-stage-${preview.token}.db")
        val info = StorageInventory.read(context, 1)
        assertTrue(info.lowSpace)
        assertTrue(info.groups.any { it.reason == "USER_OR_PRE_RESTORE_BACKUP" && it.bytes == protected.length() })
        assertTrue(info.groups.any { it.reason == "UNKNOWN_RESCUE_FILE" && it.bytes == legacy.length() })
        assertTrue(info.groups.any { it.category == StorageClass.ACTIVE && it.bytes >= stage.length() })
        val output = File(context.cacheDir, "diagnostic.json")
        manager.exportStorageReport(Uri.fromFile(output))
        val contents = output.readText()
        assertFalse(contents.contains("synthetic private"))
        assertFalse(contents.contains(legacy.name))
        assertFalse(contents.contains(protected.name))
        assertFalse(contents.contains(preview.token))
        assertEquals(BackupFormat.sha(backup), BackupFormat.sha(protected))
        assertTrue(stage.exists())
        manager.discardPreview()
        DatabaseLease.acquire(context, stage.name).close()
        evidence("sanitized-capacity", JSONObject(contents))
    }
}
