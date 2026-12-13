package com.dailyflow.app.backup

import android.database.Cursor
import androidx.sqlite.db.SupportSQLiteDatabase
import com.dailyflow.app.calendar.CalendarFormat
import com.dailyflow.app.calendar.HistoryAction
import com.dailyflow.app.calendar.HistoryAdjustments
import com.dailyflow.app.calendar.MAINLAND_REGION
import com.dailyflow.app.calendar.PersonalDayMode
import java.time.LocalDate

open class BackupFailure(val explanation: String) : Exception(explanation)
internal fun requireBackup(ok: Boolean, message: String = "备份数据不完整或不兼容") { if (!ok) throw BackupFailure(message) }
data class BackupColumn(val name: String, val integer: Boolean = false, val nullable: Boolean = false)
data class BackupTable(val name: String, val columns: List<BackupColumn>, val keys: List<String>, val schemaVersion: Int = 5) {
    val columnSql get() = columns.joinToString(",") { "`${it.name}`" }
    val selectSql get() = "SELECT $columnSql FROM `$name` ORDER BY " + keys.joinToString(",") { "`$it`" }
    fun read(cursor: Cursor): List<Any?> = columns.mapIndexed { index, column ->
        if (cursor.isNull(index)) { requireBackup(column.nullable); null }
        else if (column.integer) { requireBackup(cursor.getType(index) == Cursor.FIELD_TYPE_INTEGER); cursor.getLong(index) }
        else { requireBackup(cursor.getType(index) == Cursor.FIELD_TYPE_STRING); cursor.getString(index) }
    }.also(::validate)
    fun validate(row: List<Any?>) {
        requireBackup(row.size == columns.size)
        val values = columns.mapIndexed { i, c -> c.name to row[i] }.toMap()
        columns.forEachIndexed { i, c ->
            val value = row[i]
            if (value == null) requireBackup(c.nullable)
            else if (c.integer) requireBackup(value is Long)
            else requireBackup(value is String && value.length <= BackupFormat.MAX_STRING)
        }
        for (key in listOf("id", "taskId", "categoryId")) (values[key] as? String)?.let { requireBackup(it.isNotBlank() && it.length <= 100) }
        for (key in listOf("startDate", "date", "effectiveFrom", "untilDate", "stoppedFrom")) (values[key] as? Long)?.let { try { LocalDate.ofEpochDay(it) } catch (_: Exception) { throw BackupFailure("备份含无效日期") } }
        for (key in listOf("completed", "deleted", "enabled", "timeOverridden", "statutoryHoliday")) (values[key] as? Long)?.let { requireBackup(it in 0L..1L) }
        for (key in listOf("priority", "priorityOverride")) (values[key] as? Long)?.let { requireBackup(it in 0L..3L) }
        for (key in listOf("minute", "scheduledMinute", "scheduledMinuteOverride")) (values[key] as? Long)?.let { requireBackup(it in 0L..1439L) }
        (values["offsetDays"] as? Long)?.let { requireBackup(it in -3652059L..3652059L) }
        (values["stateRevision"] as? Long)?.let { requireBackup(it >= 0) }
        if (name == "tasks") {
            val title = values["title"] as String; val note = values["note"] as String
            requireBackup(title.isNotBlank() && title == title.trim() && title.length <= 200 && note.length <= 4000)
        }
        if (name == "task_exceptions") {
            (values["titleOverride"] as? String)?.let { requireBackup(it.isNotBlank() && it == it.trim() && it.length <= 200) }
            (values["noteOverride"] as? String)?.let { requireBackup(it.length <= 4000) }
            (values["occurrenceMode"] as? String)?.let {
                requireBackup(it in setOf("FORCE", "SKIP", "FOLLOW_RULE") && (it == "SKIP") == (values["deleted"] == 1L))
            }
        }
        if (name == "recurrence_rules" || name == "recurrence_versions") {
            val interval = values["interval"] as Long
            requireBackup(interval in 1L..Int.MAX_VALUE.toLong())
            val mask = values["weekdayMask"] as Long; val frequency = values["frequency"]
            val standard = (frequency == "DAILY" && mask == 0L) || (frequency == "WEEKLY" && mask in 1L..127L)
            val calendar = schemaVersion >= 7 && frequency in setOf("WORKDAY", "REST_DAY", "HOLIDAY_PERIOD") && mask == 0L && interval == 1L
            val monthly = schemaVersion == 8 && mask == 0L && interval == 1L &&
                (frequency == "MONTHLY" || (frequency == "MONTHLY_PAUSED" && name == "recurrence_versions"))
            requireBackup(standard || calendar || monthly)
            if ("missingDayPolicy" in values) {
                requireBackup(values["missingDayPolicy"] == "SKIP" && values["monthOfYear"] == null &&
                    values["calendarRegion"] == if (calendar) MAINLAND_REGION else null)
                if (monthly) {
                    requireBackup((values["monthDay"] as? Long)?.let { it in 1L..31L } == true, "每月重复日期无效")
                    for (key in listOf("effectiveFrom", "untilDate")) {
                        (values[key] as? Long)?.let { requireBackup(LocalDate.ofEpochDay(it).year in 1..9999) }
                    }
                } else requireBackup(values["monthDay"] == null)
            }
        }
        if(name=="calendar_datasets") {
            requireBackup(values["region"]=="CN-MAINLAND" && values["year"] as Long in 1..9999)
            requireBackup((values["datasetId"] as String).matches(Regex("[0-9a-f]{64}")) && (values["archiveSha256"] as String).matches(Regex("[0-9a-f]{64}")))
            requireBackup(values["reviewStatus"] in setOf("USER_CONFIRMED","BUILTIN_REVIEWED","SYNTHETIC"))
            (values["formatVersion"] as? Long)?.let { version ->
                val periods = values["holidayPeriodsJson"] as? String
                requireBackup(version in 1L..2L && (version == 2L) == (periods != null))
                if (periods != null) requireBackup(CalendarFormat.periodsJson(CalendarFormat.decodePeriods(periods)) == periods)
            }
        }
        if(name=="calendar_days")requireBackup(values["dayType"] in com.dailyflow.app.calendar.CalendarDayType.entries.filter{it!=com.dailyflow.app.calendar.CalendarDayType.UNKNOWN}.map{it.name})
        if(name=="calendar_years")requireBackup(values["region"]=="CN-MAINLAND" && values["year"] as Long in 1..9999 && values["revision"] as Long>0 && (values["pendingSyncRevision"]==null || values["pendingSyncRevision"]==values["revision"]))
        if(name=="completed_occurrence_snapshots") {
            requireBackup(values["origin"] in setOf("CAPTURED","LEGACY_CURRENT"))
            requireBackup((values["title"] as String).isNotBlank() && (values["title"] as String).length<=200 && (values["note"] as String).length<=4000)
        }
        if (name == "reminder_deliveries") requireBackup(values["status"] in setOf("CLAIMED", "DELIVERED", "FAILED", "CANCELED"))
        if (name == "reminder_alarm") {
            requireBackup(values["slot"] == 0L && (values["token"] as String).length in 1..100)
            requireBackup(values["state"] in setOf("PLANNED", "EXACT", "INEXACT", "ERROR", "NOTIFY_ERROR", "NOTIFICATIONS_BLOCKED"), "提醒同步尚未完成，请先重试同步再备份")
            (values["decisionStamp"] as? String)?.let { requireBackup(it.matches(Regex("[0-9a-f]{64}"))) }
        }
        if (name == "personal_day_overrides") {
            val revision = values["revision"] as Long
            requireBackup(values["region"] == MAINLAND_REGION && values["source"] == "USER_EXPLICIT" &&
                PersonalDayMode.fromStored(values["mode"] as? String) != null &&
                revision > 0 && (values["pendingSyncRevision"] == null || values["pendingSyncRevision"] == revision))
        }
        if (name == "history_adjustment_events") {
            val target = values["targetKind"] as String
            val id = values["eventId"] as String
            val action = HistoryAction.entries.firstOrNull { it.name == values["action"] }
            requireBackup(values["region"] == MAINLAND_REGION && values["source"] == "USER_EXPLICIT" &&
                id.matches(Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) && action?.target == target &&
                (values["taskId"] == null) == (target == "PERSONAL_DAY"))
            val before = values["beforeJson"] as String
            val after = values["afterJson"] as String
            requireBackup(before != after && HistoryAdjustments.validPayload(before, target) && HistoryAdjustments.validPayload(after, target))
        }
    }
    fun insert(db: SupportSQLiteDatabase, row: List<Any?>) {
        validate(row)
        db.execSQL("INSERT INTO `$name` ($columnSql) VALUES (${columns.joinToString(",") { "?" }})", row.toTypedArray())
    }
}

/** Frozen schema5 logical columns, independently checked against all exported Room metadata. */
object BackupSchema {
    private fun t(name: String, vararg columns: BackupColumn, keys: List<String>) = BackupTable(name, columns.toList(), keys)
    private fun s(name: String, nullable: Boolean = false) = BackupColumn(name, nullable = nullable)
    private fun n(name: String, nullable: Boolean = false) = BackupColumn(name, integer = true, nullable = nullable)
    val v5Tables = listOf(
        t("categories", s("id"), s("name"), keys = listOf("id")),
        t("tasks", s("id"), s("title"), s("note"), n("startDate"), s("categoryId", true), n("sortOrder"), n("createdAt"), n("updatedAt"), n("scheduledMinute", true), n("priority"), n("stateRevision"), keys = listOf("id")),
        t("recurrence_rules", s("taskId"), s("frequency"), n("interval"), n("weekdayMask"), n("untilDate", true), keys = listOf("taskId")),
        t("recurrence_versions", s("taskId"), n("effectiveFrom"), s("frequency"), n("interval"), n("weekdayMask"), n("untilDate", true), keys = listOf("taskId", "effectiveFrom")),
        t("task_day_states", s("taskId"), n("date"), n("completed"), n("updatedAt"), keys = listOf("taskId", "date")),
        t("task_exceptions", s("taskId"), n("date"), n("deleted"), s("titleOverride", true), s("noteOverride", true), n("updatedAt"), n("scheduledMinuteOverride", true), n("timeOverridden"), n("priorityOverride", true), keys = listOf("taskId", "date")),
        t("reminder_rules", s("taskId"), n("enabled"), n("minute"), n("offsetDays"), keys = listOf("taskId")),
        t("reminder_overrides", s("taskId"), n("date"), n("enabled"), n("minute"), n("offsetDays"), keys = listOf("taskId", "date")),
        t("reminder_deliveries", s("taskId"), n("date"), n("deliveredAt"), s("status"), keys = listOf("taskId", "date")),
        t("reminder_alarm", n("slot"), s("taskId"), n("date"), n("dueAt"), s("token"), s("state"), s("detail"), keys = listOf("slot")),
    )
    val v6Tables:List<BackupTable> = run {
        val base=v5Tables.map { table -> when(table.name) {
            "tasks" -> table.copy(columns=table.columns+listOf(n("stoppedFrom",true)))
            "recurrence_rules","recurrence_versions" -> table.copy(columns=table.columns+listOf(n("monthDay",true),n("monthOfYear",true),s("missingDayPolicy"),s("calendarRegion",true)))
            else -> table
        } }
        val calendar=listOf(
            t("calendar_datasets",s("datasetId"),s("region"),n("year"),s("dataVersion"),s("sourceRefsJson"),s("archiveSha256"),s("reviewStatus"),n("importedAt"),keys=listOf("datasetId")),
            t("calendar_days",s("datasetId"),n("date"),s("dayType"),s("holidayName",true),s("evidenceRef",true),keys=listOf("datasetId","date")),
            t("calendar_years",s("region"),n("year"),s("activeDatasetId"),n("revision"),n("pendingSyncRevision",true),keys=listOf("region","year")))
        (base.take(2)+calendar+base.drop(2)+listOf(t("completed_occurrence_snapshots",s("taskId"),n("date"),s("title"),s("note"),n("scheduledMinute",true),n("priority"),n("completedAt"),n("capturedAt"),s("origin"),s("calendarDatasetId",true),keys=listOf("taskId","date"))))
            .map { it.copy(schemaVersion = 6) }
    }
    private val v7Tables: List<BackupTable> = (v6Tables.map { table ->
        val added = when (table.name) {
            "calendar_datasets" -> listOf(n("formatVersion"), s("holidayPeriodsJson", true))
            "calendar_days" -> listOf(n("statutoryHoliday", true))
            "task_exceptions" -> listOf(s("occurrenceMode", true))
            "reminder_alarm" -> listOf(s("decisionStamp", true))
            else -> emptyList()
        }
        table.copy(columns = table.columns + added)
    } + listOf(
        t("personal_day_overrides", s("region"), n("date"), s("mode"), s("source"), n("revision"),
            n("pendingSyncRevision", true), n("createdAt"), n("updatedAt"), keys = listOf("region", "date")),
        t("history_adjustment_events", s("eventId"), s("region"), n("date"), s("taskId", true),
            s("targetKind"), s("action"), s("source"), s("beforeJson"), s("afterJson"),
            n("recordedAt"), keys = listOf("eventId")),
    )).map { it.copy(schemaVersion = 7) }
    val tables: List<BackupTable> = v7Tables.map { it.copy(schemaVersion = 8) }
    fun tablesFor(version: Int): List<BackupTable> = when (version) {
        5 -> v5Tables
        6 -> v6Tables
        7 -> v7Tables
        8 -> tables
        else -> throw BackupFailure("不支持此数据库备份版本")
    }
    fun table(name: String) = tables.single { it.name == name }
    internal fun calendarMaximum(db: SupportSQLiteDatabase): Long = db.query(
        "SELECT COALESCE(MAX(revision),0) FROM (SELECT revision FROM calendar_years UNION ALL SELECT revision FROM personal_day_overrides)"
    ).use { cursor -> check(cursor.moveToFirst()); cursor.getLong(0) }
    internal fun checkColumns(version: Int = 7, query:(String)->Cursor) {
        for(table in tablesFor(version))query("PRAGMA table_info(`${table.name}`)").use { c ->
            val names=mutableSetOf<String>();val keys=sortedMapOf<Int,String>()
            while(c.moveToNext()) {
                val name=c.getString(c.getColumnIndexOrThrow("name"));val expected=table.columns.singleOrNull{it.name==name}
                    ?:throw BackupFailure("数据库含未知数据列，不能遗漏备份")
                requireBackup(names.add(name) && c.getString(c.getColumnIndexOrThrow("type"))==(if(expected.integer)"INTEGER" else "TEXT"),"数据库列类型不匹配")
                requireBackup((c.getInt(c.getColumnIndexOrThrow("notnull"))!=0)==!expected.nullable,"数据库列约束不匹配")
                val pk=c.getInt(c.getColumnIndexOrThrow("pk"));if(pk>0)keys[pk]=name
            }
            requireBackup(names==table.columns.map{it.name}.toSet() && keys.values.toList()==table.keys,"数据库列或主键不匹配")
        }
    }
    fun checkDatabase(db: SupportSQLiteDatabase) {
        db.query("PRAGMA quick_check").use { c -> requireBackup(c.moveToFirst() && c.getString(0) == "ok" && !c.moveToNext(), "数据库一致性检查未通过，未进行替换") }
        db.query("PRAGMA foreign_key_check").use { requireBackup(!it.moveToFirst(), "数据关联检查未通过") }
        val actual = mutableSetOf<String>()
        db.query("SELECT name FROM sqlite_master WHERE type='table'").use { c -> while (c.moveToNext()) { val name = c.getString(0); if (!name.startsWith("sqlite_") && name !in setOf("android_metadata", "room_master_table", "room_table_modification_log")) actual.add(name) } }
        requireBackup(actual == tablesFor(db.version).map { it.name }.toSet(), "数据库含未知用户数据表，不能遗漏备份")
        checkColumns(db.version) { db.query(it) }
        if (db.version >= 6) com.dailyflow.app.calendar.CalendarDatabaseValidation.check(db)
        if (db.version == 8) {
            for (name in listOf("recurrence_rules", "recurrence_versions")) {
                val rules = table(name)
                db.query(rules.selectSql).use { cursor -> while (cursor.moveToNext()) rules.read(cursor) }
            }
            db.query("""SELECT 1 FROM tasks t JOIN recurrence_rules r ON t.id=r.taskId
                WHERE r.frequency='MONTHLY' AND (t.startDate NOT BETWEEN ? AND ? OR r.untilDate < t.startDate)
                UNION ALL SELECT 1 FROM recurrence_versions v JOIN tasks t ON t.id=v.taskId
                WHERE v.frequency IN ('MONTHLY','MONTHLY_PAUSED') AND
                (v.effectiveFrom < t.startDate OR (v.untilDate IS NOT NULL AND v.untilDate < v.effectiveFrom)) LIMIT 1""",
                arrayOf(LocalDate.of(1, 1, 1).toEpochDay(), LocalDate.of(9999, 12, 31).toEpochDay()))
                .use { requireBackup(!it.moveToFirst(), "月规则生效范围无效") }
        }
    }
}
