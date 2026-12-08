package com.dailyflow.app.backup

import android.database.Cursor
import androidx.sqlite.db.SupportSQLiteDatabase
import java.time.LocalDate

open class BackupFailure(val explanation: String) : Exception(explanation)
internal fun requireBackup(ok: Boolean, message: String = "备份数据不完整或不兼容") { if (!ok) throw BackupFailure(message) }
data class BackupColumn(val name: String, val integer: Boolean = false, val nullable: Boolean = false)
data class BackupTable(val name: String, val columns: List<BackupColumn>, val keys: List<String>) {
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
        for (key in listOf("startDate", "date", "effectiveFrom", "untilDate")) (values[key] as? Long)?.let { try { LocalDate.ofEpochDay(it) } catch (_: Exception) { throw BackupFailure("备份含无效日期") } }
        for (key in listOf("completed", "deleted", "enabled", "timeOverridden")) (values[key] as? Long)?.let { requireBackup(it in 0L..1L) }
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
        }
        if (name == "recurrence_rules" || name == "recurrence_versions") {
            requireBackup(values["interval"] as Long in 1L..Int.MAX_VALUE.toLong())
            val mask = values["weekdayMask"] as Long; val frequency = values["frequency"]
            requireBackup((frequency == "DAILY" && mask == 0L) || (frequency == "WEEKLY" && mask in 1L..127L))
        }
        if (name == "reminder_deliveries") requireBackup(values["status"] in setOf("CLAIMED", "DELIVERED", "FAILED", "CANCELED"))
        if (name == "reminder_alarm") {
            requireBackup(values["slot"] == 0L && (values["token"] as String).length in 1..100)
            requireBackup(values["state"] in setOf("PLANNED", "EXACT", "INEXACT", "ERROR", "NOTIFY_ERROR", "NOTIFICATIONS_BLOCKED"), "提醒同步尚未完成，请先重试同步再备份")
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
    val tables = listOf(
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
    fun table(name: String) = tables.single { it.name == name }
    fun checkDatabase(db: SupportSQLiteDatabase) {
        db.query("PRAGMA quick_check").use { c -> requireBackup(c.moveToFirst() && c.getString(0) == "ok" && !c.moveToNext(), "数据库一致性检查未通过，未进行替换") }
        db.query("PRAGMA foreign_key_check").use { requireBackup(!it.moveToFirst(), "数据关联检查未通过") }
        val actual = mutableSetOf<String>()
        db.query("SELECT name FROM sqlite_master WHERE type='table'").use { c -> while (c.moveToNext()) { val name = c.getString(0); if (!name.startsWith("sqlite_") && name !in setOf("android_metadata", "room_master_table", "room_table_modification_log")) actual.add(name) } }
        requireBackup(actual == tables.map { it.name }.toSet(), "数据库含未知用户数据表，不能遗漏备份")
    }
}
