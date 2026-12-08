package com.dailyflow.app.backup

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.reminders.*
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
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
class DatabaseFileLifecycleTest {
    private val context by lazy { isolatedMergeContext(ApplicationProvider.getApplicationContext<Context>(),"file-life") }
    private val name = "dailyflow.db"
    private val clock = Clock.fixed(Instant.parse("2030-03-10T07:00:00Z"), ZoneOffset.UTC)
    private val lifecycle get() = File(context.filesDir, "database-lifecycle")
    private val userBackup get() = File(context.filesDir, "user/owned.dfbackup")
    private val main get() = context.getDatabasePath(name)
    private lateinit var db: DailyFlowDatabase
    private lateinit var manager: BackupManager
    private var fault: (String) -> Unit = {}

    @Before fun seed() {
        db = DailyFlowDatabase.open(context, name)
        manager = manager { fault(it) }
        val sql = db.openHelper.writableDatabase
        sql.beginTransaction()
        try {
            sql.execSQL("INSERT INTO categories VALUES('a','First'),('b','Second')")
            repeat(120) { i ->
                sql.execSQL("INSERT INTO tasks(id,title,note,startDate,categoryId,sortOrder,createdAt,updatedAt,priority,stateRevision) VALUES(?,?,?,0,?,0,1,1,0,0)",
                    arrayOf("task-$i", "fixture $i", "synthetic note", if (i % 2 == 0) "a" else "b"))
            }
            sql.execSQL("INSERT INTO task_day_states VALUES('task-1',0,1,1),('task-2',0,0,1)")
            sql.execSQL("INSERT INTO recurrence_rules(taskId,frequency,interval,weekdayMask,untilDate) VALUES('task-1','DAILY',1,0,NULL)")
            sql.execSQL("INSERT INTO recurrence_versions(taskId,effectiveFrom,frequency,interval,weekdayMask,untilDate) VALUES('task-1',0,'DAILY',1,0,NULL)")
            sql.execSQL("INSERT INTO reminder_rules VALUES('task-1',1,720,0)")
            sql.execSQL("INSERT INTO reminder_deliveries VALUES('task-1',0,1,'DELIVERED')")
            sql.setTransactionSuccessful()
        } finally { sql.endTransaction() }
    }

    @After fun close() {
        try { db.close() } catch (_: BackupFailure) { /* Known corruption must keep its guard. */ }
    }

    private fun manager(injection: (String) -> Unit = {}): BackupManager {
        val scheduler = RecordingScheduler()
        val notifier = RecordingNotifier()
        val sync = RestoreSynchronizer(db, File(context.filesDir, "backup-sync"), scheduler, notifier, {}, clock)
        val engine = ReminderEngine(db, scheduler, notifier, clock, { ZoneOffset.UTC }, recoverRestore = sync::ready)
        return BackupManager(context, { db }, { engine }, { sync }, clock = clock, availableBytes = { Long.MAX_VALUE }, fault = injection)
    }

    private suspend fun export() {
        userBackup.parentFile!!.mkdirs()
        manager.export(Uri.fromFile(userBackup))
    }

    private fun stages() = File(lifecycle, "stages").listFiles().orEmpty().filter { it.isDirectory }.toSet()
    private fun state(stage: File) = JSONObject(File(stage, "state.json").readText())
    private fun path(stage: File) = context.getDatabasePath(state(stage).getString("database"))
    private fun isolation(stage: File) = JSONObject(File(lifecycle, "quarantine/${path(stage).name}.json").readText())
    private fun receipt(stage: File) = File(lifecycle, "cleanup/${path(stage).name}.json")
    private fun seals() = File(context.filesDir, "data-rescue").listFiles().orEmpty().filter { it.name.startsWith("preflight-") }
    private fun reopen() {
        db.close()
        db = DailyFlowDatabase.open(context, name)
        db.openHelper.readableDatabase
        manager = manager { fault(it) }
    }

    private fun record(id: String, vararg pairs: Pair<String, Any?>) {
        val result = JSONObject()
        pairs.forEach { (k, v) -> result.put(k, v) }
        File("build/file-lifecycle", "$id.json").apply { parentFile!!.mkdirs(); writeText(result.toString()) }
    }

    private suspend fun reject(block: suspend () -> Unit) {
        try { block(); fail("expected injected interruption") } catch (_: BackupFailure) { }
    }

    private suspend fun orphanAt(point: String, phase: StagePhase): File {
        if (!userBackup.isFile) export()
        val before = stages()
        fault = { if (it == point) throw IOException(point) }
        try { reject { manager.preview(Uri.fromFile(userBackup)) } } finally { fault = {} }
        val stage = (stages() - before).single()
        assertEquals(phase.name, state(stage).getString("state"))
        return stage
    }

    private fun integrity() {
        val sql = db.openHelper.readableDatabase
        assertEquals(6, sql.version)
        sql.query("PRAGMA integrity_check").use { assertTrue(it.moveToFirst()); assertEquals("ok", it.getString(0)); assertFalse(it.moveToNext()) }
        sql.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
    }

    private fun digest(): String {
        val text = BackupSchema.tables.filterNot { it.name == "reminder_alarm" }.joinToString("\n") { table ->
            db.openHelper.readableDatabase.query(table.selectSql).use { c ->
                buildList { while (c.moveToNext()) add(table.read(c)) }.toString()
            }
        }
        return text.byteInputStream().use(BackupFormat::digest)
    }

    private suspend fun preserveIncomplete(point: String, phase: StagePhase, id: String) {
        val before = digest()
        val stage = orphanAt(point, phase)
        val group = Round2AuditSupport.hashes(path(stage))
        assertTrue(group.isNotEmpty())
        reopen()
        assertEquals(group, Round2AuditSupport.hashes(path(stage)))
        assertEquals(before, digest())
        assertEquals(phase.name, isolation(stage).getString("observedPhase"))
        assertFalse(receipt(stage).exists())
        integrity()
        record(id, "phase" to phase.name, "liveDigest" to before, "files" to JSONObject(group), "inventory" to isolation(stage))
    }

    @Test fun crashImmediatelyAfterCreationRetainsEmptyStage() = runBlocking {
        preserveIncomplete("stage-created", StagePhase.CREATED, "A-created")
    }

    @Test fun crashDuringWriteRetainsRolledBackStageAndInput() = runBlocking {
        preserveIncomplete("stage-first-row", StagePhase.WRITING, "B-writing")
    }

    @Test fun crashAfterWritingBeforeValidationRetainsTheWholeStage() = runBlocking {
        preserveIncomplete("stage-written", StagePhase.VALIDATING, "C-validating")
    }

    @Test fun validatedUnreferencedStageIsRemovedAfterRestartWithVerifiedInputRetained() = runBlocking {
        val before = digest()
        val stage = orphanAt("stage-ready", StagePhase.READY)
        val staged = path(stage)
        val hash = BackupFormat.sha(staged)
        val input = File(stage, "input/data.json")
        val inputHash = BackupFormat.sha(input)
        reopen()
        assertFalse(staged.exists())
        assertEquals(inputHash, BackupFormat.sha(input))
        assertEquals(before, digest())
        integrity()
        val audit = JSONObject(receipt(stage).readText())
        assertEquals("DELETED", audit.getString("state"))
        assertEquals(hash, audit.getJSONArray("files").getJSONObject(0).getString("sha256"))
        record("D-ready", "audit" to audit, "liveDigest" to before, "verifiedInput" to inputHash)
    }

    @Test fun userBackupAndUserImportedOriginalSurviveMaintenance() = runBlocking {
        val stage = orphanAt("stage-ready", StagePhase.READY)
        val backupHash = BackupFormat.sha(userBackup)
        val original = File(manager.directory, "manual-keep.dfbackup")
        userBackup.copyTo(original)
        reopen()
        assertFalse(path(stage).exists())
        assertEquals(backupHash, BackupFormat.sha(userBackup))
        assertEquals(backupHash, BackupFormat.sha(original))
    }

    @Test fun unavailableOriginalKeepsVerifiedInputEvenAfterNormalClose() = runBlocking {
        export()
        val preview = manager.preview(Uri.fromFile(userBackup))
        val stage = stages().single { it.name == preview.token }
        val main = path(stage)
        val input = File(stage, "input/data.json")
        val hash = BackupFormat.sha(input)
        assertTrue(userBackup.delete()) // The test fixture simulates an external provider removing it.
        manager.discardPreview()
        assertFalse(main.exists())
        assertEquals(hash, BackupFormat.sha(input))
        val audit = JSONObject(receipt(stage).readText())
        assertEquals("DELETED", audit.getString("state"))
        record("missing-original", "audit" to audit, "verifiedInputRetained" to hash)
    }

    @Test fun activeRestorePreviewAndArchiveStayUsableDuringScan() = runBlocking {
        export()
        val preview = manager.preview(Uri.fromFile(userBackup))
        val stage = stages().single { it.name == preview.token }
        assertTrue(path(stage).exists())
        DatabaseFileLifecycle.maintain(context, name, db.openHelper.readableDatabase, null)
        assertTrue(path(stage).exists())
        assertFalse(receipt(stage).exists())
        val count = manager.merge(preview.token)
        assertEquals(0L, count.failed)
        manager.discardPreview()
        assertTrue(context.getDatabasePath("dfbackup-stage-${preview.token}.db").exists())
        assertEquals(preview.manifest.dataSha256,BackupFormat.sha(File(stage,"input/data.json")))
        assertTrue(ActiveDatabase.rescuePending(context)) // A durable pending plan keeps its independent input protected.
        assertTrue(count.activationPending); assertTrue(count.synchronizationPending)
    }

    private suspend fun retainForAlarm(alarmState: String) {
        val stage = orphanAt("stage-ready", StagePhase.READY)
        val hash = BackupFormat.sha(path(stage))
        db.reminderDao().saveAlarm(ReminderAlarmEntity(taskId = "fixture", date = java.time.LocalDate.now(clock),
            dueAt = 1, token = "synthetic", state = alarmState, detail = "fixture"))
        reopen()
        assertEquals(alarmState, db.reminderDao().alarm()?.state)
        assertEquals(hash, BackupFormat.sha(path(stage)))
        assertFalse(receipt(stage).exists())
        assertEquals("ACTIVE_DATABASE_OR_COMMIT_UNCONFIRMED", isolation(stage).getString("reason"))
    }

    @Test fun errorBlocksAutomaticCleanup() = runBlocking { retainForAlarm("ERROR") }

    @Test fun restorePendingBlocksAutomaticCleanup() = runBlocking { retainForAlarm("RESTORE_PENDING") }

    @Test fun externallyChangedOrUniqueStageIsQuarantined() = runBlocking {
        val stage = orphanAt("stage-ready", StagePhase.READY)
        val staged = path(stage)
        SQLiteDatabase.openDatabase(staged.path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("UPDATE tasks SET title='unique recoverable row' WHERE id='task-1'")
        }
        val hash = BackupFormat.sha(staged)
        reopen()
        assertEquals(hash, BackupFormat.sha(staged))
        assertEquals("DUPLICATE_OR_REMOVAL_NOT_CONFIRMED", isolation(stage).getString("reason"))
    }

    @Test fun mismatchedInputHashesPreventRemoval() = runBlocking {
        val stage = orphanAt("stage-ready", StagePhase.READY)
        val hash = BackupFormat.sha(path(stage))
        File(stage, "input/data.json").appendText("tamper")
        reopen()
        assertEquals(hash, BackupFormat.sha(path(stage)))
        assertEquals("DUPLICATE_OR_REMOVAL_NOT_CONFIRMED", isolation(stage).getString("reason"))
    }

    @Test fun shmWithoutWalIsInventoriedAndNotRemoved() = runBlocking {
        val stage = orphanAt("stage-ready", StagePhase.READY)
        val side = File(path(stage).path + "-shm").apply { writeText("synthetic isolated SHM") }
        val before = Round2AuditSupport.hashes(path(stage))
        reopen()
        assertEquals(before, Round2AuditSupport.hashes(path(stage)))
        val listing = isolation(stage).getJSONArray("files")
        assertEquals(2, listing.length())
        assertEquals(BackupFormat.sha(side), listing.getJSONObject(1).getString("sha256"))
        assertEquals(side.length(), listing.getJSONObject(1).getLong("bytes"))
        assertTrue(listing.getJSONObject(1).getLong("createdAt") > 0L)
        record("shm", "inventory" to isolation(stage))
    }

    private suspend fun retainWal(mismatch: Boolean) {
        val stage = orphanAt("stage-ready", StagePhase.READY)
        val staged = path(stage)
        val donor = context.getDatabasePath("clone.db")
        staged.copyTo(donor)
        SQLiteDatabase.openDatabase(donor.path, null, SQLiteDatabase.OPEN_READWRITE).use {
            assertTrue(it.enableWriteAheadLogging())
            it.rawQuery("PRAGMA wal_autocheckpoint=0", null).use { c -> while (c.moveToNext()) Unit }
            it.execSQL("UPDATE tasks SET title='committed in WAL' WHERE id='task-1'")
            Round2AuditSupport.files(donor).forEach { f ->
                f.copyTo(File(staged.path + f.name.removePrefix(donor.name)), overwrite = true)
            }
        }
        val wal = File(staged.path + "-wal")
        assertTrue(wal.length() > 32L)
        if (mismatch) RandomAccessFile(wal, "rw").use { f -> f.seek(24); val original = f.readByte(); f.seek(24); f.writeByte(original.toInt() xor 1) }
        val before = Round2AuditSupport.hashes(staged)
        reopen()
        assertEquals(before, Round2AuditSupport.hashes(staged))
        assertEquals("RELATED_FILES_PRESENT", isolation(stage).getString("reason"))
        if (!mismatch) {
            val proof = File(context.cacheDir, "wal-proof.db")
            WalEvidence.materialize(staged, wal, proof) { Long.MAX_VALUE }
            SQLiteDatabase.openDatabase(proof.path, null, SQLiteDatabase.OPEN_READONLY).use {
                it.rawQuery("SELECT title FROM tasks WHERE id='task-1'", null).use { c ->
                    assertTrue(c.moveToFirst()); assertEquals("committed in WAL", c.getString(0))
                }
            }
        }
        record(if (mismatch) "wal-mismatch" else "wal-committed", "inventory" to isolation(stage))
    }

    @Test fun committedWalAndShmAreKeptAsOneGroup() = runBlocking { retainWal(false) }

    @Test fun invalidWalGroupStaysByteIdentical() = runBlocking { retainWal(true) }

    @Test fun damagedLiveDatabaseDisablesAnyCleanup() = runBlocking {
        val stage = orphanAt("stage-ready", StagePhase.READY)
        val stageHash = BackupFormat.sha(path(stage))
        db.close()
        RandomAccessFile(main, "rw").use { it.seek(100); it.writeByte(0) }
        val damaged = BackupFormat.sha(main)
        db = DailyFlowDatabase.open(context, name)
        reject { db.openHelper.readableDatabase }
        assertEquals(damaged, BackupFormat.sha(main))
        assertEquals(stageHash, BackupFormat.sha(path(stage)))
        assertFalse(receipt(stage).exists())
    }

    private suspend fun interruptRestore(point: String, phase: StagePhase, committed: Boolean) {
        export()
        val backupHash = BackupFormat.sha(userBackup)
        val preview = manager.preview(Uri.fromFile(userBackup))
        val stage = stages().single { it.name == preview.token }
        db.openHelper.writableDatabase.execSQL("UPDATE tasks SET title='current live edit' WHERE id='task-3'")
        val before = digest()
        if (committed) {
            // Upgrade fixture: persist a real legacy COMMITTING receipt, then exercise
            // production receipt finalization. The new restore path never commits in place.
            val snapshot=File(manager.directory,"DailyFlow-pre-restore-00000000000000000001-00000000000000000000000000000001.dfbackup")
            manager.export(Uri.fromFile(snapshot))
            val prepared=BackupManager::class.java.getDeclaredField("prepared").apply{isAccessible=true}.get(manager) as PreparedImport
            val sync=RestoreSynchronizer(db,File(context.filesDir,"legacy-sync"),RecordingScheduler(),RecordingNotifier(),{},clock)
            val journal=sync.create(false)
            prepared.files.transition(StagePhase.COMMITTING,journal.token,snapshot)
            db.withTransaction { db.reminderDao().saveAlarm(journal);BackupSchema.checkDatabase(db.openHelper.writableDatabase) }
            fault = { if (it == point) throw CancellationException(point) }
            try {
                BackupManager::class.java.getDeclaredMethod("finishStageCommit",PreparedImport::class.java).apply{isAccessible=true}.invoke(manager,prepared)
                fail("expected legacy receipt interruption")
            } catch (e:java.lang.reflect.InvocationTargetException) { assertTrue(e.cause is CancellationException) }
            finally { fault={} }
        } else {
            fault = { if (it == point) throw CancellationException(point) }
            try { manager.restore(preview.token,true);fail("expected candidate interruption") }
            catch (_:CancellationException) {} finally {fault={}}
        }
        assertEquals(phase.name, state(stage).getString("state"))
        val snapshot = manager.recentSnapshots().single()
        val snapshotHash = BackupFormat.sha(snapshot)
        if(committed) assertEquals(snapshotHash, state(stage).getString("preRestoreSnapshotSha256"))
        else assertEquals("current live edit", db.taskDao().task("task-3")?.title)
        val expected = "current live edit" // The current original is never overwritten.
        if (committed) assertEquals("RESTORE_PENDING", db.reminderDao().alarm()?.state)
        else assertEquals(before, digest())
        manager.discardPreview()
        reopen()
        assertEquals(expected, db.taskDao().task("task-3")?.title)
        assertEquals("fixture 1",db.taskDao().task("task-1")?.title)
        val protected=db.taskDao().dayState("task-1",java.time.LocalDate.ofEpochDay(0))!!
        assertTrue(protected.completed);assertEquals(1L,protected.updatedAt)
        assertEquals(120, db.taskDao().taskCount())
        assertEquals(backupHash, BackupFormat.sha(userBackup))
        assertEquals(snapshotHash, BackupFormat.sha(snapshot))
        if(committed) assertTrue(path(stage).isFile)
        else {
            assertFalse(path(stage).exists())
            assertEquals("DELETED",JSONObject(receipt(stage).readText()).getString("state"))
            assertTrue(File(context.filesDir,"backup-merge").listFiles().orEmpty().isNotEmpty())
        }
        integrity()
        record(point, "phase" to phase.name, "liveTaskCount" to 120, "liveDigest" to digest(),
            "snapshot" to snapshotHash, "pending" to db.reminderDao().alarm()?.state, "isolation" to if(path(stage).exists()) isolation(stage) else JSONObject(receipt(stage).readText()))
    }

    @Test fun transactionInterruptionRollsBackAndKeepsSafetySnapshot() = runBlocking {
        interruptRestore("before-commit", StagePhase.READY, false)
    }

    @Test fun crashAfterSqlCommitBeforeMetadataKeepsPendingAndNeverReplacesAgain() = runBlocking {
        interruptRestore("stage-after-live-commit", StagePhase.COMMITTING, true)
    }

    @Test fun crashAfterCommittedMetadataKeepsPendingEvidence() = runBlocking {
        interruptRestore("stage-committed", StagePhase.COMMITTED, true)
    }

    @Test fun interruptedNormalCloseCanBeCleanedAfterRestart() = runBlocking {
        export()
        val preview = manager.preview(Uri.fromFile(userBackup))
        val stage = stages().single { it.name == preview.token }
        fault = { if (it == "stage-before-cleanup") throw IOException(it) }
        try { reject { manager.discardPreview() } } finally { fault = {} }
        assertEquals(StagePhase.CLEANUP_PENDING.name, state(stage).getString("state"))
        val hash = BackupFormat.sha(path(stage))
        reopen()
        assertFalse(path(stage).exists())
        val audit = JSONObject(receipt(stage).readText())
        assertEquals(hash, audit.getJSONArray("files").getJSONObject(0).getString("sha256"))
        record("F-cleanup-pending", "audit" to audit)
    }

    @Test fun twoManagersCannotRestoreConcurrently() = runBlocking {
        export()
        val second = manager()
        val firstToken = manager.preview(Uri.fromFile(userBackup)).token
        val secondToken = second.preview(Uri.fromFile(userBackup)).token
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        fault = { if (it == "before-commit") { entered.countDown(); check(finish.await(10, TimeUnit.SECONDS)) } }
        val ongoing = async(Dispatchers.IO) { manager.restore(firstToken, true) }
        try {
            assertTrue(withContext(Dispatchers.IO) { entered.await(10, TimeUnit.SECONDS) })
            reject { second.restore(secondToken, true) }
        } finally { finish.countDown() }
        val pending=ongoing.await();assertTrue(pending.activationPending);assertTrue(pending.synchronizationPending)
        assertEquals(1, manager.recentSnapshots().size)
        second.discardPreview()
        manager.discardPreview();db.close()
        val originals=Round2AuditSupport.hashes(main)
        DamageRescue.perform(context,true,freeBytes={Long.MAX_VALUE},clock=clock)
        assertEquals(originals,Round2AuditSupport.hashes(main))
        db=DailyFlowDatabase.open(context);manager=manager { fault(it) }
        assertEquals(120, db.taskDao().taskCount())
        second.discardPreview()
        manager.discardPreview()
    }

    @Test fun cleanupCannotRunWhileRestoreHoldsOperationLock() = runBlocking {
        val orphan = orphanAt("stage-ready", StagePhase.READY)
        val hash = BackupFormat.sha(path(orphan))
        val preview = manager.preview(Uri.fromFile(userBackup))
        val sqlite = db.openHelper.readableDatabase
        fault = { if (it == "before-commit") {
            DatabaseFileLifecycle.maintain(context, name, sqlite, null)
            assertEquals(hash, BackupFormat.sha(path(orphan)))
            assertFalse(receipt(orphan).exists())
        } }
        val pending=manager.restore(preview.token,true);assertTrue(pending.activationPending);assertTrue(pending.synchronizationPending)
        manager.discardPreview()
        db.close()
        val oldHashes=Round2AuditSupport.hashes(main)
        DamageRescue.perform(context,true,freeBytes={Long.MAX_VALUE},clock=clock)
        assertEquals(oldHashes,Round2AuditSupport.hashes(main))
        db=DailyFlowDatabase.open(context);manager=manager { fault(it) }
        assertTrue(manager.retrySynchronizationResult().completed)
        DatabaseFileLifecycle.maintain(context,ActiveDatabase.selectedName(context),db.openHelper.readableDatabase,null)
        // A retired source's stage is protected; a fresh active stage still cleans normally.
        assertEquals(hash,BackupFormat.sha(path(orphan)))
        assertFalse(receipt(orphan).exists())
        val fresh=manager.preview(Uri.fromFile(userBackup))
        val freshName="dfbackup-stage-${fresh.token}.db"
        assertTrue(context.getDatabasePath(freshName).exists())
        manager.discardPreview()
        assertFalse(context.getDatabasePath(freshName).exists())
        assertEquals("DELETED",JSONObject(File(lifecycle,"cleanup/$freshName.json").readText()).getString("state"))
        assertEquals(120, db.taskDao().taskCount())
    }

    @Test fun manualHoldAndDistinctOlderSealSurviveNormalRetention() {
        reopen()
        val distinct = seals().single()
        val original = BackupFormat.sha(File(distinct, name))
        db.openHelper.writableDatabase.execSQL("UPDATE tasks SET title='new distinct image' WHERE id='task-1'")
        reopen()
        val pinned = seals().single { it != distinct }
        File(pinned, "keep").writeText("manual hold")
        repeat(8) { reopen() }
        assertEquals(original, BackupFormat.sha(File(distinct, name)))
        assertTrue(File(pinned, "keep").isFile)
        assertEquals(7, seals().size)
    }

    @Test fun largeImportPreservesRelationsAndRoundTripKeyRecords() = runBlocking {
        val sql = db.openHelper.writableDatabase
        sql.beginTransaction()
        try {
            repeat(3000) { i ->
                sql.execSQL("INSERT INTO tasks(id,title,note,startDate,categoryId,sortOrder,createdAt,updatedAt,priority,stateRevision) VALUES(?,?,'',0,'b',0,1,1,0,0)",
                    arrayOf("large-$i", "synthetic $i"))
            }
            sql.setTransactionSuccessful()
        } finally { sql.endTransaction() }
        val before = digest()
        val stage = orphanAt("stage-ready", StagePhase.READY)
        reopen()
        assertFalse(path(stage).exists())
        assertEquals(3120, db.taskDao().taskCount())
        assertEquals(before, digest())
        integrity()
        record("large", "tasks" to 3120, "rowsDigest" to before, "integrity" to "ok", "foreignKeyViolations" to 0)
    }
}
