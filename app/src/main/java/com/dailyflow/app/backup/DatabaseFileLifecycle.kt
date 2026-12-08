package com.dailyflow.app.backup

import android.content.Context
import android.util.AtomicFile
import androidx.sqlite.db.SupportSQLiteDatabase
import com.dailyflow.app.data.SchemaContracts
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import org.json.JSONArray
import org.json.JSONObject

/** Coordinates maintenance, preview/restore and cold-start rescue across instances and processes. */
internal object DatabaseFileLifecycle {
    private const val OPERATION_LOCK = "dailyflow-backup-operation"
    val unsafeAlarmStates = setOf("ERROR", "NOTIFY_ERROR", "RESTORE_PENDING", "NOTIFICATIONS_BLOCKED")
    val suffixes = listOf("", "-wal", "-shm", "-journal")

    fun acquire(context: Context) = DatabaseLease.acquire(context, OPERATION_LOCK)
    fun requireHeld(context: Context, lease: DatabaseLease) = lease.requireHeld(context, OPERATION_LOCK)
    fun root(context: Context) = File(context.filesDir, "database-lifecycle")
    fun group(main: File) = suffixes.map { File(main.path + it) }.filter(::present)
    fun absent(file: File) = Files.notExists(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
    fun groupAbsent(main: File) = suffixes.all { absent(File(main.path + it)) }

    fun present(file: File) = Files.exists(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)

    fun regular(file: File): Boolean = file.isFile &&
        file.canonicalFile == File(file.parentFile!!.canonicalFile, file.name)

    fun write(file: File, json: JSONObject) {
        val expected = json.toString()
        ActiveDatabase.writeAtomic(AtomicFile(file), expected.toByteArray(Charsets.UTF_8))
        requireBackup(read(file).toString() == expected, "生命周期记录未能读回确认")
    }

    fun read(file: File): JSONObject {
        requireBackup(regular(file) && file.length() in 1..128_000 &&
            listOf(".new", ".bak").none { present(File(file.path + it)) })
        return JSONObject(file.readText(Charsets.UTF_8))
    }

    fun inventory(files: List<File>) = JSONArray().apply {
        files.sortedBy { it.name }.forEach { file ->
            val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java,
                java.nio.file.LinkOption.NOFOLLOW_LINKS)
            put(JSONObject().put("name", file.name).put("bytes", attrs.size())
                .put("createdAt", attrs.creationTime().toMillis())
                .put("modifiedAt", attrs.lastModifiedTime().toMillis())
                .put("sha256", if (regular(file)) BackupFormat.sha(file) else JSONObject.NULL))
        }
    }

    fun record(context: Context, area: String, name: String, json: JSONObject) {
        val target = File(root(context), "$area/$name.json")
        val previous = try { read(target).toString() } catch (_: Exception) { null }
        if (previous != json.toString()) write(target, json)
    }

    fun healthy(context: Context, name: String, db: SupportSQLiteDatabase): Boolean = try {
        !ActiveDatabase.rescuePending(context) && ActiveDatabase.selectedName(context) == name &&
            File(db.path!!).canonicalFile == context.getDatabasePath(name).canonicalFile &&
            db.version == SchemaContracts.currentVersion && !DatabaseOpenSafety.blocked(context, name) &&
            db.query("PRAGMA integrity_check").use { it.moveToFirst() && it.getString(0) == "ok" && !it.moveToNext() } &&
            db.query("PRAGMA foreign_key_check").use { !it.moveToFirst() } &&
            db.query("SELECT state FROM reminder_alarm").use { cursor ->
                var safe = true
                while (cursor.moveToNext()) if (cursor.getString(0) in unsafeAlarmStates) safe = false
                safe
            }
    } catch (_: Exception) { false }

    fun withHealthyDatabase(context: Context, name: String, db: SupportSQLiteDatabase, block: () -> Unit): Boolean {
        if (ActiveDatabase.rescuePending(context) || DatabaseOpenSafety.blocked(context, name)) return false
        db.beginTransactionNonExclusive()
        try {
            if (!healthy(context, name, db)) return false
            block()
            db.setTransactionSuccessful()
            return true
        } finally { db.endTransaction() }
    }

    fun maintain(context: Context, name: String, db: SupportSQLiteDatabase, seal: File?, fault: (String) -> Unit = {}) {
        try {
            acquire(context).use {
                val healthy = withHealthyDatabase(context, name, db) {
                    StageFileLifecycle.scan(context, name, allowRemoval = true, fault = fault)
                    if (seal != null) SealRetention.prune(context, name, seal, fault)
                }
                if (!healthy) StageFileLifecycle.scan(context, name, allowRemoval = false)
            }
        } catch (_: Exception) { /* Maintenance failure preserves candidates and never blocks a native open. */ }
    }
}
