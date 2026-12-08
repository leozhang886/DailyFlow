package com.dailyflow.app.calendar

import java.time.LocalDate

internal data class CalendarDecisionSnapshot(
    val classification: CalendarClassification,
    val officialGeneration: List<String?>,
    val personalGeneration: Long?,
    val verifiedStoredDatasetId: String?,
)

/** Validated once per active year per read transaction; the planner reuses it across its date window. */
internal class DecisionCalendars(
    private val selected: Map<Int, CalendarYearEntity?>,
    private val checked: Map<Int, Pair<VerifiedCalendar?, CalendarVerification>>,
    private val personal: Map<LocalDate, PersonalDayOverride>,
    private val fixture: ((LocalDate) -> CalendarClassification)? = null,
) {
    private val classifiers = mutableMapOf<Int, CalendarDateClassifier>()
    private val days = mutableMapOf<LocalDate, CalendarDecisionSnapshot>()

    fun day(date: LocalDate): CalendarDecisionSnapshot = days.getOrPut(date) {
        val year = date.year
        val (current, verification) = checked[year] ?: (null to CalendarVerification())
        val dependsOnNeighbours = current?.value?.formatVersion == 2
        val official = fixture?.invoke(date) ?: if (current == null) CalendarDateClassifier.unknown(date, verification)
        else classifiers.getOrPut(year) {
            val adjacent = if (dependsOnNeighbours)
                listOfNotNull(checked[year - 1]?.first, checked[year + 1]?.first) else emptyList()
            CalendarDateClassifier(listOf(current) + adjacent)
        }.classify(date)
        val keys = if (dependsOnNeighbours) listOf(year - 1, year, year + 1) else listOf(year)
        val row = personal[date]
        CalendarDecisionSnapshot(
            official.copy(personalWorkStatus = PersonalDayMode.fromStored(row?.mode)?.role ?: official.personalWorkStatus),
            keys.flatMap { key -> listOf(selected[key]?.activeDatasetId, selected[key]?.revision?.toString()) },
            row?.revision,
            current?.datasetId,
        )
    }
}
