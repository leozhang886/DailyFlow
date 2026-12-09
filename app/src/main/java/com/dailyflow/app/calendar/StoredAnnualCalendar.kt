package com.dailyflow.app.calendar

internal fun CalendarDatasetEntity.checkedCalendar(rows: List<CalendarDayEntity>, allowSynthetic: Boolean): AnnualCalendar {
    calendarRequire(region == MAINLAND_REGION && reviewStatus in setOf("SYNTHETIC", "USER_CONFIRMED", "BUILTIN_REVIEWED"))
    calendarRequire(archiveSha256.length == 64 && archiveSha256.all { it in '0'..'9' || it in 'a'..'f' })
    val value = AnnualCalendar(year, dataVersion, CalendarFormat.decodeSources(sourceRefsJson),
        rows.map { row ->
            calendarRequire(row.datasetId == datasetId)
            CalendarFileDay(row.date, CalendarDayType.valueOf(row.dayType), row.holidayName, row.evidenceRef, row.statutoryHoliday)
        }, reviewStatus == "SYNTHETIC", formatVersion, holidayPeriodsJson?.let(CalendarFormat::decodePeriods))
    CalendarFormat.verify(value, allowSynthetic)
    calendarRequire(CalendarFormat.contentHash(value) == datasetId, "年度日历持久内容校验失败")
    if (formatVersion == 2 && reviewStatus == "BUILTIN_REVIEWED") {
        calendarRequire(CalendarPackageImports.matchesBuiltIn(year, dataVersion, archiveSha256, datasetId),
            "内置年度日历来源或完整性不匹配")
    }
    return value
}
