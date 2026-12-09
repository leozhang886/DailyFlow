package com.dailyflow.app.backup

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.calendar.*
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.data.RoomTaskRepository
import com.dailyflow.app.domain.*
import com.dailyflow.app.reminders.*
import java.io.File
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
class Phase2CBackupCompatibilityTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val date = LocalDate.of(2026, 2, 21)
    private val clock = Clock.fixed(date.atStartOfDay().toInstant(ZoneOffset.UTC), ZoneOffset.UTC)
    private lateinit var db: DailyFlowDatabase
    private lateinit var manager: BackupManager

    @Before fun open() {
        db = DailyFlowDatabase.open(context)
        wire()
    }
    @After fun close() {
        try { runBlocking { manager.discardPreview() } } finally { db.close() }
    }
    private fun wire() {
        val scheduler = RecordingScheduler()
        val notifier = RecordingNotifier()
        val sync = RestoreSynchronizer(db, File(context.filesDir, "backup-sync"), scheduler, notifier, {}, clock)
        val engine = ReminderEngine(db, scheduler, notifier, clock, { ZoneOffset.UTC }, recoverRestore = sync::ready)
        manager = BackupManager(context, { db }, { engine }, { sync }, clock = clock,
            availableBytes = { Long.MAX_VALUE })
    }
    private fun archive(name: String) = File(context.cacheDir, name + "-" + UUID.randomUUID() + ".dfbackup")
    private fun legacy(format: Int): File = archive("frozen-$format").also { file ->
        javaClass.getResourceAsStream("/phase2c/legacy-format-$format.dfbackup")!!.use { input ->
            file.outputStream().use(input::copyTo)
        }
    }
    private suspend fun prepare(file: File): ImportPreview {
        val preview = manager.preview(Uri.fromFile(file))
        assertTrue(manager.restore(preview.token, true).activationPending)
        return preview
    }
    private fun hashes(name: String) = DatabaseFileLifecycle.group(context.getDatabasePath(name))
        .associate { it.name to BackupFormat.sha(it) }
    private suspend fun activate(interrupt: Boolean = false) {
        val original = ActiveDatabase.selectedName(context)
        manager.discardPreview()
        db.close()
        val before = hashes(original)
        if (interrupt) {
            try {
                DamageRescue.perform(context, true, freeBytes = { Long.MAX_VALUE }, clock = clock) {
                    if (it == "ready-to-publish") error("SYNTHETIC pre-publication interruption")
                }
                fail("Injected restore reached completion")
            } catch (_: BackupFailure) { }
            assertTrue(ActiveDatabase.rescuePending(context))
            assertEquals(original, ActiveDatabase.selectedName(context))
            assertEquals(before, hashes(original))
        }
        val result = DamageRescue.perform(context, true, freeBytes = { Long.MAX_VALUE }, clock = clock)
        assertNotEquals(original, result.activatedDatabase)
        assertEquals(before, hashes(original))
        assertFalse(ActiveDatabase.rescuePending(context))
        db = DailyFlowDatabase.open(context)
        BackupSchema.checkDatabase(db.openHelper.readableDatabase)
        wire()
    }

    @Test fun auditedFormatsOneTwoAndThreeRestoreWithCurrentPersonalDataAndHistory() = runBlocking {
        val past = date.minusDays(2)
        val personal = CalendarUserRepository(db, clock)
        personal.setDay(past, PersonalDayMode.AS_WORKDAY, true)
        personal.setDay(past, PersonalDayMode.CLEAR, true)
        val prior = requireNotNull(db.calendarUserDao().day(past))
        val events = db.calendarUserDao().events(past)
        val id = RoomTaskRepository(db, clock).create("CURRENT synthetic history", "protected note", date)
        RoomTaskRepository(db, clock).setCompleted(id, date, true)
        val completed = requireNotNull(db.calendarDao().completed(id, date))
        for (format in 1..3) {
            val input = legacy(format)
            val sha = BackupFormat.sha(input)
            val preview = prepare(input)
            assertEquals(format, preview.manifest.backupFormatVersion)
            assertEquals(if (format == 1) 5 else 6, preview.manifest.databaseSchemaVersion)
            activate()
            assertEquals(sha, BackupFormat.sha(input))
            val visible = requireNotNull(db.calendarUserDao().day(past))
            assertEquals(prior.mode, visible.mode)
            assertEquals(prior.createdAt, visible.createdAt)
            assertEquals(prior.updatedAt, visible.updatedAt)
            assertEquals(events, db.calendarUserDao().events(past))
            assertEquals(completed, db.calendarDao().completed(id, date))
        }
        assertTrue(ConflictPreservation.validate(requireNotNull(ConflictPreservation.active(context, db.openHelper.databaseName))).length() > 0)
    }

    @Test fun newFormatsRestoreWholeCalendarRulesAndDeduplicateConflictArchives() = runBlocking {
        val calendar = CalendarRepository(db, clock)
        val preview = calendar.previewBuiltIn(2026) { context.assets.open(it) }
        calendar.import(preview.token, false)
        val personal = CalendarUserRepository(db, clock)
        val past = date.minusDays(1)
        personal.setDay(past, PersonalDayMode.AS_REST_DAY, true)
        val oldEvent = db.calendarUserDao().events(past).single()
        personal.setDay(date, PersonalDayMode.AS_WORKDAY)
        val tasks = RoomTaskRepository(db, clock, true)
        val work = tasks.create("SYNTHETIC work", "same history", date, RecurrenceRule(Frequency.WORKDAY))
        tasks.setCompleted(work, date, true)
        val completed = requireNotNull(db.calendarDao().completed(work, date))
        val rest = tasks.create("SYNTHETIC rest", "", date, RecurrenceRule(Frequency.REST_DAY))
        val version = requireNotNull(db.taskDao().task(rest)).stateRevision
        tasks.changeRecurrence(rest, date.plusDays(1), RecurrenceRule(Frequency.HOLIDAY_PERIOD), version) { date }
        val format4 = archive("format4")
        manager.export(Uri.fromFile(format4))
        val frozenSha = BackupFormat.sha(format4)
        assertEquals(4, manager.preview(Uri.fromFile(format4)).manifest.backupFormatVersion)
        manager.discardPreview()
        personal.setDay(date, PersonalDayMode.CLEAR)
        db.openHelper.writableDatabase.execSQL(
            "UPDATE history_adjustment_events SET recordedAt=? WHERE eventId=?", arrayOf(oldEvent.recordedAt + 1, oldEvent.eventId))
        val changedEvent = db.calendarUserDao().events(past).single()
        var previousIds: Set<String>? = null
        repeat(2) { round ->
            val archived = prepare(format4)
            assertEquals(7, archived.manifest.databaseSchemaVersion)
            assertEquals(2L, archived.manifest.counts["personal_day_overrides"])
            assertEquals(1L, archived.manifest.counts["history_adjustment_events"])
            activate(interrupt = round == 0)
            assertEquals(frozenSha, BackupFormat.sha(format4))
            assertEquals("CLEAR", db.calendarUserDao().day(date)?.mode)
            assertEquals(changedEvent, db.calendarUserDao().events(past).single())
            assertEquals(completed, db.calendarDao().completed(work, date))
            assertEquals(Frequency.WORKDAY, db.taskDao().rule(work)?.frequency)
            assertEquals(Frequency.REST_DAY, db.taskDao().rule(rest)?.frequency)
            assertEquals(Frequency.HOLIDAY_PERIOD, db.taskDao().version(rest, date.plusDays(1))?.frequency)
            assertEquals(preview.datasetId, db.calendarDao().year(2026)?.activeDatasetId)
            assertEquals(true, CalendarRepository(db, clock).classify(date).inHolidayPeriod)
            val records = ConflictPreservation.validate(requireNotNull(ConflictPreservation.active(context, db.openHelper.databaseName)))
            val scopes = (0 until records.length()).map { records.getJSONObject(it).getString("scope") }
            assertEquals(setOf("personal_day_overrides:CN-MAINLAND:" + date.toEpochDay(),
                "history_adjustment_events:" + oldEvent.eventId), scopes.toSet())
            val ids = (0 until records.length()).map { records.getJSONObject(it).getString("id") }.toSet()
            assertEquals(2, ids.size)
            previousIds?.let { assertEquals(it, ids) }
            previousIds = ids
        }
        val format5 = archive("format5")
        manager.export(Uri.fromFile(format5))
        val attached = manager.preview(Uri.fromFile(format5)).manifest
        assertEquals(5, attached.backupFormatVersion)
        assertNotNull(attached.conflictBundleSha256)
        assertTrue(manager.restore(manager.preview(Uri.fromFile(format5)).token, true).activationPending)
        activate()
        assertEquals("CLEAR", db.calendarUserDao().day(date)?.mode)
        assertEquals(completed, db.calendarDao().completed(work, date))
        val selected = RoomTaskRepository(db, clock, true)
        assertTrue(selected.observeDay(date).first().single { it.taskId == work }.completed)
        selected.delete(rest, date, EditScope.SERIES)
        assertTrue(selected.observeDay(date.plusDays(1)).first().none { it.taskId == rest })
    }

    @Test fun currentReaderRejectsFutureProtocolAndFutureSchemaIndependently() {
        val valid = BackupFormat.unpack(legacy(2), File(context.cacheDir, "version-boundary"))
        val manifest = File(valid.data.parentFile, "manifest.json")
        val unmodified = manifest.readText()
        for ((field, unsupported, reason) in listOf(
            Triple("backupFormatVersion", 6, "备份格式版本"),
            Triple("databaseSchemaVersion", 8, "数据库备份版本"),
        )) {
            manifest.writeText(JSONObject(unmodified).put(field, unsupported).toString())
            try {
                BackupFormat.readManifest(manifest)
                fail("Unsupported " + field + " accepted")
            } catch (failure: BackupFailure) {
                assertTrue(failure.explanation, failure.explanation.contains(reason))
            }
        }
    }

    @Test fun mismatchedFormatAndLegacyPendingRequestStopBeforePublication() = runBlocking {
        val source = legacy(2)
        val unpacked = BackupFormat.unpack(source, File(context.cacheDir, "forged-header"))
        val manifest = File(unpacked.data.parentFile, "manifest.json")
        manifest.writeText(JSONObject(manifest.readText()).put("databaseSchemaVersion", 7).toString())
        try { BackupFormat.readManifest(manifest); fail("Cross-version header accepted") } catch (_: BackupFailure) { }
        val keep = RoomTaskRepository(db, clock).create("preserve original", "", date)
        prepare(source)
        manager.discardPreview()
        db.close()
        val marker = File(context.filesDir, "data-rescue/request.json")
        val legacyPlan = JSONObject(marker.readText())
        legacyPlan.remove("targetSchema")
        marker.writeText(legacyPlan.toString())
        val markerSha = BackupFormat.sha(marker)
        val selected = ActiveDatabase.readSelection(context)
        val originalHashes = hashes(selected.name)
        try {
            DamageRescue.perform(context, true, freeBytes = { Long.MAX_VALUE }, clock = clock)
            fail("Unversioned legacy plan published a v7 target")
        } catch (error: BackupFailure) { assertTrue(error.explanation.contains("旧版恢复计划")) }
        assertEquals(selected, ActiveDatabase.readSelection(context))
        assertEquals(originalHashes, hashes(selected.name))
        assertEquals(markerSha, BackupFormat.sha(marker))
        assertTrue(ActiveDatabase.rescuePending(context))
        android.database.sqlite.SQLiteDatabase.openDatabase(context.getDatabasePath(selected.name).path, null,
            android.database.sqlite.SQLiteDatabase.OPEN_READONLY).use { existing ->
            existing.rawQuery("SELECT title FROM tasks WHERE id=?", arrayOf(keep)).use { row ->
                assertTrue(row.moveToFirst()); assertEquals("preserve original", row.getString(0))
            }
        }
    }
}
