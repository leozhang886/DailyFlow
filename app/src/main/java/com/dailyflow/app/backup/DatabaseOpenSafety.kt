package com.dailyflow.app.backup

import android.content.Context
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.os.storage.StorageManager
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
    private val suffixes = listOf("", "-wal", "-shm", "-journal")
    private val liveBlocks=java.util.concurrent.ConcurrentHashMap<String,Boolean>()
    fun liveBlocked(identity:String):Boolean = liveBlocks[identity] == true
    private fun marker(context: Context,name: String) = AtomicFile(File(context.filesDir,"database-safety/blocked-${DatabaseLease.key(context,name)}.json"))
    fun blocked(context: Context,name: String): Boolean { val key=DatabaseLease.key(context,name);val file=marker(context,name).baseFile;val result=liveBlocks[key]==true || file.exists() || File(file.path+".bak").exists();liveBlocks[key]=result;return result }
    fun currentBlocked(context: Context): Boolean = try { blocked(context,ActiveDatabase.selectedName(context)) } catch (_: Exception) { true }
    private fun free(context: Context): Long {
        val immediate=context.filesDir.usableSpace
        return try { val storage=context.getSystemService(StorageManager::class.java);minOf(immediate,storage.getAllocatableBytes(storage.getUuidForPath(context.filesDir))) } catch (_: Exception) { immediate }
    }
    fun block(context: Context,name: String,folder: File?,code: String) {
        liveBlocks[DatabaseLease.key(context,name)]=true
        val record=JSONObject().put("format",1).put("state","FAILED_EVIDENCE_RETAINED").put("code",code)
        folder?.let { record.put("evidence",it.name) }
        try { ActiveDatabase.writeAtomic(marker(context,name),record.toString().toByteArray(Charsets.UTF_8)) } catch (_: Exception) { }
        (context.applicationContext as? DailyFlowApplication)?.reportDatabaseIssue(MESSAGE)
    }
    fun verify(context: Context,name: String,lease: DatabaseLease,available: () -> Long = { free(context) },fault: (String)->Unit = {}): File? {
        lease.requireHeld(context,name); requireBackup(!blocked(context,name),MESSAGE)
        val main=context.getDatabasePath(name)
        val originals=suffixes.map { File(main.path+it) }.filter { it.exists() }
        if(originals.isEmpty())return null
        requireBackup(originals.all { it.isFile },MESSAGE)
        val directory=File(context.filesDir,"data-rescue/preflight-${UUID.randomUUID().toString().replace("-","")}")
        requireBackup(directory.mkdirs(),MESSAGE)
        var image:File?=null
        val createdAt = System.currentTimeMillis()
        fun state(value:String,code:String="",counts:JSONObject?=null,reason:String?=null, proof:JSONObject?=null) {
            val json=(proof ?: JSONObject()).put("format",1).put("state",value).put("code",code)
                .put("operationId",directory.name.removePrefix("preflight-")).put("source",name).put("createdAt",createdAt)
            counts?.let{json.put("recordCounts",it)}
            reason?.let{json.put("reason",it)}
            ActiveDatabase.writeAtomic(AtomicFile(File(directory,"status.json")),json.toString().toByteArray(Charsets.UTF_8))
        }
        fun files()=suffixes.map { File(main.path+it) }.filter { it.exists() }.map{it.name}.toSet()
        var step="SEALING"
        try {
            ActiveDatabase.writeAtomic(marker(context,name),JSONObject().put("state","SEALING").put("evidence",directory.name).toString().toByteArray(Charsets.UTF_8));state(step)
            val names=originals.map{it.name}.toSet();val hashes=originals.associate{it.name to BackupFormat.sha(it)};val lengths=originals.associate{it.name to it.length()}
            val bytes=lengths.values.fold(0L){a,b->requireBackup(b>=0 && a<=Long.MAX_VALUE-b);a+b}
            requireBackup(bytes<Long.MAX_VALUE/3 && available()>=bytes*2+8L*1024*1024,"封存空间不足")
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
            liveBlocks[DatabaseLease.key(context,name)]=false
            return directory
        } catch(e:Exception) {
            try{state("FAILED_EVIDENCE_RETAINED",step,reason=(e as? BackupFailure)?.explanation ?: e.javaClass.simpleName)}catch(_:Exception){}
            block(context,name,directory,step);throw BackupFailure(MESSAGE)
        } finally {
            image?.let{copy->listOf("","-wal","-shm","-journal").forEach{File(copy.path+it).delete()}}
        }
    }
}
