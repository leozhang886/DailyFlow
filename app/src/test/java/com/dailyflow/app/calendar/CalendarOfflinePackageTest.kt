package com.dailyflow.app.calendar

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.data.RoomTaskRepository
import com.dailyflow.app.domain.Frequency
import com.dailyflow.app.domain.RecurrenceRule
import java.time.Clock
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
class CalendarOfflinePackageTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private fun asset(year: Int) = app.assets.open("annual-calendars/cn-mainland-$year.dailyflow-calendar.json")
    private fun builtIn(year: Int, active: VerifiedCalendar? = null) =
        checkNotNull(CalendarPackageImports.previewBuiltIn(year, active, openAsset = { app.assets.open(it) }))
    private fun decode(value: AnnualCalendar) =
        CalendarFormat.decode(CalendarFormat.encode(value).inputStream(), allowSynthetic = true)

    private suspend fun withDatabase(block: suspend (DailyFlowDatabase) -> Unit) {
        val db = Room.inMemoryDatabaseBuilder(app, DailyFlowDatabase::class.java).build()
        try {
            block(db)
        } finally {
            db.close()
        }
    }

    @Test fun FA04_rejectsMissingFieldsOverlappingPeriodsAndMakeupConflict() {
        val period = syntheticPeriod("2040-01-05", "2040-01-08")
        val value = syntheticCalendar(periods = listOf(period))
        val canonical = CalendarFormat.encode(value).decodeToString()
        val missingPeriods = JSONObject(canonical).apply { remove("periods") }.toString()
        val missingFlag = canonical.replaceFirst(",\"statutoryHoliday\":false", "")
        val duplicateField = canonical.replaceFirst("\"statutoryHoliday\":false", "\"statutoryHoliday\":false,\"statutoryHoliday\":false")
        for (raw in listOf(missingPeriods, missingFlag, duplicateField)) {
            assertThrows(CalendarFailure::class.java) { CalendarFormat.decode(raw.byteInputStream(), allowSynthetic = true) }
        }
        val overlaps = syntheticPeriod("2040-01-08", "2040-01-10", "B")
        val conflicts = syntheticCalendar(periods = listOf(period), changes =
            mapOf(calendarDate("2040-01-07") to CalendarDayType.MAKEUP_WORKDAY))
        val noSource = value.copy(periods = listOf(period.copy(evidenceRef = "4")))
        val reversed = value.copy(periods = listOf(period.copy(startDate = period.endDate.plusDays(1))))
        for (invalid in listOf(syntheticCalendar(periods = listOf(period, overlaps)), conflicts, noSource, reversed)) {
            assertThrows(CalendarFailure::class.java) { decode(invalid) }
        }
        assertEquals(value, decode(value).value)
    }

    @Test fun rejectsV2IncompleteYearAndMalformedUtf8() {
        val value = syntheticCalendar()
        val missingDay = value.copy(days = value.days.dropLast(1))
        val duplicate = value.copy(days = value.days.dropLast(1) + value.days.first())
        for (invalid in listOf(missingDay, duplicate)) {
            assertThrows(CalendarFailure::class.java) { decode(invalid) }
        }
        val bytes = byteArrayOf(0xc3.toByte(), 0x28)
        assertThrows(CalendarFailure::class.java) { CalendarFormat.decode(bytes.inputStream()) }
    }

    @Test fun mismatchedRawAndCanonicalHashesAreRejectedIndependently() {
        val candidate = builtIn(2026).candidate
        val original = asset(2026).use { it.readBytes() }
        assertThrows(CalendarFailure::class.java) {
            CalendarPackageImports.previewFile((original + byteArrayOf(32)).inputStream(),
                expectedArchiveSha256 = candidate.archiveSha256)
        }
        val altered = original.decodeToString().replace(candidate.value.dataVersion, "different-version")
        assertThrows(CalendarFailure::class.java) { CalendarPackageImports.previewFile(altered.byteInputStream()) }
        val changedPeriod = original.decodeToString().replace("\"2026-new-year\"", "\"new-year-different\"")
        assertThrows(CalendarFailure::class.java) { CalendarPackageImports.previewFile(changedPeriod.byteInputStream()) }
        assertEquals(candidate.datasetId, CalendarPackageImports.previewFile(original.inputStream()).candidate.datasetId)
    }

    @Test fun FA06_reviewed2026PackageMatchesEveryDayOfTheOfficialSchedule() {
        checkOfficial(2026, "国办发明电〔2025〕7号", "2025-11-04",
            "01-01/01-03 02-15/02-23 04-04/04-06 05-01/05-05 06-19/06-21 09-25/09-27 10-01/10-07",
            "01-01 02-16 02-17 02-18 02-19 04-05 05-01 05-02 06-19 09-25 10-01 10-02 10-03",
            "01-04 02-14 02-28 05-09 09-20 10-10")
    }

    @Test fun FA07_reviewed2027PackageMatchesEveryDayAndMissingSourceFails() {
        checkOfficial(2027, "国办发明电〔2026〕10号", "2026-11-05",
            "01-01/01-03 02-05/02-13 04-03/04-05 05-01/05-05 06-09/06-09 09-15/09-15 10-01/10-07",
            "01-01 02-05 02-06 02-07 02-08 04-05 05-01 05-02 06-09 09-15 10-01 10-02 10-03",
            "01-31 02-14 05-08 09-26 10-09")
        val missing = builtIn(2027).candidate.value.copy(sourceRefs = emptyList())
        assertThrows(CalendarFailure::class.java) {
            CalendarPackageImports.previewFile(CalendarFormat.encode(missing).inputStream())
        }
        assertNull(CalendarPackageImports.previewBuiltIn(2028) { error("missing year must not open an asset") })
    }

    private fun checkOfficial(year: Int, number: String, publication: String, periods: String, statutory: String, makeup: String) {
        fun day(date: String) = calendarDate("$year-$date")
        val ranges = periods.split(' ').map {
            val (first, last) = it.split('/')
            day(first)..day(last)
        }
        val statutoryDates = statutory.split(' ').map(::day).toSet()
        val makeupDates = makeup.split(' ').map(::day).toSet()
        val pack = builtIn(year).candidate
        assertEquals(number, pack.value.sourceRefs.first().documentNumber)
        assertEquals(publication, pack.value.sourceRefs.first().publishedOn)
        val engine = CalendarDateClassifier(listOf(pack))
        assertEquals(365, pack.value.days.size)
        assertEquals(ranges, pack.value.periods!!.map { it.startDate..it.endDate })
        val first = LocalDate.of(year, 1, 1)
        repeat(first.lengthOfYear()) { offset ->
            val date = first.plusDays(offset.toLong())
            val result = engine.classify(date)
            val inPeriod = ranges.any { date in it }
            assertEquals("$date statutory", date in statutoryDates, result.statutoryHoliday)
            assertEquals("$date period", inPeriod, result.inHolidayPeriod)
            assertEquals("$date makeup", date in makeupDates, result.isMakeupWorkday)
            val work = date in makeupDates || (!inPeriod && date.dayOfWeek.value < 6)
            assertEquals("$date work", work, result.isWorkday)
            assertTrue("$date confirmed", result.yearConfirmed)
        }
    }

    @Test fun DATA01_DATA03_DATA05_identicalImportsHaveStableContentAndNoPendingChoice() {
        val first = builtIn(2026)
        assertEquals(CalendarImportAction.INSTALL_BUILT_IN, first.action)
        assertEquals(365, first.changedDays)
        repeat(3) {
            val again = builtIn(2026, first.candidate)
            assertEquals(first.candidate.datasetId, again.candidate.datasetId)
            assertEquals(0, again.changedDays)
            assertEquals(CalendarImportAction.ALREADY_ACTIVE, again.action)
        }
        val manual = CalendarPackageImports.previewFile(asset(2026))
        assertEquals(CalendarImportAction.CONFIRM_SOURCE, manual.action)
        assertEquals(first.candidate.datasetId, manual.candidate.datasetId)
        assertEquals(CalendarImportAction.ALREADY_ACTIVE, CalendarPackageImports.previewFile(asset(2026), manual.candidate).action)
    }

    @Test fun DATA06_rejectsArchivedVersionConflictEvenWhenActiveIsDifferent() {
        val builtIn = builtIn(2027).candidate
        val original = builtIn.value
        val conflicting = original.copy(days = original.days.mapIndexed { i, day ->
            if (i == 0) day.copy(holidayName = "异名") else day
        })
        val active = CalendarPackageImports.previewFile(CalendarFormat.encode(original.copy(dataVersion = "another")).inputStream())
        assertThrows(CalendarFailure::class.java) {
            CalendarPackageImports.previewFile(CalendarFormat.encode(conflicting).inputStream(), active.candidate, listOf(builtIn))
        }
        assertEquals(original, builtIn.value)
    }

    @Test fun FA08_v2PreviewDoesNotReplaceInstalledV1InRoom() = runBlocking {
        withDatabase { db ->
            val repo = CalendarRepository(db, allowSynthetic = true)
            val v1 = syntheticCalendar(2026, periods = null)
            val old = repo.preview(CalendarFormat.encode(v1).inputStream())
            repo.import(old.token, sourceConfirmed = true)
            val before = db.calendarDao().year(2026)
            val beforeRows = db.calendarDao().days(old.datasetId)
            val candidate = builtIn(2026, decode(v1))
            assertEquals(CalendarImportAction.SELECT_VERSION, candidate.action)
            assertEquals(old.datasetId, candidate.previousDatasetId)
            assertTrue(candidate.changedDays > 0)
            val pending = repo.preview(asset(2026))
            assertEquals(candidate.candidate.datasetId, pending.datasetId)
            assertEquals(CalendarSourceConfirmation.PENDING, pending.verification.source)
            assertEquals(CalendarActivationStatus.INACTIVE, pending.verification.activation)
            try {
                repo.import(pending.token, sourceConfirmed = false)
                fail("Manual preview must not activate a year without source confirmation")
            } catch (_: CalendarFailure) { }
            assertEquals(before, db.calendarDao().year(2026))
            assertEquals(beforeRows, db.calendarDao().days(old.datasetId))
            assertNull(db.calendarDao().dataset(pending.datasetId))
        }
    }

    @Test fun corruptInstalledYearClassifiesAsUnknownEvenForIntactDays() = runBlocking {
        withDatabase { db ->
            val repo = CalendarRepository(db, allowSynthetic = true)
            val old = repo.preview(CalendarFormat.encode(syntheticCalendar(periods = null)).inputStream())
            repo.import(old.token, sourceConfirmed = true)
            val input = calendarDate("2040-01-03")
            assertTrue(repo.classify(input).yearConfirmed)
            db.openHelper.writableDatabase.execSQL("DELETE FROM calendar_days WHERE datasetId = ? AND date = ?",
                arrayOf(old.datasetId, input.plusDays(1).toEpochDay()))
            val result = repo.classify(input)
            assertEquals(CalendarWorkStatus.UNKNOWN, result.workStatus)
            assertFalse(result.yearConfirmed)
            assertNull(result.statutoryHoliday)
            assertNull(result.inHolidayPeriod)
        }
    }

    @Test fun existingTaskQueriesAreCalendarIndependentAndDeduplicatedPerTaskAndDate() = runBlocking {
        val date = calendarDate("2026-01-03")
        val c = CalendarDateClassifier(listOf(builtIn(2026).candidate)).classify(date)
        assertEquals(true, c.inHolidayPeriod)
        assertEquals(true, c.isRestDay)
        assertEquals(CalendarWorkStatus.UNKNOWN, CalendarDateClassifier(emptyList()).classify(date).workStatus)
        withDatabase { db ->
            val repo = RoomTaskRepository(db, Clock.systemUTC())
            val daily = repo.create("测试每日", "", date, RecurrenceRule(Frequency.DAILY))
            val weekly = repo.create("测试每周", "", date, RecurrenceRule(Frequency.WEEKLY, weekdays = setOf(DayOfWeek.SATURDAY)))
            val once = repo.create("测试单次", "", date)
            val rows = repo.observeDay(date).first()
            assertEquals(3, rows.size)
            assertEquals(setOf(daily, weekly, once), rows.map { it.taskId }.toSet())
        }
    }
}
