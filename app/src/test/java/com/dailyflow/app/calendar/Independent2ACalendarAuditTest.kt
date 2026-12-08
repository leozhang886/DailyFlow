package com.dailyflow.app.calendar

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.data.RoomTaskRepository
import com.dailyflow.app.domain.Frequency
import com.dailyflow.app.domain.RecurrenceRule
import java.io.ByteArrayInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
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
class Independent2ACalendarAuditTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private fun date(day: String): LocalDate = LocalDate.parse(day)
    private fun bytes(year: Int) = app.assets.open("annual-calendars/cn-mainland-$year.dailyflow-calendar.json").use { it.readBytes() }
    private fun builtIn(year: Int, active: VerifiedCalendar? = null) =
        checkNotNull(CalendarPackageImports.previewBuiltIn(year, active = active) { app.assets.open(it) })

    private val official by lazy { CalendarDateClassifier(listOf(builtIn(2026).candidate, builtIn(2027).candidate)) }
    private fun checkDay(input: String, type: CalendarDayType, legal: Boolean, holiday: Boolean) {
        val c = official.classify(date(input))
        assertEquals(input, type, c.type)
        assertEquals(input, legal, c.statutoryHoliday)
        assertEquals(input, holiday, c.inHolidayPeriod)
        assertEquals(input, date(input), c.date)
        assertTrue(input, c.yearConfirmed)
    }

    @Test fun officialFirstLastAndYearTransitions() {
        checkDay("2026-01-01", CalendarDayType.LEGAL_HOLIDAY, true, true)
        checkDay("2026-12-31", CalendarDayType.NORMAL_WORKDAY, false, false)
        checkDay("2027-01-01", CalendarDayType.LEGAL_HOLIDAY, true, true)
        checkDay("2027-12-31", CalendarDayType.NORMAL_WORKDAY, false, false)
        assertNotEquals(official.classify(date("2026-12-31")).datasetId, official.classify(date("2027-01-01")).datasetId)
        assertNull(official.classify(date("2025-12-31")).datasetId)
        assertEquals(CalendarWorkStatus.UNKNOWN, official.classify(date("2028-01-01")).workStatus)
    }

    @Test fun ordinaryWeekdaySaturdaySundayAndMakeup() {
        checkDay("2026-10-08", CalendarDayType.NORMAL_WORKDAY, false, false)
        checkDay("2026-10-10", CalendarDayType.MAKEUP_WORKDAY, false, false)
        checkDay("2027-09-26", CalendarDayType.MAKEUP_WORKDAY, false, false)
        checkDay("2026-10-17", CalendarDayType.NORMAL_REST_DAY, false, false)
        checkDay("2026-10-18", CalendarDayType.NORMAL_REST_DAY, false, false)
        assertEquals(true, official.classify(date("2026-10-10")).isWorkday)
        assertEquals(false, official.classify(date("2027-09-26")).isRestDay)
    }

    @Test fun officialClosedEndpointsStatutorySubsetAndOrdinaryWeekendWithinPeriod() {
        checkDay("2026-02-14", CalendarDayType.MAKEUP_WORKDAY, false, false)
        checkDay("2026-02-15", CalendarDayType.NORMAL_REST_DAY, false, true)
        checkDay("2026-02-16", CalendarDayType.LEGAL_HOLIDAY, true, true)
        checkDay("2026-02-23", CalendarDayType.ADJUSTED_REST_DAY, false, true)
        checkDay("2026-02-24", CalendarDayType.NORMAL_WORKDAY, false, false)
        checkDay("2027-02-13", CalendarDayType.NORMAL_REST_DAY, false, true)
        checkDay("2027-02-14", CalendarDayType.MAKEUP_WORKDAY, false, false)
        val weekend = official.classify(date("2027-02-13"))
        assertEquals(true, weekend.isRestDay)
        assertEquals(date("2027-02-05"), weekend.holidayPeriod?.startDate)
        assertEquals(date("2027-02-13"), weekend.holidayPeriod?.endDate)
    }

    private fun fixture(year: Int, version: String, start: String? = null, end: String? = null, v2: Boolean = false): AnnualCalendar {
        val interval = start?.let { CalendarHolidayPeriod("QA-year-end", "合成跨年", date(it), date(checkNotNull(end)), "0") }
        val first = LocalDate.of(year, 1, 1)
        val days = List(first.lengthOfYear()) { i ->
            val day = first.plusDays(i.toLong())
            val inside = interval?.contains(day) == true
            val type = when {
                day.dayOfWeek.value >= 6 -> CalendarDayType.NORMAL_REST_DAY
                inside -> CalendarDayType.ADJUSTED_REST_DAY
                else -> CalendarDayType.NORMAL_WORKDAY
            }
            CalendarFileDay(day, type, "合成跨年".takeIf { inside }, "0".takeIf { inside }, false.takeIf { v2 })
        }
        return AnnualCalendar(year, version, listOf(CalendarSource("独立合成夹具", "审计", "QA-ONLY",
            "https://www.gov.cn/audit-synthetic", "2039-01-01", "d".repeat(64))), days, true,
            if (v2) 2 else 1, if (v2) listOfNotNull(interval) else null)
    }

    private fun checked(v: AnnualCalendar) = CalendarFormat.decode(CalendarFormat.encode(v).inputStream(), allowSynthetic = true)

    @Test fun syntheticLeapAndMatchingOrMissingCrossYearSides() {
        val a = checked(fixture(2040, "leap", "2040-12-30", "2041-01-02", true))
        val b = checked(fixture(2041, "next", "2040-12-30", "2041-01-02", true))
        val c = CalendarDateClassifier(listOf(a, b))
        for (input in listOf("2040-02-28", "2040-02-29", "2040-03-01")) {
            assertEquals("leap", c.classify(date(input)).dataVersion)
        }
        assertEquals(true, c.classify(date("2040-12-30")).inHolidayPeriod)
        assertEquals(true, c.classify(date("2041-01-02")).inHolidayPeriod)
        assertEquals(false, c.classify(date("2041-01-03")).inHolidayPeriod)
        assertEquals(366, a.value.days.size)
        assertNull(CalendarDateClassifier(listOf(a)).classify(date("2041-01-01")).inHolidayPeriod)
    }

    @Test fun contradictoryCrossYearBoundariesAreUnknownForThePeriodOnly() {
        val a = checked(fixture(2040, "a", "2040-12-31", "2041-01-02", true))
        val b = checked(fixture(2041, "b", "2040-12-31", "2041-01-03", true))
        val c = CalendarDateClassifier(listOf(a, b))
        for (input in listOf("2040-12-31", "2041-01-01", "2041-01-03")) {
            val result = c.classify(date(input))
            assertEquals(true, result.isRestDay)
            assertNull(result.inHolidayPeriod)
            assertEquals(false, result.statutoryHoliday)
        }
    }

    @Test fun missingFileAndUnregisteredYearNeverProvideAPartialSnapshot() {
        assertNull(CalendarPackageImports.previewBuiltIn(2028) { fail("unexpected asset read"); ByteArrayInputStream(byteArrayOf()) })
        assertThrows(FileNotFoundException::class.java) {
            CalendarPackageImports.previewBuiltIn(2026) { throw FileNotFoundException("audit fixture") }
        }
        val c = CalendarDateClassifier(emptyList()).classify(date("2026-01-04"))
        assertFalse(c.yearConfirmed)
        assertNull(c.statutoryHoliday)
        assertNull(c.inHolidayPeriod)
        assertNull(c.isWorkday)
        assertNull(c.isRestDay)
    }

    @Test fun byteCorruptionWrongAssetAndCanonicalDamageUseDifferentChecks() {
        val original = bytes(2027)
        assertThrows(CalendarFailure::class.java) {
            CalendarPackageImports.previewBuiltIn(2026) { original.inputStream() }
        }
        assertThrows(CalendarFailure::class.java) {
            CalendarPackageImports.previewFile(original.copyOf(original.size / 2).inputStream())
        }
        val rawTamper = original + byteArrayOf(32)
        assertEquals(builtIn(2027).candidate.datasetId, CalendarPackageImports.previewFile(rawTamper.inputStream()).candidate.datasetId)
        assertThrows(CalendarFailure::class.java) {
            CalendarPackageImports.previewBuiltIn(2027) { rawTamper.inputStream() }
        }
        val semanticTamper = original.decodeToString().replaceFirst("2027-new-year", "audit-mutated")
        assertThrows(CalendarFailure::class.java) { CalendarPackageImports.previewFile(semanticTamper.byteInputStream()) }
        assertEquals(CalendarWorkStatus.UNKNOWN, CalendarDateClassifier(emptyList()).classify(date("2027-01-01")).workStatus)
    }

    @Test fun structuralErrorsRejectWrongYearDuplicateIncompleteImpossibleDateAndClassification() {
        val decoded = builtIn(2027).candidate.value
        val invalid = listOf(
            decoded.copy(year = 2026),
            decoded.copy(days = decoded.days.dropLast(1)),
            decoded.copy(days = decoded.days.dropLast(1) + decoded.days.first()),
            decoded.copy(days = decoded.days.map { if (it.date == date("2027-10-09")) it.copy(type = CalendarDayType.NORMAL_WORKDAY) else it }),
            decoded.copy(days = decoded.days.map { if (it.date == date("2027-01-01")) it.copy(statutoryHoliday = false) else it }),
        )
        for (value in invalid) {
            assertThrows(CalendarFailure::class.java) { CalendarPackageImports.previewFile(CalendarFormat.encode(value).inputStream()) }
        }
        val json = JSONObject(bytes(2027).decodeToString())
        json.getJSONArray("days").getJSONObject(0).put("date", "2027-02-29")
        assertThrows(CalendarFailure::class.java) { CalendarPackageImports.previewFile(json.toString().byteInputStream()) }
    }

    @Test fun repeatedPreviewSelectsSameIdentityAndRejectsConflictingArchivedVersion() {
        val first = builtIn(2026)
        assertEquals(CalendarImportAction.INSTALL_BUILT_IN, first.action)
        assertEquals(365, first.changedDays)
        repeat(5) {
            val result = builtIn(2026, first.candidate)
            assertEquals(first.candidate.datasetId, result.candidate.datasetId)
            assertEquals(CalendarImportAction.ALREADY_ACTIVE, result.action)
            assertEquals(0, result.changedDays)
        }
        val original = first.candidate.value
        val other = original.copy(days = original.days.map { if (it.date == date("2026-01-01")) it.copy(holidayName = "仅审计名称") else it })
        assertThrows(CalendarFailure::class.java) {
            CalendarPackageImports.previewFile(CalendarFormat.encode(other).inputStream(), archived = listOf(first.candidate))
        }
    }

    private suspend fun withRoom(test: suspend (DailyFlowDatabase) -> Unit) {
        val db = Room.inMemoryDatabaseBuilder(app, DailyFlowDatabase::class.java).build()
        try { test(db) } finally { db.close() }
    }

    @Test fun offlinePreviewInterruptedAndV6WriteRefusalLeaveEveryPriorRowIntact() = runBlocking {
        withRoom { db ->
            val repo = CalendarRepository(db, allowSynthetic = true)
            val prepared = repo.preview(CalendarFormat.encode(fixture(2026, "before")).inputStream())
            repo.import(prepared.token, true)
            val prior = requireNotNull(db.calendarDao().year(2026))
            val days = db.calendarDao().days(prior.activeDatasetId)
            val priorDataset = db.calendarDao().dataset(prior.activeDatasetId)
            var firstRead = true
            var closed = false
            val data = bytes(2026)
            val interrupted = object : InputStream() {
                override fun read(): Int = throw IOException("audit read interruption")
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (!firstRead) throw IOException("audit read interruption")
                    firstRead = false
                    val count = minOf(99, length)
                    data.copyInto(buffer, offset, 0, count)
                    return count
                }
                override fun close() { closed = true }
            }
            assertThrows(CalendarFailure::class.java) { CalendarPackageImports.previewFile(interrupted) }
            assertTrue(closed)
            val pending = repo.preview(data.inputStream())
            assertEquals(CalendarSourceConfirmation.PENDING, pending.verification.source)
            assertEquals(CalendarActivationStatus.INACTIVE, pending.verification.activation)
            try {
                repo.import(pending.token, sourceConfirmed = false)
                fail("Preview must not commit without source confirmation")
            } catch (_: CalendarFailure) { }
            assertEquals(prior, db.calendarDao().year(2026))
            assertEquals(priorDataset, db.calendarDao().dataset(prior.activeDatasetId))
            assertEquals(days, db.calendarDao().days(prior.activeDatasetId))
            assertNull(db.calendarDao().dataset(builtIn(2026).candidate.datasetId))
        }
    }

    @Test fun legacyReselectIsAtomicAndFailedTransactionKeepsActiveRowsAndPending() = runBlocking {
        withRoom { db ->
            val repo = CalendarRepository(db, allowSynthetic = true)
            val a = CalendarFormat.encode(fixture(2040, "a"))
            val b = CalendarFormat.encode(fixture(2040, "b"))
            val first = repo.preview(a.inputStream())
            assertEquals(1L, repo.import(first.token, true).revision)
            assertEquals(2L, repo.import(repo.preview(b.inputStream()).token, true).revision)
            assertEquals(3L, repo.import(repo.preview(a.inputStream()).token, true).revision)
            assertFalse(repo.import(repo.preview(a.inputStream()).token, true).changed)
            val stable = requireNotNull(db.calendarDao().year(2040))
            val rows = db.calendarDao().days(stable.activeDatasetId)
            assertEquals(first.datasetId, stable.activeDatasetId)
            assertEquals(3L, stable.pendingSyncRevision)
            val failing = CalendarRepository(db, fault = { if (it == "calendar-days-written") throw IOException("audit before commit") }, allowSynthetic = true)
            val third = failing.preview(CalendarFormat.encode(fixture(2040, "c")).inputStream())
            try { failing.import(third.token, true); fail("injected import must fail") } catch (_: IOException) { }
            assertEquals(stable, db.calendarDao().year(2040))
            assertEquals(rows, db.calendarDao().days(stable.activeDatasetId))
            assertNull(db.calendarDao().dataset(third.datasetId))
        }
    }

    @Test fun damagedInstalledYearIsUnknownEvenForIntactQueryAndLegacyTasksStayUnique() = runBlocking {
        withRoom { db ->
            val day = date("2026-02-15")
            val m = official.classify(day)
            assertEquals(true, m.isRestDay)
            assertEquals(true, m.inHolidayPeriod)
            val repo = CalendarRepository(db, allowSynthetic = true)
            val p = repo.preview(CalendarFormat.encode(fixture(2026, "a")).inputStream())
            repo.import(p.token, true)
            val tasks = RoomTaskRepository(db)
            val ids = setOf(tasks.create("审计日", "", day, RecurrenceRule(Frequency.DAILY)),
                tasks.create("审计周", "", day, RecurrenceRule(Frequency.WEEKLY, weekdays = setOf(DayOfWeek.SUNDAY))),
                tasks.create("审计一次", "", day))
            assertEquals(true, repo.classify(day).isRestDay)
            val before = tasks.observeDay(day).first()
            db.openHelper.writableDatabase.execSQL("DELETE FROM calendar_days WHERE datasetId=? AND date=?",
                arrayOf(p.datasetId, day.minusDays(1).toEpochDay()))
            val unknown = repo.classify(day)
            assertEquals(CalendarWorkStatus.UNKNOWN, unknown.workStatus)
            assertFalse(unknown.yearConfirmed)
            val after = tasks.observeDay(day).first()
            assertEquals(before, after)
            assertEquals(3, after.size)
            assertEquals(ids, after.map { it.taskId }.toSet())
            assertTrue(after.all { it.date == day })
        }
    }

    @Test fun unconfirmedManualCandidateDoesNotProduceAnOfficialConfirmation() {
        val preview = CalendarPackageImports.previewFile(bytes(2027).inputStream())
        assertEquals(CalendarImportAction.CONFIRM_SOURCE, preview.action)
        val result = CalendarDateClassifier(listOf(preview.candidate)).classify(date("2027-02-14"))
        println("manual preview audit actual: action=${preview.action}, confirmed=${result.yearConfirmed}, work=${result.workStatus}")
        assertFalse("an unconfirmed file must not be reported as an official active year", result.yearConfirmed)
    }
}
