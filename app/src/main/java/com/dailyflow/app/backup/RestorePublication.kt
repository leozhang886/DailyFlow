package com.dailyflow.app.backup

import android.content.Context
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import com.dailyflow.app.data.SchemaContracts
import java.io.FileOutputStream
import org.json.JSONObject

/** A durable binding between the recovery plan, the previous selection and the exact replacement. */
internal class RestorePublication private constructor(
    val previous: ActiveDatabase.Selection,
    val target: ActiveDatabase.Selection,
    val databaseSha256: String,
    val verified: Boolean,
) {
    fun verifyFiles(context: Context) {
        val main = context.getDatabasePath(target.name)
        requireBackup(DatabaseFileLifecycle.regular(main) && DatabaseFileLifecycle.group(main) == listOf(main) &&
            BackupFormat.sha(main) == databaseSha256, "新库或旁文件在验证后变化，恢复计划已保留")
        ConflictPreservation.verifyPublicationBinding(context, target.name, target.conflictSha256)
    }

    fun verifyOpened(context: Context, expectedTasks: Long, fault: (String) -> Unit) {
        requireBackup(ActiveDatabase.readSelection(context) == target && ActiveDatabase.selectedName(context) == target.name,
            "新活动库指针与恢复计划不一致")
        verifyFiles(context)
        fault("before-active-open")
        // The generated replacement was checkpointed in DELETE mode before its digest was recorded.
        // Read-only opening here therefore cannot create WAL or mutate the pinned database.
        val flags = SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
        SQLiteDatabase.openDatabase(context.getDatabasePath(target.name).path, null, flags, DatabaseErrorHandler {}).use { db ->
            fault("active-opened")
            checkDatabase(db, expectedTasks)
        }
        verifyFiles(context)
    }

    fun rollbackUnverified(context: Context) {
        requireBackup(!verified)
        if (ActiveDatabase.readSelection(context) != target) return
        ActiveDatabase.verifyRetained(context, previous)
        ActiveDatabase.writeSelection(context, previous)
        requireBackup(ActiveDatabase.selectedName(context) == previous.name, "原活动库指针未能读回确认")
    }

    companion object {
        fun read(request: JSONObject): RestorePublication? {
            if (!request.has("publication")) return null
            val record = request.getJSONObject("publication")
            val previous = ActiveDatabase.Selection.parse(record.getJSONObject("previous"))
            val target = ActiveDatabase.Selection.parse(record.getJSONObject("target"))
            val sha = request.getString("activationSha256")
            requireBackup(record.getInt("format") == 1 && record.length() == 4 &&
                previous.name != target.name && target.name != "dailyflow.db" &&
                target.name == request.getString("activationName") && sha.matches(Regex("[0-9a-f]{64}")),
                "恢复发布记录与原计划不一致")
            return RestorePublication(previous, target, sha, record.getBoolean("verified"))
        }

        fun prepare(
            context: Context, request: JSONObject, previous: ActiveDatabase.Selection, name: String,
            attachmentSha: String?, expectedTasks: Long,
        ) {
            val main = context.getDatabasePath(name)
            requireBackup(DatabaseFileLifecycle.regular(main) && DatabaseFileLifecycle.group(main) == listOf(main),
                "生成的新库仍有待处理旁文件")
            // This is an unpublished duplicate, reopened and checked by Room before this step.
            // Normalize the new duplicate only. Do not change the source or a pinned candidate.
            val flags = SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS
            SQLiteDatabase.openDatabase(main.path, null, flags, DatabaseErrorHandler {}).use { db ->
                db.rawQuery("PRAGMA journal_mode=DELETE", null).use {
                    requireBackup(it.moveToFirst() && it.getString(0).equals("delete", ignoreCase = true),
                        "新库无法进入可独立验证的日志模式")
                }
                checkDatabase(db, expectedTasks)
            }
            requireBackup(DatabaseFileLifecycle.group(main) == listOf(main), "新库仍含未确认旁文件")
            FileOutputStream(main, true).use { it.fd.sync() }
            request.put("activationName", name).put("activationSha256", BackupFormat.sha(main))
                .put("publication", JSONObject().put("format", 1).put("previous", previous.json())
                    .put("target", ActiveDatabase.Selection(name, attachmentSha).json()).put("verified", false))
        }

        private fun checkDatabase(db: SQLiteDatabase, expectedTasks: Long) {
            requireBackup(db.version == SchemaContracts.currentVersion, "新活动数据库版本不匹配")
            db.rawQuery("SELECT identity_hash FROM room_master_table WHERE id=42", null).use {
                requireBackup(it.moveToFirst() && it.getString(0) == SchemaContracts.currentIdentity && !it.moveToNext(),
                    "新活动数据库 Room 身份不匹配")
            }
            db.rawQuery("PRAGMA integrity_check", null).use {
                requireBackup(it.moveToFirst() && it.getString(0) == "ok" && !it.moveToNext(),
                    "新活动数据库完整性检查失败")
            }
            db.rawQuery("PRAGMA foreign_key_check", null).use {
                requireBackup(!it.moveToFirst(), "新活动数据库关联检查失败")
            }
            BackupSchema.checkColumns(db.version) { db.rawQuery(it, null) }
            db.rawQuery("SELECT count(*) FROM tasks", null).use {
                requireBackup(it.moveToFirst() && it.getLong(0) == expectedTasks, "新活动数据库任务数量不一致")
            }
        }
    }
}
