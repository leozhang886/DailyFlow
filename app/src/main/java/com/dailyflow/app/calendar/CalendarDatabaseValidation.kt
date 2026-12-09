package com.dailyflow.app.calendar

import androidx.sqlite.db.SupportSQLiteDatabase
import java.time.LocalDate

internal object CalendarDatabaseValidation {
    fun check(db:SupportSQLiteDatabase) {
        db.query("SELECT 1 FROM calendar_datasets GROUP BY region,year,dataVersion HAVING COUNT(*)>1 LIMIT 1").use{calendarRequire(!it.moveToFirst(),"已归档的年度版本存在内容冲突")}
        val v7 = db.version >= 7
        db.query("SELECT * FROM calendar_datasets").use { cursor ->
            while (cursor.moveToNext()) {
                fun text(name: String) = cursor.getString(cursor.getColumnIndexOrThrow(name))
                val id = text("datasetId")
                val dataset = CalendarDatasetEntity(id, text("region"), cursor.getInt(cursor.getColumnIndexOrThrow("year")),
                    text("dataVersion"), text("sourceRefsJson"), text("archiveSha256"), text("reviewStatus"),
                    cursor.getLong(cursor.getColumnIndexOrThrow("importedAt")),
                    if (v7) cursor.getInt(cursor.getColumnIndexOrThrow("formatVersion")) else 1,
                    if (v7) text("holidayPeriodsJson") else null)
                val columns = if (v7) "date,dayType,holidayName,evidenceRef,statutoryHoliday" else "date,dayType,holidayName,evidenceRef"
                val rows = mutableListOf<CalendarDayEntity>()
                db.query("SELECT $columns FROM calendar_days WHERE datasetId=? ORDER BY date", arrayOf(id)).use { days ->
                    while (days.moveToNext()) {
                        calendarRequire(rows.size < 366)
                        val statutory = if (v7 && !days.isNull(4)) days.getLong(4).let {
                            calendarRequire(it in 0L..1L)
                            it == 1L
                        } else null
                        rows += CalendarDayEntity(id, LocalDate.ofEpochDay(days.getLong(0)), days.getString(1),
                            if (days.isNull(2)) null else days.getString(2), if (days.isNull(3)) null else days.getString(3),
                            statutory)
                    }
                }
                dataset.checkedCalendar(rows, allowSynthetic = true)
            }
        }
    }
}
