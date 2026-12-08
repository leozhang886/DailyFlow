package com.dailyflow.app.calendar

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.data.RoomTaskRepository
import com.dailyflow.app.domain.Frequency
import com.dailyflow.app.domain.RecurrenceRule
import java.time.DayOfWeek
import java.time.LocalDate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
class CalendarConfirmationTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val day = LocalDate.of(2027, 2, 14)
    private fun openAsset(path: String) = app.assets.open(path)
    private fun openYear() = openAsset("annual-calendars/cn-mainland-2027.dailyflow-calendar.json")
    private fun builtIn() = requireNotNull(CalendarPackageImports.previewBuiltIn(2027, openAsset = ::openAsset))
    private fun classify(pack: VerifiedCalendar) = CalendarDateClassifier(listOf(pack)).classify(day)

    private fun assertPending(result: CalendarClassification) {
        assertFalse(result.yearConfirmed)
        assertEquals(CalendarWorkStatus.UNKNOWN, result.workStatus)
        assertNull(result.isWorkday)
        assertNull(result.isRestDay)
        assertNull(result.statutoryHoliday)
        assertNull(result.inHolidayPeriod)
    }

    private suspend fun withRoom(test: suspend (DailyFlowDatabase) -> Unit) {
        val db = Room.inMemoryDatabaseBuilder(app, DailyFlowDatabase::class.java).build()
        try { test(db) } finally { db.close() }
    }

    // Use the real days and source metadata in the already supported v1 structure, in a test database.
    private fun legacyFile(): ByteArray {
        val source = builtIn().candidate.value
        return CalendarFormat.encode(source.copy(
            formatVersion = 1, periods = null, days = source.days.map { it.copy(statutoryHoliday = null) },
        ))
    }

    @Test fun handSelectedFileStillRequiresSourceConfirmation() {
        val preview = CalendarPackageImports.previewFile(openYear())
        assertEquals(CalendarImportAction.CONFIRM_SOURCE, preview.action)
        assertEquals(CalendarSourceConfirmation.PENDING, preview.candidate.verification.source)
        assertEquals(CalendarIntegrityStatus.VERIFIED, preview.candidate.verification.integrity)
        assertEquals(CalendarActivationStatus.INACTIVE, preview.candidate.verification.activation)
        assertPending(classify(preview.candidate))
        assertEquals(CalendarDayType.MAKEUP_WORKDAY, preview.candidate.value.days.single { it.date == day }.type)
    }

    @Test fun matchingExpectedArchiveHashDoesNotEstablishSourceOrActivation() {
        val expected = builtIn().candidate.archiveSha256
        val candidate = CalendarPackageImports.previewFile(openYear(), expectedArchiveSha256 = expected).candidate
        assertEquals(expected, candidate.archiveSha256)
        assertEquals(CalendarIntegrityStatus.VERIFIED, candidate.verification.integrity)
        assertPending(classify(candidate))
    }

    @Test fun decodingAloneLeavesSourcePending() {
        val candidate = openYear().use { CalendarFormat.decode(it) }
        assertEquals(CalendarSourceConfirmation.PENDING, candidate.verification.source)
        assertPending(classify(candidate))
    }

    @Test fun checkedBuiltinIsSourceReviewedButNotDatabaseActive() = runBlocking {
        withRoom { db ->
            val reviewed = builtIn().candidate
            val classified = classify(reviewed)
            assertTrue(classified.yearConfirmed)
            assertEquals(CalendarSourceConfirmation.BUILTIN_REVIEWED, classified.verification.source)
            assertEquals(CalendarIntegrityStatus.VERIFIED, classified.verification.integrity)
            assertEquals(CalendarActivationStatus.INACTIVE, classified.verification.activation)
            assertPending(CalendarRepository(db).classify(day))
        }
    }

    @Test fun missingYearIsNotYetCheckedAndHasNoActiveSelection() = runBlocking {
        withRoom { db ->
            val absent = CalendarRepository(db).classify(day)
            assertPending(absent)
            assertEquals(CalendarIntegrityStatus.NOT_CHECKED, absent.verification.integrity)
            assertEquals(CalendarActivationStatus.INACTIVE, absent.verification.activation)
            assertFalse(CalendarDateClassifier(emptyList()).classify(day).yearConfirmed)
        }
    }

    @Test fun incompleteArchiveIsRejectedBeforeAnySelection() = runBlocking {
        withRoom { db ->
            val value = builtIn().candidate.value
            val partial = CalendarFormat.encode(value.copy(days = value.days.dropLast(1)))
            assertThrows(CalendarFailure::class.java) { CalendarPackageImports.previewFile(partial.inputStream()) }
            assertNull(db.calendarDao().year(2027))
            assertPending(CalendarRepository(db).classify(day))
        }
    }

    @Test fun missingDayInActiveLegacySelectionFailsIntegrityForIntactQuery() = runBlocking {
        withRoom { db ->
            val repo = CalendarRepository(db)
            val p = repo.preview(legacyFile().inputStream())
            repo.import(p.token, true)
            assertTrue(repo.classify(day).yearConfirmed)
            db.openHelper.writableDatabase.execSQL("DELETE FROM calendar_days WHERE datasetId = ? AND date = ?",
                arrayOf(p.datasetId, day.plusDays(1).toEpochDay()))
            val failed = repo.classify(day)
            assertPending(failed)
            assertEquals(CalendarSourceConfirmation.USER_CONFIRMED, failed.verification.source)
            assertEquals(CalendarIntegrityStatus.FAILED, failed.verification.integrity)
            assertEquals(CalendarActivationStatus.ACTIVE, failed.verification.activation)
        }
    }

    @Test fun badArchiveHashAndChangedActivePayloadKeepDatesUnconfirmed() = runBlocking {
        withRoom { db ->
            assertThrows(CalendarFailure::class.java) {
                CalendarPackageImports.previewFile(openYear(), expectedArchiveSha256 = "0".repeat(64))
            }
            val repo = CalendarRepository(db)
            assertPending(repo.classify(day))
            val p = repo.preview(legacyFile().inputStream())
            repo.import(p.token, true)
            db.openHelper.writableDatabase.execSQL("UPDATE calendar_days SET holidayName = ? WHERE datasetId = ? AND date = ?",
                arrayOf("仅测试内容差异", p.datasetId, day.toEpochDay()))
            val failed = repo.classify(day)
            assertPending(failed)
            assertEquals(CalendarIntegrityStatus.FAILED, failed.verification.integrity)
        }
    }

    @Test fun legacyPreviewRequiresExplicitConfirmationAndCommittedActivePointer() = runBlocking {
        withRoom { db ->
            val repo = CalendarRepository(db)
            val p = repo.preview(legacyFile().inputStream())
            assertPending(repo.classify(day))
            try {
                repo.import(p.token, false)
                fail("unconfirmed import must be rejected")
            } catch (_: CalendarFailure) {
                assertNull(db.calendarDao().year(2027))
                assertPending(repo.classify(day))
            }
            repo.import(p.token, true)
            val selected = repo.classify(day)
            assertTrue(selected.yearConfirmed)
            assertEquals(CalendarVerification(CalendarSourceConfirmation.USER_CONFIRMED, CalendarIntegrityStatus.VERIFIED,
                CalendarActivationStatus.ACTIVE), selected.verification)
            assertEquals(p.datasetId, selected.datasetId)
        }
    }

    @Test fun repeatingPreviewDoesNotAlterPersistedSelectionOrPromoteDraft() = runBlocking {
        withRoom { db ->
            val repo = CalendarRepository(db)
            val p = repo.preview(legacyFile().inputStream())
            repo.import(p.token, true)
            val before = repo.classify(day)
            val activeBefore = db.calendarDao().year(2027)
            val draft = CalendarPackageImports.previewFile(openYear()).candidate
            repeat(3) {
                val again = CalendarPackageImports.previewFile(openYear(), active = draft)
                assertEquals(CalendarImportAction.ALREADY_ACTIVE, again.action)
                assertEquals(CalendarActivationStatus.INACTIVE, again.candidate.verification.activation)
                assertPending(classify(again.candidate))
                assertEquals(before, repo.classify(day))
                assertEquals(activeBefore, db.calendarDao().year(2027))
            }
        }
    }

    @Test fun pendingCalendarLeavesLegacyDailyWeeklyAndSingleOccurrencesUnchanged() = runBlocking {
        withRoom { db ->
            val repository = RoomTaskRepository(db)
            val ids = setOf(repository.create("每日", "", day, RecurrenceRule(Frequency.DAILY)),
                repository.create("每周", "", day, RecurrenceRule(Frequency.WEEKLY, weekdays = setOf(DayOfWeek.SUNDAY))),
                repository.create("单次", "", day))
            val before = repository.observeDay(day).first()
            assertPending(classify(CalendarPackageImports.previewFile(openYear()).candidate))
            val after = repository.observeDay(day).first()
            assertEquals(before, after)
            assertEquals(3, after.size)
            assertEquals(ids, after.map { it.taskId }.toSet())
        }
    }

    @Test fun sourceApprovedInactiveUserDataStillDoesNotConfirmADate() {
        val checked = builtIn().candidate
        val approvedOnly = VerifiedCalendar(checked.value, checked.datasetId, checked.archiveSha256,
            CalendarVerification(CalendarSourceConfirmation.USER_CONFIRMED, CalendarIntegrityStatus.VERIFIED,
                CalendarActivationStatus.INACTIVE))
        assertPending(classify(approvedOnly))
    }

    @Test fun roomStillUsesAllFourteenExportedVersionSixTables() = runBlocking {
        withRoom { db ->
            val sqlite = db.openHelper.writableDatabase
            assertEquals(7, sqlite.version)
            fun exportedTables(version: Int): Set<String> {
                val resource = requireNotNull(javaClass.classLoader?.getResourceAsStream(
                    "com.dailyflow.app.data.DailyFlowDatabase/$version.json"))
                val entities = JSONObject(resource.bufferedReader().use { it.readText() })
                    .getJSONObject("database").getJSONArray("entities")
                return (0 until entities.length()).map { entities.getJSONObject(it).getString("tableName") }.toSet()
            }
            val legacy = exportedTables(6)
            assertEquals(14, legacy.size)
            val expected = exportedTables(7)
            assertEquals(legacy + setOf("personal_day_overrides", "history_adjustment_events"), expected)
            val actual = sqlite.query("SELECT name FROM sqlite_master WHERE type='table'").use { rows ->
                buildSet {
                    while (rows.moveToNext()) {
                        val name = rows.getString(0)
                        if (!name.startsWith("sqlite_") && name !in setOf("android_metadata", "room_master_table")) add(name)
                    }
                }
            }
            assertEquals(16, expected.size)
            assertEquals(expected, actual)
        }
    }
}
