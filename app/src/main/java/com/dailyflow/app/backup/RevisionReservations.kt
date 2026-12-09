package com.dailyflow.app.backup

import android.content.Context
import android.util.AtomicFile
import androidx.sqlite.db.SupportSQLiteDatabase
import java.io.File
import java.security.MessageDigest
import java.time.Clock
import org.json.JSONObject

/** Runtime freshness counter, deliberately never rolled back with user data. */
internal object RevisionReservations {
    private fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    fun maximum(db: SupportSQLiteDatabase): Long = db.query("SELECT coalesce(max(stateRevision),0) FROM tasks").use { it.moveToFirst(); it.getLong(0) }
    @Synchronized fun reserve(context: Context, clock: Clock, vararg observed: Long): Long {
        val file = AtomicFile(File(context.filesDir, "backup-revision-sequence.json"))
        val old = if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()) {
            requireBackup(file.baseFile.length() <= 1024 && File(file.baseFile.path + ".bak").length() <= 1024)
            try {
                val json = JSONObject(file.openRead().use { it.readBytes() }.toString(Charsets.UTF_8))
                val value = json.getString("value")
                requireBackup(json.length() == 2 && json.getString("sha256") == digest(value))
                value.toLong().also { requireBackup(it >= 0) }
            } catch (_: Exception) { throw BackupFailure("操作版本记录损坏，已停止恢复；当前数据未被替换") }
        } else 0L
        val max = maxOf(old, observed.maxOrNull() ?: 0L, clock.millis().coerceAtLeast(0))
        requireBackup(max < Long.MAX_VALUE, "操作版本已达上限，未替换当前数据")
        val next = max + 1
        val value = next.toString()
        ActiveDatabase.writeAtomic(file, JSONObject().put("value", value).put("sha256", digest(value)).toString().toByteArray(Charsets.UTF_8))
        return next
    }
}
