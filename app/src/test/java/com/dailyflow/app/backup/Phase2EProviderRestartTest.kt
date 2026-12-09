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
class Phase2EProviderRestartTest {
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
            assertTrue(result.activationPending)
            val original = ActiveDatabase.selectedName(ctx)
            val oldPath = ctx.getDatabasePath(original)
            live.close()
            val preserved = hashes(oldPath)
            val activated = DamageRescue.perform(ctx, true, freeBytes = { Long.MAX_VALUE })
            assertNotEquals(original, activated.activatedDatabase)
            assertEquals(activated.activatedDatabase, ActiveDatabase.selectedName(ctx))
            assertEquals(preserved, hashes(oldPath))
            val restored = DailyFlowDatabase.open(ctx)
            val combinedCount = try {
                assertEquals(2, restored.taskDao().taskCount())
                assertNotNull(restored.taskDao().task("recover-first"))
                assertNotNull(restored.taskDao().task("live-before"))
                assertNull(restored.taskDao().task("restore-second"))
                assertEquals(7, restored.openHelper.readableDatabase.version)
                BackupSchema.checkDatabase(restored.openHelper.readableDatabase)
                restored.taskDao().taskCount()
            } finally { restored.close() }
            manager.discardPreview()
            assertEquals(initialHashes, listOf(first,second,bad).associate { it.name to BackupFormat.sha(it) })
            assertEquals(initialHashes[first.name],BackupFormat.sha(keep))
            assertEquals(2, manager.retainedInputs().size)
            proof("provider.json",JSONObject().put("externalHashes",JSONObject(initialHashes))
                .put("retainedHashes",JSONObject(manager.retainedInputs().associate { it.name to BackupFormat.sha(it) }))
                .put("uriReadAfterSwitch",providerReadAfterSwitch).put("providerDeniedBeforeRestore",true)
                .put("cancelled",cancellationHit).put("committedRestoreRows",combinedCount)
                .put("result",result.toString()).put("integrity","ok").put("foreignKeyViolations",0))
        } finally { live.close() }
    }

}
