package com.dailyflow.app.data

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.backup.BackupSchema
import com.dailyflow.app.calendar.*
import com.dailyflow.app.domain.*
import java.time.Clock
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class Independent2BRecurrenceAuditTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private fun day(text: String) = LocalDate.parse(text)
    private fun clock(date: LocalDate) = Clock.fixed(date.atStartOfDay().toInstant(ZoneOffset.UTC), ZoneOffset.UTC)
    private fun official(year: Int = 2026) =
        requireNotNull(CalendarPackageImports.previewBuiltIn(year) { app.assets.open(it) }).candidate

    private suspend fun inDatabase(file: String? = null, check: suspend (DailyFlowDatabase) -> Unit) {
        val db = if (file == null) Room.inMemoryDatabaseBuilder(app, DailyFlowDatabase::class.java).build()
            else Room.databaseBuilder(app, DailyFlowDatabase::class.java, file).build()
        try { check(db) } finally { db.close() }
    }

    private fun fixture(db: DailyFlowDatabase, today: LocalDate, classifier: CalendarDateClassifier? = null) =
        RoomTaskRepository(db, clock(today), true, classifier?.let { it::classify })

    private fun qualification(date: LocalDate, frequency: Frequency, value: CalendarClassification?) =
        RecurrenceEngine.qualification(OccurrenceContext(date), RecurrenceRule(frequency), date, date, value)

    private suspend fun rejects(operation: suspend () -> Unit) {
        try { operation(); fail("The operation unexpectedly committed") } catch (_: IllegalArgumentException) { return }
    }

    private fun snapshotCount(db: DailyFlowDatabase): Int =
        db.openHelper.readableDatabase.query("SELECT count(*) FROM completed_occurrence_snapshots").use { cursor ->
            assertTrue(cursor.moveToFirst())
            cursor.getInt(0)
        }

    @Test fun sixRulesFollowOfficialIntervalsAndOrdinaryCalendarArithmetic() = runBlocking {
        inDatabase { db ->
            val start = day("2026-01-01")
            val repo = fixture(db, start, CalendarDateClassifier(listOf(official(), official(2027))))
            val once = repo.create("once", "", day("2026-02-21"))
            val daily = repo.create("daily", "", start, RecurrenceRule(Frequency.DAILY))
            val weekly = repo.create("weekly", "", start, RecurrenceRule(Frequency.WEEKLY,
                weekdays = setOf(DayOfWeek.TUESDAY, DayOfWeek.SATURDAY)))
            val work = repo.create("work", "", start, RecurrenceRule(Frequency.WORKDAY))
            val rest = repo.create("rest", "", start, RecurrenceRule(Frequency.REST_DAY))
            val period = repo.create("period", "", start, RecurrenceRule(Frequency.HOLIDAY_PERIOD))
            val cases = linkedMapOf(
                "2026-02-14" to setOf(daily, weekly, work),
                "2026-02-15" to setOf(daily, rest, period),
                "2026-02-21" to setOf(once, daily, weekly, rest, period),
                "2026-02-23" to setOf(daily, rest, period),
                "2026-02-24" to setOf(daily, weekly, work),
                "2026-10-07" to setOf(daily, rest, period),
                "2026-10-08" to setOf(daily, work),
                "2026-12-31" to setOf(daily, work),
                "2027-01-01" to setOf(daily, rest, period),
            )
            for ((text, expected) in cases) {
                val date = day(text)
                val planned = repo.observePlannedDay(date).first()
                assertEquals(text, expected, planned.map { it.taskId }.toSet())
                assertEquals(text, expected.size, planned.map { it.taskId to it.date }.distinct().size)
                assertEquals(text, expected.size, planned.size)
                assertEquals(planned, repo.observeDay(date).first())
            }
            assertEquals(6, db.taskDao().taskCount())
            assertEquals(0, db.taskDao().dayStateCount())
        }
    }

    @Test fun pendingSourceIntegrityActivationAndYearStayDistinct() {
        val date = day("2026-02-21")
        val builtIn = official()
        val manual = CalendarPackageImports.previewFile(app.assets.open("annual-calendars/cn-mainland-2026.dailyflow-calendar.json"))
        val pending = CalendarDateClassifier(listOf(manual.candidate)).classify(date)
        assertEquals(CalendarImportAction.CONFIRM_SOURCE, manual.action)
        assertEquals(CalendarSourceConfirmation.PENDING, pending.verification.source)
        assertEquals(CalendarIntegrityStatus.VERIFIED, pending.verification.integrity)
        assertEquals(CalendarActivationStatus.INACTIVE, pending.verification.activation)
        val inactive = builtIn.verification.copy(source = CalendarSourceConfirmation.USER_CONFIRMED)
        val failed = inactive.copy(activation = CalendarActivationStatus.ACTIVE, integrity = CalendarIntegrityStatus.FAILED)
        val unverified = listOf(inactive, failed).map { verification ->
            CalendarDateClassifier(listOf(VerifiedCalendar(builtIn.value, builtIn.datasetId,
                builtIn.archiveSha256, verification))).classify(date)
        }
        for (value in listOf(pending, *unverified.toTypedArray(), CalendarDateClassifier(emptyList()).classify(date), null)) {
            for (frequency in Frequency.entries.filter { it.usesCalendar }) {
                assertEquals(OccurrenceQualification.PENDING, qualification(date, frequency, value))
            }
            assertEquals(OccurrenceQualification.MATCH, qualification(date, Frequency.DAILY, value))
            assertEquals(OccurrenceQualification.MATCH, RecurrenceEngine.qualification(OccurrenceContext(date),
                RecurrenceRule(Frequency.WEEKLY, weekdays = setOf(date.dayOfWeek)), date, date, value))
            assertEquals(OccurrenceQualification.MATCH, RecurrenceEngine.qualification(OccurrenceContext(date), null, date, date, value))
        }
        val reviewed = CalendarDateClassifier(listOf(builtIn)).classify(date)
        assertEquals(CalendarActivationStatus.INACTIVE, reviewed.verification.activation)
        assertEquals(OccurrenceQualification.MATCH, qualification(date, Frequency.HOLIDAY_PERIOD, reviewed))
    }

    @Test fun installedV1CorruptionAndV2PreviewLeaveDatabaseUnchanged() = runBlocking {
        inDatabase { db ->
            val date = day("2026-01-08")
            val calendars = CalendarRepository(db)
            val source = official().value
            val legacy = source.copy(formatVersion = 1, periods = null, days = source.days.map { it.copy(statutoryHoliday = null) })
            val repo = fixture(db, date)
            val work = repo.create("work", "", date, RecurrenceRule(Frequency.WORKDAY))
            val holiday = repo.create("holiday", "", date, RecurrenceRule(Frequency.HOLIDAY_PERIOD))
            assertEquals(2, repo.observePlannedDay(date).first().count { it.qualification == OccurrenceQualification.PENDING })
            val preview = calendars.preview(CalendarFormat.encode(legacy).inputStream())
            calendars.import(preview.token, true)
            assertEquals(listOf(work), repo.observeDay(date).first().map { it.taskId })
            assertEquals(OccurrenceQualification.PENDING, repo.observePlannedDay(date).first().single { it.taskId == holiday }.qualification)
            val before = db.calendarDao().year(2026)
            val versionTwo = app.assets.open("annual-calendars/cn-mainland-2026.dailyflow-calendar.json")
            try { calendars.preview(versionTwo); fail("v2 passed the v6 activation preview") } catch (_: CalendarFailure) { }
            assertEquals(before, db.calendarDao().year(2026))
            db.openHelper.writableDatabase.execSQL("UPDATE calendar_days SET dayType=? WHERE datasetId=? AND date=?",
                arrayOf("NORMAL_REST_DAY", requireNotNull(before).activeDatasetId, date.toEpochDay()))
            assertEquals(CalendarIntegrityStatus.FAILED, calendars.classify(date).verification.integrity)
            assertTrue(repo.observeDay(date).first().isEmpty())
            assertEquals(2, repo.observePlannedDay(date).first().count { it.qualification == OccurrenceQualification.PENDING })
        }
    }

    @Test fun concurrentVersionAndCompletionCommitOnceForTheSameDate() = runBlocking {
        inDatabase { db ->
            val start = day("2026-02-14")
            val date = day("2026-02-21")
            val repo = fixture(db, start, CalendarDateClassifier(listOf(official())))
            val id = repo.create("version", "", start, RecurrenceRule(Frequency.DAILY, untilDate = date))
            val revision = requireNotNull(db.taskDao().task(id)).stateRevision
            val outcomes = coroutineScope {
                listOf(Frequency.REST_DAY, Frequency.HOLIDAY_PERIOD).map { frequency ->
                    async {
                        try {
                            repo.changeRecurrence(id, date, RecurrenceRule(frequency), revision) { start }
                            true
                        } catch (_: IllegalArgumentException) { false }
                    }
                }.awaitAll()
            }
            assertEquals(1, outcomes.count { it })
            assertEquals(1, db.taskDao().versions(id).size)
            val version = requireNotNull(db.taskDao().version(id, date))
            assertNull(version.untilDate)
            assertEquals("CN-MAINLAND", version.calendarRegion)
            coroutineScope { List(4) { async { repo.setCompleted(id, date, true) } }.awaitAll() }
            val row = repo.observeDay(date).first().single()
            assertEquals(id to date, row.taskId to row.date)
            assertTrue(row.completed)
            assertEquals(1, db.taskDao().dayStateCount())
            assertEquals(1, snapshotCount(db))
            assertEquals(1, db.taskDao().taskCount())
            assertEquals(row, repo.observeDay(date).first().single())
            assertEquals(revision + 2, requireNotNull(db.taskDao().task(id)).stateRevision)
        }
    }

    @Test fun forceAndSkipKeepIdentityAndHistoryAcrossPhysicalReopen() = runBlocking {
        val file = "audit-2b-" + UUID.randomUUID() + ".db"
        val done = day("2026-10-02")
        val recheck = done.plusDays(2)
        val stop = recheck.plusDays(6)
        val annual = CalendarDateClassifier(listOf(official()))
        lateinit var id: String
        lateinit var snapshot: CompletedOccurrenceSnapshot
        try {
            inDatabase(file) { db ->
                val repo = fixture(db, done, annual)
                id = repo.create("原标题", "原备注", done, RecurrenceRule(Frequency.HOLIDAY_PERIOD, untilDate = done))
                repo.setCompleted(id, done, true)
                snapshot = requireNotNull(db.calendarDao().completed(id, done))
                repo.updateContent(id, done, "后续标题", "后续备注", EditScope.SERIES)
                val version = requireNotNull(db.taskDao().task(id)).stateRevision
                repo.changeRecurrence(id, recheck, RecurrenceRule(Frequency.DAILY, untilDate = recheck), version) { done }
                val forced = recheck.plusDays(1)
                db.taskDao().saveException(TaskExceptionEntity(id, forced, deleted = true, updatedAt = 0))
                repo.recoverException(id, forced, true)
                assertEquals(id, repo.observeDay(forced).first().single().taskId)
                repo.delete(id, forced, EditScope.SINGLE)
                assertTrue(repo.observeDay(forced).first().isEmpty())
                assertTrue(repo.observeDay(forced.plusDays(1)).first().isEmpty())
                fixture(db, stop, annual).delete(id, stop, EditScope.SERIES)
                assertEquals(snapshot, db.calendarDao().completed(id, done))
            }
            inDatabase(file) { reopened ->
                val repo = fixture(reopened, stop, annual)
                val restored = repo.observeHistory(done, recheck).first().single { it.date == done }
                assertEquals(id to done, restored.taskId to restored.date)
                assertEquals(snapshot.title, restored.title)
                assertEquals(snapshot.note, restored.note)
                assertEquals(snapshot.completedAt, restored.completedAt)
                assertTrue(restored.completed)
                assertEquals(snapshot, reopened.calendarDao().completed(id, done))
                assertTrue(repo.observeDay(stop).first().isEmpty())
                assertEquals(1, reopened.taskDao().dayStateCount())
                assertEquals(1, snapshotCount(reopened))
            }
        } finally { app.deleteDatabase(file) }
    }

    @Test fun productionGateRejectsCreateDraftUpdateAndVersionBeforeCommit() = runBlocking {
        inDatabase { db ->
            val date = day("2026-05-02")
            val repo = RoomTaskRepository(db, clock(date))
            val original = RecurrenceRule(Frequency.WEEKLY, weekdays = setOf(date.dayOfWeek))
            val id = repo.create("original", "note", date, original)
            repo.setCompleted(id, date, true)
            val row = db.taskDao().task(id)
            val completion = db.calendarDao().completed(id, date)
            assertFalse(repo.calendarRuleEditingEnabled)
            for (frequency in Frequency.entries.filter { it.usesCalendar }) {
                val rule = RecurrenceRule(frequency)
                val draft = TaskDraft("changed", "", date, rule = rule)
                rejects { repo.create("blocked", "", date, rule) }
                rejects { repo.createTask(draft) }
                rejects { repo.changeRecurrence(id, date, rule, requireNotNull(row).stateRevision) { date } }
                rejects { repo.updateTask(id, date, draft, EditScope.SERIES) }
                rejects { repo.updateTask(id, date, draft, EditScope.SINGLE) }
                assertEquals(row, db.taskDao().task(id))
                assertEquals(completion, db.calendarDao().completed(id, date))
                assertNull(db.taskDao().exception(id, date))
                assertTrue(db.taskDao().versions(id).isEmpty())
            }
            val control = requireNotNull(repo.loadDraft(id, date, EditScope.SERIES))
            repo.updateTask(id, date, control.copy(title = "legacy-edit"), EditScope.SERIES)
            assertEquals("legacy-edit", db.taskDao().task(id)?.title)
            assertEquals(completion, db.calendarDao().completed(id, date))
            assertEquals(1, db.taskDao().taskCount())
            assertEquals(6, db.openHelper.writableDatabase.version)
            BackupSchema.checkDatabase(db.openHelper.writableDatabase)
        }
    }
}
