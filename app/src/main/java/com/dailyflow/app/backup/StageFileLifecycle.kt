package com.dailyflow.app.backup

import android.content.Context
import android.database.Cursor
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import java.io.File
import org.json.JSONObject

internal enum class StagePhase { CREATED, WRITING, VALIDATING, READY, COMMITTING, COMMITTED, CLEANUP_PENDING }

/** Only this code owns the durable import inputs. SQLite sidecars are never manually removed. */
internal class StageFileLifecycle private constructor(
    private val context: Context,
    private val folder: File,
    private val metadata: JSONObject
) {
    val input = File(folder, "input")
    val name: String get() = metadata.getString("database")
    private val record = File(folder, "state.json")
    private val phase get() = StagePhase.valueOf(metadata.getString("state"))
    val committed get() = phase == StagePhase.COMMITTED

    fun bindInput(unpacked: UnpackedBackup) {
        requireBackup(unpacked.archiveSha256 == metadata.getString("archiveSha256"))
        metadata.put("inputFiles", DatabaseFileLifecycle.inventory(input.listFiles()!!.toList()))
        transition(StagePhase.WRITING)
    }

    fun transition(next: StagePhase, restoreToken: String? = null, snapshot: File? = null) {
        if (next == StagePhase.COMMITTING && phase == StagePhase.COMMITTING) {
            metadata.optString("preRestoreSnapshot").takeIf { it.isNotEmpty() }?.let { previous ->
                val attempts = metadata.optJSONArray("uncertainSnapshots") ?: org.json.JSONArray()
                attempts.put(previous)
                metadata.put("uncertainSnapshots", attempts)
            }
        }
        restoreToken?.let {
            metadata.remove("preRestoreSnapshot")
            metadata.remove("preRestoreSnapshotSha256")
            metadata.put("restoreOperation", it)
        }
        snapshot?.let {
            metadata.put("preRestoreSnapshot", it.name).put("preRestoreSnapshotSha256", BackupFormat.sha(it))
        }
        metadata.put("state", next.name)
        DatabaseFileLifecycle.write(record, metadata)
    }

    fun attestClosed(discardRequested: Boolean): Boolean {
        if (phase !in setOf(StagePhase.READY, StagePhase.COMMITTED, StagePhase.CLEANUP_PENDING)) return false
        return DatabaseLease.acquire(context, name).use {
            val main = context.getDatabasePath(name)
            if (DatabaseFileLifecycle.group(main) != listOf(main) || !DatabaseFileLifecycle.regular(main)) return false
            metadata.put("closedDatabaseSha256", BackupFormat.sha(main))
            transition(if (discardRequested) StagePhase.CLEANUP_PENDING else phase)
            true
        }
    }

    fun checkedInput(): BackupManifest {
        val files = input.listFiles() ?: throw BackupFailure("暂存输入缺失")
        requireBackup(input.canonicalFile == File(folder.canonicalFile, "input") &&
            (files.map { it.name }.toSet() == BackupFormat.entryNames || files.map { it.name }.toSet() == BackupFormat.extendedEntryNames) && files.all(DatabaseFileLifecycle::regular))
        val current = DatabaseFileLifecycle.inventory(files.toList())
        requireBackup(current.toString() == metadata.getJSONArray("inputFiles").toString())
        val manifest = BackupFormat.readManifest(File(input, "manifest.json"))
        requireBackup(BackupFormat.sha(File(input, "data.json")) == manifest.dataSha256)
        val conflicts=File(input,"conflicts.zip"); requireBackup((manifest.conflictBundleSha256!=null)==conflicts.exists());if(conflicts.exists()){requireBackup(BackupFormat.sha(conflicts)==manifest.conflictBundleSha256);ConflictPreservation.validate(conflicts)}
        return manifest
    }

    /** Read only an independent copy, after acquiring the same lease as the Room helper. */
    private fun proveDuplicate(main: File, expectedHash: String) {
        val manifest = checkedInput()
        val tables=BackupSchema.tablesFor(manifest.databaseSchemaVersion)
        val data=File(input,"data.json")
        val image = File.createTempFile("dfstage-proof-", ".db", context.cacheDir)
        try {
            main.inputStream().use { BackupFormat.copyBounded(it, image, Long.MAX_VALUE) }
            requireBackup(BackupFormat.sha(image) == expectedHash)
            SQLiteDatabase.openDatabase(image.path, null, SQLiteDatabase.OPEN_READWRITE, DatabaseErrorHandler {}).use { db ->
                // Only this freshly copied image is opened. Normalize its journal so a successful proof
                // does not leave a disposable WAL/SHM group in the cache.
                db.rawQuery("PRAGMA journal_mode=DELETE", null).use {
                    requireBackup(it.moveToFirst() && it.getString(0).equals("delete", ignoreCase = true))
                }
                db.rawQuery("PRAGMA integrity_check", null).use { requireBackup(it.moveToFirst() && it.getString(0) == "ok" && !it.moveToNext()) }
                db.rawQuery("PRAGMA foreign_key_check", null).use { requireBackup(!it.moveToFirst()) }
                requireBackup(db.version in maxOf(6, manifest.databaseSchemaVersion)..com.dailyflow.app.data.SchemaContracts.currentVersion)
                db.rawQuery("SELECT identity_hash FROM room_master_table WHERE id=42", null).use {
                    requireBackup(it.moveToFirst() && it.getString(0) == com.dailyflow.app.data.SchemaContracts.identity(db.version) && !it.moveToNext())
                }
                val actual = mutableSetOf<String>()
                db.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null).use {
                    while (it.moveToNext()) actual.add(it.getString(0))
                }
                val stageTables = BackupSchema.tablesFor(db.version)
                requireBackup(actual - setOf("android_metadata", "room_master_table", "room_table_modification_log", "sqlite_sequence") ==
                    stageTables.map { it.name }.toSet())
                BackupSchema.checkColumns(db.version) { db.rawQuery(it,null) }
                for (table in tables) {
                    db.rawQuery("SELECT count(*) FROM `${table.name}`", null).use {
                        requireBackup(it.moveToFirst() && it.getLong(0) == manifest.counts.getValue(table.name))
                    }
                }
                for(table in stageTables.filter{it.name !in tables.map{t->t.name}})db.rawQuery("SELECT count(*) FROM `${table.name}`",null).use{requireBackup(it.moveToFirst() && it.getLong(0)==0L)}
                if(manifest.databaseSchemaVersion==5) {
                    db.rawQuery("SELECT 1 FROM tasks WHERE stoppedFrom IS NOT NULL LIMIT 1",null).use{requireBackup(!it.moveToFirst())}
                    for(table in listOf("recurrence_rules","recurrence_versions"))db.rawQuery("SELECT 1 FROM $table WHERE monthDay IS NOT NULL OR monthOfYear IS NOT NULL OR missingDayPolicy IS NULL OR missingDayPolicy!='SKIP' OR calendarRegion IS NOT NULL LIMIT 1",null).use{requireBackup(!it.moveToFirst())}
                }
                if (db.version >= 7 && manifest.databaseSchemaVersion < 7) {
                    for (check in listOf("calendar_datasets WHERE formatVersion!=1 OR holidayPeriodsJson IS NOT NULL",
                        "calendar_days WHERE statutoryHoliday IS NOT NULL", "task_exceptions WHERE occurrenceMode IS NOT NULL",
                        "reminder_alarm WHERE decisionStamp IS NOT NULL")) {
                        db.rawQuery("SELECT 1 FROM $check LIMIT 1", null).use { requireBackup(!it.moveToFirst()) }
                    }
                }
                var activeTable: BackupTable? = null
                var cursor: Cursor? = null
                try {
                    BackupFormat.readRows(data, manifest) { table, row ->
                        if (table != activeTable) {
                            cursor?.close()
                            cursor = db.rawQuery(table.selectSql, null)
                            activeTable = table
                        }
                        val current = checkNotNull(cursor)
                        requireBackup(current.moveToNext() && table.read(current) == row)
                    }
                } finally { cursor?.close() }
            }
        } finally {
            // Only a standalone disposable image is unlinked. Unexpected sidecars remain protected.
            if (DatabaseFileLifecycle.group(image) == listOf(image)) image.delete()
        }
    }

    private fun cleanup(main: File, group: List<File>, discardCommitted: Boolean, fault: (String) -> Unit): Boolean {
        if (phase !in setOf(StagePhase.READY, StagePhase.COMMITTED, StagePhase.CLEANUP_PENDING) ||
            group != listOf(main) || !DatabaseFileLifecycle.regular(main) || DatabaseFileLifecycle.present(File(folder, "keep"))) return false
        val files = DatabaseFileLifecycle.inventory(group)
        val hash = files.getJSONObject(0).getString("sha256")
        requireBackup(hash == metadata.getString("closedDatabaseSha256"))
        proveDuplicate(main, hash)
        requireBackup(DatabaseFileLifecycle.group(main) == group && BackupFormat.sha(main) == hash)
        val audit = JSONObject(metadata.toString()).put("files", files)
        DatabaseFileLifecycle.record(context, "cleanup", name, audit.put("state", "CLEANUP_PENDING"))
        if (!main.delete()) {
            DatabaseFileLifecycle.record(context, "cleanup", name, audit.put("state", "CLEANUP_FAILED")
                .put("reason", "UNLINK_FAILED"))
            return false
        }
        fault("stage-after-unlink")
        requireBackup(DatabaseFileLifecycle.groupAbsent(main))
        DatabaseFileLifecycle.record(context, "cleanup", name, audit.put("state", "DELETED").put("completedAt", System.currentTimeMillis()))
        if (discardCommitted) discardDuplicateInput()
        return true
    }

    /** Explicitly closing a committed preview may remove only its redundant extracted files. */
    private fun discardDuplicateInput() {
        val digest = metadata.getString("archiveSha256")
        requireBackup(digest.matches(Regex("[0-9a-f]{64}")))
        val owned = retainedArchiveDirectory(context)
        val retained = File(owned, "$digest.dfbackup")
        if (!ownsRetainedArchiveDirectory(context, owned) ||
            !DatabaseFileLifecycle.regular(retained) || BackupFormat.sha(retained) != digest) return
        if (folder.list()?.toSet() != setOf(input.name,record.name)) return
        checkedInput()
        for (entry in input.listFiles()!!.map{it.name}) requireBackup(File(input, entry).delete())
        requireBackup(input.delete() && record.delete() && folder.delete() && DatabaseFileLifecycle.absent(folder))
    }

    private fun reconcileRemoved(receipt: File): Boolean {
        val intent = try { DatabaseFileLifecycle.read(receipt) } catch (_: Exception) { return false }
        if (intent.optString("state") != "CLEANUP_PENDING") return false
        requireBackup(phase in setOf(StagePhase.READY, StagePhase.COMMITTED, StagePhase.CLEANUP_PENDING))
        for (key in listOf("type", "operationId", "source", "database", "archiveSha256", "closedDatabaseSha256")) {
            requireBackup(intent.getString(key) == metadata.getString(key))
        }
        val files = intent.getJSONArray("files")
        requireBackup(files.length() == 1 && files.getJSONObject(0).getString("name") == name &&
            files.getJSONObject(0).getString("sha256") == metadata.getString("closedDatabaseSha256"))
        checkedInput()
        requireBackup(DatabaseFileLifecycle.groupAbsent(context.getDatabasePath(name)))
        DatabaseFileLifecycle.record(context, "cleanup", name, intent.put("state", "DELETED")
            .put("resumed", true).put("completedAt", System.currentTimeMillis()))
        return true
    }

    companion object {
        private val ids = Regex("[0-9a-f]{32}")
        private val databaseNames = Regex("dfbackup-stage-([0-9a-f]{32})\\.db")
        fun retainedArchiveDirectory(context: Context) = File(context.filesDir, "data-backups/recovery-inputs")
        fun ownsRetainedArchiveDirectory(context: Context, directory: File): Boolean =
            directory.canonicalFile == File(context.filesDir.canonicalFile, "data-backups/recovery-inputs")
        private fun root(context: Context) = File(DatabaseFileLifecycle.root(context), "stages")

        fun create(context: Context, source: String?, token: String, archiveSha256: String): StageFileLifecycle {
            requireBackup(token.matches(ids))
            val folder = File(root(context), token)
            requireBackup(folder.mkdirs())
            val metadata = JSONObject().put("format", 1).put("type", "STAGING").put("operationId", token)
                .put("createdAt", System.currentTimeMillis()).put("source", source ?: JSONObject.NULL)
                .put("database", "dfbackup-stage-$token.db").put("archiveSha256", archiveSha256)
            return StageFileLifecycle(context, folder, metadata).also { it.transition(StagePhase.CREATED) }
        }

        private fun records(context: Context): List<JSONObject> =
            root(context).listFiles().orEmpty().filter { it.name.matches(ids) }.map {
                DatabaseFileLifecycle.read(File(it, "state.json"))
            }

        /** Null means the ownership records cannot be read. Keep all existing snapshots then. */
        fun protectedSnapshots(context: Context): Set<String>? = try {
            buildSet {
                for (record in records(context)) {
                    if (record.getString("state") == StagePhase.COMMITTING.name) {
                        record.optString("preRestoreSnapshot").takeIf { it.isNotEmpty() }?.let { add(it) }
                    }
                    record.optJSONArray("uncertainSnapshots")?.let { snapshots ->
                        for (index in 0 until snapshots.length()) add(snapshots.getString(index))
                    }
                }
            }
        } catch (_: Exception) { null }

        fun groupNames(context: Context): Set<String> {
            val names = context.databaseList().map { it.removeSuffix("-wal").removeSuffix("-shm").removeSuffix("-journal") }
            val known = root(context).listFiles().orEmpty().filter { it.name.matches(ids) }.map { "dfbackup-stage-${it.name}.db" }
            return (names + known).filter { it.matches(databaseNames) }.toSet()
        }

        fun directory(context: Context, name: String): File? =
            databaseNames.matchEntire(name)?.groupValues?.get(1)?.let { File(root(context), it) }

        fun scan(context: Context, activeName: String, allowRemoval: Boolean,
            only: Set<String>? = null, discardCommitted: Set<String> = emptySet(), fault: (String) -> Unit = {}) {
            for (name in (only ?: groupNames(context)).sorted()) {
                val token = databaseNames.matchEntire(name)?.groupValues?.get(1) ?: continue
                val lease = try { DatabaseLease.acquire(context, name) } catch (_: Exception) { continue }
                lease.use {
                    try { inspect(context, activeName, name, token, allowRemoval, name in discardCommitted, fault) } catch (_: Exception) { }
                }
            }
        }

        private fun inspect(context: Context, activeName: String, name: String, token: String, allowRemoval: Boolean, discardCommitted: Boolean, fault: (String) -> Unit) {
            val folder = File(root(context), token)
            val main = context.getDatabasePath(name)
            val group = DatabaseFileLifecycle.group(main)
            val metadata = try {
                requireBackup(folder.canonicalFile == File(folder.parentFile!!.canonicalFile, token))
                DatabaseFileLifecycle.read(File(folder, "state.json")).also {
                    requireBackup(it.getInt("format") == 1 && it.getString("type") == "STAGING" &&
                        it.getString("operationId") == token && it.getString("database") == name)
                }
            } catch (_: Exception) { null }
            val receipt = File(DatabaseFileLifecycle.root(context), "cleanup/$name.json")
            val prior = try { DatabaseFileLifecycle.read(receipt) } catch (_: Exception) { null }
            if (prior?.optString("state") == "DELETED") {
                if (DatabaseFileLifecycle.groupAbsent(main)) return
                DatabaseFileLifecycle.record(context, "cleanup", name, prior.put("state", "QUARANTINED")
                    .put("reason", "DELETED_STAGE_REAPPEARED"))
            }
            val stage = metadata?.let { StageFileLifecycle(context, folder, it) }
            val reason = when {
                stage == null -> "UNKNOWN_OWNER"
                metadata.optString("source") != activeName -> "DIFFERENT_OR_UNKNOWN_SOURCE"
                group.isEmpty() -> {
                    if (allowRemoval && try { stage.reconcileRemoved(receipt) } catch (_: Exception) { false }) return
                    "NO_DATABASE_CREATED_OR_REMOVAL_INTERRUPTED"
                }
                group != listOf(main) -> "RELATED_FILES_PRESENT"
                !allowRemoval -> "ACTIVE_DATABASE_OR_COMMIT_UNCONFIRMED"
                else -> try {
                    if (stage.cleanup(main, group, discardCommitted, fault)) return
                    "UNFINISHED_OR_PINNED"
                } catch (_: Exception) { "DUPLICATE_OR_REMOVAL_NOT_CONFIRMED" }
            }
            val entry = JSONObject().put("type", "STAGING").put("operationId", token).put("state", "QUARANTINED")
                .put("reason", reason).put("observedPhase", metadata?.optString("state") ?: "UNKNOWN")
                .put("files", DatabaseFileLifecycle.inventory(group))
            DatabaseFileLifecycle.record(context, "quarantine", name, entry)
        }
    }
}
