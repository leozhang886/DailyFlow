package com.dailyflow.app.backup

import android.content.Context
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.util.AtomicFile
import com.dailyflow.app.DailyFlowApplication
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Immutable raw evidence is never opened by SQLite or automatically pruned. */
internal object DatabaseOpenSafety {
    const val MESSAGE = "数据库可能存在未恢复数据，原件已保留，自动恢复未完成。请保留应用数据并进行救援处理。"
    private val liveBlocks = java.util.concurrent.ConcurrentHashMap<String, String>()
    fun liveBlocked(identity: String): Boolean = liveBlocks.containsKey(identity)
    fun blockMessage(context: Context, name: String) = liveBlocks[DatabaseLease.key(context, name)] ?: MESSAGE
    private fun marker(context: Context,name: String) = AtomicFile(File(context.filesDir,"database-safety/blocked-${DatabaseLease.key(context,name)}.json"))
    fun blocked(context: Context, name: String): Boolean {
        val key = DatabaseLease.key(context, name)
        if (liveBlocked(key)) return true
        val file = marker(context, name).baseFile
        if (listOf("", ".bak", ".new").all { DatabaseFileLifecycle.absent(File(file.path + it)) }) return false
        val receipt = try { DatabaseFileLifecycle.read(file) } catch (_: Exception) { null }
        // Restore the permanent blocker in memory for background work after a cold start.
        // An in-progress or retryable preflight must never acquire that permanent latch.
        if (receipt?.optString("state") == "FAILED_EVIDENCE_RETAINED") liveBlocks.putIfAbsent(key, MESSAGE)
        return true
    }

    private fun retryRecord(context: Context, name: String): JSONObject? {
        if (liveBlocked(DatabaseLease.key(context, name))) return null
        return try {
            DatabaseFileLifecycle.read(marker(context, name).baseFile).takeIf {
                it.getInt("format") == 1 && it.getString("source") == name && when (it.getString("state")) {
                    "RETRYABLE_SPACE", "VERIFYING_COPY" -> it.getString("code") in setOf("SEALING", "SEALED_VERIFIED", "VALIDATING_COPY")
                    "RETRYABLE_CLOSE_SPACE" -> it.getString("code") == "NATIVE_CLOSE_SPACE"
                    else -> false
                }
            }
        } catch (_: Exception) { null }
    }

    fun permanentlyBlocked(context: Context, name: String) = blocked(context, name) && retryRecord(context, name) == null

    private fun reportSpace(context: Context) {
        (context.applicationContext as? DailyFlowApplication)?.reportDatabaseIssue(BackupDiskSpace.OPEN_MESSAGE)
    }
    fun currentBlocked(context: Context): Boolean = try {
        val name = ActiveDatabase.selectedName(context)
        blocked(context, name) || FirstDatabaseInitialization.retryPending(context, name)
    } catch (_: Exception) { true }
    fun free(context: Context): Long {
        val immediate = context.filesDir.usableSpace
        return try {
            val manager = context.getSystemService(android.os.storage.StorageManager::class.java)
            minOf(immediate, manager.getAllocatableBytes(manager.getUuidForPath(context.filesDir)))
        } catch (_: Exception) { immediate }
    }

    fun block(context: Context,name: String,folder: File?,code: String) {
        liveBlocks[DatabaseLease.key(context, name)] = MESSAGE
        val record=JSONObject().put("format",1).put("state","FAILED_EVIDENCE_RETAINED").put("code",code)
        folder?.let { record.put("evidence",it.name) }
        try { ActiveDatabase.writeAtomic(marker(context,name),record.toString().toByteArray(Charsets.UTF_8)) } catch (_: Exception) { }
        (context.applicationContext as? DailyFlowApplication)?.reportDatabaseIssue(MESSAGE)
    }
    fun deferAfterCloseSpace(context: Context, name: String, lease: DatabaseLease, seal: File?): Boolean {
        lease.requireHeld(context, name)
        if (blocked(context, name)) return false
        val main = context.getDatabasePath(name)
        val originals = DatabaseFileLifecycle.group(main)
        if (main !in originals || !originals.all(DatabaseFileLifecycle::regular)) return false
        val record = JSONObject().put("format", 1).put("state", "RETRYABLE_CLOSE_SPACE")
            .put("source", name).put("code", "NATIVE_CLOSE_SPACE")
            .put("originals", DatabaseFileLifecycle.inventory(originals))
        seal?.let { record.put("evidence", it.name) }
        DatabaseFileLifecycle.write(marker(context, name).baseFile, record)
        // The old helper must retain its lease and must not attempt another checkpoint.
        liveBlocks[DatabaseLease.key(context, name)] = BackupDiskSpace.CLOSE_MESSAGE
        (context.applicationContext as? DailyFlowApplication)?.reportDatabaseIssue(BackupDiskSpace.CLOSE_MESSAGE)
        return true
    }

    fun verify(context: Context,name: String,lease: DatabaseLease,available: () -> Long = { free(context) },fault: (String)->Unit = {}): File? {
        lease.requireHeld(context, name)
        val retry = retryRecord(context, name)
        requireBackup(!blocked(context, name) || retry != null && !liveBlocked(DatabaseLease.key(context, name)), MESSAGE)
        val main = context.getDatabasePath(name)
        val originals = DatabaseFileLifecycle.group(main)
        if (retry != null) {
            val exact = try {
                originals.isNotEmpty() && originals.all(DatabaseFileLifecycle::regular) &&
                    DatabaseFileLifecycle.inventory(originals).toString() == retry.getJSONArray("originals").toString()
            } catch (_: Exception) { false }
            if (!exact) {
                block(context, name, null, "SPACE_RETRY_ORIGINAL_CHANGED")
                throw BackupFailure(MESSAGE)
            }
        }
        if (originals.isEmpty()) return null
        requireBackup(originals.all(DatabaseFileLifecycle::regular), MESSAGE)
        val inventory = DatabaseFileLifecycle.inventory(originals)
        val directory=File(context.filesDir,"data-rescue/preflight-${UUID.randomUUID().toString().replace("-","")}")
        if (!directory.mkdirs()) {
            if (available() < BackupDiskSpace.preflightRequired(originals)) {
                reportSpace(context)
                throw StorageSpaceFailure()
            }
            throw BackupFailure(MESSAGE)
        }
        var image:File?=null
        val createdAt = System.currentTimeMillis()
        fun state(value:String,code:String="",counts:JSONObject?=null,reason:String?=null, proof:JSONObject?=null) {
            val json=(proof ?: JSONObject()).put("format",1).put("state",value).put("code",code)
                .put("operationId",directory.name.removePrefix("preflight-")).put("source",name).put("createdAt",createdAt)
            counts?.let{json.put("recordCounts",it)}
            reason?.let{json.put("reason",it)}
            ActiveDatabase.writeAtomic(AtomicFile(File(directory,"status.json")),json.toString().toByteArray(Charsets.UTF_8))
        }
        fun files() = DatabaseFileLifecycle.group(main).map { it.name }.toSet()
        var step = "SEALING"
        fun retryable(state: String) = JSONObject().put("format", 1).put("state", state).put("source", name)
            .put("code", step).put("evidence", directory.name).put("originals", inventory)
        try {
            // An interrupted proof can be restarted on the identical originals. This marker
            // is cleared only at the boundary before the first native open.
            DatabaseFileLifecycle.write(marker(context, name).baseFile, retryable("VERIFYING_COPY"))
            state(step)
            val entriesAtStart = (0 until inventory.length()).map { inventory.getJSONObject(it) }
            val names = entriesAtStart.map { it.getString("name") }.toSet()
            val hashes = entriesAtStart.associate { it.getString("name") to it.getString("sha256") }
            val lengths = entriesAtStart.associate { it.getString("name") to it.getLong("bytes") }
            BackupDiskSpace.requireAvailable(available(), BackupDiskSpace.preflightRequired(originals))
            val entries=JSONArray()
            for(source in originals) {
                fault("seal-copy");val target=File(directory,source.name)
                requireBackup(!target.exists());source.inputStream().use{input->FileOutputStream(target).use{output->input.copyTo(output,16*1024);output.fd.sync()}}
                fault("seal-verify")
                val copied=BackupFormat.sha(target)
                requireBackup(source.length()==lengths[source.name] && target.length()==lengths[source.name] && copied==hashes[source.name] && BackupFormat.sha(source)==copied,"封存校验失败")
                entries.put(JSONObject().put("name",source.name).put("originalBytes",lengths[source.name]).put("originalSha256",hashes[source.name]).put("sealedBytes",target.length()).put("sealedSha256",copied))
            }
            fun unchanged(){ requireBackup(files()==names && originals.all{it.isFile && it.length()==lengths[it.name] && BackupFormat.sha(it)==hashes[it.name]},"封存期间文件集合发生变化") }
            unchanged();val manifest=File(directory,"seal-manifest.json")
            ActiveDatabase.writeAtomic(AtomicFile(manifest),JSONObject().put("format",1).put("files",entries).toString().toByteArray(Charsets.UTF_8))
            FileOutputStream(File(directory,"seal.sha256")).use{it.write(BackupFormat.sha(manifest).toByteArray(Charsets.US_ASCII));it.fd.sync()}
            step="SEALED_VERIFIED";state(step);fault("after-seal")
            requireBackup(main.isFile,"主数据库缺失")
            requireBackup(!File(main.path+"-shm").isFile || File(main.path+"-wal").isFile,"SHM存在但WAL缺失")
            requireBackup(File(main.path+"-journal").length()==0L,"存在未确认的回滚日志")
            step="VALIDATING_COPY";state(step)
            image=File.createTempFile("dfguard-",".db",context.cacheDir).apply{requireBackup(delete())}
            val wal=File(directory,main.name+"-wal").takeIf{it.isFile}
            val result=WalEvidence.materialize(File(directory,main.name),wal,image!!,available)
            fault("before-copy-check")
            val proof = JSONObject().put("imageSha256", BackupFormat.sha(image!!))
                .put("manifestSha256", BackupFormat.sha(manifest))
            val opened=SQLiteDatabase.openDatabase(image!!.path,null,SQLiteDatabase.OPEN_READWRITE,DatabaseErrorHandler { })
            val counts=opened.use{database->
                database.rawQuery("PRAGMA integrity_check",null).use{requireBackup(it.moveToFirst() && it.getString(0)=="ok" && !it.moveToNext(),"副本完整性检查失败")}
                database.rawQuery("PRAGMA foreign_key_check",null).use{requireBackup(!it.moveToFirst(),"副本外键不一致")}
                requireBackup(database.version in 1..5,"数据库版本不支持")
                val identities=listOf("d7c3aa9526c623c0b0552c83c35cdcf6","9138a9aee00e3cb5091915e95f165d23","d53f3fc74a1b32bdb4d0cacf0c299ab1","3709c54bd97ba71b740ecc631cce7ff9","dfd0c6c3a1d63f61c9f1a6986793b0e1")
                database.rawQuery("SELECT identity_hash FROM room_master_table WHERE id=42",null).use{requireBackup(it.moveToFirst() && it.getString(0)==identities[database.version-1] && !it.moveToNext(),"Room结构身份不匹配")}
                val expected=BackupSchema.tables.filter{table->when(table.name){"recurrence_versions"->database.version>=4;"reminder_rules","reminder_overrides","reminder_deliveries","reminder_alarm"->database.version>=5;else->true}}.map{it.name}.toSet()
                val actual=mutableSetOf<String>();database.rawQuery("SELECT name FROM sqlite_master WHERE type='table'",null).use{c->while(c.moveToNext()){val t=c.getString(0);if(!t.startsWith("sqlite_") && t !in setOf("android_metadata","room_master_table","room_table_modification_log"))actual.add(t)}}
                requireBackup(actual==expected,"副本用户表不完整或存在未知表")
                val unsafe = database.version == 5 && database.rawQuery("SELECT state FROM reminder_alarm", null).use { cursor ->
                    var found = false
                    while (cursor.moveToNext()) if (cursor.getString(0) in DatabaseFileLifecycle.unsafeAlarmStates) found = true
                    found
                }
                proof.put("schema", database.version).put("hasUnsafeAlarm", unsafe)
                val rows=JSONObject()
                for(table in expected){var count=0L;database.rawQuery("SELECT * FROM `$table`",null).use{c->while(c.moveToNext()){for(i in 0 until c.columnCount)if(!c.isNull(i)){if(c.getType(i)==android.database.Cursor.FIELD_TYPE_STRING)c.getString(i) else c.getLong(i)};count++}};rows.put(table,count)}
                rows
            }
            fault("before-native-open");unchanged()
            state("VALIDATED_FOR_OPEN","WAL_FRAMES_${result.frames}",counts,proof=proof)
            marker(context,name).delete() // Only the provisional blocker. The immutable evidence is retained.
            val markerFile = marker(context, name).baseFile
            requireBackup(listOf("", ".bak", ".new").all { DatabaseFileLifecycle.absent(File(markerFile.path + it)) }, MESSAGE)
            liveBlocks.remove(DatabaseLease.key(context,name))
            return directory
        } catch(e:Exception) {
            try{state("FAILED_EVIDENCE_RETAINED",step,reason=(e as? BackupFailure)?.explanation ?: e.javaClass.simpleName)}catch(_:Exception){}
            // All operations above use read-only original streams. Only a typed capacity failure
            // with an unchanged original group may be retried, from a new full preflight.
            val unchanged = try {
                DatabaseFileLifecycle.inventory(DatabaseFileLifecycle.group(main)).toString() == inventory.toString()
            } catch (_: Exception) { false }
            if (BackupDiskSpace.isFull(e) && unchanged) {
                try {
                    DatabaseFileLifecycle.write(marker(context, name).baseFile, retryable("RETRYABLE_SPACE"))
                } catch (_: Exception) { /* A full disk may prevent updating the provisional record. */ }
                if (!blocked(context, name) || retryRecord(context, name) != null) {
                    reportSpace(context)
                    throw StorageSpaceFailure()
                }
            }
            block(context,name,directory,step);throw BackupFailure(MESSAGE)
        } finally {
            image?.let{copy->listOf("","-wal","-shm","-journal").forEach{File(copy.path+it).delete()}}
        }
    }
}
