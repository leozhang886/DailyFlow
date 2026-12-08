package com.dailyflow.app.backup

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ProviderInfo
import android.net.Uri
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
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
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class Round2IndependentDataAuditTest {
    private val day = LocalDate.of(2029, 4, 18)
    private val name = "dailyflow.db"
    private fun context(id: String): Context {
        val root = File("build/a2", id).absoluteFile
        return object : ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = File(root, "f").apply { mkdirs() }
            override fun getCacheDir() = File(root, "c").apply { mkdirs() }
            private val dbs get() = File(root, "d").apply { mkdirs() }
            override fun getDatabasePath(name: String) = File(dbs, name)
            override fun databaseList(): Array<String> = dbs.list() ?: emptyArray()
        }
    }
    private fun proof(name: String, data: JSONObject) {
        val directory = File("build/a2-evidence").apply { mkdirs() }
        File(directory, name).writeText(data.toString(2))
    }
    private fun hashes(main: File) = DatabaseFileLifecycle.group(main).associate { it.name to BackupFormat.sha(it) }
    private fun row(id: String) = TaskEntity(id, "independent synthetic $id", "", day, createdAt=1, updatedAt=1)
    private fun provider(ctx: Context, authority: String, source: File): Pair<Uri, BackupTestProvider> {
        val port = BackupTestProvider().apply {
            file = source
            denyWrite = true
            attachInfo(ctx, ProviderInfo().apply { this.authority = authority })
        }
        ShadowContentResolver.registerProviderInternal(authority, port)
        return Uri.parse("content://$authority/document/backup.dfbackup") to port
    }
    private suspend fun makeBackup(ctx: Context, destination: File, id: String) {
        val source = Room.inMemoryDatabaseBuilder(ctx, DailyFlowDatabase::class.java).build()
        try {
            source.taskDao().insertTask(row(id))
            val payload = File(ctx.cacheDir,"$id.json")
            BackupFormat.pack(payload, destination, BackupFormat.snapshot(source, payload))
        } finally { source.close() }
    }
    private suspend fun reject(block: suspend () -> Unit): BackupFailure {
        try { block(); fail("unexpected successful operation") } catch (e: BackupFailure) { return e }
        error("unexpected")
    }
    @Test fun providerBackupsSurviveValidationFailureCancellationSwitchAndActualRestore() = runBlocking<Unit> {
        val ctx = context("provider")
        val out = File("build/a2-evidence/provider").apply { check(mkdirs()) }
        val first = File(out,"first.dfbackup")
        val second = File(out,"second.dfbackup")
        val bad = File(out,"malformed.dfbackup").apply { writeText("synthetic invalid archive") }
        makeBackup(ctx, first, "recover-first")
        makeBackup(ctx, second, "restore-second")
        val initialHashes = listOf(first, second, bad).associate { it.name to BackupFormat.sha(it) }
        val (firstUri, firstPort) = provider(ctx, "round2-first", first)
        val (secondUri, _) = provider(ctx, "round2-second", second)
        val (badUri, _) = provider(ctx, "round2-bad", bad)
        val read = AndroidBackupDocuments(ctx)
        val live = DailyFlowDatabase.open(ctx)
        try {
            live.taskDao().insertTask(row("live-before"))
            val scheduler = RecordingScheduler()
            val notifier = RecordingNotifier()
            val sync = RestoreSynchronizer(live, File(ctx.filesDir,"a2-sync"),scheduler,notifier)
            val engine = ReminderEngine(live,scheduler,notifier,Clock.systemUTC(),recoverRestore=sync::ready)
            var stopAtStage = false
            var capacity = Long.MAX_VALUE
            var cancellationHit = false
            val manager = BackupManager(ctx,{live},{engine},{sync},availableBytes={capacity}) {
                if (stopAtStage && it == "stage-first-row") throw IOException("synthetic staging I/O")
            }
            val old = manager.preview(firstUri)
            assertEquals(1,manager.retainedInputs().size)
            val keep = manager.retainedInputs().single()
            assertTrue(keep.canonicalPath.startsWith(ctx.filesDir.canonicalPath + File.separator))
            assertNotEquals(first.canonicalFile, keep.canonicalFile)
            assertEquals(initialHashes[first.name], BackupFormat.sha(keep))
            reject { manager.preview(badUri) }
            assertEquals(1,manager.retainedInputs().size)
            stopAtStage = true
            reject { manager.preview(secondUri) }
            stopAtStage = false
            capacity = 0
            assertTrue(reject { manager.preview(secondUri) } is StorageSpaceFailure)
            capacity = Long.MAX_VALUE
            val job = async {
                val self = currentCoroutineContext().job
                manager.preview(secondUri) {
                    cancellationHit = true
                    self.cancel(CancellationException("audit cancels before copy"))
                }
            }
            try { job.await(); fail("preview cancellation must not return success") } catch (_: CancellationException) { }
            assertTrue(cancellationHit)
            assertEquals(1,manager.retainedInputs().size)
            val replacement = manager.preview(secondUri)
            assertEquals(initialHashes[second.name], replacement.sha256)
            assertTrue(reject { manager.merge(old.token) }.explanation.contains("失效"))
            manager.discardPreview()
            val providerReadAfterSwitch = read.read(firstUri).use(BackupFormat::digest)
            assertEquals(initialHashes[first.name],providerReadAfterSwitch)
            firstPort.denyRead = true
            reject { manager.preview(firstUri) }
            val active = manager.previewInternal(keep)
            assertNotEquals(old.token,active.token)
            assertEquals(old.sha256,active.sha256)
            val result = manager.restore(active.token, true)
            assertEquals(1,live.taskDao().taskCount())
            assertNotNull(live.taskDao().task("recover-first"))
            assertNull(live.taskDao().task("live-before"))
            assertNull(live.taskDao().task("restore-second"))
            val sql=live.openHelper.readableDatabase
            assertTrue(sql.query("PRAGMA integrity_check").use { it.moveToFirst() && it.getString(0)=="ok" && !it.moveToNext() })
            assertTrue(sql.query("PRAGMA foreign_key_check").use { !it.moveToFirst() })
            manager.discardPreview()
            assertEquals(initialHashes, listOf(first,second,bad).associate { it.name to BackupFormat.sha(it) })
            assertEquals(initialHashes[first.name],BackupFormat.sha(keep))
            assertEquals(2, manager.retainedInputs().size)
            proof("provider.json",JSONObject().put("externalHashes",JSONObject(initialHashes))
                .put("retainedHashes",JSONObject(manager.retainedInputs().associate { it.name to BackupFormat.sha(it) }))
                .put("uriReadAfterSwitch",providerReadAfterSwitch).put("providerDeniedBeforeRestore",true)
                .put("cancelled",cancellationHit).put("committedRestoreRows",live.taskDao().taskCount())
                .put("result",result.toString()).put("integrity","ok").put("foreignKeyViolations",0))
        } finally { live.close() }
    }

    @Test fun firstNativeCreationOnSqliteFullWritesRecoverableCapacityState() = runBlocking<Unit> {
        val ctx = context("quota-measured")
        val main = ctx.getDatabasePath(name)
        assertTrue(DatabaseFileLifecycle.groupAbsent(main))
        var onCreateEntries = 0
        var measuredPageCount = 0
        var sqliteFull = false
        val limited = object : SupportSQLiteOpenHelper.Factory {
            override fun create(cfg: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
            val original = cfg.callback
            val quota = object : SupportSQLiteOpenHelper.Callback(original.version) {
                override fun onConfigure(db: SupportSQLiteDatabase) {
                    original.onConfigure(db)

                }
                override fun onCreate(db: SupportSQLiteDatabase) {
                    onCreateEntries++
                    val current = db.query("PRAGMA page_count").use { check(it.moveToFirst());maxOf(1,it.getInt(0)) }
                    val applied = db.query("PRAGMA max_page_count=$current").use { check(it.moveToFirst());it.getInt(0) }
                    assertEquals(current,applied)
                    measuredPageCount=applied
                    try { original.onCreate(db) } catch (e: Exception) {
                        sqliteFull = BackupDiskSpace.isFull(e)
                        throw e
                    }
                }
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
                    original.onUpgrade(db,oldVersion,newVersion)
                override fun onOpen(db: SupportSQLiteDatabase) = original.onOpen(db)
            }
                return PreservingOpenHelper().create(SupportSQLiteOpenHelper.Configuration.builder(cfg.context)
                    .name(cfg.name).callback(quota).build())
            }
        }
        val limitedDb = Room.databaseBuilder(ctx,DailyFlowDatabase::class.java,name).openHelperFactory(limited).build()
        val first = runCatching { limitedDb.taskDao().taskCount() }
        val retry = runCatching { DatabaseOpenSafety.permanentlyBlocked(ctx,name) }.getOrDefault(true)
        val actual = hashes(main)
        val record = File(ctx.filesDir,"database-safety").listFiles().orEmpty()
            .filter { it.name.endsWith(".json") }.singleOrNull()?.let(DatabaseFileLifecycle::read)
        val copy = File("build/a2-evidence/quota-adjusted/quota-raw").apply { mkdirs() }
        for (file in DatabaseFileLifecycle.group(main)) file.copyTo(File(copy,file.name))
        proof("quota-adjusted/creation-quota.json",JSONObject().put("nativeCreateEntries",onCreateEntries)
            .put("nativeSqliteFull",sqliteFull).put("measuredPageCountLimit",measuredPageCount).put("exception",first.exceptionOrNull()?.toString())
            .put("permanentlyBlocked",retry).put("durableState",record).put("rawHashes",JSONObject(actual))
            .put("pid",Round2AuditSupport.pid))
        assertTrue("must have reached real Room schema creation under SQLite's own capacity cap",onCreateEntries>0)
        assertTrue("real schema creation must signal SQLITE_FULL",sqliteFull)
        assertTrue("failed creation cannot be presented as success",first.isFailure)
        assertFalse("a typed capacity failure on a proven fresh database must remain recoverable",retry)
    }
    @Test fun freshWorkerMustOpenAndWriteAfterCreationQuotaIsRemoved() = runBlocking<Unit> {
        val ctx = context("quota-measured")
        val first = JSONObject(File("build/a2-evidence/quota-adjusted/creation-quota.json").readText())
        assertTrue(first.getBoolean("nativeSqliteFull"))
        assertNotEquals(first.getString("pid"),Round2AuditSupport.pid)
        val control=DailyFlowDatabase.open(context("quota-control-measured"))
        try {
            assertEquals(0,control.taskDao().taskCount())
            control.taskDao().insertTask(row("independent-control"))
            assertEquals(1,control.taskDao().taskCount())
        } finally { control.close() }
        val before = hashes(ctx.getDatabasePath(name))
        val db=DailyFlowDatabase.open(ctx)
        val attempt=runCatching {
            assertEquals(0,db.taskDao().taskCount())
            db.taskDao().insertTask(row("first-after-release"))
            assertNotNull(db.taskDao().task("first-after-release"))
        }
        val after=hashes(ctx.getDatabasePath(name))
        proof("quota-adjusted/creation-cold-restart.json",JSONObject().put("pid",Round2AuditSupport.pid).put("quotaInstalled",false).put("unlimitedControlCreatedAndWrote",true)
            .put("reopenedAndWrote",attempt.isSuccess).put("error",attempt.exceptionOrNull()?.toString())
            .put("before",JSONObject(before)).put("after",JSONObject(after))
            .put("durablyBlocked",DatabaseOpenSafety.blocked(ctx,name)))
        try { assertTrue("fresh Room connection with no quota should open after the capacity fault: "+attempt.exceptionOrNull(),attempt.isSuccess) }
        finally { db.close() }
    }

    @Test fun existingDifferentDatabaseRevokesPriorDeletionReceiptAndKeepsExactBytes() = runBlocking<Unit> {
        val ctx = context("receipt")
        val live = DailyFlowDatabase.open(ctx)
        val source = File(ctx.cacheDir,"source.dfbackup")
        makeBackup(ctx,source,"stage-only")
        val staged: File
        val receipt: File
        val observed: JSONObject
        try {
            live.taskDao().insertTask(row("live-different"))
            val scheduler=RecordingScheduler()
            val notifier=RecordingNotifier()
            val sync=RestoreSynchronizer(live,File(ctx.filesDir,"sync-receipt"),scheduler,notifier)
            val engine=ReminderEngine(live,scheduler,notifier,Clock.systemUTC(),recoverRestore=sync::ready)
            val manager=BackupManager(ctx,{live},{engine},{sync},availableBytes={Long.MAX_VALUE})
            val preview=manager.preview(Uri.fromFile(source))
            staged=ctx.getDatabasePath("dfbackup-stage-"+preview.token+".db")
            assertTrue(staged.isFile)
            manager.discardPreview()
            receipt=File(DatabaseFileLifecycle.root(ctx),"cleanup/"+staged.name+".json")
            observed=DatabaseFileLifecycle.read(receipt)
            assertEquals("DELETED",observed.getString("state"))
            assertTrue(DatabaseFileLifecycle.groupAbsent(staged))
            assertNotNull(manager.storageReport().lastCleanup)
        } finally { live.close() }

        val sourceMain=ctx.getDatabasePath(name)
        assertEquals(listOf(sourceMain),DatabaseFileLifecycle.group(sourceMain))
        sourceMain.copyTo(staged)
        val reappeared=BackupFormat.sha(staged)
        val beforeScan=StorageInventory.read(ctx,Long.MAX_VALUE)
        assertNull(beforeScan.lastCleanup)
        val reopened=DailyFlowDatabase.open(ctx)
        try {
            assertEquals(1,reopened.taskDao().taskCount())
            assertEquals(reappeared,BackupFormat.sha(staged))
            val current=DatabaseFileLifecycle.read(receipt)
            assertEquals("QUARANTINED",current.getString("state"))
            assertNull(StorageInventory.read(ctx,Long.MAX_VALUE).lastCleanup)
            proof("reappeared-database.json",JSONObject().put("before",observed).put("after",current)
                .put("reappearedSha256",reappeared).put("fileRetained",staged.isFile)
                .put("reportedDeleted",false).put("liveRows",reopened.taskDao().taskCount()))
        } finally { reopened.close() }
    }}