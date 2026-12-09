
package com.dailyflow.app.backup

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteFullException
import android.net.Uri
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.data.*
import com.dailyflow.app.domain.Frequency
import com.dailyflow.app.reminders.*
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestName
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class AuditFix3DataSafetyTest {
    @get:Rule val testName = TestName()
    private val evidence get() = File("build/fix3-storage", testName.methodName).apply { mkdirs() }
    private val day = LocalDate.of(2029, 6, 1)
    private val name = "dailyflow.db"

    private fun context(id: String): Context {
        val root = File("build/f3", id).absoluteFile
        return object : ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = File(root, "f").apply { mkdirs() }
            override fun getCacheDir() = File(root, "c").apply { mkdirs() }
            private val dbs get() = File(root, "d").apply { mkdirs() }
            override fun getDatabasePath(name: String) = File(dbs, name)
            override fun databaseList(): Array<String> = dbs.list() ?: emptyArray()
        }
    }

    private fun manager(ctx: Context, db: DailyFlowDatabase, fault: (String) -> Unit = {},
        documents: BackupDocuments = AndroidBackupDocuments(ctx)): BackupManager {
        val scheduler = RecordingScheduler()
        val notifier = RecordingNotifier()
        val sync = RestoreSynchronizer(db, File(ctx.filesDir, "sync"), scheduler, notifier)
        val engine = ReminderEngine(db, scheduler, notifier, Clock.systemUTC(), recoverRestore = sync::ready)
        return BackupManager(ctx, { db }, { engine }, { sync }, documents, availableBytes = { Long.MAX_VALUE }, fault = fault)
    }

    private fun row(id: String, category: String? = null) =
        TaskEntity(id, "synthetic " + id, "test only", day, categoryId = category, createdAt = 1, updatedAt = 2)

    private suspend fun populate(db: DailyFlowDatabase, id: String) {
        db.withTransaction {
            val tasks = db.taskDao()
            tasks.insertCategory(CategoryEntity("category", "synthetic group"))
            repeat(4) { tasks.insertTask(row("$id-$it", "category")) }
            tasks.insertRule(RecurrenceRuleEntity("$id-0", Frequency.DAILY, 1, 0, null))
            tasks.saveDayState(TaskDayStateEntity("$id-0", day.minusDays(1), true, 3))
            tasks.saveDayState(TaskDayStateEntity("$id-1", day, true, 3))
            db.reminderDao().saveRule(ReminderRuleEntity("$id-2", true, 490, 0))
        }
    }

    private suspend fun backup(ctx: Context, root: File, id: String): File {
        val db = Room.inMemoryDatabaseBuilder(ctx, DailyFlowDatabase::class.java).build()
        return try {
            populate(db, id)
            val json = File(root, "$id.json")
            File(root, "$id.dfbackup").also {
                BackupFormat.pack(json, it, BackupFormat.snapshot(db, json), Instant.parse("2029-06-01T10:00:00Z"))
            }
        } finally { db.close() }
    }

    private fun hashes(file: File) = DatabaseFileLifecycle.group(file).associate { it.name to BackupFormat.sha(it) }
    private fun input(ctx: Context, p: ImportPreview) =
        File(DatabaseFileLifecycle.root(ctx), "stages/" + p.token + "/input/data.json")

    private suspend fun failure(block: suspend () -> Unit): BackupFailure {
        try { block(); fail("operation unexpectedly succeeded") } catch (e: BackupFailure) { return e }
        error("unreachable")
    }

    private suspend fun snapshot(db: DailyFlowDatabase, label: String): JSONObject {
        val data = File(evidence, "$label.json")
        val counts = BackupFormat.snapshot(db, data)
        assertEquals(4L, counts.getValue("tasks"))
        assertEquals(2L, counts.getValue("task_day_states"))
        assertEquals(1L, counts.getValue("recurrence_rules"))
        assertEquals(1L, counts.getValue("reminder_rules"))
        assertEquals(1L, counts.getValue("categories"))
        assertEquals(row("live-2", "category"), db.taskDao().task("live-2"))
        return JSONObject().put("payload", BackupFormat.sha(data)).put("counts", JSONObject(counts))
    }

    @Test fun oneHundredSwitchesPreserveBothInputsAndInvalidateEveryOldToken() = runBlocking<Unit> {
        val ctx = context("hundred")
        val a = backup(ctx, evidence, "original")
        val b = backup(ctx, evidence, "next")
        val external = mapOf(a to BackupFormat.sha(a), b to BackupFormat.sha(b))
        val live = DailyFlowDatabase.open(ctx)
        try {
            populate(live, "live")
            val before = snapshot(live, "before")
            val raw = hashes(ctx.getDatabasePath(name))
            val manager = manager(ctx, live)
            var last = manager.preview(Uri.fromFile(a))
            val manifest = last.manifest
            val initial = input(ctx, last)
            val events = JSONArray()
            repeat(100) { i ->
                val old = last
                val oldInput = input(ctx, old)
                val file = if (i % 2 == 0) b else a
                last = manager.preview(Uri.fromFile(file))
                assertEquals(external.getValue(file), last.sha256)
                assertEquals(last.manifest.dataSha256, BackupFormat.sha(input(ctx, last)))
                assertEquals(old.manifest.dataSha256, BackupFormat.sha(oldInput))
                assertTrue(failure { manager.merge(old.token) }.explanation.contains("预览已失效"))
                assertFalse(ctx.getDatabasePath("dfbackup-stage-" + old.token + ".db").exists())
                assertEquals(external, external.keys.associateWith(BackupFormat::sha))
                events.put(JSONObject().put("switch", i + 1).put("retained", BackupFormat.sha(oldInput))
                    .put("next", last.sha256).put("external", JSONArray(external.values)))
            }
            assertEquals(manifest.dataSha256, BackupFormat.sha(initial))
            val retained = manager.retainedInputs().associateBy(BackupFormat::sha)
            assertEquals(external.values.toSet(), retained.keys)
            val reopened = manager.previewInternal(retained.getValue(external.getValue(a)))
            assertEquals(manifest, reopened.manifest)
            manager.discardPreview()
            assertEquals(before.toString(), snapshot(live, "after").toString())
            assertEquals(raw, hashes(ctx.getDatabasePath(name)))
            File(evidence, "switches.json").writeText(JSONObject().put("events", events)
                .put("live", before).put("databaseGroup", JSONObject(raw)).toString(2))
        } finally { live.close() }
    }

    @Test fun copyAndVerifiedPublicationFailuresRetainOriginalBytes() = runBlocking<Unit> {
        val ctx = context("fail")
        val a = backup(ctx, evidence, "original")
        val b = backup(ctx, evidence, "next")
        val hashes = listOf(a, b).associateWith(BackupFormat::sha)
        val live = DailyFlowDatabase.open(ctx)
        try {
            populate(live, "live")
            val before = snapshot(live, "before")
            var copyFails = false
            var publishFails = false
            val port = AndroidBackupDocuments(ctx)
            val docs = object : BackupDocuments by port {
                override fun read(uri: Uri): InputStream {
                    val input = port.read(uri)
                    if (!copyFails || uri != Uri.fromFile(b)) return input
                    return object : InputStream() {
                        private var calls = 0
                        override fun read() = error("bulk copy expected")
                        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                            if (++calls == 2) throw IOException("synthetic incomplete copy")
                            return input.read(bytes, offset, minOf(length, 20))
                        }
                        override fun close() = input.close()
                    }
                }
            }
            val manager = manager(ctx, live, documents = docs, fault = {
                if (it == "preview-before-input-publish" && publishFails) throw SQLiteFullException("synthetic full")
            })
            val initial = manager.preview(Uri.fromFile(a))
            copyFails = true
            failure { manager.preview(Uri.fromFile(b)) }
            copyFails = false
            publishFails = true
            assertTrue(failure { manager.preview(Uri.fromFile(b)) }.explanation.contains("空间不足"))
            assertEquals(initial.manifest.dataSha256, BackupFormat.sha(input(ctx, initial)))
            assertEquals(initial.sha256, BackupFormat.sha(manager.retainedInputs().single()))
            assertEquals(hashes, hashes.keys.associateWith(BackupFormat::sha))
            assertTrue(failure { manager.restore(initial.token, true) }.explanation.contains("预览已失效"))
            assertEquals(before.toString(), snapshot(live, "after").toString())
        } finally { live.close() }
    }

    @Test fun simultaneousPreviewsSerializeAndKeepBothValidatedArchives() = runBlocking<Unit> {
        val ctx = context("parallel")
        val a = backup(ctx, evidence, "first")
        val b = backup(ctx, evidence, "second")
        val sources = listOf(a, b).map(BackupFormat::sha).toSet()
        val live = DailyFlowDatabase.open(ctx)
        try {
            populate(live, "live")
            val before = snapshot(live, "before")
            val ready = CountDownLatch(1)
            val release = CountDownLatch(1)
            val port = AndroidBackupDocuments(ctx)
            val docs = object : BackupDocuments by port {
                override fun read(uri: Uri): InputStream {
                    if (uri == Uri.fromFile(a)) {
                        ready.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                    }
                    return port.read(uri)
                }
            }
            val manager = manager(ctx, live, documents = docs)
            val first = async(Dispatchers.IO) { manager.preview(Uri.fromFile(a)) }
            assertTrue(ready.await(10, TimeUnit.SECONDS))
            val second = async(Dispatchers.IO) { manager.preview(Uri.fromFile(b)) }
            release.countDown()
            val old = first.await()
            val fresh = second.await()
            assertTrue(failure { manager.merge(old.token) }.explanation.contains("预览已失效"))
            assertEquals(BackupFormat.sha(a), old.sha256)
            assertEquals(BackupFormat.sha(b), fresh.sha256)
            assertEquals(old.manifest.dataSha256, BackupFormat.sha(input(ctx, old)))
            assertEquals(fresh.manifest.dataSha256, BackupFormat.sha(input(ctx, fresh)))
            assertEquals(sources, manager.retainedInputs().map(BackupFormat::sha).toSet())
            assertEquals(before.toString(), snapshot(live, "after").toString())
            manager.discardPreview()
        } finally { live.close() }
    }

    @Test fun repeatedCapacityFailuresThenVerifiedReopenOrQuarantineChangedOriginal() = runBlocking<Unit> {
        for (mutate in listOf(false, true)) {
            val ctx = context("space-$mutate")
            val main = ctx.getDatabasePath(name)
            DailyFlowDatabase.open(ctx).let { db -> try { populate(db, "live") } finally { db.close() } }
            val before = hashes(main)
            var available = 0L
            var failProof = false
            val db = Room.databaseBuilder(ctx, DailyFlowDatabase::class.java, name)
                .openHelperFactory(PreservingOpenHelper({ available }) { point ->
                    if (failProof && point == "before-copy-check") throw SQLiteFullException("synthetic proof full")
                }).build()
            try {
                repeat(2) {
                    assertTrue(failure { db.taskDao().taskCount() } is StorageSpaceFailure)
                    assertEquals(before, hashes(main))
                    assertTrue(DatabaseOpenSafety.blocked(ctx, name))
                    assertFalse(DatabaseOpenSafety.permanentlyBlocked(ctx, name))
                }
                available = Long.MAX_VALUE
                failProof = true
                assertTrue(failure { db.taskDao().taskCount() } is StorageSpaceFailure)
                assertEquals(before, hashes(main))
                failProof = false
                if (mutate) {
                    val sidecar = File(main.path + "-wal").apply { writeText("synthetic changed WAL") }
                    val changed = hashes(main)
                    assertFalse(failure { db.taskDao().taskCount() } is StorageSpaceFailure)
                    assertEquals(changed, hashes(main))
                    assertTrue(sidecar.isFile)
                    assertTrue(DatabaseOpenSafety.permanentlyBlocked(ctx, name))
                } else {
                    snapshot(db, "reopened")
                    assertFalse(DatabaseOpenSafety.blocked(ctx, name))
                    db.taskDao().insertTask(row("new"))
                    assertEquals(5, db.taskDao().taskCount())
                }
                File(evidence, "space-$mutate.json").writeText(JSONObject().put("before", JSONObject(before))
                    .put("after", JSONObject(hashes(main))).put("blocked", DatabaseOpenSafety.blocked(ctx, name)).toString(2))
            } finally { db.close() }
        }
    }

    @Test fun fullDuringBackupAndDuringRestoreLeavesLiveRowsAndInputsVerifiable() = runBlocking<Unit> {
        val ctx = context("full-backup")
        // A restore must contain current completed history before testing a later write fault.
        val a = backup(ctx, evidence, "live")
        val archiveHash = BackupFormat.sha(a)
        val export = File(evidence, "export.dfbackup")
        val live = DailyFlowDatabase.open(ctx)
        try {
            populate(live, "live")
            val before = snapshot(live, "before")
            val raw = hashes(ctx.getDatabasePath(name))
            var at = "snapshot-start"
            val manager = manager(ctx, live, fault = { if (it == at) throw SQLiteFullException("synthetic full") })
            assertTrue(failure { manager.export(Uri.fromFile(export)) }.explanation.contains("空间不足"))
            assertFalse(export.exists())
            assertEquals(raw, hashes(ctx.getDatabasePath(name)))
            at = ""
            val preview = manager.preview(Uri.fromFile(a))
            at = "before-commit"
            assertTrue(failure { manager.restore(preview.token, true) }.explanation.contains("空间不足"))
            assertEquals(before.toString(), snapshot(live, "after").toString())
            assertEquals(archiveHash, BackupFormat.sha(a))
            assertEquals(archiveHash, BackupFormat.sha(manager.retainedInputs().single()))
            assertEquals(preview.manifest.dataSha256, BackupFormat.sha(input(ctx, preview)))
            val saved = manager.recentSnapshots().single()
            val snapshotHash = BackupFormat.sha(saved)
            assertEquals(4L, BackupFormat.unpack(saved, File(evidence, "checked-snapshot")).manifest.counts["tasks"])
            assertEquals(snapshotHash, BackupFormat.sha(saved))
            File(evidence, "rollback.json").writeText(JSONObject().put("original", archiveHash)
                .put("snapshot", snapshotHash).put("before", JSONObject(raw))
                .put("after", JSONObject(hashes(ctx.getDatabasePath(name)))).put("contents", before).toString(2))
            at = ""
            manager.discardPreview()
        } finally { live.close() }
        DailyFlowDatabase.open(ctx).let { reopened ->
            try { snapshot(reopened, "reopened") } finally { reopened.close() }
        }
    }

    @Test fun sqlitePageLimitRaisesFullWithoutFillingTheHostDisk() = runBlocking<Unit> {
        val ctx = context("full-sql")
        val live = DailyFlowDatabase.open(ctx)
        try {
            populate(live, "live")
            val before = snapshot(live, "before")
            val raw = hashes(ctx.getDatabasePath(name))
            fun value(sql: androidx.sqlite.db.SupportSQLiteDatabase, statement: String) = sql.query(statement).use {
                assertTrue(it.moveToFirst())
                it.getLong(0)
            }
            var full = false
            try {
                live.withTransaction {
                    val sql = live.openHelper.writableDatabase
                    val pages = value(sql, "PRAGMA page_count")
                    assertEquals(pages, value(sql, "PRAGMA max_page_count=$pages"))
                    try {
                        sql.execSQL("UPDATE tasks SET note=? WHERE id='live-0'", arrayOf("x".repeat(512000)))
                    } catch (e: android.database.sqlite.SQLiteException) {
                        full = BackupDiskSpace.isFull(e)
                        throw e
                    }
                }
            } catch (e: android.database.sqlite.SQLiteException) {
                if (!full) throw e
            } catch (e: IllegalStateException) {
                if (!full) throw e // SQLite may already have rolled back the transaction.
            }
            assertTrue("SQLite must signal SQLITE_FULL on its own write path", full)
            live.withTransaction {
                value(live.openHelper.writableDatabase, "PRAGMA max_page_count=1073741823")
            }
            assertEquals(before.toString(), snapshot(live, "after").toString())
            File(evidence, "sqlite-full.json").writeText(JSONObject().put("full", full)
                .put("before", JSONObject(raw)).put("after", JSONObject(hashes(ctx.getDatabasePath(name))))
                .put("contents", before).toString(2))
        } finally { live.close() }
        val reopened = DailyFlowDatabase.open(ctx)
        try {
            snapshot(reopened, "reopened")
            reopened.taskDao().insertTask(row("after-free"))
            assertEquals(5, reopened.taskDao().taskCount())
        } finally { reopened.close() }
    }

    @Test fun committedCloseRequiresAnAppOwnedArchiveBeforeRemovingDerivedInput() = runBlocking<Unit> {
        for (available in listOf(true, false)) {
            val ctx = context("committed-$available")
            val archive = backup(ctx, evidence, "source-$available")
            val originalSha = BackupFormat.sha(archive)
            val live = DailyFlowDatabase.open(ctx)
            try {
                populate(live, "live")
                val manager = manager(ctx, live)
                val preview = manager.preview(Uri.fromFile(archive))
                val staged = input(ctx, preview)
                val retained = manager.retainedInputs().single()
                assertEquals(originalSha, BackupFormat.sha(retained))
                // Legacy COMMITTED receipts still need the original ownership gate on upgrade.
                // New cold merges are covered by MergeRecoverySafetyTest and process recovery.
                val field=BackupManager::class.java.getDeclaredField("prepared").apply{isAccessible=true}
                val prepared=field.get(manager) as PreparedImport
                val scheduler=RecordingScheduler();val notifier=RecordingNotifier()
                val journal=RestoreSynchronizer(live,File(ctx.filesDir,"legacy-sync"),scheduler,notifier).create(false)
                prepared.files.transition(StagePhase.COMMITTING,journal.token)
                live.withTransaction {
                    for(table in BackupSchema.tables.filter{it.name !in setOf("categories","reminder_alarm")}) {
                        prepared.stage.openHelper.readableDatabase.query(table.selectSql).use{c->while(c.moveToNext())table.insert(live.openHelper.writableDatabase,table.read(c))}
                    }
                    BackupSchema.checkDatabase(live.openHelper.writableDatabase)
                }
                prepared.files.transition(StagePhase.COMMITTED)
                if (!available) {
                    val held = File(evidence, "withheld-synthetic.dfbackup")
                    assertFalse(held.exists())
                    assertTrue(retained.renameTo(held))
                    assertEquals(originalSha, BackupFormat.sha(held))
                }
                manager.discardPreview()
                assertEquals(originalSha, BackupFormat.sha(archive))
                assertEquals(8, live.taskDao().taskCount())
                assertFalse(ctx.getDatabasePath("dfbackup-stage-" + preview.token + ".db").exists())
                if (available) {
                    assertFalse(staged.parentFile!!.parentFile!!.exists())
                    assertEquals(originalSha, BackupFormat.sha(retained))
                    assertEquals(originalSha, manager.previewInternal(retained).sha256)
                    manager.discardPreview()
                } else {
                    assertEquals(preview.manifest.dataSha256, BackupFormat.sha(staged))
                }
            } finally { live.close() }
        }
    }

    @Test fun restoredStageWalInvalidatesTerminalReceiptWithoutTouchingBytes() = runBlocking<Unit> {
        val ctx = context("receipt")
        val archive = backup(ctx, evidence, "incoming")
        val externalHash = BackupFormat.sha(archive)
        DailyFlowDatabase.open(ctx).let { live ->
            try {
                populate(live, "live")
                val manager = manager(ctx, live)
                val p = manager.preview(Uri.fromFile(archive))
                val stageName = "dfbackup-stage-" + p.token + ".db"
                manager.discardPreview()
                val receipt = File(DatabaseFileLifecycle.root(ctx), "cleanup/$stageName.json")
                assertEquals("DELETED", DatabaseFileLifecycle.read(receipt).getString("state"))
                assertNotNull(manager.storageReport().lastCleanup)
                val side = File(ctx.getDatabasePath(stageName).path + "-wal").apply { writeText("synthetic restored sidecar") }
                val sha = BackupFormat.sha(side)
                assertNull(manager.storageReport().lastCleanup)
                live.close()
                DailyFlowDatabase.open(ctx).let { reopened ->
                    try { snapshot(reopened, "live-after") } finally { reopened.close() }
                }
                assertEquals("QUARANTINED", DatabaseFileLifecycle.read(receipt).getString("state"))
                assertEquals(sha, BackupFormat.sha(side))
                assertEquals(externalHash, BackupFormat.sha(archive))
                assertEquals(p.manifest.dataSha256, BackupFormat.sha(input(ctx, p)))
                File(evidence, "receipt.json").writeText(DatabaseFileLifecycle.read(receipt).toString(2))
            } finally { if (live.isOpen) live.close() }
        }
    }

    @Test fun killedWorkerDuringSwitchRetainsOriginalAndNewArchive() = runBlocking<Unit> {
        assumeTrue(System.getenv("DAILYFLOW_HALT_STAGE_TEST") == "86")
        val ctx = context("switch-kill")
        val a = backup(ctx, evidence, "old")
        val b = backup(ctx, evidence, "new")
        val live = DailyFlowDatabase.open(ctx)
        populate(live, "live")
        val manager = manager(ctx, live)
        try {
            val initial = manager.preview(Uri.fromFile(a))
            manager.preview(Uri.fromFile(b)) { progress ->
                if (progress.stage.startsWith("校验完成")) {
                    val proof = JSONObject().put("pid", Round2AuditSupport.pid).put("token", initial.token)
                        .put("inputs", JSONArray(managerHashes(ctx))).put("firstInput", BackupFormat.sha(input(ctx, initial)))
                        .put("live", JSONObject(hashes(ctx.getDatabasePath(name))))
                        .put("oldSource", BackupFormat.sha(a)).put("newSource", BackupFormat.sha(b))
                    FileOutputStream(File(evidence, "before-kill.json")).use {
                        it.write(proof.toString().toByteArray(Charsets.UTF_8))
                        it.fd.sync()
                    }
                    Runtime.getRuntime().halt(86)
                }
            }
            fail("isolated worker did not terminate")
        } finally { live.close() }
    }

    @Test fun nativeCloseSpaceFaultPreservesWalAndBlocksSameProcess() = runBlocking<Unit> {
        assumeTrue(System.getenv("DAILYFLOW_HALT_STAGE_TEST") == "86")
        val ctx = context("close-kill")
        val live = Room.databaseBuilder(ctx, DailyFlowDatabase::class.java, name)
            .openHelperFactory(PreservingOpenHelper({ Long.MAX_VALUE }) {
                if (it == "before-native-close") throw SQLiteFullException("synthetic full before checkpoint on close")
            }).build()
        populate(live, "live")
        val contents = snapshot(live, "before")
        val main = ctx.getDatabasePath(name)
        val before = hashes(main)
        assertTrue(name + "-wal" in before)
        assertTrue(name + "-shm" in before)
        try { live.close(); fail("injected close must fail") } catch (_: SQLiteFullException) { }
        assertEquals(before, hashes(main))
        assertTrue(DatabaseOpenSafety.permanentlyBlocked(ctx, name))
        assertEquals(BackupDiskSpace.CLOSE_MESSAGE, DatabaseOpenSafety.blockMessage(ctx, name))
        val proof = JSONObject().put("pid", Round2AuditSupport.pid).put("before", JSONObject(before)).put("contents", contents)
        FileOutputStream(File(evidence, "before-close-restart.json")).use {
            it.write(proof.toString().toByteArray(Charsets.UTF_8))
            it.fd.sync()
        }
        Runtime.getRuntime().halt(86)
    }

    @Test fun coldOpenAfterCloseSpaceFailureChecksRawWalAndReadsCommittedRows() = runBlocking<Unit> {
        assumeTrue(System.getenv("DAILYFLOW_VERIFY_STAGE_TEST") == "1")
        val ctx = context("close-kill")
        val prior = File(evidence.parentFile, "nativeCloseSpaceFaultPreservesWalAndBlocksSameProcess")
        val proof = JSONObject(File(prior, "before-close-restart.json").readText())
        assertNotEquals(proof.getString("pid"), Round2AuditSupport.pid)
        val before = proof.getJSONObject("before")
        assertEquals(before.keys().asSequence().associateWith { before.getString(it) }, hashes(ctx.getDatabasePath(name)))
        assertFalse(DatabaseOpenSafety.permanentlyBlocked(ctx, name))
        val live = DailyFlowDatabase.open(ctx)
        try {
            assertEquals(proof.getJSONObject("contents").toString(), snapshot(live, "reopened").toString())
            assertFalse(DatabaseOpenSafety.blocked(ctx, name))
            live.taskDao().insertTask(row("after-close-recovery"))
            assertEquals(5, live.taskDao().taskCount())
            File(evidence, "close-restart.json").writeText(proof.put("nextPid", Round2AuditSupport.pid).toString(2))
        } finally { live.close() }
    }

    private fun managerHashes(ctx: Context) = File(ctx.filesDir, "data-backups/recovery-inputs").listFiles()
        .orEmpty().filter { it.extension == "dfbackup" }.map(BackupFormat::sha).sorted()

    @Test fun independentRestartReopensRetainedInputAfterSwitchInterruption() = runBlocking<Unit> {
        assumeTrue(System.getenv("DAILYFLOW_VERIFY_STAGE_TEST") == "1")
        val ctx = context("switch-kill")
        val prior = File(evidence.parentFile, "killedWorkerDuringSwitchRetainsOriginalAndNewArchive")
        val proof = JSONObject(File(prior, "before-kill.json").readText())
        assertNotEquals(proof.getString("pid"), Round2AuditSupport.pid)
        val recorded = proof.getJSONObject("live")
        assertEquals(recorded.keys().asSequence().associateWith { recorded.getString(it) }, hashes(ctx.getDatabasePath(name)))
        assertEquals(proof.getJSONArray("inputs").toString(), JSONArray(managerHashes(ctx)).toString())
        assertEquals(proof.getString("oldSource"), BackupFormat.sha(File(prior, "old.dfbackup")))
        assertEquals(proof.getString("newSource"), BackupFormat.sha(File(prior, "new.dfbackup")))
        val live = DailyFlowDatabase.open(ctx)
        try {
            val before = snapshot(live, "reopened")
            val manager = manager(ctx, live)
            assertTrue(failure { manager.merge(proof.getString("token")) }.explanation.contains("预览已失效"))
            val selected = manager.retainedInputs().single { BackupFormat.sha(it) == proof.getString("oldSource") }
            val p = manager.previewInternal(selected)
            assertEquals(proof.getString("firstInput"), p.manifest.dataSha256)
            assertEquals(proof.getString("firstInput"), BackupFormat.sha(input(ctx, p)))
            assertEquals(proof.getString("oldSource"), BackupFormat.sha(selected))
            assertEquals(before.toString(), snapshot(live, "after").toString())
            manager.discardPreview()
            File(evidence, "after-restart.json").writeText(proof.put("newPid", Round2AuditSupport.pid).toString(2))
        } finally { live.close() }
    }
}
