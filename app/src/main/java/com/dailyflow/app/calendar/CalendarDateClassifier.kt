package com.dailyflow.app.calendar

import java.time.LocalDate

/** A read-only view of one package per year, gated by source and integrity. */
class CalendarDateClassifier(calendars: Collection<VerifiedCalendar>) {
    private val years = calendars.associateBy { it.value.year }
    private val days = years.mapValues { (_, pack) -> pack.value.days.associateBy { it.date } }

    init {
        require(years.size == calendars.size) { "每个年度只能使用一个选定的数据集" }
    }

    fun classify(date: LocalDate): CalendarClassification {
        val pack = years[date.year] ?: return unknown(date)
        if (!pack.verification.canClassify) return unknown(date, pack.verification)
        val day = days.getValue(date.year)[date]
            ?: return unknown(date, pack.verification.copy(integrity = CalendarIntegrityStatus.FAILED))
        val ownPeriods = pack.value.periods
        val period = ownPeriods?.firstOrNull { date in it }
        val periodStatus = when {
            ownPeriods == null -> null
            conflictsAcrossYears(date, pack, period) -> null
            else -> period != null
        }
        return CalendarClassification(
            date = date,
            type = day.type,
            holidayName = day.holidayName,
            datasetId = pack.datasetId,
            statutoryHoliday = day.statutoryHoliday ?: (day.type == CalendarDayType.LEGAL_HOLIDAY),
            inHolidayPeriod = periodStatus,
            holidayPeriod = period.takeIf { periodStatus == true },
            dataVersion = pack.value.dataVersion,
            sources = pack.value.sourceRefs,
            verification = pack.verification,
        )
    }

    private fun conflictsAcrossYears(date: LocalDate, pack: VerifiedCalendar, own: CalendarHolidayPeriod?): Boolean {
        return years.any { (year, other) ->
            val periods = other.value.periods
            if (year == date.year || periods == null || !other.verification.canClassify) return@any false
            val overlapsOtherYear = own != null && year in own.startDate.year..own.endDate.year
            val othersClaimDate = periods.filter { date in it }
            when {
                overlapsOtherYear -> periods.none { samePeriod(pack, checkNotNull(own), other, it) }
                othersClaimDate.isNotEmpty() -> own == null || othersClaimDate.any { !samePeriod(pack, own, other, it) }
                else -> false
            }
        }
    }

    private fun samePeriod(first: VerifiedCalendar, a: CalendarHolidayPeriod, second: VerifiedCalendar, b: CalendarHolidayPeriod): Boolean {
        val sourceA = first.value.sourceRefs[a.evidenceRef.toInt()]
        val sourceB = second.value.sourceRefs[b.evidenceRef.toInt()]
        return a.periodId == b.periodId && a.startDate == b.startDate && a.endDate == b.endDate &&
            sourceA.issuer == sourceB.issuer && sourceA.documentNumber == sourceB.documentNumber
    }

    companion object {
        internal fun unknown(date: LocalDate, verification: CalendarVerification = CalendarVerification()) =
            CalendarClassification(date, CalendarDayType.UNKNOWN, verification = verification)
    }
}
