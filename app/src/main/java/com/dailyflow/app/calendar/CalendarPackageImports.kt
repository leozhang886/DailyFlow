package com.dailyflow.app.calendar

import java.io.InputStream

enum class CalendarImportAction { INSTALL_BUILT_IN, SELECT_VERSION, CONFIRM_SOURCE, ALREADY_ACTIVE }

data class CalendarPackagePreview(
    val candidate: VerifiedCalendar,
    val previousDatasetId: String?,
    val changedDays: Int,
    val action: CalendarImportAction,
)

/** Reads offline candidates without changing the installed calendar. */
object CalendarPackageImports {
    private data class BuiltIn(val dataVersion: String, val archiveSha256: String, val datasetId: String)

    private val builtIn = mapOf(
        2026 to BuiltIn("2026-guoban-2025-7-r1", "1abdc2d5bde4cf4d63cda1404031daf6edaee6caf0ae0f0de12f132e4dbdb05b",
            "2f86830a47d28fe3c02a31c45d963a438f1e2cee2965f3cf6d9d7d7a66329146"),
        2027 to BuiltIn("2027-guoban-2026-10-r1", "56423f67f0eac68eec036d1616c565fbff7edbe18a46abe050bcf4fd2efc15fc",
            "fe8e87e91a1c2f5e013ecf4a7caeaf6324b87e24bd120f0dfc6f786a86fe58b6"),
    )

    val builtInYears: Set<Int> get() = builtIn.keys.toSet()
    internal fun matchesBuiltIn(year: Int, version: String, archiveSha: String, datasetId: String): Boolean =
        builtIn[year] == BuiltIn(version, archiveSha, datasetId)

    fun previewFile(
        input: InputStream,
        active: VerifiedCalendar? = null,
        archived: Collection<VerifiedCalendar> = emptyList(),
        expectedArchiveSha256: String? = null,
    ): CalendarPackagePreview {
        val candidate = input.use { CalendarFormat.decode(it, expectedArchiveSha256 = expectedArchiveSha256) }
        return compare(candidate, active, archived)
    }

    fun previewBuiltIn(
        year: Int,
        active: VerifiedCalendar? = null,
        archived: Collection<VerifiedCalendar> = emptyList(),
        openAsset: (String) -> InputStream,
    ): CalendarPackagePreview? {
        val entry = builtIn[year] ?: return null
        val candidate = openAsset("annual-calendars/cn-mainland-$year.dailyflow-calendar.json").use {
            CalendarFormat.decode(it, expectedArchiveSha256 = entry.archiveSha256)
        }
        calendarRequire(candidate.value.year == year && candidate.value.formatVersion == 2 &&
            matchesBuiltIn(year, candidate.value.dataVersion, candidate.archiveSha256, candidate.datasetId),
            "内置年度日历身份不匹配")
        val reviewed = VerifiedCalendar(candidate.value, candidate.datasetId, candidate.archiveSha256,
            candidate.verification.copy(source = CalendarSourceConfirmation.BUILTIN_REVIEWED))
        return compare(reviewed, active, archived)
    }

    private fun compare(
        candidate: VerifiedCalendar,
        active: VerifiedCalendar?,
        archived: Collection<VerifiedCalendar>,
    ): CalendarPackagePreview {
        val year = candidate.value.year
        calendarRequire(active == null || active.value.year == year, "当前数据与预览年度不一致")
        calendarRequire((archived + listOfNotNull(active)).none {
            it.value.year == year && it.value.dataVersion == candidate.value.dataVersion && it.datasetId != candidate.datasetId
        }, "已归档的同年度版本对应不同内容，请使用明确的新版本")

        val action = when {
            active?.datasetId == candidate.datasetId -> CalendarImportAction.ALREADY_ACTIVE
            candidate.verification.source != CalendarSourceConfirmation.BUILTIN_REVIEWED -> CalendarImportAction.CONFIRM_SOURCE
            active != null -> CalendarImportAction.SELECT_VERSION
            else -> CalendarImportAction.INSTALL_BUILT_IN
        }
        val previousDays = active?.value?.days.orEmpty().associateBy { it.date }
        val changedDays = candidate.value.days.count { day ->
            val previousPeriod = active?.value?.periods?.firstOrNull { day.date in it }
            val candidatePeriod = candidate.value.periods?.firstOrNull { day.date in it }
            previousDays[day.date] != day || previousPeriod != candidatePeriod
        }
        return CalendarPackagePreview(candidate, active?.datasetId, changedDays, action)
    }
}
