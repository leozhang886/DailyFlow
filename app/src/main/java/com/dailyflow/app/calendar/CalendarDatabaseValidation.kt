package com.dailyflow.app.calendar

import androidx.sqlite.db.SupportSQLiteDatabase
import java.time.LocalDate

internal object CalendarDatabaseValidation {
    fun check(db:SupportSQLiteDatabase) {
        db.query("SELECT 1 FROM calendar_datasets GROUP BY region,year,dataVersion HAVING COUNT(*)>1 LIMIT 1").use{calendarRequire(!it.moveToFirst(),"已归档的年度版本存在内容冲突")}
        db.query("SELECT * FROM calendar_datasets").use { c ->while(c.moveToNext()){
            fun text(name:String)=c.getString(c.getColumnIndexOrThrow(name))
            val id=text("datasetId");val year=c.getInt(c.getColumnIndexOrThrow("year"));val rows=mutableListOf<CalendarFileDay>()
            db.query("SELECT date,dayType,holidayName,evidenceRef FROM calendar_days WHERE datasetId=? ORDER BY date",arrayOf(id)).use{d->while(d.moveToNext()){
                calendarRequire(rows.size<366);rows+=CalendarFileDay(LocalDate.ofEpochDay(d.getLong(0)),CalendarDayType.valueOf(d.getString(1)),if(d.isNull(2))null else d.getString(2),if(d.isNull(3))null else d.getString(3))
            }}
            val value=AnnualCalendar(year,text("dataVersion"),CalendarFormat.decodeSources(text("sourceRefsJson")),rows,text("reviewStatus")=="SYNTHETIC")
            CalendarFormat.verify(value,allowSynthetic=true)
            calendarRequire(id==CalendarFormat.contentHash(value),"年度日历持久内容校验失败")
        }}
    }
}
