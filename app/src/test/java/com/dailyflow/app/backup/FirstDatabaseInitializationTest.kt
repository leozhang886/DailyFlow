package com.dailyflow.app.backup

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteFullException
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.data.TaskEntity
import com.dailyflow.app.reminders.ReminderAlarmEntity
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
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
class FirstDatabaseInitializationTest {
    @get:Rule val method = TestName()
    private val name = "dailyflow.db"
    private val day = LocalDate.of(2031, 2, 3)

    private fun context(id: String = method.methodName): Context {
        val root = File("build/f4", id.take(14) + "-" + id.hashCode().toUInt().toString(16)).absoluteFile
        return object : ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = File(root, "f").apply { mkdirs() }
            override fun getCacheDir() = File(root, "c").apply { mkdirs() }
            private val dbs get() = File(root, "d").apply { mkdirs() }
            override fun getDatabasePath(name: String) = File(dbs, name)
            override fun databaseList(): Array<String> = dbs.list() ?: emptyArray()
        }
    }

    private fun receipt(ctx: Context) = File(ctx.filesDir, "database-safety/first-initialization.json")
    private fun state(ctx: Context) = DatabaseFileLifecycle.read(receipt(ctx))
    private fun group(ctx: Context) = DatabaseFileLifecycle.group(ctx.getDatabasePath(name))
    private fun hashes(ctx: Context) = group(ctx).associate { it.name to BackupFormat.sha(it) }
    private fun row(id: String) = TaskEntity(id, "synthetic $id", "", day, createdAt = 1, updatedAt = 1)
    private fun record(ctx: Context, note: String) {
        val folder = File("build/fix4-evidence", method.methodName).apply { mkdirs() }
        val json = JSONObject().put("observation", note).put("files", JSONObject(hashes(ctx)))
            .put("pid", Round2AuditSupport.pid)
        if (receipt(ctx).isFile) json.put("receipt", JSONObject(receipt(ctx).readText()))
        FileOutputStream(File(folder, "observation.json")).use {
            it.write(json.toString(2).toByteArray(Charsets.UTF_8))
            it.fd.sync()
        }
    }

    private fun room(ctx: Context, available: () -> Long = { Long.MAX_VALUE }, fault: (String) -> Unit = {},
        create: ((SupportSQLiteDatabase, () -> Unit) -> Unit)? = null): DailyFlowDatabase {
        val preserving = PreservingOpenHelper(available, fault)
        val factory = if (create == null) preserving else object : SupportSQLiteOpenHelper.Factory {
            override fun create(cfg: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
                val original = cfg.callback
                val callback = object : SupportSQLiteOpenHelper.Callback(original.version) {
                    override fun onConfigure(db: SupportSQLiteDatabase) = original.onConfigure(db)
                    override fun onCreate(db: SupportSQLiteDatabase) = create(db) { original.onCreate(db) }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
                        original.onUpgrade(db, oldVersion, newVersion)
                    override fun onOpen(db: SupportSQLiteDatabase) = original.onOpen(db)
                }
                return preserving.create(SupportSQLiteOpenHelper.Configuration.builder(cfg.context)
                    .name(cfg.name).callback(callback).build())
            }
        }
        return Room.databaseBuilder(ctx, DailyFlowDatabase::class.java, name).openHelperFactory(factory).build()
    }

    private suspend fun reject(block: suspend () -> Unit): BackupFailure {
        try { block(); fail("operation unexpectedly succeeded") } catch (e: BackupFailure) { return e }
        error("unreachable")
    }

    private suspend fun space(ctx: Context, db: DailyFlowDatabase) {
        val e = reject { db.taskDao().taskCount() }
        assertEquals(FirstDatabaseInitialization.MESSAGE, e.explanation)
        assertEquals("RETRYABLE_SPACE", state(ctx).getString("state"))
        assertTrue(FirstDatabaseInitialization.retryPending(ctx))
        assertFalse(DatabaseOpenSafety.permanentlyBlocked(ctx, name))
    }

    private fun full(point: String) {
        if (point == "first-init-before-native-open") throw SQLiteFullException("synthetic early capacity failure")
    }

    private suspend fun seed(ctx: Context, alarmState: String? = null) {
        val db = room(ctx)
        try {
            db.taskDao().insertTask(row("existing"))
            if (alarmState != null) db.reminderDao().saveAlarm(
                ReminderAlarmEntity(taskId = "existing", date = day, dueAt = 1, token = "existing", state = alarmState))
        } finally { db.close() }
    }

    @Test fun freshRoomCreationIsVerifiedBeforeUse() = runBlocking<Unit> {
        val ctx = context()
        assertTrue(DatabaseFileLifecycle.groupAbsent(ctx.getDatabasePath(name)))
        val db = DailyFlowDatabase.open(ctx)
        try {
            assertEquals(0, db.taskDao().taskCount())
            assertEquals(7, db.openHelper.readableDatabase.version)
            BackupSchema.checkDatabase(db.openHelper.readableDatabase)
            assertEquals("COMPLETE", state(ctx).getString("state"))
            assertFalse(DatabaseOpenSafety.currentBlocked(ctx))
            record(ctx, "fresh verified Room")
        } finally { db.close() }
    }

    @Config(sdk = [35])
    @Test fun sdk35FirstInitializationCommitsRetryAndCompletionStates() = runBlocking<Unit> {
        val ctx = context()
        var capacity = 0L
        val db = room(ctx, available = { capacity })
        try {
            space(ctx, db)
            val operation = state(ctx).getString("operationId")
            capacity = Long.MAX_VALUE
            assertEquals(0, db.taskDao().taskCount())
            assertEquals("COMPLETE", state(ctx).getString("state"))
            assertEquals(operation, state(ctx).getString("operationId"))
            assertEquals(2, state(ctx).getInt("attempt"))
            assertTrue(listOf(".new", ".bak").all { DatabaseFileLifecycle.absent(File(receipt(ctx).path + it)) })
            db.taskDao().insertTask(row("sdk35-first-task"))
            assertEquals("sdk35-first-task", db.taskDao().task("sdk35-first-task")?.id)
            record(ctx, "SDK 35 retry and verified completion both persisted")
        } finally { db.close() }
    }

    @Test fun immediateFullHasNoDatabaseAndPersistsTypedReceipt() = runBlocking<Unit> {
        val ctx = context()
        val db = room(ctx, fault = ::full)
        try {
            space(ctx, db)
            assertTrue(group(ctx).isEmpty())
            assertEquals(0, state(ctx).getJSONArray("originals").length())
            record(ctx, "capacity failure before native open")
        } finally { db.close() }
    }

    @Test fun fullDuringSchemaRollsBackPartialDefinitions() = runBlocking<Unit> {
        val ctx = context()
        val db = room(ctx, create = { sql, _ ->
            sql.execSQL("CREATE TABLE synthetic_partial_schema (id INTEGER PRIMARY KEY)")
            throw SQLiteFullException("synthetic schema fault")
        })
        try { space(ctx, db); record(ctx, "Room creation transaction rolled back") } finally { db.close() }
        val retry = DailyFlowDatabase.open(ctx)
        try {
            assertEquals(0, retry.taskDao().taskCount())
            retry.openHelper.readableDatabase.query("SELECT 1 FROM sqlite_master WHERE name='synthetic_partial_schema'").use {
                assertFalse(it.moveToFirst())
            }
        } finally { retry.close() }
    }

    @Test fun fullDuringSyntheticInitialRowRollsBackSchemaAndSeed() = runBlocking<Unit> {
        val ctx = context()
        val db = room(ctx, create = { sql, create ->
            create()
            sql.execSQL("CREATE TABLE synthetic_seed (id INTEGER PRIMARY KEY)")
            sql.execSQL("INSERT INTO synthetic_seed VALUES (1)")
            throw SQLiteFullException("synthetic initial write fault")
        })
        try { space(ctx, db); record(ctx, "synthetic seed transaction rolled back") } finally { db.close() }
        val retry = DailyFlowDatabase.open(ctx)
        try {
            assertEquals(0, retry.taskDao().taskCount())
            retry.openHelper.readableDatabase.query("SELECT 1 FROM sqlite_master WHERE name='synthetic_seed'").use {
                assertFalse(it.moveToFirst())
            }
        } finally { retry.close() }
    }

    @Test fun exactVersionZeroMainCanBeReopenedAfterProof() = runBlocking<Unit> {
        val ctx = context()
        val db = room(ctx, create = { _, _ -> throw SQLiteFullException("synthetic after engine creates main") })
        try { space(ctx, db) } finally { db.close() }
        val raw = hashes(ctx)
        assertEquals(setOf(name), raw.keys)
        assertEquals(raw[name], state(ctx).getJSONArray("originals").getJSONObject(0).getString("sha256"))
        record(ctx, "version-zero raw main fingerprint")
        val retry = DailyFlowDatabase.open(ctx)
        try {
            assertEquals(0, retry.taskDao().taskCount())
            assertEquals("COMPLETE", state(ctx).getString("state"))
        } finally { retry.close() }
    }

    private suspend fun relatedFileBlocks(suffix: String) {
        val ctx = context()
        val db = room(ctx, fault = ::full)
        try { space(ctx, db) } finally { db.close() }
        val side = File(ctx.getDatabasePath(name).path + suffix).apply { writeBytes(byteArrayOf(17, 39, 91)) }
        val before = BackupFormat.sha(side)
        // Explicitly named Room also has to enforce the file guard.
        val retry = room(ctx)
        try {
            assertEquals(DatabaseOpenSafety.MESSAGE, reject { retry.taskDao().taskCount() }.explanation)
            assertEquals(before, BackupFormat.sha(side))
            assertFalse(ctx.getDatabasePath(name).exists())
            assertEquals("UNCONFIRMED", state(ctx).getString("state"))
            record(ctx, "unknown related file retained")
        } finally { retry.close() }
    }

    @Test fun walAppearingAfterFailureIsPreserved() = runBlocking<Unit> { relatedFileBlocks("-wal") }
    @Test fun shmAppearingAfterFailureIsPreserved() = runBlocking<Unit> { relatedFileBlocks("-shm") }

    @Test fun unexpectedMainCannotBecomeInitializationInput() = runBlocking<Unit> {
        val ctx = context()
        val db = room(ctx, fault = ::full)
        try { space(ctx, db) } finally { db.close() }
        val unrelated = ctx.getDatabasePath(name).apply { writeText("synthetic unknown file") }
        val before = BackupFormat.sha(unrelated)
        val retry = room(ctx)
        try {
            reject { retry.taskDao().taskCount() }
            assertEquals(before, BackupFormat.sha(unrelated))
            assertEquals("UNCONFIRMED", state(ctx).getString("state"))
            record(ctx, "unowned main unchanged")
        } finally { retry.close() }
    }

    @Test fun sameHelperCanRetryAfterCapacityReturns() = runBlocking<Unit> {
        val ctx = context()
        var capacity = 0L
        val db = room(ctx, available = { capacity })
        try {
            space(ctx, db)
            capacity = Long.MAX_VALUE
            assertEquals(0, db.taskDao().taskCount())
            assertEquals(2, state(ctx).getInt("attempt"))
            record(ctx, "same Room helper recovered")
        } finally { db.close() }
    }

    @Test fun twoNativeCapacityFailuresCanBeFollowedByThirdSuccess() = runBlocking<Unit> {
        val ctx = context()
        var remaining = 2
        val db = room(ctx, fault = { if (it == "first-init-before-native-open" && remaining-- > 0) full(it) })
        try {
            space(ctx, db)
            val operation = state(ctx).getString("operationId")
            space(ctx, db)
            assertEquals(operation, state(ctx).getString("operationId"))
            assertEquals(2, state(ctx).getInt("attempt"))
            assertEquals(0, db.taskDao().taskCount())
            assertEquals(3, state(ctx).getInt("attempt"))
            record(ctx, "two capacity failures and third success")
        } finally { db.close() }
    }

    @Test fun retryStillLowNeverAccessesNativeDatabase() = runBlocking<Unit> {
        val ctx = context()
        var low = true
        var native = 0
        val db = room(ctx, available = { if (low) 0 else Long.MAX_VALUE },
            fault = { if (it == "first-init-before-native-open") native++ })
        try {
            space(ctx, db)
            val before = BackupFormat.sha(receipt(ctx))
            space(ctx, db)
            assertEquals(0, native)
            assertEquals(before, BackupFormat.sha(receipt(ctx)))
            assertTrue(group(ctx).isEmpty())
            record(ctx, "insufficient capacity still reported without native open")
        } finally { db.close() }
    }

    @Test fun releasingFailedConnectionMakesLeaseAvailable() = runBlocking<Unit> {
        val ctx = context()
        val first = room(ctx, fault = ::full)
        try {
            space(ctx, first)
            DatabaseLease.acquire(ctx, name).use { it.requireHeld(ctx, name) }
            val second = DailyFlowDatabase.open(ctx)
            try { assertEquals(0, second.taskDao().taskCount()) } finally { second.close() }
            record(ctx, "failed connection released before retry")
        } finally { first.close() }
    }

    @Test fun hardExitAfterNativeCreationBeforeCompletion() = runBlocking<Unit> {
        check(System.getenv("DAILYFLOW_HALT_STAGE_TEST") == "86")
        val ctx = context("hard-exit")
        val db = room(ctx, fault = { if (it == "first-init-before-complete-record") {
            assertEquals("VERIFYING", state(ctx).getString("state"))
            record(ctx, "halt at the verified native database before recording completion")
            Runtime.getRuntime().halt(86)
        } })
        db.taskDao().taskCount()
        fail("process did not reach halt")
    }

    @Test fun anotherProcessRejectsInterruptedUnpublishedInitialization() = runBlocking<Unit> {
        val ctx = context("hard-exit")
        val before = JSONObject(File("build/fix4-evidence/hardExitAfterNativeCreationBeforeCompletion/observation.json").readText())
        assertNotEquals(before.getString("pid"), Round2AuditSupport.pid)
        assertEquals("VERIFYING", state(ctx).getString("state"))
        assertEquals(before.getJSONObject("files").toString(), JSONObject(hashes(ctx)).toString())
        reject { DailyFlowDatabase.open(ctx) }
        assertEquals(before.getJSONObject("files").toString(), JSONObject(hashes(ctx)).toString())
        record(ctx, "fresh JVM kept interrupted initialization bytes")
    }

    @Test fun tornFailureReceiptCannotAuthorizeRetry() = runBlocking<Unit> {
        val ctx = context()
        val db = room(ctx, fault = {
            full(it)
            if (it == "first-init-before-retry-record") {
                File(receipt(ctx).path + ".new").writeText("synthetic interrupted write")
                throw IOException("synthetic receipt failure")
            }
        })
        reject { db.taskDao().taskCount() }
        assertFalse(FirstDatabaseInitialization.retryPending(ctx))
        assertFalse(DatabaseOpenSafety.permanentlyBlocked(ctx, name))
        assertTrue(File(receipt(ctx).path + ".new").isFile)
        reject { DailyFlowDatabase.open(ctx) }
        record(ctx, "torn receipt kept with the original intent")
    }

    @Test fun verifiedNativeSchemaWithoutCompletionReceiptRemainsUnpublished() = runBlocking<Unit> {
        val ctx = context()
        var before = emptyMap<String, String>()
        val db = room(ctx, fault = { if (it == "first-init-before-complete-record") {
            before = hashes(ctx)
            throw IOException("synthetic completion record failure")
        } })
        reject { db.taskDao().taskCount() }
        assertTrue(before.isNotEmpty())
        assertEquals("VERIFYING", state(ctx).getString("state"))
        reject { DailyFlowDatabase.open(ctx) }
        reject { db.close() }
        assertEquals(before, hashes(ctx))
        record(ctx, "verified-but-unpublished bytes retained")
    }

    @Test fun existingDatabaseCapacityFailureUsesExistingPreflightRetry() = runBlocking<Unit> {
        val ctx = context()
        seed(ctx)
        val before = hashes(ctx)
        val prior = BackupFormat.sha(receipt(ctx))
        val db = room(ctx, fault = { if (it == "before-copy-check") throw SQLiteFullException("existing preflight space") })
        try {
            assertEquals(BackupDiskSpace.OPEN_MESSAGE, reject { db.taskDao().taskCount() }.explanation)
            assertFalse(FirstDatabaseInitialization.retryPending(ctx))
            assertEquals(before, hashes(ctx))
            assertEquals(prior, BackupFormat.sha(receipt(ctx)))
        } finally { db.close() }
        val retry = DailyFlowDatabase.open(ctx)
        try { assertEquals("existing", retry.taskDao().task("existing")?.id) } finally { retry.close() }
        record(ctx, "existing preflight path recovered original task")
    }

    @Test fun existingCorruptMainNeverEntersFirstInitialization() = runBlocking<Unit> {
        val ctx = context()
        seed(ctx)
        val main = ctx.getDatabasePath(name)
        java.io.RandomAccessFile(main, "rw").use { it.writeBytes("synthetic damaged header") }
        val before = hashes(ctx)
        val db = room(ctx)
        try {
            reject { db.taskDao().taskCount() }
            assertEquals(before, hashes(ctx))
            assertTrue(DatabaseOpenSafety.permanentlyBlocked(ctx, name))
            assertEquals("COMPLETE", state(ctx).getString("state"))
            record(ctx, "corrupt existing data retained")
        } finally { db.close() }
    }

    @Test fun unknownWalOfExistingDatabaseRemainsBlockedAndByteIdentical() = runBlocking<Unit> {
        val ctx = context()
        seed(ctx)
        File(ctx.getDatabasePath(name).path + "-wal").writeText("synthetic unknown WAL")
        val before = hashes(ctx)
        val db = room(ctx)
        try {
            reject { db.taskDao().taskCount() }
            assertEquals(before, hashes(ctx))
            assertTrue(DatabaseOpenSafety.permanentlyBlocked(ctx, name))
            record(ctx, "existing unknown WAL retained")
        } finally { db.close() }
    }

    private suspend fun preserveAlarm(value: String) {
        val ctx = context()
        seed(ctx, value)
        val db = DailyFlowDatabase.open(ctx)
        try {
            assertEquals(value, db.reminderDao().alarm()?.state)
            assertEquals(1, db.taskDao().taskCount())
            assertEquals("COMPLETE", state(ctx).getString("state"))
            record(ctx, "existing alarm state preserved")
        } finally { db.close() }
    }

    @Test fun restorePendingStateSurvivesOpen() = runBlocking<Unit> { preserveAlarm("RESTORE_PENDING") }
    @Test fun errorStateSurvivesOpen() = runBlocking<Unit> { preserveAlarm("ERROR") }

    @Test fun retryPreservesExternalArchiveAndOnlyRetainedInput() = runBlocking<Unit> {
        val ctx = context()
        val source = Room.inMemoryDatabaseBuilder(ctx, DailyFlowDatabase::class.java).build()
        val external = File(ctx.cacheDir, "synthetic-external.dfbackup")
        try {
            source.taskDao().insertTask(row("only-archive"))
            val json = File(ctx.cacheDir, "input.json")
            BackupFormat.pack(json, external, BackupFormat.snapshot(source, json))
        } finally { source.close() }
        val digest = BackupFormat.sha(external)
        val owned = File(StageFileLifecycle.retainedArchiveDirectory(ctx).apply { mkdirs() }, "$digest.dfbackup")
        external.copyTo(owned)
        val db = room(ctx, fault = ::full)
        try { space(ctx, db) } finally { db.close() }
        val retry = DailyFlowDatabase.open(ctx)
        try {
            assertEquals(0, retry.taskDao().taskCount())
            assertEquals(digest, BackupFormat.sha(external))
            assertEquals(digest, BackupFormat.sha(owned))
            record(ctx, "external and sole app-owned recovery input matched original SHA-256")
        } finally { retry.close() }
    }

    @Test fun firstTaskAfterRetrySurvivesDatabaseReopen() = runBlocking<Unit> {
        val ctx = context()
        val db = room(ctx, fault = ::full)
        try { space(ctx, db) } finally { db.close() }
        val retry = DailyFlowDatabase.open(ctx)
        try {
            assertEquals(0, retry.taskDao().taskCount())
            retry.taskDao().insertTask(row("after-retry"))
        } finally { retry.close() }
        val reopened = DailyFlowDatabase.open(ctx)
        try {
            assertEquals(1, reopened.taskDao().taskCount())
            assertEquals("after-retry", reopened.taskDao().task("after-retry")?.id)
            record(ctx, "first task persisted through physical reopen")
        } finally { reopened.close() }
    }

    @Test fun legacyPermanentMarkerHasNoRetryAuthority() = runBlocking<Unit> {
        val ctx = context()
        DatabaseOpenSafety.block(ctx, name, null, "NATIVE_OPEN_FAILED")
        val f = File(ctx.filesDir, "database-safety/blocked-${DatabaseLease.key(ctx, name)}.json")
        val before = BackupFormat.sha(f)
        reject { DailyFlowDatabase.open(ctx) }
        assertEquals(before, BackupFormat.sha(f))
        assertTrue(group(ctx).isEmpty())
        assertFalse(receipt(ctx).exists())
    }

    @Test fun completedSchemaHasOneIdentityAndNoSyntheticRowsAfterRetry() = runBlocking<Unit> {
        val ctx = context()
        val db = room(ctx, fault = ::full)
        try { space(ctx, db) } finally { db.close() }
        val retry = DailyFlowDatabase.open(ctx)
        try {
            assertEquals(0, retry.taskDao().taskCount())
            val sql = retry.openHelper.readableDatabase
            BackupSchema.checkDatabase(sql)
            sql.query("SELECT count(*) FROM room_master_table").use {
                assertTrue(it.moveToFirst()); assertEquals(1, it.getInt(0))
            }
            for (table in BackupSchema.tables) sql.query("SELECT count(*) FROM ${table.name}").use {
                assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(0))
            }
            assertEquals("COMPLETE", state(ctx).getString("state"))
            record(ctx, "one Room identity and no duplicate initial rows")
        } finally { retry.close() }
    }
}