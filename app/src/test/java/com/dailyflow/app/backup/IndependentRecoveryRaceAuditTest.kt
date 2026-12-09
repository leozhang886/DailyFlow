package com.dailyflow.app.backup

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ProviderInfo
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.data.TaskEntity
import com.dailyflow.app.reminders.RecordingNotifier
import com.dailyflow.app.reminders.RecordingScheduler
import com.dailyflow.app.reminders.ReminderEngine
import java.io.File
import java.io.InputStream
import java.time.Clock
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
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
class IndependentRecoveryRaceAuditTest {
    @Test fun sourceVanishesDuringCleanup() = runBlocking<Unit> {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val evidence = File("build/independent-fix2-audit/resumed-last-copy").absoluteFile.apply { check(mkdirs()) }
        // Match the frozen restart fixture's short, audit-owned context paths.
        val privateRoot = File("build/audit-race-private").absoluteFile.apply { check(mkdirs()) }
        val context = object : ContextWrapper(app) {
            private val data = File(privateRoot, "db").apply { mkdirs() }
            override fun getApplicationContext(): Context = this
            override fun getDatabasePath(name: String): File = File(data, name)
            override fun databaseList(): Array<String> = data.list() ?: emptyArray()
            override fun getFilesDir(): File = File(privateRoot, "files").apply { mkdirs() }
            override fun getCacheDir(): File = File(privateRoot, "cache").apply { mkdirs() }
        }
        val trace = File(evidence, "trace.txt")
        fun event(step: String) { trace.appendText(step + "\n") }
        val day = LocalDate.of(2027, 4, 3)
        val old = File(context.cacheDir, "external-previous.dfbackup")
        val newer = File(context.cacheDir, "external-next.dfbackup")
        suspend fun createBackup(target: File, id: String) {
            val source = Room.inMemoryDatabaseBuilder(context, DailyFlowDatabase::class.java).build()
            try {
                source.taskDao().insertTask(TaskEntity(id, "synthetic audit record", "", day, createdAt = 1, updatedAt = 1))
                val payload = File(evidence, id + "-fixture.json")
                BackupFormat.pack(payload, target, BackupFormat.snapshot(source, payload))
            } finally { source.close() }
        }
        createBackup(old, "recovery-only")
        createBackup(newer, "fresh-preview")
        event("two synthetic source documents created")
        old.copyTo(File(evidence, "previous-synthetic.dfbackup"))
        val oldSha = BackupFormat.sha(old)
        val provider = BackupTestProvider().apply {
            file = old
            attachInfo(context, ProviderInfo().apply { authority = "independent-race-document" })
        }
        ShadowContentResolver.registerProviderInternal("independent-race-document", provider)
        event("local document provider registered")
        val uri = Uri.parse("content://independent-race-document/doc/synthetic")
        val live = DailyFlowDatabase.open(context)
        try {
            live.taskDao().insertTask(TaskEntity("live-only", "synthetic live row", "", day, createdAt = 1, updatedAt = 1))
            val scheduler = RecordingScheduler()
            val notifier = RecordingNotifier()
            val sync = RestoreSynchronizer(live, File(context.filesDir, "independent-race-sync"), scheduler, notifier)
            val engine = ReminderEngine(live, scheduler, notifier, Clock.systemUTC(), recoverRestore = sync::ready)
            val port = AndroidBackupDocuments(context)
            var reads = 0
            val documents = object : BackupDocuments by port {
                override fun read(selected: Uri): InputStream {
                    if (selected == uri) reads++
                    event(if (selected == uri) "opening old local document, read $reads" else "opening replacement document")
                    return try { port.read(selected).also { event("document stream opened") } }
                    catch (e: Exception) { event("document open error " + e.javaClass.simpleName); throw e }
                }
            }
            lateinit var oldStage: File
            lateinit var input: File
            var faultReached = false
            var verifiedInputAtBoundary = ""
            val manager = BackupManager(context, { live }, { engine }, { sync }, documents = documents,
                availableBytes = { Long.MAX_VALUE }) { point ->
                if (point == "stage-after-unlink" && !faultReached) {
                    assertEquals(1, reads)
                    assertFalse(oldStage.exists())
                    assertEquals(oldSha, BackupFormat.sha(old))
                    verifiedInputAtBoundary = BackupFormat.sha(input)
                    // Simulate the independent document owner removing its file at the actual unlink boundary.
                    val removedFromProvider = File(evidence, "moved-provider-document.dfbackup")
                    assertFalse(removedFromProvider.exists())
                    assertTrue(old.renameTo(removedFromProvider))
                    assertEquals(oldSha, BackupFormat.sha(removedFromProvider))
                    event("provider document moved outside app-owned paths at unlink boundary")
                    faultReached = true
                }
            }
            event("opening initial preview")
            val initial = manager.preview(uri)
            event("initial preview returned")
            oldStage = context.getDatabasePath("dfbackup-stage-${initial.token}.db")
            input = File(DatabaseFileLifecycle.root(context), "stages/${initial.token}/input/data.json")
            assertTrue(oldStage.isFile)
            val originalInputSha = BackupFormat.sha(input)
            assertEquals(originalInputSha, initial.manifest.dataSha256)
            assertEquals(oldSha, initial.sha256)
            assertEquals(1, reads)
            assertNull(live.taskDao().task("recovery-only"))
            assertTrue(manager.recentSnapshots().isEmpty())
            assertFalse(File(context.filesDir, "data-rescue").exists())
            val oldStageHash = BackupFormat.sha(oldStage)
            event("switching to replacement preview")
            val next = manager.preview(Uri.fromFile(newer))
            event("replacement preview returned")
            assertEquals(1L, next.manifest.counts["tasks"])
            assertTrue(faultReached)
            assertEquals(originalInputSha, verifiedInputAtBoundary)
            val closure = File(DatabaseFileLifecycle.root(context), "cleanup/${oldStage.name}.json")
            val report = DatabaseFileLifecycle.read(closure)
            val archiveCopyRemains = File(context.cacheDir, "backup-work").walkTopDown()
                .filter { it.isFile && it.name.endsWith(".dfbackup") }.any { BackupFormat.sha(it) == oldSha }
            val duplicateInputExists = File(DatabaseFileLifecycle.root(context), "stages").walkTopDown()
                .filter { it.isFile && it.name == "data.json" }.any { BackupFormat.sha(it) == originalInputSha }
            val orphanProofs = context.cacheDir.list().orEmpty().count { it.startsWith("dfstage-proof-") || it.startsWith("dfguard-") }
            assertEquals("unexpected proof copies require forensic review", 0, orphanProofs)
            val recoverable = old.exists() || oldStage.exists() || input.isFile || archiveCopyRemains || duplicateInputExists ||
                live.taskDao().task("recovery-only") != null
            val proof = JSONObject().put("oldArchiveSha256", oldSha).put("inputSha256", originalInputSha)
                .put("oldMainSha256WhileActive", oldStageHash).put("providerReadCount", reads)
                .put("faultReached", faultReached).put("originalRemovedByDocumentOwner", !old.exists())
                .put("oldStageExistsAfter", oldStage.exists()).put("independentInputExistsAfter", input.exists())
                .put("temporaryOldArchiveExistsAfter", archiveCopyRemains).put("otherVerifiedInputAfter", duplicateInputExists)
                .put("orphanProofCopies", orphanProofs)
                .put("cleanupState", report.getString("state")).put("newPreviewReturned", true)
                .put("liveRows", live.taskDao().taskCount()).put("recoverableInsideAppOrProviderAfter", recoverable)
            File(evidence, "observation.json").writeText(proof.toString(2))
            assertTrue("The last independently recoverable input must survive an external-source disappearance during cleanup", recoverable)
            assertEquals(originalInputSha, BackupFormat.sha(input))
            val retained = manager.retainedInputs().single { BackupFormat.sha(it) == oldSha }
            try { manager.merge(initial.token); fail("old token must be invalid") } catch (e: BackupFailure) {
                assertTrue(e.explanation.contains("预览已失效"))
            }
            val reopened = manager.previewInternal(retained)
            assertEquals(oldSha, reopened.sha256)
            assertEquals(originalInputSha, reopened.manifest.dataSha256)
            assertEquals(originalInputSha, BackupFormat.sha(input))
            assertEquals(oldSha, BackupFormat.sha(retained))
            assertEquals(1, live.taskDao().taskCount())
            manager.discardPreview()
        } finally { live.close() }
    }
}
