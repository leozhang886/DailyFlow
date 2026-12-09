package com.dailyflow.app.backup

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.calendar.CalendarDayType
import com.dailyflow.app.calendar.CalendarRepository
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.data.RoomTaskRepository
import com.dailyflow.app.reminders.RecordingNotifier
import com.dailyflow.app.reminders.RecordingScheduler
import com.dailyflow.app.reminders.ReminderEngine
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestName
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

private val auditDate = LocalDate.of(2044, 7, 8)
private val auditClock = Clock.fixed(Instant.parse("2044-07-08T08:00:00Z"), ZoneOffset.UTC)
private fun syntheticContext(root: File): Context =
    object : ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir() = File(root, "f").apply { mkdirs() }
        override fun getCacheDir() = File(root, "c").apply { mkdirs() }
        override fun getDatabasePath(name: String) = File(root, "d/$name").apply { parentFile!!.mkdirs() }
        override fun databaseList() = File(root, "d").list() ?: emptyArray()
    }

private fun backupManager(context: Context, db: DailyFlowDatabase): BackupManager {
    val scheduler = RecordingScheduler()
    val notifier = RecordingNotifier()
    val sync = RestoreSynchronizer(db, File(context.filesDir, "backup-sync"), scheduler, notifier, {}, auditClock)
    val engine = ReminderEngine(db, scheduler, notifier, auditClock, { ZoneOffset.UTC }, recoverRestore = sync::ready)
    return BackupManager(context, { db }, { engine }, { sync }, clock = auditClock, availableBytes = { Long.MAX_VALUE })
}

private fun rawGroup(context: Context, name: String) =
    DatabaseFileLifecycle.group(context.getDatabasePath(name)).associate { it.name to BackupFormat.sha(it) }

private fun writeProof(path: File, result: JSONObject) {
    path.parentFile!!.mkdirs()
    path.outputStream().use {
        it.write(result.toString(2).toByteArray(Charsets.UTF_8))
        it.fd.sync()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class IndependentMergeAuditTest {
    @get:Rule val name = TestName()
    private val root by lazy { File("build/ira", UUID.randomUUID().toString().take(10)).absoluteFile }
    private val ctx by lazy { syntheticContext(root) }
    private val evidence get() = File("build/independent-merge-audit", "${name.methodName}.json")

    private fun history(db: DailyFlowDatabase): List<List<Any?>> {
        val table = BackupSchema.table("completed_occurrence_snapshots")
        return db.openHelper.readableDatabase.query(table.selectSql).use { c ->
            buildList { while (c.moveToNext()) add(table.read(c)) }
        }
    }

    private suspend fun seed(db: DailyFlowDatabase, id: String, index: Int, completed: Boolean = true) {
        val date = auditDate.plusDays(index.toLong())
        val sql = db.openHelper.writableDatabase
        sql.execSQL("INSERT INTO tasks(id,title,note,startDate,categoryId,sortOrder,createdAt,updatedAt,priority,stateRevision) VALUES(?,?,?,?,?,0,22,23,1,0)",
            arrayOf(id, "synthetic same title", "synthetic note $id", date.toEpochDay(), "cat"))
        sql.execSQL("INSERT INTO recurrence_rules(taskId,frequency,interval,weekdayMask,untilDate) VALUES(?,'DAILY',2,0,NULL)", arrayOf(id))
        sql.execSQL("INSERT INTO task_exceptions(taskId,date,deleted,titleOverride,noteOverride,updatedAt,timeOverridden) VALUES(?,?,0,?,?,99,0)",
            arrayOf(id, date.toEpochDay(), "synthetic occurrence $id", "synthetic historical note $id"))
        if (completed) {
            sql.execSQL("INSERT INTO task_day_states VALUES(?,?,1,?)", arrayOf(id,date.toEpochDay(),1700000000000L+index))
            CompletedHistory.captureLegacy(sql,id)
        }
    }

    private suspend fun writeV1(db: DailyFlowDatabase, destination: File) {
        val tables = JSONArray()
        val counts = JSONObject()
        for (table in BackupSchema.v5Tables) {
            val rows = JSONArray()
            db.openHelper.readableDatabase.query(table.selectSql).use { c ->
                while (c.moveToNext()) rows.put(JSONArray(table.read(c).map { it ?: JSONObject.NULL }))
            }
            counts.put(table.name,rows.length())
            tables.put(JSONObject().put("name",table.name).put("columns",JSONArray(table.columns.map { it.name })).put("rows",rows))
        }
        val data = JSONObject().put("tables",tables).toString().toByteArray(Charsets.UTF_8)
        val dataSha = data.inputStream().use(BackupFormat::digest)
        val manifest = JSONObject().put("backupFormatVersion",1).put("databaseSchemaVersion",5)
            .put("appVersion","0.9.0-stability-polish").put("versionCode",10).put("createdAt",auditClock.instant().toString())
            .put("description","synthetic legacy independent audit").put("recordCounts",counts).put("dataSha256",dataSha)
            .toString().toByteArray(Charsets.UTF_8)
        val manifestSha = manifest.inputStream().use(BackupFormat::digest)
        ZipOutputStream(destination.outputStream()).use { out ->
            for ((entry, bytes) in listOf("data.json" to data, "manifest.json" to manifest,
                "checksums.sha256" to "$dataSha  data.json\n$manifestSha  manifest.json\n".toByteArray(Charsets.UTF_8))) {
                out.putNextEntry(ZipEntry(entry))
                out.write(bytes)
                out.closeEntry()
            }
        }
    }

    private suspend fun prepare(db: DailyFlowDatabase, file: File): ImportResult {
        val manager = backupManager(ctx,db)
        try {
            val preview = manager.preview(Uri.fromFile(file))
            val result = manager.restore(preview.token,true)
            assertTrue(result.activationPending)
            assertTrue(result.synchronizationPending)
            assertTrue(manager.recentSnapshots().all { it.length() > 0 })
            assertTrue(manager.recentSnapshots().isNotEmpty())
            return result
        } finally {
            manager.discardPreview()
            db.close()
        }
    }

    private suspend fun activate(): DailyFlowDatabase {
        val source = ActiveDatabase.selectedName(ctx)
        val before = rawGroup(ctx,source)
        DamageRescue.perform(ctx,true,freeBytes={Long.MAX_VALUE},clock=auditClock)
        assertEquals(before,rawGroup(ctx,source))
        assertFalse(ActiveDatabase.rescuePending(ctx))
        val db = DailyFlowDatabase.open(ctx)
        BackupSchema.checkDatabase(db.openHelper.readableDatabase)
        assertTrue(backupManager(ctx,db).retrySynchronizationResult().completed)
        return db
    }

    @Test fun legacyEightyPreservesAllHundredCurrentHistoriesAndFiveIncomingHistories() = runBlocking {
        val incoming = File(ctx.cacheDir,"legacy-80.dfbackup")
        val db = DailyFlowDatabase.open(ctx)
        val oldDb = DailyFlowDatabase.open(ctx,"synthetic-v1-source.db")
        val expected: List<List<Any?>>
        try {
            for (item in listOf(db,oldDb)) item.openHelper.writableDatabase.execSQL("INSERT INTO categories VALUES('cat','synthetic category')")
            for (i in 0 until 100) seed(db,"shared-$i",i)
            for (i in 0 until 75) seed(oldDb,"shared-$i",i)
            for (i in 100 until 105) seed(oldDb,"incoming-$i",i)
            expected = history(db)
            assertEquals(100,expected.size)
            writeV1(oldDb,incoming)
        } finally { oldDb.close() }
        val incomingHash = BackupFormat.sha(incoming)
        val preflight = BackupFormat.unpack(incoming,File(ctx.cacheDir,"audit-v1-preflight"))
        assertEquals(1,preflight.manifest.backupFormatVersion)
        assertEquals(5,preflight.manifest.databaseSchemaVersion)
        assertEquals(80L,preflight.manifest.counts["task_day_states"])
        val counts = prepare(db,incoming)
        assertEquals(0L,counts.conflicts)
        val first = activate()
        try {
            assertEquals(expected,history(first))
            assertEquals(105,first.taskDao().taskCount())
            for (i in 100 until 105) {
                val id = "incoming-$i"
                assertEquals("synthetic note $id",first.taskDao().task(id)!!.note)
                val state = first.taskDao().dayState(id,auditDate.plusDays(i.toLong()))!!
                assertTrue(state.completed)
                assertEquals(1700000000000L+i,state.updatedAt)
                first.openHelper.readableDatabase.query("SELECT titleOverride,noteOverride FROM task_exceptions WHERE taskId=?",arrayOf(id)).use {
                    assertTrue(it.moveToFirst())
                    assertEquals("synthetic occurrence $id",it.getString(0))
                    assertEquals("synthetic historical note $id",it.getString(1))
                    assertFalse(it.moveToNext())
                }
            }
            assertEquals(CalendarDayType.UNKNOWN,CalendarRepository(first).classify(auditDate).type)
        } finally { first.close() }
        val reopened = DailyFlowDatabase.open(ctx)
        assertEquals(expected,history(reopened))
        prepare(reopened,incoming)
        val twice = activate()
        try {
            assertEquals(expected,history(twice))
            assertEquals(105,twice.taskDao().taskCount())
            assertEquals(105,twice.taskDao().dayStateCount())
        } finally { twice.close() }
        assertEquals(incomingHash,BackupFormat.sha(incoming))
        writeProof(evidence,JSONObject().put("currentSnapshotsFieldEqual",100).put("incomingHistoryVerified",5)
            .put("sourceV1History",80).put("repeatedRestoreDayStates",105).put("inputSha256",incomingHash))
    }

    @Test fun repeatedIdenticalConflictKeepsOneLogicalConflictAndBothSourceGraphs() = runBlocking {
        val incoming = File(ctx.cacheDir,"conflicting.dfbackup")
        val db = DailyFlowDatabase.open(ctx)
        val sql = db.openHelper.writableDatabase
        sql.execSQL("INSERT INTO categories VALUES('cat','synthetic backup category')")
        seed(db,"conflict-main",0)
        backupManager(ctx,db).export(Uri.fromFile(incoming))
        sql.execSQL("UPDATE categories SET name='synthetic current category'")
        sql.execSQL("UPDATE tasks SET title='synthetic current title',note='synthetic current note' WHERE id='conflict-main'")
        sql.execSQL("UPDATE task_day_states SET updatedAt=1700000009999")
        sql.execSQL("UPDATE completed_occurrence_snapshots SET completedAt=1700000009999,note='synthetic current completion note'")
        sql.execSQL("UPDATE recurrence_rules SET interval=3")
        sql.execSQL("UPDATE task_exceptions SET noteOverride='synthetic current exception'")
        val expected = history(db)
        val sourceHash = BackupFormat.sha(incoming)
        var live = db
        val counts = JSONArray()
        for (attempt in 1..3) {
            prepare(live,incoming)
            live = activate()
            assertEquals(expected,history(live))
            assertEquals(1,live.taskDao().taskCount())
            assertEquals("synthetic current note",live.taskDao().task("conflict-main")!!.note)
            val conflictStore = requireNotNull(ConflictPreservation.active(ctx,live.openHelper.databaseName))
            val records = ConflictPreservation.validate(conflictStore)
            counts.put(records.length())
            ZipFile(conflictStore).use { z ->
                val row = (0 until records.length()).map(records::getJSONObject)
                    .first { it.getString("scope")=="tasks:conflict-main" }
                assertEquals("UNRESOLVED",row.getString("state"))
                for ((side, category, note, interval, completionTime, exceptionNote) in listOf(
                    listOf("current","synthetic current category","synthetic current note",3,1700000009999L,"synthetic current exception"),
                    listOf("incoming","synthetic backup category","synthetic note conflict-main",2,1700000000000L,"synthetic historical note conflict-main")
                ).map { values -> SourceProof(values[0] as String,values[1] as String,values[2] as String,values[3] as Int,values[4] as Long,values[5] as String) }) {
                    val ref = row.getJSONObject(side)
                    val data = z.getInputStream(z.getEntry(ref.getString("data"))).bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
                    val tables = data.getJSONArray("tables")
                    fun stored(table: String) = (0 until tables.length()).map(tables::getJSONObject).single { it.getString("name")==table }.getJSONArray("rows").getJSONArray(0)
                    assertEquals(category,stored("categories").getString(1))
                    assertEquals(note,stored("tasks").getString(2))
                    assertEquals("cat",stored("tasks").getString(4))
                    assertEquals(interval,stored("recurrence_rules").getInt(2))
                    assertEquals(completionTime,stored("task_day_states").getLong(3))
                    assertEquals(exceptionNote,stored("task_exceptions").getString(4))
                }
            }
        }
        try {
            val next = File(ctx.cacheDir,"reexport.dfbackup")
            backupManager(ctx,live).export(Uri.fromFile(next))
            val decoded = BackupFormat.unpack(next,File(ctx.cacheDir,"reexport-proof"))
            assertEquals(3,decoded.manifest.backupFormatVersion)
            assertEquals(counts.getInt(2),ConflictPreservation.validate(decoded.conflicts!!).length())
            writeProof(evidence,JSONObject().put("sameInputSha256",sourceHash).put("attemptConflictCounts",counts)
                .put("activeTasks",1).put("bothSourceGraphsCompared",true).put("reexportedFormat",3))
            assertEquals(sourceHash,BackupFormat.sha(incoming))
            assertEquals("Applying the exact same backup again must not append duplicate logical conflicts",
                listOf(counts.getInt(0),counts.getInt(0),counts.getInt(0)),(0..2).map(counts::getInt))
        } finally { live.close() }
    }

    private data class SourceProof(val side:String,val category:String,val note:String,val interval:Int,val time:Long,val exception:String)

    @Test fun unpairedShmMustBlockColdActivationAndPreserveAllBytes() = runBlocking {
        val db = DailyFlowDatabase.open(ctx)
        RoomTaskRepository(db,auditClock).create("synthetic task","synthetic note",auditDate)
        val input = File(ctx.cacheDir,"single.dfbackup")
        backupManager(ctx,db).export(Uri.fromFile(input))
        prepare(db,input)
        val original = ctx.getDatabasePath("dailyflow.db")
        assertFalse(File(original.path+"-wal").exists())
        val shm = File(original.path+"-shm")
        assertFalse(shm.exists())
        shm.writeText("synthetic unpaired SHM with no proven WAL")
        val before = rawGroup(ctx,"dailyflow.db")
        val attempt = runCatching { DamageRescue.perform(ctx,true,freeBytes={Long.MAX_VALUE},clock=auditClock) }
        val after = rawGroup(ctx,"dailyflow.db")
        writeProof(evidence,JSONObject().put("before",JSONObject(before)).put("after",JSONObject(after))
            .put("walPresent",File(original.path+"-wal").exists()).put("shmPresent",shm.exists())
            .put("activated",attempt.getOrNull()?.activatedDatabase ?: JSONObject.NULL)
            .put("failure",attempt.exceptionOrNull()?.message ?: JSONObject.NULL))
        assertEquals(before,after)
        assertTrue("Cold activation must reject SHM without a confirmed WAL",attempt.exceptionOrNull() is BackupFailure)
        assertTrue(ActiveDatabase.rescuePending(ctx))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class IndependentColdActivationAuditTest {
    private fun testRoot(boundary: String) = File("build/ir-crash",boundary).absoluteFile

    @Test fun interruptSealing() = runBlocking { interrupt("seal-copy") }
    @Test fun interruptBeforeActivation() = runBlocking { interrupt("before-activation") }
    @Test fun interruptAfterPointerActivation() = runBlocking { interrupt("after-activation") }
    @Test fun retryInterruptedSealing() = runBlocking { retry("seal-copy") }
    @Test fun retryBeforeActivation() = runBlocking { retry("before-activation") }
    @Test fun retryAfterPointerActivation() = runBlocking { retry("after-activation") }

    private suspend fun interrupt(boundary: String) {
        assertEquals(boundary,System.getenv("DAILYFLOW_AUDIT_HALT"))
        val root = testRoot(boundary)
        assertFalse(root.exists())
        val ctx = syntheticContext(root)
        val db = DailyFlowDatabase.open(ctx)
        val manager = backupManager(ctx,db)
        val repo = RoomTaskRepository(db,auditClock)
        val saved = repo.create("synthetic backup","backup note",auditDate)
        repo.setCompleted(saved,auditDate,true)
        val incoming = File(ctx.cacheDir,"audit.dfbackup")
        manager.export(Uri.fromFile(incoming))
        val extra = repo.create("synthetic current only","current note",auditDate)
        repo.setCompleted(extra,auditDate,true)
        val preview = manager.preview(Uri.fromFile(incoming))
        assertTrue(manager.restore(preview.token,true).activationPending)
        assertEquals(1,manager.recentSnapshots().size)
        val snapshot = manager.recentSnapshots().single()
        manager.discardPreview()
        db.close()
        var visits = 0
        val source = rawGroup(ctx,"dailyflow.db")
        DamageRescue.perform(ctx,true,freeBytes={Long.MAX_VALUE},clock=auditClock,fault={ point ->
            if(point == boundary) {
                visits++
                val receipt = File(ctx.filesDir,"data-rescue/request.json")
                assertTrue(receipt.isFile)
                writeProof(File(root,"interruption.json"),JSONObject().put("pid",Round2AuditSupport.pid)
                    .put("boundary",boundary).put("visit",visits)
                    .put("sourceHashes",JSONObject(source)).put("currentOnly",extra).put("both",saved)
                    .put("inputHash",BackupFormat.sha(incoming)).put("snapshot",snapshot.absolutePath)
                    .put("snapshotHash",BackupFormat.sha(snapshot)).put("requestHash",BackupFormat.sha(receipt))
                    .put("partialSealExists",File(ctx.filesDir,"data-rescue").listFiles().orEmpty().any{it.name.startsWith("sealed-")}))
                Runtime.getRuntime().halt(86)
            }
        })
        fail("Boundary was not reached")
    }

    private suspend fun retry(boundary: String) {
        val root = testRoot(boundary)
        val ctx = syntheticContext(root)
        val prior = JSONObject(File(root,"interruption.json").readText(Charsets.UTF_8))
        assertNotEquals(prior.getString("pid"),Round2AuditSupport.pid)
        val source = rawGroup(ctx,"dailyflow.db")
        val recorded = prior.getJSONObject("sourceHashes")
        assertEquals(source,recorded.keys().asSequence().associateWith(recorded::getString))
        assertTrue(ActiveDatabase.rescuePending(ctx))
        val result = runCatching { DamageRescue.perform(ctx,true,freeBytes={Long.MAX_VALUE},clock=auditClock) }
        writeProof(File(root,"retry.json"),JSONObject().put("pid",Round2AuditSupport.pid).put("before",prior)
            .put("activated",result.getOrNull()?.activatedDatabase ?: JSONObject.NULL)
            .put("failure",result.exceptionOrNull()?.message ?: JSONObject.NULL)
            .put("sourceHashesAfter",JSONObject(rawGroup(ctx,"dailyflow.db")))
            .put("planStillPending",ActiveDatabase.rescuePending(ctx)))
        assertEquals(source,rawGroup(ctx,"dailyflow.db"))
        assertEquals(prior.getString("inputHash"),BackupFormat.sha(File(ctx.cacheDir,"audit.dfbackup")))
        assertEquals(prior.getString("snapshotHash"),BackupFormat.sha(File(prior.getString("snapshot"))))
        assertTrue("Same verified plan must be retryable after interruption at $boundary",result.isSuccess)
        assertFalse(ActiveDatabase.rescuePending(ctx))
        val db = DailyFlowDatabase.open(ctx)
        try {
            BackupSchema.checkDatabase(db.openHelper.readableDatabase)
            assertEquals("current note",db.taskDao().task(prior.getString("currentOnly"))!!.note)
            for (key in listOf("both","currentOnly")) {
                val history = db.taskDao().dayState(prior.getString(key),auditDate)!!
                assertTrue(history.completed)
                assertEquals(auditClock.millis(),history.updatedAt)
            }
            assertEquals(2,db.taskDao().taskCount())
            assertTrue(backupManager(ctx,db).retrySynchronizationResult().completed)
        } finally { db.close() }
    }
}
