package com.dailyflow.app.backup

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.BuildConfig
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.data.RoomTaskRepository
import com.dailyflow.app.domain.EditScope
import com.dailyflow.app.reminders.ReminderEngine
import com.dailyflow.app.reminders.RecordingNotifier
import com.dailyflow.app.reminders.RecordingScheduler
import com.dailyflow.app.ui.BackupViewModel
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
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
@OptIn(ExperimentalCoroutinesApi::class)
class Phase2JBackupStabilityTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val day = LocalDate.of(2030, 3, 10)
    private val clock = Clock.fixed(Instant.parse("2030-03-10T07:00:00Z"), ZoneOffset.UTC)
    private val views = ViewModelStore()
    private lateinit var db: DailyFlowDatabase
    private lateinit var repo: RoomTaskRepository
    private lateinit var manager: BackupManager
    private var model: BackupViewModel? = null

    @Before fun setup() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        db = Room.inMemoryDatabaseBuilder(context, DailyFlowDatabase::class.java).build()
        repo = RoomTaskRepository(db, clock)
        val scheduler = RecordingScheduler()
        val notifier = RecordingNotifier()
        val sync = RestoreSynchronizer(db, File(context.filesDir, "phase2j-sync"), scheduler, notifier, {}, clock)
        val engine = ReminderEngine(db, scheduler, notifier, clock, { ZoneOffset.UTC }, recoverRestore = sync::ready)
        manager = BackupManager(context, { db }, { engine }, { sync }, clock = clock, availableBytes = { Long.MAX_VALUE })
    }

    @After fun cleanup() {
        val job = model?.viewModelScope?.coroutineContext?.get(Job)
        views.clear()
        try { runBlocking { withTimeout(10_000) { job?.join(); manager.discardPreview() } } }
        finally { try { db.close() } finally { Dispatchers.resetMain() } }
    }

    private suspend fun fixtures(): Triple<String, File, File> {
        val id = repo.create("合成原始任务", "合成备注", day, null)
        val good = File(manager.directory, "DailyFlow-pre-restore-1-${"a".repeat(32)}.dfbackup")
        manager.export(Uri.fromFile(good))
        val bad = File(manager.directory, "DailyFlow-pre-restore-2-${"b".repeat(32)}.dfbackup").apply { writeText("truncated fixture") }
        repo.updateContent(id, day, "当前编辑后的任务", "合成备注", EditScope.SINGLE)
        return Triple(id, good, bad)
    }

    @Test fun failedInternalPreviewRevokesPriorRestoreTokenAndPreservesLiveRows() = runBlocking {
        val (id, good, bad) = fixtures()
        val old = manager.previewInternal(good)
        try { manager.previewInternal(bad); fail("invalid snapshot must fail validation") } catch (_: BackupFailure) { }
        try { manager.restore(old.token, true); fail("the prior token must be revoked") } catch (e: BackupFailure) {
            assertTrue(e.explanation, e.explanation.contains("预览已失效"))
        }
        assertEquals("当前编辑后的任务", db.taskDao().task(id)?.title)
        assertEquals(1, db.taskDao().taskCount())
        assertEquals(1L, manager.previewInternal(good).manifest.total)
    }

    @Test fun damagedInternalSelectionClearsTheEarlierPreviewInTheViewModel() = runBlocking {
        val (id, good, bad) = fixtures()
        val vm = BackupViewModel(manager).also { model = it; views.put("backup", it) }
        vm.previewInternal(good)
        withTimeout(10_000) { vm.state.first { !it.busy && it.preview != null } }
        vm.previewInternal(bad)
        val after = withTimeout(10_000) { vm.state.first { !it.busy && it.error != null } }
        assertNull(after.preview)
        assertNull(after.currentCounts)
        vm.restore(true)
        assertFalse(vm.state.value.busy)
        assertEquals("当前编辑后的任务", db.taskDao().task(id)?.title)
    }

    @Test fun exportedBackupRecordsTheActualAppVersionAndKeepsTheExistingFormat() = runBlocking {
        val (_, good, _) = fixtures()
        val manifest = manager.previewInternal(good).manifest
        assertEquals(BuildConfig.VERSION_NAME, manifest.appVersion)
        assertEquals(BuildConfig.VERSION_CODE.toLong(), manifest.versionCode)
        assertEquals(2, manifest.backupFormatVersion)
        assertEquals(6, manifest.databaseSchemaVersion)
        assertEquals(1L, manifest.counts["tasks"])
        val folder = File(System.getProperty("user.dir"), "build/phase2j-backup").apply { mkdirs() }
        File(folder,"version.json").writeText(JSONObject().put("versionName",manifest.appVersion)
            .put("versionCode",manifest.versionCode).put("format",manifest.backupFormatVersion)
            .put("room",manifest.databaseSchemaVersion).put("tasks",manifest.counts["tasks"]).toString(),Charsets.UTF_8)
    }
}
