package com.dailyflow.app.backup

import android.content.Context
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import com.dailyflow.app.DailyFlowApplication
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Records ownership of the first default database before SQLite can create any files. */
internal object FirstDatabaseInitialization {
    const val TITLE = "存储空间不足，暂时无法初始化应用"
    const val MESSAGE = "DailyFlow 尚未完成首次数据库创建。请释放设备存储空间，然后重新尝试。"
    private const val DEFAULT = "dailyflow.db"
    private val SCHEMA_IDENTITY get() = com.dailyflow.app.data.SchemaContracts.currentIdentity
    private enum class State { CREATING, RETRYABLE_SPACE, VERIFYING, COMPLETE, UNCONFIRMED }
    private data class Receipt(val operation: String, val attempt: Int, val state: State, val originals: JSONArray)

    private val userRetry = ThreadLocal<Boolean>()
    fun <T> explicitlyRetry(block: () -> T): T {
        val previous = userRetry.get()
        userRetry.set(true)
        try { return block() } finally {
            if (previous == null) userRetry.remove() else userRetry.set(previous)
        }
    }

    private fun receiptFile(context: Context) = File(context.filesDir, "database-safety/first-initialization.json")
    private fun absentWithSidecars(file: File) = listOf("", ".bak", ".new").all {
        DatabaseFileLifecycle.absent(File(file.path + it))
    }

    private fun read(context: Context): Receipt? {
        val file = receiptFile(context)
        if (absentWithSidecars(file)) return null
        val record = DatabaseFileLifecycle.read(file)
        requireBackup(record.getInt("format") == 1 && record.getString("source") == DEFAULT)
        requireBackup(record.getString("identity") == DatabaseLease.key(context, DEFAULT))
        val operation = record.getString("operationId")
        val attempt = record.getInt("attempt")
        val state = State.valueOf(record.getString("state"))
        val originals = record.getJSONArray("originals")
        requireBackup(operation.matches(Regex("[0-9a-f]{32}")) && attempt in 1 until Int.MAX_VALUE)
        requireBackup(originals.length() <= 1 && (originals.length() == 0 || originals.getJSONObject(0).getString("name") == DEFAULT))
        if (state == State.RETRYABLE_SPACE) requireBackup(record.getString("reason") == "SQLITE_FULL_OR_ENOSPC")
        return Receipt(operation, attempt, state, originals)
    }

    fun retryPending(context: Context, name: String = DEFAULT): Boolean =
        name == DEFAULT && runCatching { read(context)?.state == State.RETRYABLE_SPACE }.getOrDefault(false)

    fun requireSelectable(context: Context, name: String) {
        if (name != DEFAULT) return
        val record = try { read(context) } catch (_: Exception) { throw BackupFailure(DatabaseOpenSafety.MESSAGE) }
        when (record?.state) {
            null, State.RETRYABLE_SPACE -> Unit
            State.COMPLETE -> requireBackup(!DatabaseFileLifecycle.absent(context.getDatabasePath(name)), DatabaseOpenSafety.MESSAGE)
            else -> throw BackupFailure(DatabaseOpenSafety.MESSAGE)
        }
    }

    private fun canOwnDefault(context: Context): Boolean =
        absentWithSidecars(File(context.filesDir, "active-data.json")) &&
            absentWithSidecars(File(context.filesDir, "data-rescue/request.json")) &&
            context.databaseList().none { it.startsWith("dailyflow-restored-") }

    /** Uncertain existence, related files and non-regular files are all ineligible. */
    private fun snapshot(context: Context): JSONArray {
        val main = context.getDatabasePath(DEFAULT)
        requireBackup(DatabaseFileLifecycle.suffixes.drop(1).all {
            DatabaseFileLifecycle.absent(File(main.path + it))
        }, DatabaseOpenSafety.MESSAGE)
        if (DatabaseFileLifecycle.absent(main)) return JSONArray()
        requireBackup(DatabaseFileLifecycle.regular(main) && main.length() in 1..BackupDiskSpace.RESERVE,
            DatabaseOpenSafety.MESSAGE)
        return DatabaseFileLifecycle.inventory(listOf(main))
    }

    private fun record(context: Context, operation: String, attempt: Int, state: State,
        originals: JSONArray, reason: String? = null) {
        val file = receiptFile(context)
        requireBackup(listOf(".bak", ".new").all { DatabaseFileLifecycle.absent(File(file.path + it)) })
        val json = JSONObject().put("format", 1).put("source", DEFAULT)
            .put("identity", DatabaseLease.key(context, DEFAULT)).put("operationId", operation)
            .put("attempt", attempt).put("state", state.name).put("originals", originals)
        reason?.let { json.put("reason", it) }
        // Commit this initialization intent without relying on platform renameTo
        // replacement behavior. An unsupported or interrupted commit keeps its draft
        // and the previous intent; the reader will refuse both until investigated.
        requireBackup(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs())
        val expected = json.toString()
        val draft = File(file.path + ".new")
        FileChannel.open(draft.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { channel ->
            val bytes = ByteBuffer.wrap(expected.toByteArray(Charsets.UTF_8))
            while (bytes.hasRemaining()) channel.write(bytes)
            channel.force(true)
        }
        Files.move(draft.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        requireBackup(DatabaseFileLifecycle.read(file).toString() == expected)
    }

    private fun report(context: Context, message: String) {
        (context.applicationContext as? DailyFlowApplication)?.reportDatabaseIssue(message)
    }

    private fun capacity(context: Context): StorageSpaceFailure {
        report(context, MESSAGE)
        return StorageSpaceFailure(MESSAGE)
    }

    private fun confirmRetryInput(context: Context, originals: JSONArray) {
        requireBackup(snapshot(context).toString() == originals.toString(), DatabaseOpenSafety.MESSAGE)
        if (originals.length() == 0) return
        val main = context.getDatabasePath(DEFAULT)
        val copy = File.createTempFile("dfinit-", ".db", context.cacheDir)
        try {
            Files.copy(main.toPath(), copy.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            requireBackup(BackupFormat.sha(copy) == originals.getJSONObject(0).getString("sha256"))
            SQLiteDatabase.openDatabase(copy.path, null, SQLiteDatabase.OPEN_READONLY or
                SQLiteDatabase.NO_LOCALIZED_COLLATORS, DatabaseErrorHandler { }).use { db ->
                requireBackup(db.version == 0)
                db.rawQuery("PRAGMA integrity_check", null).use {
                    requireBackup(it.moveToFirst() && it.getString(0) == "ok" && !it.moveToNext())
                }
                db.rawQuery("SELECT name, type FROM sqlite_master", null).use {
                    while (it.moveToNext()) requireBackup(it.getString(0) == "android_metadata" && it.getString(1) == "table")
                }
            }
            requireBackup(snapshot(context).toString() == originals.toString(), DatabaseOpenSafety.MESSAGE)
        } finally {
            DatabaseFileLifecycle.suffixes.forEach { File(copy.path + it).delete() }
        }
    }

    fun prepare(context: Context, name: String, lease: DatabaseLease, available: () -> Long): Attempt? {
        if (name != DEFAULT) return null
        lease.requireHeld(context, name)
        requireSelectable(context, name)
        val existing = read(context)
        if (existing?.state == State.COMPLETE || DatabaseOpenSafety.blocked(context, name)) return null
        val main = context.getDatabasePath(name)
        if (existing == null && (!DatabaseFileLifecycle.groupAbsent(main) || !canOwnDefault(context))) return null

        if (existing != null) {
            if (context.applicationContext is DailyFlowApplication && userRetry.get() != true) throw capacity(context)
            try {
                requireBackup(canOwnDefault(context))
                // Check the group before a capacity message can defer an unsafe retry.
                requireBackup(snapshot(context).toString() == existing.originals.toString())
                if (available() < BackupDiskSpace.RESERVE) throw capacity(context)
                confirmRetryInput(context, existing.originals)
            } catch (e: Exception) {
                if (BackupDiskSpace.isFull(e) || available() < BackupDiskSpace.RESERVE &&
                    runCatching { snapshot(context).toString() == existing.originals.toString() && canOwnDefault(context) }.getOrDefault(false)) {
                    throw capacity(context)
                }
                try { record(context, existing.operation, existing.attempt, State.UNCONFIRMED, existing.originals) }
                catch (_: Exception) { }
                report(context, DatabaseOpenSafety.MESSAGE)
                throw BackupFailure(DatabaseOpenSafety.MESSAGE)
            }
        }

        val operation = existing?.operation ?: UUID.randomUUID().toString().replace("-", "")
        val attempt = (existing?.attempt ?: 0) + 1
        val originals = existing?.originals ?: JSONArray()
        try {
            record(context, operation, attempt, State.CREATING, originals)
        } catch (e: Exception) {
            // SQLite has not been called. Any torn journal is still treated as unconfirmed.
            if (existing == null && absentWithSidecars(receiptFile(context)) &&
                DatabaseFileLifecycle.groupAbsent(main) && (BackupDiskSpace.isFull(e) || available() < BackupDiskSpace.RESERVE)) {
                throw capacity(context)
            }
            report(context, DatabaseOpenSafety.MESSAGE)
            throw BackupFailure(DatabaseOpenSafety.MESSAGE)
        }
        return Attempt(context, operation, attempt, originals, available)
    }

    class Attempt internal constructor(private val context: Context, private val operation: String,
        private val number: Int, private val originals: JSONArray, private val available: () -> Long) {
        fun beforeOpen() {
            requireBackup(canOwnDefault(context) && snapshot(context).toString() == originals.toString(),
                DatabaseOpenSafety.MESSAGE)
            if (available() < BackupDiskSpace.RESERVE) throw StorageSpaceFailure(MESSAGE)
        }

        /** The framework unwinds failed onCreate before this method is called. */
        fun deferSpaceFailure(close: () -> Unit, fault: (String) -> Unit): StorageSpaceFailure {
            requireBackup(!DatabaseOpenSafety.blocked(context, DEFAULT) && canOwnDefault(context))
            val before = snapshot(context)
            close()
            val after = snapshot(context)
            requireBackup(after.toString() == before.toString())
            fault("first-init-before-retry-record")
            record(context, operation, number, State.RETRYABLE_SPACE, after, "SQLITE_FULL_OR_ENOSPC")
            return capacity(context)
        }

        fun verifyAndComplete(db: SupportSQLiteDatabase, fault: (String) -> Unit) {
            record(context, operation, number, State.VERIFYING, originals)
            fault("first-init-before-verification")
            requireBackup(db.version == com.dailyflow.app.data.SchemaContracts.currentVersion &&
                File(checkNotNull(db.path)).canonicalFile == context.getDatabasePath(DEFAULT).canonicalFile)
            BackupSchema.checkDatabase(db)
            db.query("PRAGMA integrity_check").use {
                requireBackup(it.moveToFirst() && it.getString(0) == "ok" && !it.moveToNext())
            }
            db.query("SELECT identity_hash FROM room_master_table WHERE id=42").use {
                requireBackup(it.moveToFirst() && it.getString(0) == SCHEMA_IDENTITY && !it.moveToNext())
            }
            requireBackup(!DatabaseOpenSafety.blocked(context, DEFAULT) && canOwnDefault(context))
            fault("first-init-before-complete-record")
            record(context, operation, number, State.COMPLETE, JSONArray())
        }

        fun unconfirmed() {
            // Keep the last durable intent and every file. Nothing has been published to Room callers.
            report(context, DatabaseOpenSafety.MESSAGE)
        }
    }
}
