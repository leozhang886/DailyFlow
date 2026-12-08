package com.dailyflow.app.backup

import android.app.Application
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.sqlite.SQLiteDatabase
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
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.time.Clock
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class IndependentStorageAuditTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<Context>()
    private val name = "dailyflow.db"
    private val main get() = ctx.getDatabasePath(name)
    private val day = LocalDate.of(2028, 2, 29)
    private val rescue get() = File(ctx.filesDir, "data-rescue")
    private val ledger get() = File(ctx.filesDir, "database-lifecycle/cleanup")
    private fun evidence(name: String) = File("build/independent-fix2-audit", name).apply { parentFile!!.mkdirs() }
    private fun result(name: String, row: JSONObject) = evidence("$name.json").writeText(row.toString(2))
    private fun dirs() = rescue.listFiles().orEmpty().filter { it.isDirectory && it.name.startsWith("preflight-") }
    private fun retired() = rescue.listFiles().orEmpty().filter { it.name.startsWith("retired-preflight-") }
    private fun hashes(main: File) = listOf("", "-wal", "-shm", "-journal")
        .map { File(main.path + it) }.filter { it.isFile }.associate { it.name to BackupFormat.sha(it) }

    private fun open(fault: (String) -> Unit = {}, bytes: () -> Long = { Long.MAX_VALUE }): DailyFlowDatabase =
        Room.databaseBuilder(ctx, DailyFlowDatabase::class.java, name)
            .openHelperFactory(PreservingOpenHelper(bytes, fault)).build()

    private fun record(id: String, date: LocalDate = day) =
        TaskEntity(id, "synthetic audit task", "", date, createdAt = 1, updatedAt = 1)

    private suspend fun seed(count: Int) {
        val db = open()
        try { repeat(count) { db.taskDao().insertTask(record("original-$it")) } }
        finally { db.close() }
    }

    private suspend fun read(count: Int, fault: (String) -> Unit = {}) {
        val db = open(fault)
        try {
            assertEquals(count, db.taskDao().taskCount())
            db.openHelper.readableDatabase.query("PRAGMA integrity_check").use {
                assertTrue(it.moveToFirst()); assertEquals("ok", it.getString(0)); assertFalse(it.moveToNext())
            }
        } finally { db.close() }
    }

    private fun manager(db: DailyFlowDatabase, fault: (String) -> Unit = {}): BackupManager {
        val scheduler = RecordingScheduler()
        val notifier = RecordingNotifier()
        val sync = RestoreSynchronizer(db, File(ctx.filesDir, "audit-sync"), scheduler, notifier)
        val engine = ReminderEngine(db, scheduler, notifier, Clock.systemUTC(), recoverRestore = sync::ready)
        return BackupManager(ctx, { db }, { engine }, { sync }, availableBytes = { Long.MAX_VALUE }, fault = fault)
    }

    private fun receiptGroups() = ledger.listFiles().orEmpty().filter { it.name.startsWith("preflight-") }
        .associate { it.name.removeSuffix(".json") to DatabaseFileLifecycle.read(it) }

    @Test fun independentHundredPreflightsAccountForEveryRealGroupAndReceipt() = runBlocking<Unit> {
        seed(7)
        val baseline = BackupFormat.sha(main)
        val safeBackup = File(ctx.filesDir, "data-backups/audit-user-retain.dfbackup").apply {
            parentFile!!.mkdirs()
            writeText("synthetic immutable user fixture")
        }
        val userSha = BackupFormat.sha(safeBackup)
        val all = mutableSetOf<String>()
        val events = JSONArray()
        repeat(100) { index ->
            val before = dirs().map { it.name }.toSet()
            read(7)
            val surviving = dirs()
            val names = surviving.map { it.name }.toSet()
            val new = (names - before).single()
            all.add(new)
            val group = surviving.single { it.name == new }
            assertEquals(baseline, BackupFormat.sha(File(group, name)))
            assertEquals(minOf(index + 1, 5), surviving.size)
            events.put(JSONObject().put("n", index + 1).put("new", new)
                .put("main", BackupFormat.sha(File(group, name))).put("survivors", JSONArray(names)))
        }
        val survivors = dirs().map { it.name }.toSet()
        val receipts = receiptGroups()
        assertEquals(all - survivors, receipts.keys)
        assertEquals(95, receipts.size)
        for ((key, entry) in receipts) {
            assertEquals("DELETED", entry.getString("state"))
            assertFalse(File(rescue, key).exists())
            assertFalse(File(rescue, "retired-$key").exists())
            val files = entry.getJSONArray("files")
            val raw = (0 until files.length()).map { files.getJSONObject(it) }.single { it.getString("name") == name }
            assertEquals(baseline, raw.getString("sha256"))
            val visited = mutableSetOf(key)
            var dest = entry.getString("retained")
            while (dest in receipts) {
                assertTrue(visited.add(dest))
                val next = receipts.getValue(dest)
                assertEquals(entry.getString("imageSha256"), next.getString("imageSha256"))
                dest = next.getString("retained")
            }
            assertTrue(dest in survivors)
        }
        assertEquals(userSha, BackupFormat.sha(safeBackup))
        assertEquals(baseline, BackupFormat.sha(main))
        assertTrue(retired().isEmpty())
        assertFalse(ctx.cacheDir.list().orEmpty().any { it.startsWith("dfguard-") || it.startsWith("dfstage-proof-") })
        result("hundred", JSONObject().put("events", events).put("receiptCount", receipts.size)
            .put("rawMainHash", baseline).put("userBackupHash", userSha).put("survivors", JSONArray(survivors)))
    }

    @Test fun distinctTaskCountsRemainAvailableAfterPruningOnlyEquivalentGroups() = runBlocking<Unit> {
        seed(1)
        read(1)
        val first = dirs().single()
        val oldHash = BackupFormat.sha(File(first, name))
        val updated = open()
        try { updated.taskDao().insertTask(record("second")); updated.taskDao().insertTask(record("third")) }
        finally { updated.close() }
        repeat(9) { read(3) }
        assertEquals(6, dirs().size)
        assertEquals(1, dirs().count { BackupFormat.sha(File(it, name)) == oldHash })
        val info = StorageInventory.read(ctx, Long.MAX_VALUE)
        assertEquals(5, info.groups.count { it.category == StorageClass.NORMAL_SEALS })
        assertEquals(1, info.groups.count { it.reason == "DISTINCT_VERIFIED_HISTORY" })
        result("different-task-counts", info.diagnostics())
    }

    @Test fun sameMainWithDifferentRealCommittedWalIsNeverRetiredAsEquivalent() = runBlocking<Unit> {
        val seed = DailyFlowDatabase.open(ctx, "independent-wal-seed.db")
        try { seed.taskDao().insertTask(record("base")) } finally { seed.close() }
        val source = ctx.getDatabasePath("independent-wal-seed.db")
        val captured = File("build/independent-fix2-audit/wal-forks").apply { mkdirs() }
        fun fork(label: String): File {
            val work = File(ctx.cacheDir, "$label.db")
            source.copyTo(work)
            val folder = File(captured, label).apply { mkdirs() }
            SQLiteDatabase.openDatabase(work.path, null, SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING).use { sqlite ->
                sqlite.rawQuery("PRAGMA wal_autocheckpoint=0", null).use { it.moveToFirst() }
                sqlite.execSQL("INSERT INTO tasks(id,title,note,startDate,sortOrder,createdAt,updatedAt,priority,stateRevision) VALUES(?,?,?,0,0,1,1,0,0)",
                    arrayOf(label, "synthetic committed WAL task", ""))
                for (suffix in listOf("", "-wal", "-shm")) {
                    File(work.path+suffix).copyTo(File(folder, name+suffix))
                }
            }
            return folder
        }
        val a = fork("wal-left")
        val b = fork("wal-right")
        assertEquals(BackupFormat.sha(File(a,name)), BackupFormat.sha(File(b,name)))
        assertNotEquals(BackupFormat.sha(File(a,"$name-wal")), BackupFormat.sha(File(b,"$name-wal")))
        val installed = mutableListOf<File>()
        for ((dir, id) in listOf(a to "wal-left", b to "wal-right")) {
            val prior = dirs().map { it.name }.toSet()
            for (suffix in listOf("", "-wal", "-shm")) File(dir, name+suffix).copyTo(File(main.path+suffix), overwrite = true)
            val db = open()
            try {
                assertEquals(2, db.taskDao().taskCount())
                assertNotNull(db.taskDao().task(id))
            } finally { db.close() }
            installed.add(dirs().single { it.name !in prior })
        }
        val raw = installed.map { hashes(File(it, name)) }
        repeat(8) { read(2) }
        assertEquals(raw, installed.map { hashes(File(it, name)) })
        assertEquals(2, installed.map { DatabaseFileLifecycle.read(File(it, "status.json")).getString("imageSha256") }.toSet().size)
        assertTrue(installed.none { it.name in receiptGroups() })
        result("wal-forks/observation", JSONObject().put("raw", JSONArray(raw.map(::JSONObject)))
            .put("distinctReplayHashes", 2).put("retained", installed.all { it.isDirectory }))
    }

    @Test fun permissionDeniedOnRetiredMemberPreventsFurtherUnlinkUntilLaterOpen() = runBlocking<Unit> {
        seed(4)
        repeat(5) { read(4) }
        read(4) { if (it == "seal-after-retire") throw IOException("audit interruption") }
        val target = retired().single()
        val raw = File(target, name)
        val hash = BackupFormat.sha(raw)
        val members = target.list()!!.sorted()
        val denySharedRead = Class.forName("com.sun.nio.file.ExtendedOpenOption").enumConstants
            .single { (it as Enum<*>).name == "NOSHARE_READ" } as java.nio.file.OpenOption
        Files.newByteChannel(raw.toPath(), StandardOpenOption.READ, denySharedRead).use {
            var rejected = false
            try { raw.inputStream().use { input -> input.read() } } catch (_: IOException) { rejected = true }
            assertTrue("NTFS sharing denial must be real", rejected)
            read(4)
            assertEquals(members, target.list()!!.sorted())
        }
        assertEquals(hash, BackupFormat.sha(raw))
        read(4)
        assertFalse(target.exists())
        val receipt = receiptGroups().getValue(target.name.removePrefix("retired-"))
        assertEquals("DELETED", receipt.getString("state"))
        assertTrue(receipt.getBoolean("resumed"))
        result("permission-and-resume", JSONObject().put("readDeniedByWindows", true).put("membersWhileLocked", JSONArray(members))
            .put("unchangedMainHash", hash).put("resumed", receipt))
    }

    @Test fun cleanupLeaseRejectsBackupPreviewAndRestoreDuringDeletionWindow() = runBlocking<Unit> {
        seed(3)
        val donor = open()
        val archive = File(ctx.cacheDir, "race-source.dfbackup")
        val port = manager(donor)
        port.export(Uri.fromFile(archive))
        val preview = port.preview(Uri.fromFile(archive))
        donor.close()
        repeat(4) { read(3) }
        val results = JSONArray()
        var hit = false
        read(3) { point ->
            if (point != "seal-after-retire" || hit) return@read
            hit = true
            runBlocking {
                for ((operation, invoke) in listOf<Pair<String, suspend () -> Any>>(
                    "backup" to { port.export(Uri.fromFile(File(ctx.cacheDir, "denied.dfbackup"))) },
                    "preview" to { port.preview(Uri.fromFile(archive)) },
                    "restore" to { port.restore(preview.token, true) })) {
                    try { invoke(); fail("$operation bypassed lock") }
                    catch (_: BackupFailure) { results.put(operation) }
                }
            }
        }
        assertTrue(hit)
        assertEquals(3, results.length())
        assertFalse(File(ctx.cacheDir, "denied.dfbackup").exists())
        assertEquals(5, dirs().size)
        port.discardPreview()
        result("cleanup-contention", JSONObject().put("refused", results).put("liveTaskCount", 3))
    }

    @Test fun eighteenFailuresInventoryExactBytesAndProtectMissingOrDamagedMetadata() = runBlocking<Unit> {
        val live = open()
        var inject = ""
        val port = manager(live) { if (it == inject) throw IOException("audit stage fault") }
        val backup = File(ctx.cacheDir, "audit-interrupt.dfbackup")
        try {
            live.taskDao().insertTask(record("live"))
            port.export(Uri.fromFile(backup))
            val userSha = BackupFormat.sha(backup)
            val all = linkedMapOf<String, Map<String, String>>()
            val data = JSONArray()
            repeat(18) { i ->
                val before = StageFileLifecycle.groupNames(ctx)
                inject = listOf("stage-created", "stage-first-row", "stage-written")[i % 3]
                try { port.preview(Uri.fromFile(backup)); fail("fault was not hit") } catch (_: BackupFailure) { }
                inject = ""
                val new = (StageFileLifecycle.groupNames(ctx)-before).single()
                all[new] = hashes(ctx.getDatabasePath(new))
                val status = File(StageFileLifecycle.directory(ctx,new), "state.json")
                if (i == 3) assertTrue(status.delete())
                if (i == 11) status.writeText("not json")
                val report = port.storageReport()
                val rows = report.groups.filter { it.category == StorageClass.ISOLATED }
                assertEquals(i+1, rows.size)
                val expected = all.keys.sumOf { n ->
                    val folder = StageFileLifecycle.directory(ctx,n)!!
                    folder.walkTopDown().filter { it.isFile }.sumOf { it.length() } +
                        all.getValue(n).keys.sumOf { ctx.getDatabasePath(it).length() }
                }
                assertEquals(expected, rows.sumOf { it.bytes })
                data.put(JSONObject().put("attempt",i+1).put("groups",rows.size).put("bytes",expected))
            }
            live.close()
            repeat(2) { read(1) }
            all.forEach { (n,digests) -> assertEquals(digests, hashes(ctx.getDatabasePath(n))) }
            val after = StorageInventory.read(ctx, 0)
            assertTrue(after.lowSpace)
            assertEquals(2, after.groups.count { it.reason=="UNKNOWN_STAGE" })
            assertEquals(18, after.groups.count { it.category==StorageClass.ISOLATED })
            assertEquals(userSha, BackupFormat.sha(backup))
            result("eighteen", JSONObject().put("growth",data).put("afterRestart",after.diagnostics()))
        } finally { live.close() }
    }

    @Test fun diagnosticsUseContentUriAndKeepPrivatePayloadOutOnSuccessAndDeniedAccess() = runBlocking<Unit> {
        val live = open()
        try {
            live.taskDao().insertTask(record("private-fake-id").copy(title="private-fake-title", note="private-fake-note"))
            val protected = File(ctx.filesDir, "data-backups/private-fake-name.dfbackup").apply {
                parentFile!!.mkdirs()
                writeText("private-fake-payload")
            }
            val hash = BackupFormat.sha(protected)
            val provider = BackupTestProvider().apply {
                file = File(ctx.cacheDir, "diagnostic-target.json")
                attachInfo(ctx, ProviderInfo().apply { authority = "independent-storage-output" })
            }
            ShadowContentResolver.registerProviderInternal("independent-storage-output", provider)
            val uri = Uri.parse("content://independent-storage-output/doc/diagnostic")
            val port = manager(live)
            port.exportStorageReport(uri)
            val json = provider.file.readText()
            assertEquals(1, JSONObject(json).getInt("format"))
            assertFalse(json.contains("private-fake"))
            assertFalse(json.contains(ctx.filesDir.path))
            val success = BackupFormat.sha(provider.file)
            provider.denyWrite = true
            var rejected = false
            try { port.exportStorageReport(uri) } catch (_: Exception) { rejected = true }
            assertTrue(rejected)
            assertEquals(success, BackupFormat.sha(provider.file))
            provider.denyWrite = false
            provider.denyRead = true
            rejected = false
            try { port.exportStorageReport(uri) } catch (_: Exception) { rejected = true }
            assertTrue(rejected)
            assertEquals(hash, BackupFormat.sha(protected))
            assertEquals(1, live.taskDao().taskCount())
            result("diagnostic-content-uri", JSONObject().put("report", JSONObject(json))
                .put("readDeniedRejected", true).put("writeDeniedRejected", true))
        } finally { live.close() }
    }
    @Test fun aCompletedReceiptMustReconcileByteIdenticalRetiredMembersReappearingAfterRestart() = runBlocking<Unit> {
        seed(4)
        repeat(6) { read(4) }
        val (id, done) = receiptGroups().entries.single()
        assertEquals("DELETED", done.getString("state"))
        val target = File(rescue, "retired-$id").apply { mkdirs() }
        val old = File(target, name)
        File(dirs().first(), name).copyTo(old)
        val raw = done.getJSONArray("files").let { entries ->
            (0 until entries.length()).map { entries.getJSONObject(it) }.single { it.getString("name")==name }
        }
        assertEquals(raw.getString("sha256"), BackupFormat.sha(old))
        val report = StorageInventory.read(ctx, Long.MAX_VALUE)
        assertNull(report.lastCleanup)
        assertEquals(1, report.groups.count { it.reason=="RETIREMENT_RECHECK" })
        read(4)
        val stillRetired = target.exists()
        val finalState = receiptGroups().getValue(id).getString("state")
        result("terminal-receipt", JSONObject().put("priorState", "DELETED")
            .put("exactMemberSha256", raw.getString("sha256")).put("lastCleanupReported", report.lastCleanup != null)
            .put("retiredStillExistsAfterOpen", stillRetired).put("stateAfterOpen", finalState))
        assertFalse("A terminal receipt with surviving data must be reconciled or marked unconfirmed", stillRetired && finalState=="DELETED")
    }

    @Test fun capacityWarningMustCoverActualPreflightHeadroomAndSpaceRecovery() = runBlocking<Unit> {
        val live = open()
        try {
            repeat(450) { live.taskDao().insertTask(record("space-$it").copy(note="x".repeat(2500))) }
        } finally { live.close() }
        val before = hashes(main)
        val available = 9L * 1024L * 1024L
        val required = main.length()*2 + 8L*1024L*1024L
        assertTrue(required > available)
        val report = StorageInventory.read(ctx, available)
        val short = open(bytes = { available })
        var refused = false
        try { short.taskDao().taskCount() } catch (_: BackupFailure) { refused = true }
        finally { short.close() }
        assertTrue(refused)
        assertEquals(before, hashes(main))
        val plentiful = open()
        var stillRefused = false
        var taskCreateRefused = false
        var backupRefused = false
        val export = File(ctx.cacheDir, "audit-post-recovery.dfbackup")
        try {
            try { assertEquals(450, plentiful.taskDao().taskCount()) } catch (_: BackupFailure) { stillRefused = true }
            try { plentiful.taskDao().insertTask(record("space-recovered")) } catch (_: BackupFailure) { taskCreateRefused = true }
            try { manager(plentiful).export(Uri.fromFile(export)) } catch (_: BackupFailure) { backupRefused = true }
            if (!stillRefused) {
                assertEquals(record("space-recovered"), plentiful.taskDao().task("space-recovered"))
                assertEquals("x".repeat(2500), plentiful.taskDao().task("space-449")?.note)
            }
        } finally { plentiful.close() }
        result("actual-space-headroom", JSONObject().put("available", available).put("required", required)
            .put("warned", report.lowSpace).put("preflightRefused", refused)
            .put("stillRefusedAfterFreeingSpace", stillRefused).put("taskCreationRefused", taskCreateRefused)
            .put("backupRefused", backupRefused).put("exportFileExists", export.isFile).put("unchanged", true))
        assertTrue("The capacity warning must flag space below the next preflight requirement", report.lowSpace)
        assertFalse("Restored capacity must permit a safe verified retry", stillRefused)
        assertFalse(taskCreateRefused)
        assertFalse(backupRefused)
        assertTrue(export.isFile)
        read(451)
    }
}
