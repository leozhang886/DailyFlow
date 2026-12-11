package com.dailyflow.app.calendar

import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

internal fun calendarDate(value: String): LocalDate = LocalDate.parse(value)

internal fun syntheticPeriod(start: String, end: String, id: String = "A") =
    CalendarHolidayPeriod(id, "合成假期 $id", calendarDate(start), calendarDate(end), "0")

internal fun syntheticCalendar(
    year: Int = 2040,
    periods: List<CalendarHolidayPeriod>? = emptyList(),
    changes: Map<LocalDate, CalendarDayType> = emptyMap(),
    version: String = "test-$year",
): AnnualCalendar {
    val first = LocalDate.of(year, 1, 1)
    val days = (0 until first.lengthOfYear()).map { offset ->
        val date = first.plusDays(offset.toLong())
        val weekend = date.dayOfWeek.value >= 6
        val period = periods?.firstOrNull { date in it }
        val type = changes[date] ?: when {
            weekend -> CalendarDayType.NORMAL_REST_DAY
            period != null -> CalendarDayType.ADJUSTED_REST_DAY
            else -> CalendarDayType.NORMAL_WORKDAY
        }
        CalendarFileDay(date, type, if (date in changes || period != null) "合成" else null,
            if (date in changes || period != null) "0" else null,
            if (periods == null) null else type == CalendarDayType.LEGAL_HOLIDAY)
    }
    return AnnualCalendar(year, version, listOf(CalendarSource("合成公告", "合成", "TEST-1",
        "https://www.gov.cn/example-test", "2039-11-01", "a".repeat(64))), days,
        synthetic = true, formatVersion = if (periods == null) 1 else 2, periods = periods)
}

class CalendarDateClassifierTest {
    private val holiday = syntheticPeriod("2040-01-05", "2040-01-08")
    private val dataset = syntheticCalendar(periods = listOf(holiday), changes = mapOf(
        calendarDate("2040-01-07") to CalendarDayType.LEGAL_HOLIDAY,
        calendarDate("2040-01-14") to CalendarDayType.MAKEUP_WORKDAY,
    ))
    private fun classifier(vararg values: AnnualCalendar) = CalendarDateClassifier(values.map {
        VerifiedCalendar(it, "fixture-${it.year}", "fixture")
    })
    private val engine = classifier(dataset)
    private fun on(day: String) = engine.classify(calendarDate(day))

    @Test fun DATE01_ordinaryWeekday() {
        val day = on("2040-01-03")
        assertEquals(CalendarWorkStatus.WORK, day.workStatus)
        assertEquals(false, day.statutoryHoliday)
        assertEquals(false, day.inHolidayPeriod)
        assertTrue(day.yearConfirmed)
        assertEquals(dataset.dataVersion, day.dataVersion)
        assertEquals(dataset.sourceRefs, day.sources)
    }

    @Test fun DATE02_ordinaryWeekendOutsideThePeriod() {
        val day = on("2040-01-15")
        assertEquals(CalendarDayType.NORMAL_REST_DAY, day.type)
        assertEquals(true, day.isRestDay)
        assertEquals(false, day.inHolidayPeriod)
    }

    @Test fun DATE03_statutoryDayAlsoFallsInsideConfirmedPeriod() {
        val day = on("2040-01-07")
        assertEquals(true, day.statutoryHoliday)
        assertEquals(holiday, day.holidayPeriod)
        assertEquals(true, day.inHolidayPeriod)
    }

    @Test fun DATE04_adjustedWeekdayRest() {
        val day = on("2040-01-05")
        assertTrue(day.isAdjustedRestDay)
        assertEquals(true, day.isRestDay)
        assertEquals(false, day.statutoryHoliday)
        assertEquals(true, day.inHolidayPeriod)
    }

    @Test fun DATE05_weekendMakeupDayIsWork() {
        val day = on("2040-01-14")
        assertTrue(day.isMakeupWorkday)
        assertEquals(true, day.isWorkday)
        assertEquals(false, day.inHolidayPeriod)
    }

    @Test fun DATE06_unknownHasNoOfficialBooleanValues() {
        val day = on("2041-01-01")
        assertEquals(CalendarWorkStatus.UNKNOWN, day.workStatus)
        assertNull(day.isWorkday)
        assertNull(day.isRestDay)
        assertNull(day.statutoryHoliday)
        assertNull(day.inHolidayPeriod)
        assertFalse(day.yearConfirmed)
        assertNull(day.dataVersion)
        assertTrue(day.sources.isEmpty())
    }

    @Test fun DATE07_statutorySundayStaysRest() {
        val day = on("2040-01-08")
        val sunday = classifier(syntheticCalendar(periods = listOf(holiday), changes =
            mapOf(day.date to CalendarDayType.LEGAL_HOLIDAY))).classify(day.date)
        assertEquals(7, sunday.date.dayOfWeek.value)
        assertEquals(true, sunday.statutoryHoliday)
        assertEquals(false, sunday.isWorkday)
    }

    @Test fun DATE08_nameAloneHasNoCalendarMeaning() {
        val named = dataset.copy(periods = emptyList(), days = dataset.days.map {
            if (it.date == calendarDate("2040-01-15")) it.copy(holidayName = "合成展示名") else it
        })
        val day = classifier(named).classify(calendarDate("2040-01-15"))
        assertEquals("合成展示名", day.holidayName)
        assertEquals(false, day.statutoryHoliday)
        assertEquals(false, day.inHolidayPeriod)
    }

    @Test fun DATE09_adjacentIntervalsRetainTheirOwnIdentity() {
        val second = syntheticPeriod("2040-01-09", "2040-01-10", "B")
        val c = classifier(syntheticCalendar(periods = listOf(holiday, second)))
        assertEquals("A", c.classify(calendarDate("2040-01-08")).holidayPeriod?.periodId)
        assertEquals("B", c.classify(calendarDate("2040-01-09")).holidayPeriod?.periodId)
        assertEquals(false, c.classify(calendarDate("2040-01-11")).inHolidayPeriod)
    }

    private val crossed = syntheticPeriod("2040-12-31", "2041-01-02")
    private fun crossYear() = classifier(syntheticCalendar(2040, listOf(crossed)), syntheticCalendar(2041, listOf(crossed)))

    @Test fun DATE10_crossYearDecemberSideUsesOwnVersion() {
        val day = crossYear().classify(calendarDate("2040-12-31"))
        assertEquals(crossed, day.holidayPeriod)
        assertEquals("test-2040", day.dataVersion)
    }

    @Test fun DATE11_crossYearJanuarySideUsesOwnVersion() {
        val day = crossYear().classify(calendarDate("2041-01-02"))
        assertEquals(crossed, day.holidayPeriod)
        assertEquals("test-2041", day.dataVersion)
    }

    @Test fun DATE12_missingYearDoesNotInheritAdjacentCoverage() {
        val c = classifier(syntheticCalendar(2040, listOf(crossed)))
        assertEquals(true, c.classify(calendarDate("2040-12-31")).inHolidayPeriod)
        assertNull(c.classify(calendarDate("2041-01-01")).inHolidayPeriod)
    }

    @Test fun DATE13_monthEndUsesExactLocalDate() {
        for (input in listOf("2040-01-31", "2040-02-01")) {
            val day = on(input)
            assertEquals(calendarDate(input), day.date)
            assertTrue(day.yearConfirmed)
        }
    }

    @Test fun DATE14_leapDayUsesThe366DayDataset() {
        assertEquals(366, dataset.days.size)
        assertTrue(on("2040-02-29").yearConfirmed)
        assertEquals(false, on("2040-02-29").inHolidayPeriod)
    }

    @Test fun DATE15_commonYearFebruaryEndsOn28() {
        val common = syntheticCalendar(2041)
        assertEquals(365, common.days.size)
        val c = classifier(common)
        val end = calendarDate("2041-02-28")
        assertTrue(c.classify(end).yearConfirmed)
        assertEquals(calendarDate("2041-03-01"), c.classify(end.plusDays(1)).date)
    }

    @Test fun DATE16_fixedLocalDateIsIndependentOfDeviceZone() {
        val instant = Instant.parse("2040-01-04T12:00:00Z")
        val before = Clock.fixed(instant, ZoneId.of("Pacific/Honolulu"))
        val after = Clock.fixed(instant, ZoneId.of("Pacific/Kiritimati"))
        val fixedDate = calendarDate("2040-01-05")
        assertNotEquals(LocalDate.now(before), LocalDate.now(after))
        assertEquals(engine.classify(fixedDate), classifier(dataset).classify(fixedDate))
        assertEquals(false, engine.classify(LocalDate.now(before)).inHolidayPeriod)
        assertEquals(true, engine.classify(LocalDate.now(after)).inHolidayPeriod)
    }

    @Test fun DATE17_localMidnightMovesToNextClassification() {
        val zone = ZoneId.of("Asia/Shanghai")
        val before = Clock.fixed(Instant.parse("2040-01-04T15:59:59Z"), zone)
        val after = Clock.fixed(before.instant().plusSeconds(1), zone)
        assertEquals(false, engine.classify(LocalDate.now(before)).inHolidayPeriod)
        assertEquals(true, engine.classify(LocalDate.now(after)).inHolidayPeriod)
    }

    @Test fun DATE18_sameSnapshotReturnsSameMultiDimensionResult() {
        val day = on("2040-01-08")
        assertEquals(day, on("2040-01-08"))
        assertEquals(true, day.isRestDay)
        assertEquals(true, day.inHolidayPeriod)
        assertEquals(false, day.statutoryHoliday)
    }

    @Test fun FA01_closedIntervalIncludesFirstLastAndInterior() {
        val dates = (-1L..4L).map { engine.classify(holiday.startDate.plusDays(it)).inHolidayPeriod }
        assertEquals(listOf(false, true, true, true, true, false), dates)
    }

    @Test fun FA02_weekendsInsideAndOutsideKeepRestWithDifferentPeriodResults() {
        val inside = on("2040-01-08")
        val outside = on("2040-01-15")
        assertEquals(CalendarDayType.NORMAL_REST_DAY, inside.type)
        assertEquals(CalendarDayType.NORMAL_REST_DAY, outside.type)
        assertEquals(listOf(true, false), listOf(inside.inHolidayPeriod, outside.inHolidayPeriod))
    }

    @Test fun FA03_crossYearDisagreementOnlyInvalidatesPeriodDimension() {
        val disputed = crossed.copy(endDate = calendarDate("2041-01-03"))
        val c = classifier(syntheticCalendar(2040, listOf(crossed)), syntheticCalendar(2041, listOf(disputed)))
        for (input in listOf("2040-12-31", "2041-01-02", "2041-01-03")) {
            val day = c.classify(calendarDate(input))
            assertTrue(day.yearConfirmed)
            assertEquals(true, day.isRestDay)
            assertEquals(false, day.statutoryHoliday)
            assertNull(day.inHolidayPeriod)
        }
        assertEquals(false, c.classify(calendarDate("2041-01-04")).inHolidayPeriod)

        val omitDecember = classifier(syntheticCalendar(2040), syntheticCalendar(2041, listOf(crossed)))
        assertNull(omitDecember.classify(calendarDate("2040-12-31")).inHolidayPeriod)
        assertNull(omitDecember.classify(calendarDate("2041-01-01")).inHolidayPeriod)
    }

    @Test fun FA05_legacyStatutoryDayKeepsWorkStatusAndUnknownPeriod() {
        val date = calendarDate("2040-01-08")
        val value = syntheticCalendar(periods = null, changes = mapOf(date to CalendarDayType.LEGAL_HOLIDAY))
        val day = classifier(value).classify(date)
        assertEquals(true, day.isRestDay)
        assertEquals(true, day.statutoryHoliday)
        assertTrue(day.yearConfirmed)
        assertNull(day.inHolidayPeriod)
    }

    @Test fun FA09_statutoryDayCanBeOutsideTheCompletePeriodList() {
        val date = calendarDate("2040-01-15")
        val value = syntheticCalendar(changes = mapOf(date to CalendarDayType.LEGAL_HOLIDAY))
        val day = classifier(value).classify(date)
        assertEquals(true, day.statutoryHoliday)
        assertEquals(false, day.inHolidayPeriod)
    }
}
