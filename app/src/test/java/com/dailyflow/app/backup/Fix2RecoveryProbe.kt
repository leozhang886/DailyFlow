package com.dailyflow.app.backup

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.data.RoomTaskRepository
import com.dailyflow.app.domain.EditScope
import com.dailyflow.app.reminders.RecordingNotifier
import com.dailyflow.app.reminders.RecordingScheduler
import com.dailyflow.app.reminders.ReminderEngine
import java.io.File
import java.io.IOException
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
@Config(sdk=[28], application=Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class Fix2RecoveryProbe {
    private val day = LocalDate.of(2044, 7, 9)
    private val clock = Clock.fixed(Instant.parse("2044-07-09T08:00:00Z"),ZoneOffset.UTC)
    private fun context(root: File): Context = object : ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir() = File(root,"f").apply { mkdirs() }
        override fun getCacheDir() = File(root,"c").apply { mkdirs() }
        override fun getDatabasePath(name: String) = File(root,"d/$name").apply { parentFile!!.mkdirs() }
        override fun databaseList() = File(root,"d").list() ?: emptyArray()
    }

    private fun manager(ctx: Context, db: DailyFlowDatabase): BackupManager {
        val scheduler = RecordingScheduler()
        val notifier = RecordingNotifier()
        val sync = RestoreSynchronizer(db,File(ctx.filesDir,"backup-sync"),scheduler,notifier,{},clock)
        val engine = ReminderEngine(db,scheduler,notifier,clock,{ ZoneOffset.UTC },recoverRestore=sync::ready)
        return BackupManager(ctx,{db},{engine},{sync},clock=clock,availableBytes={Long.MAX_VALUE})
    }

    private data class Preparation(val ctx: Context, val id: String, val input: File, val snapshot: File)
    private fun root(name: String) = File("build/df2",name).absoluteFile
    private fun fresh() = root(UUID.randomUUID().toString().take(9))
    private fun request(ctx: Context) = File(ctx.filesDir,"data-rescue/request.json")
    private fun main(ctx: Context) = ctx.getDatabasePath("dailyflow.db")
    private fun hashes(ctx: Context) = Round2AuditSupport.hashes(main(ctx))
    private fun side(ctx: Context, suffix: String) = File(main(ctx).path+suffix)
    private fun proof(file: File, data: JSONObject) {
        file.parentFile!!.mkdirs()
        file.outputStream().use {
            it.write(data.toString(2).toByteArray(Charsets.UTF_8))
            it.fd.sync()
        }
    }
    private suspend fun prepare(root: File, conflict: Boolean = false): Preparation {
        val ctx = context(root)
        val db = DailyFlowDatabase.open(ctx)
        val manager = manager(ctx,db)
        try {
            val repo = RoomTaskRepository(db,clock)
            val id = repo.create("synthetic incoming","recorded note",day)
            repo.setCompleted(id,day,true)
            val input = File(ctx.cacheDir,"input.dfbackup")
            manager.export(Uri.fromFile(input))
            if (conflict) {
                db.openHelper.writableDatabase.execSQL("UPDATE tasks SET note='current note'")
                db.openHelper.writableDatabase.execSQL("UPDATE completed_occurrence_snapshots SET note='current historical note'")
            }
            val preview = manager.preview(Uri.fromFile(input))
            assertTrue(manager.restore(preview.token,true).activationPending)
            return Preparation(ctx,id,input,manager.recentSnapshots().single())
        } finally {
            manager.discardPreview()
            db.close()
        }
    }

    private suspend fun perform(ctx: Context, fault: (String)->Unit = {}): RescueResult =
        DamageRescue.perform(ctx,true,freeBytes={Long.MAX_VALUE},clock=clock,fault=fault)

    private suspend fun verifyActivated(p: Preparation, expected: String = "recorded note") {
        assertFalse(ActiveDatabase.rescuePending(p.ctx))
        assertNotEquals("dailyflow.db",ActiveDatabase.selectedName(p.ctx))
        val db = DailyFlowDatabase.open(p.ctx)
        try {
            BackupSchema.checkDatabase(db.openHelper.readableDatabase)
            assertEquals(expected,db.taskDao().task(p.id)!!.note)
            val completed = db.taskDao().dayState(p.id,day)!!
            assertTrue(completed.completed)
            assertEquals(clock.millis(),completed.updatedAt)
            assertTrue(manager(p.ctx,db).retrySynchronizationResult().completed)
        } finally { db.close() }
    }

    @Test fun unverifiedGroupsDoNotPublishAndKnownConditionCanBeCleared() = runBlocking {
        val conditions = listOf("-shm" to byteArrayOf(), "-shm" to "synthetic unknown index".toByteArray(),
            "-wal" to byteArrayOf(), "-wal" to ByteArray(32), "-journal" to byteArrayOf(1,2,3))
        for ((suffix, bytes) in conditions) {
            val p = prepare(fresh())
            val companion = side(p.ctx,suffix)
            companion.writeBytes(bytes)
            val before = hashes(p.ctx)
            val inputHash = BackupFormat.sha(p.input)
            val snapshotHash = BackupFormat.sha(p.snapshot)
            assertTrue(runCatching { perform(p.ctx) }.exceptionOrNull() is BackupFailure)
            assertEquals("dailyflow.db",ActiveDatabase.selectedName(p.ctx))
            assertEquals(before,hashes(p.ctx))
            assertEquals(inputHash,BackupFormat.sha(p.input))
            assertEquals(snapshotHash,BackupFormat.sha(p.snapshot))
            assertTrue(ActiveDatabase.rescuePending(p.ctx))
            // Move only the known test fixture out of the database group, and only outside the app.
            val held = File(p.ctx.cacheDir,"retained-test-companion")
            assertTrue(companion.renameTo(held))
            assertEquals(before.getValue(companion.name),BackupFormat.sha(held))
            // Corrupt nonempty WAL is sealed before byte verification and stays pinned to its baseline.
            if (suffix != "-wal" || bytes.isEmpty()) {
                perform(p.ctx)
                verifyActivated(p)
            } else {
                assertTrue(runCatching { perform(p.ctx) }.exceptionOrNull() is BackupFailure)
                assertEquals("dailyflow.db",ActiveDatabase.selectedName(p.ctx))
            }
        }
    }

    @Test fun verifiedCommittedWalCanActivateWithOrWithoutShm() = runBlocking {
        for (hasShm in listOf(false,true)) {
            val p = prepare(fresh())
            val donor = p.ctx.getDatabasePath("wal-donor.db")
            main(p.ctx).copyTo(donor)
            SQLiteDatabase.openDatabase(donor.path,null,SQLiteDatabase.OPEN_READWRITE).use { sqlite ->
                assertTrue(sqlite.enableWriteAheadLogging())
                sqlite.rawQuery("PRAGMA wal_autocheckpoint=0",null).use { c -> while(c.moveToNext()) Unit }
                // Two real commits whose net logical state equals the queued preimage.
                sqlite.execSQL("UPDATE tasks SET note='intermediate committed value'")
                sqlite.execSQL("UPDATE tasks SET note='recorded note'")
                File(donor.path+"-wal").copyTo(side(p.ctx,"-wal"))
                if (hasShm) File(donor.path+"-shm").copyTo(side(p.ctx,"-shm"))
            }
            assertTrue(side(p.ctx,"-wal").length()>32)
            val before = hashes(p.ctx)
            perform(p.ctx)
            assertEquals(before,hashes(p.ctx))
            verifyActivated(p)
        }
    }

    @Test fun roomIdentityAndFinalSourceAndTargetChangesBlockPointerPublication() = runBlocking {
        val identity = prepare(fresh())
        SQLiteDatabase.openDatabase(main(identity.ctx).path,null,SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("UPDATE room_master_table SET identity_hash='unverified-test-identity'")
        }
        val original = hashes(identity.ctx)
        assertTrue(runCatching { perform(identity.ctx) }.exceptionOrNull() is BackupFailure)
        assertEquals(original,hashes(identity.ctx))
        assertEquals("dailyflow.db",ActiveDatabase.selectedName(identity.ctx))
        for (targetMutation in listOf(false,true)) {
            val p = prepare(fresh())
            val before = hashes(p.ctx)
            var crossed = false
            val result = runCatching {
                perform(p.ctx) { phase ->
                    if (phase == "before-pointer-write") {
                        crossed = true
                        val file = if (!targetMutation) main(p.ctx) else {
                            val target = JSONObject(request(p.ctx).readText()).getString("activationName")
                            p.ctx.getDatabasePath(target)
                        }
                        File(file.path+"-shm").writeText("synthetic change at publication")
                    }
                }
            }
            assertTrue(crossed)
            assertTrue(result.exceptionOrNull() is BackupFailure)
            assertEquals("dailyflow.db",ActiveDatabase.selectedName(p.ctx))
            assertEquals(before["dailyflow.db"],hashes(p.ctx)["dailyflow.db"])
            assertTrue(ActiveDatabase.rescuePending(p.ctx))
        }
    }

    @Test fun lowCapacityAndInterruptedWriteRetainExactInputAndResumeSamePlan() = runBlocking {
        val p = prepare(fresh())
        val before = hashes(p.ctx)
        val initial = JSONObject(request(p.ctx).readText())
        val inputSha = BackupFormat.sha(p.input)
        assertTrue(runCatching { DamageRescue.perform(p.ctx,true,freeBytes={0},clock=clock) }.exceptionOrNull() is BackupFailure)
        assertEquals(before,hashes(p.ctx))
        assertTrue(runCatching { perform(p.ctx) { if(it=="seal-temporary-synced") throw IOException("synthetic copy interruption") } }
            .exceptionOrNull() is BackupFailure)
        val unfinished = JSONObject(request(p.ctx).readText())
        assertEquals(initial.getString("id"),unfinished.getString("id"))
        assertFalse(unfinished.optBoolean("sealed",false))
        val folder = File(request(p.ctx).parentFile,unfinished.getString("sealDirectory"))
        val partial = File(folder,"dailyflow.db.partial")
        assertTrue(partial.isFile)
        val partialHash = BackupFormat.sha(partial)
        perform(p.ctx)
        assertEquals(before,hashes(p.ctx))
        assertEquals(inputSha,BackupFormat.sha(p.input))
        assertEquals(partialHash,BackupFormat.sha(partial))
        assertTrue(File(folder.parentFile,"completed-${initial.getString("id")}.json").isFile)
        verifyActivated(p)
    }

    @Test fun repeatFiveTimesAndPreserveNewConflictVersion() = runBlocking {
        val p = prepare(root("replay"),conflict=true)
        perform(p.ctx)
        verifyActivated(p,"current note")
        val count = replay(p.ctx,p.input,4)
        assertEquals(listOf(1,1,1,1),count)
        proof(File(root("replay"),"replay.json"),JSONObject().put("pid",Round2AuditSupport.pid).put("id",p.id)
            .put("counts",org.json.JSONArray(listOf(1)+count)).put("inputSha",BackupFormat.sha(p.input)))
    }

    @Test fun replayInNewProcessPreservesScopeAndDistinctVersion() = runBlocking {
        val root = root("replay")
        val prior = JSONObject(File(root,"replay.json").readText())
        assertNotEquals(prior.getString("pid"),Round2AuditSupport.pid)
        val ctx = context(root)
        val input = File(ctx.cacheDir,"input.dfbackup")
        assertEquals(prior.getString("inputSha"),BackupFormat.sha(input))
        assertEquals(listOf(1),replay(ctx,input,1))
        val db = DailyFlowDatabase.open(ctx)
        try {
            val id = prior.getString("id")
            RoomTaskRepository(db,clock).updateContent(id,day,"changed title","genuinely different note",EditScope.SINGLE)
            assertEquals("genuinely different note",db.taskDao().task(id)!!.note)
        } finally { db.close() }
        assertEquals(listOf(2,2),replay(ctx,input,2))
        proof(File(root,"reopened.json"),JSONObject().put("pid",Round2AuditSupport.pid).put("priorPid",prior.getString("pid"))
            .put("sameInput",true).put("versions",2))
    }

    private suspend fun replay(ctx: Context, input: File, times: Int): List<Int> {
        val counts = mutableListOf<Int>()
        repeat(times) {
            val db = DailyFlowDatabase.open(ctx)
            val manager = manager(ctx,db)
            try { assertTrue(manager.restore(manager.preview(Uri.fromFile(input)).token,true).activationPending) }
            finally { manager.discardPreview(); db.close() }
            perform(ctx)
            val active = DailyFlowDatabase.open(ctx)
            try {
                assertTrue(manager(ctx,active).retrySynchronizationResult().completed)
                assertEquals(1,active.taskDao().taskCount())
                assertEquals(1,active.taskDao().dayStateCount())
                val bundle = requireNotNull(ConflictPreservation.active(ctx,active.openHelper.databaseName))
                counts.add(ConflictPreservation.validate(bundle).length())
            } finally { active.close() }
        }
        return counts
    }

    @Test fun interruptAtConfiguredBoundary() = runBlocking {
        val point = checkNotNull(System.getenv("DAILYFLOW_AUDIT_HALT"))
        val root = root(point)
        val p = prepare(root)
        val before = hashes(p.ctx)
        val planId = JSONObject(request(p.ctx).readText()).getString("id")
        perform(p.ctx) { phase ->
            if (phase == point) {
                proof(File(root,"halt.json"),JSONObject().put("pid",Round2AuditSupport.pid).put("point",point)
                    .put("plan",planId).put("hashes",JSONObject(before)).put("id",p.id)
                    .put("snapshot",p.snapshot.absolutePath).put("snapshotSha",BackupFormat.sha(p.snapshot))
                    .put("inputSha",BackupFormat.sha(p.input)))
                Runtime.getRuntime().halt(86)
            }
        }
        fail("Boundary $point was not reached")
    }

    @Test fun resumeAtConfiguredBoundary() = runBlocking {
        val point = checkNotNull(System.getenv("DAILYFLOW_FIX2_RESUME"))
        val root = root(point)
        val ctx = context(root)
        val prior = JSONObject(File(root,"halt.json").readText())
        assertNotEquals(prior.getString("pid"),Round2AuditSupport.pid)
        val p = Preparation(ctx,prior.getString("id"),File(ctx.cacheDir,"input.dfbackup"),File(prior.getString("snapshot")))
        val before = hashes(ctx)
        val expected = prior.getJSONObject("hashes")
        assertEquals(expected.keys().asSequence().associateWith(expected::getString),before)
        val plan = JSONObject(request(ctx).readText())
        assertEquals(prior.getString("plan"),plan.getString("id"))
        perform(ctx)
        assertEquals(before,hashes(ctx))
        assertEquals(prior.getString("inputSha"),BackupFormat.sha(p.input))
        assertEquals(prior.getString("snapshotSha"),BackupFormat.sha(p.snapshot))
        verifyActivated(p)
        proof(File(root,"resume.json"),JSONObject().put("pid",Round2AuditSupport.pid).put("priorPid",prior.getString("pid"))
            .put("samePlan",true).put("originalsUnchanged",true).put("boundary",point))
    }
}
