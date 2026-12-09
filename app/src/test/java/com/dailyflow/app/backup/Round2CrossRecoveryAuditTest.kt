package com.dailyflow.app.backup

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.calendar.*
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.data.RoomTaskRepository
import com.dailyflow.app.domain.EditScope
import com.dailyflow.app.reminders.RecordingNotifier
import com.dailyflow.app.reminders.RecordingScheduler
import com.dailyflow.app.reminders.ReminderEngine
import java.io.File
import java.io.RandomAccessFile
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import java.util.zip.ZipFile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class Round2CrossRecoveryAuditTest {
    private val day = LocalDate.of(2044, 7, 9)
    private val clock = Clock.fixed(Instant.parse("2044-07-09T08:00:00Z"), ZoneOffset.UTC)
    private fun fixture(name: String) = File("build/round2-fixtures/$name").absoluteFile
    private fun fresh() = fixture(UUID.randomUUID().toString().take(9))
    private fun context(root: File) = object : ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir() = File(root, "files").apply { mkdirs() }
        override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
        override fun getDatabasePath(name: String) = File(root, "db/$name").also { it.parentFile!!.mkdirs() }
        override fun databaseList() = File(root, "db").list() ?: emptyArray()
    }
    private fun manager(ctx: Context, db: DailyFlowDatabase): BackupManager {
        val scheduler = RecordingScheduler()
        val notifier = RecordingNotifier()
        val sync = RestoreSynchronizer(db, File(ctx.filesDir, "backup-sync"), scheduler, notifier, {}, clock)
        val engine = ReminderEngine(db, scheduler, notifier, clock, { ZoneOffset.UTC }, recoverRestore = sync::ready)
        return BackupManager(ctx, { db }, { engine }, { sync }, clock = clock, availableBytes = { Long.MAX_VALUE })
    }
    private fun request(ctx: Context) = File(ctx.filesDir, "data-rescue/request.json")
    private fun plan(ctx: Context) = JSONObject(request(ctx).readText())
    private fun history(db: DailyFlowDatabase, id: String): List<Any?> {
        val table = BackupSchema.table("completed_occurrence_snapshots")
        val query = "SELECT " + table.columnSql + " FROM completed_occurrence_snapshots WHERE taskId=?"
        return db.openHelper.readableDatabase.query(query, arrayOf(id)).use { cursor ->
            assertTrue(cursor.moveToFirst())
            val row = table.read(cursor)
            assertFalse(cursor.moveToNext())
            row
        }
    }
    private fun group(ctx: Context, name: String) = DatabaseFileLifecycle.group(ctx.getDatabasePath(name))
        .associate { it.name to BackupFormat.sha(it) }
    private fun write(file: File, data: JSONObject) {
        file.parentFile!!.mkdirs()
        assertFalse(file.exists())
        file.outputStream().use { out -> out.write(data.toString(2).toByteArray()); out.fd.sync() }
    }
    private suspend fun perform(ctx: Context, cold: Boolean = true, fault: (String) -> Unit = {}) =
        DamageRescue.perform(ctx, cold, freeBytes = { Long.MAX_VALUE }, clock = clock, fault = fault)

    private data class Prepared(val source: String, val id: String, val input: File, val snapshot: File)
    private suspend fun seedConflict(ctx: Context): Prepared {
        val db = DailyFlowDatabase.open(ctx)
        val backup = manager(ctx, db)
        try {
            val repo = RoomTaskRepository(db, clock)
            val id = repo.create("SYNTHETIC same title", "incoming note", day,
                com.dailyflow.app.domain.RecurrenceRule(com.dailyflow.app.domain.Frequency.DAILY))
            db.reminderDao().saveRule(com.dailyflow.app.reminders.ReminderRuleEntity(id, true, 720, 0))
            repo.setCompleted(id, day, true)
            val input = File(ctx.cacheDir, "source-a.dfbackup")
            backup.export(Uri.fromFile(input))
            repo.updateContent(id, day, "SYNTHETIC same title", "active note", EditScope.SERIES)
            db.reminderDao().saveRule(com.dailyflow.app.reminders.ReminderRuleEntity(id, false, 720, 0))
            db.openHelper.writableDatabase.execSQL("UPDATE completed_occurrence_snapshots SET note=? WHERE taskId=?",
                arrayOf("active completion", id))
            assertTrue(backup.merge(backup.preview(Uri.fromFile(input)).token).activationPending)
            return Prepared("dailyflow.db", id, input, backup.recentSnapshots().single())
        } finally { backup.discardPreview(); db.close() }
    }

    @Test fun changedDestinationConflictArchiveCannotBePublishedAsAUsableDatabase() = runBlocking {
        val root = fresh()
        val ctx = context(root)
        val prepared = seedConflict(ctx)
        val before = group(ctx, prepared.source)
        val inputSha = BackupFormat.sha(prepared.input)
        val snapshotSha = BackupFormat.sha(prepared.snapshot)
        val initial = plan(ctx)
        val id = initial.getString("id")
        val retainedInput = File(request(ctx).parentFile, initial.getString("archive"))
        val queuedSha = BackupFormat.sha(retainedInput)
        var checkedHash: String? = null
        var changedHash: String? = null
        var targetName: String? = null
        val run = runCatching {
            perform(ctx) { phase ->
                if (phase == "before-pointer-write") {
                    targetName = plan(ctx).getString("activationName")
                    val installed = File(ctx.filesDir, "backup-conflicts/$targetName.zip")
                    assertTrue(installed.isFile)
                    assertTrue(ConflictPreservation.validate(installed).length() > 0)
                    checkedHash = BackupFormat.sha(installed)
                    installed.copyTo(File(root, "preserved-valid-conflict.zip"))
                    RandomAccessFile(installed, "rw").use { file ->
                        val offset = file.length() - 1
                        file.seek(offset)
                        val value = file.readUnsignedByte()
                        file.seek(offset)
                        file.write(value xor 1)
                        file.fd.sync()
                    }
                    changedHash = BackupFormat.sha(installed)
                }
            }
        }
        assertNotNull(checkedHash)
        assertNotEquals(checkedHash, changedHash)
        val pointer = File(ctx.filesDir, "active-data.json")
        val rawPointer = if (pointer.isFile) JSONObject(pointer.readText()) else JSONObject()
        val readableSelection = runCatching { ActiveDatabase.selectedName(ctx) }
        val receipt = File(request(ctx).parentFile, "completed-$id.json")
        val sameFiles = before == group(ctx, prepared.source)
        val sameInput = inputSha == BackupFormat.sha(prepared.input) && queuedSha == BackupFormat.sha(retainedInput)
        val sameSnapshot = snapshotSha == BackupFormat.sha(prepared.snapshot)
        write(File(root, "cross.json"), JSONObject().put("case", "conflict companion changed after verification")
            .put("plan", id).put("target", targetName).put("installedBefore", checkedHash).put("installedAfter", changedHash)
            .put("beforeOriginal", JSONObject(before)).put("afterOriginal", JSONObject(group(ctx, prepared.source)))
            .put("pointer", rawPointer).put("selected", readableSelection.getOrNull() ?: JSONObject.NULL)
            .put("selectionFailure", readableSelection.exceptionOrNull()?.message ?: JSONObject.NULL)
            .put("reportedSuccess", run.isSuccess).put("failure", run.exceptionOrNull()?.message ?: JSONObject.NULL)
            .put("originalRetired", ActiveDatabase.retired(ctx, prepared.source)).put("receiptWritten", receipt.isFile)
            .put("pending", ActiveDatabase.rescuePending(ctx)).put("originalInputIntact", sameInput)
            .put("snapshotIntact", sameSnapshot).put("originalFilesIntact", sameFiles))
        assertTrue(sameFiles && sameInput && sameSnapshot)
        assertTrue("A changed archive paired with the target must block publication", run.exceptionOrNull() is BackupFailure)
        assertEquals(prepared.source, readableSelection.getOrThrow())
        assertFalse(ActiveDatabase.retired(ctx, prepared.source))
        assertTrue(ActiveDatabase.rescuePending(ctx))
        assertFalse(receipt.exists())
    }

    private suspend fun legacyProjection(db: DailyFlowDatabase, id: String): List<Any?> {
        val item = RoomTaskRepository(db, clock).observeDay(day).first().single { it.taskId == id }
        val state = requireNotNull(db.taskDao().dayState(id, day))
        return listOf(item.taskId, item.date.toEpochDay(), item.title, item.note, item.scheduledMinute,
            item.priority.name, item.completedAt, item.historyContentOrigin, item.completed, state.updatedAt)
    }

    @Test fun migrationCalendarUpdateAndStableLegacyArchiveSurviveBlockAndRetry() = runBlocking {
        val root = fresh()
        val ctx = context(root)
        val file = ctx.getDatabasePath("dailyflow.db")
        val schema = javaClass.classLoader!!.getResourceAsStream("com.dailyflow.app.data.DailyFlowDatabase/5.json")!!
            .bufferedReader().use { JSONObject(it.readText()).getJSONObject("database") }
        val stableId = "round2-current-completed"
        SQLiteDatabase.openOrCreateDatabase(file, null).use { old ->
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val table = entities.getJSONObject(i)
                val name = table.getString("tableName")
                old.execSQL(table.getString("createSql").replace("\u0024{TABLE_NAME}", name))
                val indices = table.getJSONArray("indices")
                for (j in 0 until indices.length()) old.execSQL(indices.getJSONObject(j).getString("createSql").replace("\u0024{TABLE_NAME}", name))
            }
            val queries = schema.getJSONArray("setupQueries")
            for (i in 0 until queries.length()) old.execSQL(queries.getString(i))
            old.execSQL("INSERT INTO tasks(id,title,note,startDate,sortOrder,createdAt,updatedAt,priority,stateRevision) VALUES(?,?,?,?,0,22,23,1,0)",
                arrayOf(stableId, "SYNTHETIC migrated title", "SYNTHETIC migrated note", day.toEpochDay()))
            old.execSQL("INSERT INTO task_day_states VALUES(?,?,1,?)", arrayOf(stableId, day.toEpochDay(), 1700000000123L))
            old.version = 5
        }
        val legacy = File("../../inputs/legacy-round1-v1.dfbackup").canonicalFile
        assertTrue(legacy.isFile)
        val legacySha = BackupFormat.sha(legacy)
        val db = DailyFlowDatabase.open(ctx)
        val backup = manager(ctx, db)
        val currentHistory: List<Any?>
        val installed: String
        val snapshot: File
        try {
            assertEquals(6, db.openHelper.readableDatabase.version)
            currentHistory = legacyProjection(db, stableId)
            assertEquals(listOf(stableId, day.toEpochDay(), "SYNTHETIC migrated title", "SYNTHETIC migrated note", null,
                "LOW", 1700000000123L, "LEGACY_CURRENT", true, 1700000000123L), currentHistory)
            val calendar = CalendarRepository(db, clock, allowSynthetic = true)
            val ref = CalendarSource("synthetic", "test issuer", "AUDIT-ONLY", "https://www.gov.cn/audit-test", "2043-12-01", "4".repeat(64))
            val first = day.withDayOfYear(1)
            for ((version, extended) in listOf("audit-a" to false, "audit-b" to true)) {
                val days = (0 until first.lengthOfYear()).map { index ->
                    val date = first.plusDays(index.toLong())
                    if (date == day && extended) CalendarFileDay(date, CalendarDayType.MAKEUP_WORKDAY, "synthetic adjustment", "0")
                    else CalendarFileDay(date, if (date.dayOfWeek.value < 6) CalendarDayType.NORMAL_WORKDAY else CalendarDayType.NORMAL_REST_DAY, null, null)
                }
                val bytes = CalendarFormat.encode(AnnualCalendar(day.year, version, listOf(ref), days, true))
                assertTrue(calendar.import(calendar.preview(bytes.inputStream()).token, true).changed)
            }
            assertEquals(CalendarDayType.MAKEUP_WORKDAY, calendar.classify(day).type)
            installed = db.calendarDao().year(day.year)!!.activeDatasetId
            assertEquals(currentHistory, legacyProjection(db, stableId))
            val preview = backup.preview(Uri.fromFile(legacy))
            assertEquals(1, preview.manifest.backupFormatVersion)
            assertEquals(5, preview.manifest.databaseSchemaVersion)
            assertTrue(backup.restore(preview.token, true).activationPending)
            snapshot = backup.recentSnapshots().single()
        } finally { backup.discardPreview(); db.close() }
        val planId = plan(ctx).getString("id")
        val side = File(file.path + "-shm")
        assertFalse(side.exists())
        side.writeText("SYNTHETIC unpaired, preserved in test evidence")
        val before = group(ctx, file.name)
        val snapSha = BackupFormat.sha(snapshot)
        for (cold in listOf(false, true, true)) {
            val error = runCatching { perform(ctx, cold) }.exceptionOrNull()
            assertTrue(error is BackupFailure)
            assertTrue(error!!.message!!.contains(if (cold) "SHM" else "关闭"))
            assertEquals(planId, plan(ctx).getString("id"))
            assertEquals(before, group(ctx, file.name))
            assertEquals(file.name, ActiveDatabase.selectedName(ctx))
            assertEquals(snapSha, BackupFormat.sha(snapshot))
            assertEquals(legacySha, BackupFormat.sha(legacy))
        }
        val fixtureHeld = File(root, "retained-synthetic.shm")
        assertTrue(side.renameTo(fixtureHeld))
        assertEquals(before.getValue(side.name), BackupFormat.sha(fixtureHeld))
        val activated = perform(ctx)
        val selected = ActiveDatabase.selectedName(ctx)
        assertEquals(activated.activatedDatabase, selected)
        assertFalse(ActiveDatabase.rescuePending(ctx))
        assertEquals(before - side.name, group(ctx, file.name))
        val active = DailyFlowDatabase.open(ctx)
        try {
            BackupSchema.checkDatabase(active.openHelper.readableDatabase)
            assertEquals(installed, active.calendarDao().year(day.year)!!.activeDatasetId)
            assertEquals(CalendarDayType.MAKEUP_WORKDAY, CalendarRepository(active, clock, allowSynthetic = true).classify(day).type)
            assertEquals(CalendarDayType.UNKNOWN, CalendarRepository(active, clock).classify(day).type)
            assertEquals(currentHistory, legacyProjection(active, stableId))
            assertTrue(active.taskDao().dayState(stableId, day)!!.completed)
            assertEquals(1700000000123L, active.taskDao().dayState(stableId, day)!!.updatedAt)
            assertTrue(active.taskDao().taskCount() > 1)
            assertTrue(manager(ctx, active).retrySynchronizationResult().completed)
        } finally { active.close() }
        assertEquals(snapSha, BackupFormat.sha(snapshot))
        assertEquals(legacySha, BackupFormat.sha(legacy))
        write(File(root, "cross.json"), JSONObject().put("case", "v5 to v6 + calendar update + legacy v1 + blocked and resumed")
            .put("sourceBefore", JSONObject(before)).put("plan", planId).put("selected", selected)
            .put("snapshotSha", snapSha).put("legacySha", legacySha).put("dataset", installed)
            .put("historicalFields", JSONArray(currentHistory)).put("legacyCompletionTimestamp", 1700000000123L))
    }
    private suspend fun restoreAgain(ctx: Context, input: File, samePath: Boolean = false) {
        val selected = ActiveDatabase.selectedName(ctx)
        val originalInput = BackupFormat.sha(input)
        val db = DailyFlowDatabase.open(ctx)
        val backup = manager(ctx, db)
        try {
            val preview = backup.preview(Uri.fromFile(input))
            val prepared = if (samePath) backup.merge(preview.token) else backup.restore(preview.token, true)
            assertTrue(prepared.activationPending)
        } finally { backup.discardPreview(); db.close() }
        val original = group(ctx, selected)
        val resumed = perform(ctx)
        assertEquals(resumed.activatedDatabase, ActiveDatabase.selectedName(ctx))
        assertEquals(original, group(ctx, selected))
        assertEquals(originalInput, BackupFormat.sha(input))
        assertFalse(ActiveDatabase.rescuePending(ctx))
        val active = DailyFlowDatabase.open(ctx)
        try {
            BackupSchema.checkDatabase(active.openHelper.readableDatabase)
            assertTrue(manager(ctx, active).retrySynchronizationResult().completed)
        } finally { active.close() }
    }

    private fun extractRows(graph: JSONObject, name: String): List<JSONArray> {
        val tables = graph.getJSONArray("tables")
        val rows = (0 until tables.length()).map(tables::getJSONObject).single { it.getString("name") == name }.getJSONArray("rows")
        return (0 until rows.length()).map(rows::getJSONArray)
    }

    private suspend fun proveConflicts(ctx: Context, id: String, notes: Set<String>, totalTasks: Int): Map<String, String> {
        val db = DailyFlowDatabase.open(ctx)
        try {
            assertEquals(totalTasks, db.taskDao().taskCount())
            assertTrue(db.taskDao().dayState(id, day)!!.completed)
            assertEquals(clock.millis(), db.taskDao().dayState(id, day)!!.updatedAt)
            assertEquals("active completion", history(db, id)[3])
            assertFalse(db.reminderDao().rule(id)!!.enabled)
            assertNotEquals(id, db.reminderDao().alarm()?.taskId)
            val bundle = requireNotNull(ConflictPreservation.active(ctx, db.openHelper.databaseName))
            val index = ConflictPreservation.validate(bundle)
            val checked = linkedMapOf<String, String>()
            val currentNotes = mutableSetOf<String>()
            ZipFile(bundle).use { zip ->
                fun graph(side: JSONObject): JSONObject {
                    val dataName = side.getString("data")
                    val data = zip.getInputStream(zip.getEntry(dataName)).use { it.readBytes() }
                    assertEquals(dataName.substringBefore('.'), data.inputStream().use(BackupFormat::digest))
                    val manifestName = side.getString("manifest")
                    val bytes = zip.getInputStream(zip.getEntry(manifestName)).use { it.readBytes() }
                    assertEquals(manifestName.substringBefore('.'), bytes.inputStream().use(BackupFormat::digest))
                    assertEquals(dataName.substringBefore('.'), JSONObject(bytes.decodeToString()).getString("dataSha256"))
                    return JSONObject(data.decodeToString())
                }
                for (i in 0 until index.length()) {
                    val record = index.getJSONObject(i)
                    if (record.getString("scope") != "tasks:$id") continue
                    val current = graph(record.getJSONObject("current"))
                    val incoming = graph(record.getJSONObject("incoming"))
                    fun task(g: JSONObject) = extractRows(g, "tasks").single { it.getString(0) == id }
                    currentNotes.add(task(current).getString(2))
                    assertEquals("incoming note", task(incoming).getString(2))
                    for (source in listOf(current, incoming)) {
                        val state = extractRows(source, "task_day_states").single { it.getString(0) == id }
                        assertEquals(day.toEpochDay(), state.getLong(1))
                        assertEquals(1, state.getInt(2))
                        assertEquals(clock.millis(), state.getLong(3))
                    }
                    assertEquals(1, extractRows(incoming, "reminder_rules").single { it.getString(0) == id }.getInt(1))
                    assertEquals(0, extractRows(current, "reminder_rules").single { it.getString(0) == id }.getInt(1))
                    assertEquals(1, extractRows(current, "recurrence_rules").count { it.getString(0) == id })
                    assertNull(checked.put(record.getString("id"), record.getJSONObject("incoming").getString("data")))
                }
            }
            assertEquals(notes, currentNotes)
            return checked
        } finally { db.close() }
    }

    @Test fun replayStartsWithTwoIdenticalRecoveriesAndReadableGraphs() = runBlocking {
        val root = fixture("independent-replay")
        val ctx = context(root)
        assertFalse(File(root, "replay.json").exists())
        val seed = seedConflict(ctx)
        perform(ctx)
        val original = DailyFlowDatabase.open(ctx)
        try { assertTrue(manager(ctx, original).retrySynchronizationResult().completed) } finally { original.close() }
        val first = proveConflicts(ctx, seed.id, setOf("active note"), 1)
        assertEquals(1, first.size)
        restoreAgain(ctx, seed.input, true)
        assertEquals(first, proveConflicts(ctx, seed.id, setOf("active note"), 1))
        write(File(root, "replay.json"), JSONObject().put("pid", Round2AuditSupport.pid)
            .put("id", seed.id).put("input", BackupFormat.sha(seed.input)).put("records", JSONObject(first)).put("passes", 2))
    }

    @Test fun newProcessReplaysAndPreservesDifferentSourcesAndContentVersions() = runBlocking {
        val root = fixture("independent-replay")
        val previous = JSONObject(File(root, "replay.json").readText())
        assertNotEquals(previous.getString("pid"), Round2AuditSupport.pid)
        val ctx = context(root)
        val id = previous.getString("id")
        val archiveA = File(ctx.cacheDir, "source-a.dfbackup")
        assertEquals(previous.getString("input"), BackupFormat.sha(archiveA))
        val old = previous.getJSONObject("records")
        val sameRecords = old.keys().asSequence().associateWith(old::getString)
        repeat(3) {
            restoreAgain(ctx, archiveA)
            assertEquals(sameRecords, proveConflicts(ctx, id, setOf("active note"), 1))
        }

        val donor = context(fresh())
        val empty = DailyFlowDatabase.open(donor)
        try { assertEquals(0, empty.taskDao().taskCount()) } finally { empty.close() }
        restoreAgain(donor, archiveA)
        val otherDb = DailyFlowDatabase.open(donor)
        val archiveB = File(ctx.cacheDir, "source-b.dfbackup")
        val otherId: String
        try {
            val repo = RoomTaskRepository(otherDb, clock)
            otherId = repo.create("SYNTHETIC same title", "unrelated ID", day)
            assertNotEquals(id, otherId)
            manager(donor, otherDb).export(Uri.fromFile(archiveB))
        } finally { otherDb.close() }
        assertNotEquals(BackupFormat.sha(archiveA), BackupFormat.sha(archiveB))
        restoreAgain(ctx, archiveB)
        val withSecondSource = proveConflicts(ctx, id, setOf("active note"), 2)
        assertEquals(2, withSecondSource.size)
        assertEquals(2, withSecondSource.values.toSet().size)
        assertTrue(withSecondSource.entries.containsAll(sameRecords.entries))
        restoreAgain(ctx, archiveB)
        assertEquals(withSecondSource, proveConflicts(ctx, id, setOf("active note"), 2))

        val db = DailyFlowDatabase.open(ctx)
        val exported = File(ctx.cacheDir, "combined-v3.dfbackup")
        try {
            assertEquals("unrelated ID", db.taskDao().task(otherId)!!.note)
            val m = manager(ctx, db)
            m.export(Uri.fromFile(exported))
            val v3 = BackupFormat.unpack(exported, File(ctx.cacheDir, "v3-verified"))
            assertEquals(3, v3.manifest.backupFormatVersion)
            assertEquals(withSecondSource.size, ConflictPreservation.validate(requireNotNull(v3.conflicts)).length())
        } finally { db.close() }
        restoreAgain(ctx, exported)
        assertEquals(withSecondSource, proveConflicts(ctx, id, setOf("active note"), 2))

        val updated = DailyFlowDatabase.open(ctx)
        try {
            RoomTaskRepository(updated, clock).updateContent(id, day, "SYNTHETIC same title", "another content version", EditScope.SERIES)
        } finally { updated.close() }
        restoreAgain(ctx, archiveA)
        val versions = proveConflicts(ctx, id, setOf("active note", "another content version"), 2)
        assertEquals(3, versions.size)
        assertTrue(versions.entries.containsAll(withSecondSource.entries))
        restoreAgain(ctx, archiveA)
        assertEquals(versions, proveConflicts(ctx, id, setOf("active note", "another content version"), 2))
        write(File(root, "reopened.json"), JSONObject().put("pid", Round2AuditSupport.pid)
            .put("previousPid", previous.getString("pid")).put("sameInputPasses", 5)
            .put("taskIds", JSONArray(listOf(id, otherId))).put("inputA", BackupFormat.sha(archiveA))
            .put("inputB", BackupFormat.sha(archiveB)).put("v3", BackupFormat.sha(exported))
            .put("conflictSources", JSONObject(versions)))
    }
    @Test fun haltDuringPartialSealWithWalAndConflict() = runBlocking {
        val root = fixture("prefix-halt")
        val ctx = context(root)
        val p = seedConflict(ctx)
        val main = ctx.getDatabasePath(p.source)
        val donor = File(root, "donor.db")
        main.copyTo(donor)
        SQLiteDatabase.openDatabase(donor.path, null, SQLiteDatabase.OPEN_READWRITE).use { sqlite ->
            assertTrue(sqlite.enableWriteAheadLogging())
            sqlite.rawQuery("PRAGMA wal_autocheckpoint=0", null).use { c -> while (c.moveToNext()) Unit }
            sqlite.execSQL("UPDATE tasks SET note='first committed frame' WHERE id=?", arrayOf(p.id))
            sqlite.execSQL("UPDATE tasks SET note='active note' WHERE id=?", arrayOf(p.id))
            File(donor.path + "-wal").copyTo(File(main.path + "-wal"))
            File(donor.path + "-shm").copyTo(File(main.path + "-shm"))
        }
        val before = group(ctx, p.source)
        assertEquals(setOf(p.source, p.source + "-wal", p.source + "-shm"), before.keys)
        perform(ctx) { phase ->
            if (phase == "seal-copy") {
                val current = plan(ctx)
                assertFalse(current.optBoolean("sealed"))
                val folder = File(request(ctx).parentFile, current.getString("sealDirectory"))
                val partial = File(folder, p.source + ".partial")
                val prefix = ByteArray(512).also { buffer -> java.io.DataInputStream(main.inputStream()).use { it.readFully(buffer) } }
                assertEquals(512, prefix.size)
                assertTrue(main.length() > prefix.size)
                assertFalse(partial.exists())
                partial.outputStream().use { out -> out.write(prefix); out.fd.sync() }
                val archive = File(request(ctx).parentFile, current.getString("archive"))
                write(File(root, "stage.json"), JSONObject().put("pid", Round2AuditSupport.pid)
                    .put("id", p.id).put("source", p.source).put("plan", current.getString("id"))
                    .put("before", JSONObject(before)).put("partial", partial.path).put("partialSha", BackupFormat.sha(partial))
                    .put("archive", archive.path).put("archiveSha", BackupFormat.sha(archive))
                    .put("input", p.input.path).put("inputSha", BackupFormat.sha(p.input))
                    .put("snapshot", p.snapshot.path).put("snapshotSha", BackupFormat.sha(p.snapshot)))
                Runtime.getRuntime().halt(86)
            }
        }
        fail("Controlled halt did not reach the partial seal")
    }

    @Test fun reopenPartialSealRejectsChangedGroupAndResumesConflictOnce() = runBlocking {
        val root = fixture("prefix-halt")
        val prior = JSONObject(File(root, "stage.json").readText())
        assertNotEquals(prior.getString("pid"), Round2AuditSupport.pid)
        val ctx = context(root)
        val source = prior.getString("source")
        val baseline = prior.getJSONObject("before")
        val expected = baseline.keys().asSequence().associateWith(baseline::getString)
        val id = prior.getString("id")
        assertEquals(expected, group(ctx, source))
        val requestId = prior.getString("plan")
        assertEquals(requestId, plan(ctx).getString("id"))
        assertFalse(plan(ctx).optBoolean("sealed"))
        for (name in listOf("partial", "archive", "input", "snapshot")) {
            assertEquals(prior.getString(name + "Sha"), BackupFormat.sha(File(prior.getString(name))))
        }
        val journal = File(ctx.getDatabasePath(source).path + "-journal")
        journal.writeText("SYNTHETIC new rollback journal")
        val altered = group(ctx, source)
        assertTrue(runCatching { perform(ctx) }.exceptionOrNull() is BackupFailure)
        assertEquals(altered, group(ctx, source))
        assertEquals(source, ActiveDatabase.selectedName(ctx))
        assertEquals(requestId, plan(ctx).getString("id"))
        val witness = File(root, "preserved-journal")
        assertTrue(journal.renameTo(witness))
        assertEquals(altered.getValue(journal.name), BackupFormat.sha(witness))
        val outcome = perform(ctx)
        assertEquals(outcome.activatedDatabase, ActiveDatabase.selectedName(ctx))
        assertEquals(expected, group(ctx, source))
        assertFalse(ActiveDatabase.rescuePending(ctx))
        val receipt = File(request(ctx).parentFile, "completed-$requestId.json")
        assertTrue(receipt.isFile)
        for (name in listOf("partial", "archive", "input", "snapshot")) {
            assertEquals(prior.getString(name + "Sha"), BackupFormat.sha(File(prior.getString(name))))
        }
        val db = DailyFlowDatabase.open(ctx)
        try { assertTrue(manager(ctx, db).retrySynchronizationResult().completed) } finally { db.close() }
        val graphs = proveConflicts(ctx, id, setOf("active note"), 1)
        assertEquals(1, graphs.size)
        val selected = ActiveDatabase.selectedName(ctx)
        assertTrue(runCatching { perform(ctx) }.exceptionOrNull() is BackupFailure)
        assertEquals(selected, ActiveDatabase.selectedName(ctx))
        write(File(root, "resume.json"), JSONObject().put("oldPid", prior.getString("pid")).put("pid", Round2AuditSupport.pid)
            .put("samePlan", requestId).put("beforeAndAfter", JSONObject(expected)).put("selected", selected)
            .put("partialSha", prior.getString("partialSha")).put("newJournalSafelyHeld", BackupFormat.sha(witness))
            .put("retainedConflictIds", JSONObject(graphs)).put("completionReceipt", BackupFormat.sha(receipt)))
    }
}
