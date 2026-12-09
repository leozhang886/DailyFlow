package com.dailyflow.app.calendar

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.data.RoomTaskRepository
import com.dailyflow.app.domain.Frequency
import com.dailyflow.app.domain.RecurrenceRule
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.time.LocalDate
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
class IndependentRound2CalendarAuditTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val originalDate = LocalDate.of(2027, 2, 14)
    private fun open(path: String) = app.assets.open(path)
    private fun officialAsset(year: Int) = open("annual-calendars/cn-mainland-$year.dailyflow-calendar.json")
    private fun builtIn(year: Int) = requireNotNull(CalendarPackageImports.previewBuiltIn(year, openAsset = ::open))
    private fun classify(pack: VerifiedCalendar, date: LocalDate = originalDate) =
        CalendarDateClassifier(listOf(pack)).classify(date)

    private fun unknown(result: CalendarClassification) {
        assertFalse(result.yearConfirmed)
        assertEquals(CalendarDayType.UNKNOWN, result.type)
        assertEquals(CalendarWorkStatus.UNKNOWN, result.workStatus)
        assertNull(result.isWorkday)
        assertNull(result.isRestDay)
        assertNull(result.statutoryHoliday)
        assertNull(result.inHolidayPeriod)
        assertNull(result.holidayPeriod)
    }

    private suspend fun withDatabase(block: suspend (DailyFlowDatabase) -> Unit) {
        val db = Room.inMemoryDatabaseBuilder(app, DailyFlowDatabase::class.java).build()
        try { block(db) } finally { db.close() }
    }

    // Only the in-memory test file uses v1. The official v2 asset remains byte-for-byte unchanged.
    private fun legacyFile(year: Int): ByteArray {
        val v = builtIn(year).candidate.value
        return CalendarFormat.encode(v.copy(formatVersion = 1, periods = null,
            days = v.days.map { it.copy(statutoryHoliday = null) }))
    }

    @Test fun frozenInputReportsEveryStatusWithoutChangingItsBytes() {
        val bytes = officialAsset(2027).use { it.readBytes() }
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        assertEquals("56423f67f0eac68eec036d1616c565fbff7edbe18a46abe050bcf4fd2efc15fc", sha)
        val p = CalendarPackageImports.previewFile(ByteArrayInputStream(bytes))
        val result = classify(p.candidate)
        println("R2 frozen input: year=2027 date=$originalDate sha256=$sha action=${p.action} source=${result.verification.source} integrity=${result.verification.integrity} activation=${result.verification.activation} yearConfirmed=${result.yearConfirmed} classification=${result.type}")
        assertEquals(CalendarImportAction.CONFIRM_SOURCE, p.action)
        assertEquals(CalendarVerification(CalendarSourceConfirmation.PENDING, CalendarIntegrityStatus.VERIFIED,
            CalendarActivationStatus.INACTIVE), result.verification)
        assertEquals(p.candidate.verification, result.verification)
        unknown(result)
    }

    @Test fun sourceIntegrityActivationMatrixHasOnlyIntendedAuthority() {
        val validated = builtIn(2027).candidate
        for (source in listOf(CalendarSourceConfirmation.PENDING, CalendarSourceConfirmation.USER_CONFIRMED)) {
            for (integrity in CalendarIntegrityStatus.entries) {
                for (activation in CalendarActivationStatus.entries) {
                    val state = CalendarVerification(source, integrity, activation)
                    val pack = VerifiedCalendar(validated.value, validated.datasetId, validated.archiveSha256, state)
                    val actual = classify(pack)
                    val expected = source == CalendarSourceConfirmation.USER_CONFIRMED &&
                        integrity == CalendarIntegrityStatus.VERIFIED && activation == CalendarActivationStatus.ACTIVE
                    println("R2 matrix: $source $integrity $activation -> ${actual.yearConfirmed}, ${actual.type}")
                    assertEquals(state, actual.verification)
                    assertEquals(expected, actual.yearConfirmed)
                    if (expected) {
                        assertEquals(CalendarDayType.MAKEUP_WORKDAY, actual.type)
                        assertEquals(true, actual.isWorkday)
                    } else unknown(actual)
                }
            }
        }
        val absent = CalendarDateClassifier(emptyList()).classify(originalDate)
        assertEquals(CalendarVerification(), absent.verification)
        unknown(absent)
    }

    @Test fun reviewedOfflineResourceDoesNotCreateAnActiveRoomYear() = runBlocking {
        withDatabase { db ->
            val v2 = builtIn(2027)
            val r = classify(v2.candidate)
            assertEquals(CalendarSourceConfirmation.BUILTIN_REVIEWED, r.verification.source)
            assertEquals(CalendarIntegrityStatus.VERIFIED, r.verification.integrity)
            assertEquals(CalendarActivationStatus.INACTIVE, r.verification.activation)
            assertTrue(r.yearConfirmed)
            assertEquals(CalendarImportAction.INSTALL_BUILT_IN, v2.action)
            val repo = CalendarRepository(db)
            assertNull(db.calendarDao().year(2027))
            unknown(repo.classify(originalDate))
            val pending = repo.preview(officialAsset(2027))
            assertEquals(v2.candidate.datasetId, pending.datasetId)
            assertEquals(CalendarSourceConfirmation.PENDING, pending.verification.source)
            assertEquals(CalendarIntegrityStatus.VERIFIED, pending.verification.integrity)
            assertEquals(CalendarActivationStatus.INACTIVE, pending.verification.activation)
            try {
                repo.import(pending.token, sourceConfirmed = false)
                fail("Manual preview must not install a year without confirming its source")
            } catch (_: CalendarFailure) { }
            assertNull(db.calendarDao().year(2027))
            assertNull(db.calendarDao().dataset(v2.candidate.datasetId))
            unknown(repo.classify(originalDate))
        }
    }

    @Test fun previewAndMatchingPreviewLabelCannotReplaceAnActiveLegacyYear() = runBlocking {
        withDatabase { db ->
            val repo = CalendarRepository(db)
            val v1 = legacyFile(2027)
            val prepared = repo.preview(v1.inputStream())
            unknown(repo.classify(originalDate))
            try {
                repo.import(prepared.token, false)
                fail("consent is required")
            } catch (_: CalendarFailure) {
                assertNull(db.calendarDao().year(2027))
            }
            repo.import(prepared.token, true)
            val active = requireNotNull(db.calendarDao().year(2027))
            val saved = db.calendarDao().dataset(active.activeDatasetId)
            val days = db.calendarDao().days(active.activeDatasetId)
            val before = repo.classify(originalDate)
            assertEquals(CalendarVerification(CalendarSourceConfirmation.USER_CONFIRMED,
                CalendarIntegrityStatus.VERIFIED, CalendarActivationStatus.ACTIVE), before.verification)
            assertTrue(before.yearConfirmed)
            val candidate = CalendarPackageImports.previewFile(officialAsset(2027)).candidate
            repeat(4) {
                val replay = CalendarPackageImports.previewFile(officialAsset(2027), active = candidate)
                assertEquals(CalendarImportAction.ALREADY_ACTIVE, replay.action)
                assertEquals(CalendarActivationStatus.INACTIVE, replay.candidate.verification.activation)
                unknown(classify(replay.candidate))
            }
            assertEquals(before, repo.classify(originalDate))
            assertEquals(active, db.calendarDao().year(2027))
            assertEquals(saved, db.calendarDao().dataset(active.activeDatasetId))
            assertEquals(days, db.calendarDao().days(active.activeDatasetId))
            assertNull(db.calendarDao().dataset(candidate.datasetId))
            assertEquals(7, db.openHelper.writableDatabase.version)
        }
    }

    private fun checkedRange(year: Int, end: LocalDate, source: CalendarSourceConfirmation): VerifiedCalendar {
        val first = LocalDate.of(year, 1, 1)
        val range = CalendarHolidayPeriod("round2-cross-year", "合成跨年", LocalDate.of(2044, 12, 31), end, "0")
        val days = List(first.lengthOfYear()) { index ->
            val d = first.plusDays(index.toLong())
            val inRange = d in range
            val kind = when {
                d.dayOfWeek.value >= 6 -> CalendarDayType.NORMAL_REST_DAY
                inRange -> CalendarDayType.ADJUSTED_REST_DAY
                else -> CalendarDayType.NORMAL_WORKDAY
            }
            CalendarFileDay(d, kind, "合成跨年".takeIf { inRange }, "0".takeIf { inRange }, false)
        }
        val data = AnnualCalendar(year, "r2-$year", listOf(CalendarSource("合成测试公告", "合成测试",
            "ROUND2", "https://www.gov.cn/audit-only", "2044-11-01", "5".repeat(64))),
            days, synthetic = true, formatVersion = 2, periods = listOf(range))
        val decoded = CalendarFormat.decode(CalendarFormat.encode(data).inputStream(), allowSynthetic = true)
        return VerifiedCalendar(decoded.value, decoded.datasetId, decoded.archiveSha256,
            CalendarVerification(source, CalendarIntegrityStatus.VERIFIED, CalendarActivationStatus.INACTIVE))
    }

    @Test fun pendingNeighborCannotAlterTrustedCrossYearHoliday() {
        val december = checkedRange(2044, LocalDate.of(2045, 1, 2), CalendarSourceConfirmation.SYNTHETIC_TEST)
        val pending = checkedRange(2045, LocalDate.of(2045, 1, 3), CalendarSourceConfirmation.PENDING)
        val checkedConflict = checkedRange(2045, LocalDate.of(2045, 1, 3), CalendarSourceConfirmation.SYNTHETIC_TEST)
        val last = LocalDate.of(2044, 12, 31)
        val first = last.plusDays(1)
        val withPending = CalendarDateClassifier(listOf(december, pending))
        assertEquals(classify(december, last), withPending.classify(last))
        assertEquals(true, withPending.classify(last).inHolidayPeriod)
        unknown(withPending.classify(first))
        val disputed = CalendarDateClassifier(listOf(december, checkedConflict)).classify(last)
        assertTrue(disputed.yearConfirmed)
        assertEquals(true, disputed.isRestDay)
        assertNull(disputed.inHolidayPeriod)
    }

    @Test fun failedActiveIntegrityRetainsPointerAndOrdinaryOccurrences() = runBlocking {
        withDatabase { db ->
            val date = LocalDate.of(2026, 10, 8)
            val tasks = RoomTaskRepository(db)
            val ids = setOf(tasks.create("审计单次", "", date), tasks.create("审计每日", "", date, RecurrenceRule(Frequency.DAILY)),
                tasks.create("审计每周", "", date, RecurrenceRule(Frequency.WEEKLY, weekdays = setOf(date.dayOfWeek))))
            val before = tasks.observeDay(date).first()
            val repo = CalendarRepository(db)
            val p = repo.preview(legacyFile(2026).inputStream())
            repo.import(p.token, true)
            val active = db.calendarDao().year(2026)
            assertEquals(CalendarIntegrityStatus.VERIFIED, repo.classify(date).verification.integrity)
            db.openHelper.writableDatabase.execSQL(
                "UPDATE calendar_days SET holidayName = ? WHERE datasetId = ? AND date = ?",
                arrayOf("只在独立测试造出不匹配", p.datasetId, date.plusDays(1).toEpochDay()),
            )
            val invalid = repo.classify(date)
            assertEquals(CalendarVerification(CalendarSourceConfirmation.USER_CONFIRMED,
                CalendarIntegrityStatus.FAILED, CalendarActivationStatus.ACTIVE), invalid.verification)
            unknown(invalid)
            assertEquals(active, db.calendarDao().year(2026))
            assertEquals(before, tasks.observeDay(date).first())
            assertEquals(ids, before.map { it.taskId }.toSet())
            assertEquals(3, before.size)
        }
    }
}
