package com.dailyflow.app.backup

import android.app.NotificationManager
import android.content.Context
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.util.AtomicFile
import android.util.JsonWriter
import androidx.room.withTransaction
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.reminders.*
import com.dailyflow.app.widget.WidgetUpdates
import java.io.File
import java.io.FileOutputStream
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

data class RescueResult(val originalFilesPreserved: Int, val readableRecords: Long, val tasksRestored: Long, val activatedDatabase: String)

/** Cold-start only: original files are byte-copied, never passed to SQLite or deleted. */
object DamageRescue {
    private fun root(context: Context) = File(context.filesDir, "data-rescue").apply { mkdirs() }
    private fun requestFile(context: Context) = AtomicFile(File(root(context), "request.json"))
    private fun uuid() = UUID.randomUUID().toString().replace("-", "")
    private fun readRequest(context: Context): JSONObject {
        val file = requestFile(context); requireBackup(file.baseFile.length() <= 64 * 1024 && File(file.baseFile.path + ".bak").length() <= 64 * 1024)
        return JSONObject(file.openRead().use { it.readBytes() }.toString(Charsets.UTF_8)).also { requireBackup(it.getInt("format") == 1) }
    }
    internal fun blocksSource(context: Context, name: String): Boolean {
        if(!ActiveDatabase.rescuePending(context))return false
        return try { val names=readRequest(context).getJSONArray("sourceNames");(0 until names.length()).any{names.getString(it)==name} }
        catch(_:Exception){true}
    }
    internal fun mergePending(context:Context):Boolean = ActiveDatabase.rescuePending(context) &&
        runCatching{readRequest(context).has("mergeSourceDataSha256")}.getOrDefault(false)
    fun queue(context: Context, archive: File, preview: ImportPreview, replaceFailed: Boolean = false) {
        DatabaseFileLifecycle.acquire(context).use { queueWithLease(context, archive, preview, replaceFailed, it) }
    }
    internal fun queueWithLease(context: Context, archive: File, preview: ImportPreview, replaceFailed: Boolean, lease: DatabaseLease, sourceDataSha256:String?=null) {
        DatabaseFileLifecycle.requireHeld(context, lease)
        val directory = root(context)
        if (ActiveDatabase.rescuePending(context)) {
            requireBackup(replaceFailed, "已有救援计划，未覆盖原记录")
            val previous = readRequest(context); requireBackup(!previous.has("activationName"), "已有验证后的新库，请先完成切换")
            val saved = File(directory, "previous-request-${uuid()}.json")
            saved.writeBytes(previous.toString().toByteArray(Charsets.UTF_8)); FileOutputStream(saved, true).use { it.fd.sync() }
        }
        requireBackup(preview.manifest.counts.filterKeys { it !in setOf("reminder_alarm", "reminder_deliveries") }.values.sum() > 0, "所选备份不含用户数据，不能用空库替代损坏原件")
        requireBackup(BackupFormat.sha(archive) == preview.sha256)
        val names = try { listOf(ActiveDatabase.selectedName(context)) } catch (_: BackupFailure) {
            context.databaseList().map { it.removeSuffix("-wal").removeSuffix("-shm").removeSuffix("-journal") }.filter(ActiveDatabase::validName).distinct()
        }
        requireBackup(names.isNotEmpty() && names.all(ActiveDatabase::validName), "无法确认原数据库位置，已停止救援")
        requireBackup(names.any { name -> listOf("", "-wal", "-shm", "-journal").any { File(context.getDatabasePath(name).path + it).isFile } }, "没有可封存的数据库原件，未创建空库")
        val id = uuid(); val incoming = File(directory, "incoming-$id.dfbackup")
        archive.inputStream().use { BackupFormat.copyBounded(it, incoming) }; requireBackup(BackupFormat.sha(incoming) == preview.sha256)
        val request = JSONObject().put("format", 1).put("id", id).put("archive", incoming.name).put("sha256", preview.sha256).put("sourceNames", JSONArray(names))
        if(sourceDataSha256!=null){requireBackup(sourceDataSha256.matches(Regex("[0-9a-f]{64}")) && names.size==1);request.put("mergeSourceDataSha256",sourceDataSha256)}
        ActiveDatabase.writeAtomic(requestFile(context), request.toString().toByteArray(Charsets.UTF_8))
    }
    private fun copyFile(source: File, target: File) {
        requireBackup(source.isFile && !target.exists()); target.parentFile?.mkdirs()
        source.inputStream().use { input -> FileOutputStream(target).use { out -> input.copyTo(out, 16 * 1024); out.fd.sync() } }
        requireBackup(source.length() == target.length() && BackupFormat.sha(source) == BackupFormat.sha(target), "原件封存校验失败，已停止")
    }
    suspend fun perform(context: Context, coldStart: Boolean, progress: (String) -> Unit = {}, freeBytes: () -> Long = { BackupDiskSpace.available(context) }, clock:java.time.Clock=java.time.Clock.systemDefaultZone(), fault: (String) -> Unit = {}): RescueResult = withContext(Dispatchers.IO) {
        requireBackup(coldStart, "请完全关闭后重新打开应用；当前进程仍持有数据库，不进行原件操作")
        val leases=mutableListOf(DatabaseFileLifecycle.acquire(context))
        try {
            val directory = root(context); val request = readRequest(context); val id = request.getString("id"); requireBackup(id.matches(Regex("[0-9a-f]{32}")))
            val archiveName = request.getString("archive"); requireBackup(archiveName == "incoming-$id.dfbackup")
            val archive = File(directory, archiveName); requireBackup(archive.isFile && BackupFormat.sha(archive) == request.getString("sha256"), "救援备份已损坏，原库保持不变")
            val names = (0 until request.getJSONArray("sourceNames").length()).map { request.getJSONArray("sourceNames").getString(it) }; requireBackup(names.isNotEmpty() && names.all(ActiveDatabase::validName))
            requireBackup(names.distinct()==names)
            names.sorted().forEach{leases.add(DatabaseLease.acquire(context,it))}
            val originals = names.flatMap { name -> listOf("", "-wal", "-shm", "-journal").map { File(context.getDatabasePath(name).path + it) }.filter { it.isFile } }
            requireBackup(originals.isNotEmpty()); val originalHashes = originals.associate { it.absolutePath to BackupFormat.sha(it) }
            val totalBytes = originals.sumOf { it.length() }; requireBackup(totalBytes >= 0 && totalBytes < Long.MAX_VALUE / 3 && freeBytes() >= totalBytes * 2 + 96L * 1024 * 1024, "空间不足，原件未被覆盖，救援已停止")
            val sealed = File(directory, "sealed-$id")
            progress("正在封存数据库原件、WAL与SHM")
            if (!request.has("sealed")) {
                requireBackup(!sealed.exists() && sealed.mkdirs(), "已有未完成封存记录，请保留原件并重新选择备份")
                val entries = JSONArray()
                originals.forEach { source -> currentCoroutineContext().ensureActive(); fault("seal-copy"); val target = File(sealed, source.name); copyFile(source, target); entries.put(JSONObject().put("name", source.name).put("bytes", source.length()).put("sha256", originalHashes.getValue(source.absolutePath))) }
                val pointer = File(context.filesDir, "active-data.json"); if (pointer.isFile) copyFile(pointer, File(sealed, "active-data.json"))
                val sealManifest = File(sealed, "sealed-manifest.json"); sealManifest.writeText(JSONObject().put("format", 1).put("files", entries).toString(), Charsets.UTF_8); FileOutputStream(sealManifest, true).use { it.fd.sync() }
                request.put("sealed", true); ActiveDatabase.writeAtomic(requestFile(context), request.toString().toByteArray(Charsets.UTF_8))
            }
            val seal = JSONObject(File(sealed, "sealed-manifest.json").readText(Charsets.UTF_8)).getJSONArray("files")
            requireBackup((0 until seal.length()).map{seal.getJSONObject(it).getString("name")}.toSet()==originals.map{it.name}.toSet() && seal.length()==originals.size,"封存文件集合不完整，未继续恢复")
            for (i in 0 until seal.length()) { val entry = seal.getJSONObject(i); val name = entry.getString("name"); requireBackup(name in originals.map { it.name }); requireBackup(BackupFormat.sha(File(sealed, name)) == entry.getString("sha256") && originalHashes[originals.single { it.name == name }.absolutePath] == entry.getString("sha256"), "原件或封存副本发生变化，已停止") }
            val work = File(directory, "work-${uuid()}").apply { requireBackup(mkdirs()) }
            for (i in 0 until seal.length()) { val name = seal.getJSONObject(i).getString("name"); copyFile(File(sealed, name), File(work, name)) }
            if(request.has("mergeSourceDataSha256")) {
                requireBackup(names.size==1,"合并恢复原库身份未确认")
                val name=names.single()
                requireBackup(File(sealed,name+"-journal").let{!it.exists()||it.length()==0L},"回滚日志状态未确认，原件保留，合并恢复停止")
                val imageName="dfcheck-${uuid()}.db"
                val image=context.getDatabasePath(imageName)
                WalEvidence.materialize(File(sealed,name),File(sealed,name+"-wal").takeIf{it.length()>0},image,freeBytes)
                val source=DailyFlowDatabase.open(context,imageName)
                val data=File(work,"verified-source.json")
                try {BackupSchema.checkDatabase(source.openHelper.readableDatabase);BackupFormat.snapshot(source,data)} finally{source.close()}
                requireBackup(BackupFormat.sha(data)==request.getString("mergeSourceDataSha256"),"原库与准备快照不一致，未切换；原件、快照和备份均已保留")
                fault("merge-source-verified")
            }
            progress("仅在工作副本进行完整性检查、数据页整理与可读记录提取")
            val attempts = names.map { inspectCopy(File(work, it), work) }
            val attemptFile = File(work, "inspection.json"); attemptFile.writeText(JSONArray(attempts.map { it.summary }).toString(), Charsets.UTF_8)
            val readable = attempts.sumOf { it.summary.getLong("readableRecords") }
            val coroutine = currentCoroutineContext()
            val decoded = BackupFormat.unpack(archive, File(work, "verified-backup")) { coroutine.ensureActive() }
            requireBackup(decoded.manifest.counts.filterKeys { it !in setOf("reminder_alarm", "reminder_deliveries") }.values.sum() > 0, "空备份不能替代损坏原库")
            requireBackup(request.has("mergeSourceDataSha256"),"此旧恢复计划没有当前历史合并校验，不能直接用备份替换原库。封存原件、备份及副本检查资料已保留，请先核验当前数据。")
            progress("正在从已验证备份建立独立新库")
            val newName = if (request.has("activationName")) request.getString("activationName") else "dailyflow-restored-${uuid()}.db"
            requireBackup(ActiveDatabase.validName(newName) && newName != "dailyflow.db")
            if (!request.has("activationName")) {
                requireBackup(!context.getDatabasePath(newName).exists()); val restored = DailyFlowDatabase.open(context, newName)
                try {
                    restored.withTransaction {
                        var importedAlarm:ReminderAlarmEntity?=null
                        BackupFormat.readRows(decoded.data, decoded.manifest) { table, row -> fault("insert:${table.name}"); if (table.name != "reminder_alarm") table.insert(restored.openHelper.writableDatabase, row)
                            else importedAlarm=ReminderAlarmEntity(taskId=row[1] as String,date=LocalDate.ofEpochDay(row[2] as Long),dueAt=row[3] as Long,token=row[4] as String,state=row[5] as String,detail=row[6] as String)
                        }
                        val calendarRevision=restored.openHelper.readableDatabase.query("SELECT COALESCE(MAX(revision),0) FROM calendar_years").use{it.moveToFirst();it.getLong(0)}
                        val revision = RevisionReservations.reserve(context, java.time.Clock.systemUTC(), maxOf(RevisionReservations.maximum(restored.openHelper.readableDatabase),calendarRevision))
                        restored.openHelper.writableDatabase.execSQL("UPDATE calendar_years SET revision=?,pendingSyncRevision=?",arrayOf(revision,revision))
                        restored.openHelper.writableDatabase.execSQL("UPDATE tasks SET stateRevision=?", arrayOf(revision))
                        attempts.forEach { attempt -> attempt.guards?.let { guards ->
                            android.util.JsonReader(guards.bufferedReader(Charsets.UTF_8)).use { r -> r.beginArray(); while (r.hasNext()) { r.beginArray(); val task = r.nextString(); val date = r.nextLong(); val time = r.nextLong(); val status = r.nextString(); requireBackup(!r.hasNext()); r.endArray(); requireBackup(status in setOf("CLAIMED", "DELIVERED", "CANCELED")); restored.openHelper.writableDatabase.execSQL("INSERT OR REPLACE INTO reminder_deliveries(taskId,date,deliveredAt,status) VALUES(?,?,?,?)", arrayOf(task, date, time, status)) }; r.endArray() }
                        } }
                        val notifier = AndroidReminderNotifier(context); val scheduler = AndroidReminderScheduler(context)
                        val sync = RestoreSynchronizer(restored, File(context.filesDir, "backup-sync"), scheduler, notifier, { WidgetUpdates.request(context) },clock)
                        val active = context.getSystemService(NotificationManager::class.java).activeNotifications.mapNotNull { item ->
                            val tag = item.tag ?: return@mapNotNull null
                            if (!tag.startsWith("dailyflow-reminder:")) return@mapNotNull null
                            val value = tag.removePrefix("dailyflow-reminder:"); try { ReminderKey(value.substringBeforeLast(':'), LocalDate.parse(value.substringAfterLast(':'))) } catch (_: Exception) { null }
                        }
                        val resume=if(request.has("mergeSourceDataSha256"))importedAlarm?.takeIf{alarm ->
                            val late=clock.millis()-alarm.dueAt
                            alarm.state in setOf("PLANNED","EXACT","INEXACT","ERROR","NOTIFY_ERROR") && alarm.dueAt<=clock.millis() && late in 0..ReminderEngine.LATE_WINDOW &&
                                (alarm.taskId==ReminderEngine.MAINTENANCE || restored.reminderDao().snapshot().plan(ReminderKey(alarm.taskId,alarm.date),clock.zone)?.dueAt==alarm.dueAt)
                        }?.copy(token=UUID.randomUUID().toString(),state="PLANNED",detail="") else null
                        val marker = sync.create(true, attempts.firstNotNullOfOrNull { it.alarm }, active,resume); restored.reminderDao().saveAlarm(marker)
                        BackupSchema.checkDatabase(restored.openHelper.writableDatabase); fault("before-new-commit")
                    }
                    BackupSchema.checkDatabase(restored.openHelper.readableDatabase)
                    restored.openHelper.readableDatabase.query("SELECT count(*) FROM tasks").use { requireBackup(it.moveToFirst() && it.getLong(0) == decoded.manifest.counts.getValue("tasks")) }
                } finally { restored.close() }
                val reopened=DailyFlowDatabase.open(context,newName)
                try {
                    BackupSchema.checkDatabase(reopened.openHelper.readableDatabase)
                    reopened.openHelper.readableDatabase.query("SELECT count(*) FROM tasks").use{requireBackup(it.moveToFirst() && it.getLong(0)==decoded.manifest.counts.getValue("tasks"))}
                } finally{reopened.close()}
                val actual = context.getDatabasePath(newName); FileOutputStream(actual, true).use { it.fd.sync() }
                request.put("activationName", newName).put("activationSha256", BackupFormat.sha(actual)); ActiveDatabase.writeAtomic(requestFile(context), request.toString().toByteArray(Charsets.UTF_8))
            } else requireBackup(BackupFormat.sha(context.getDatabasePath(newName)) == request.getString("activationSha256"), "已生成的新库发生变化，已停止切换")
            originalHashes.forEach { (path, hash) -> requireBackup(File(path).isFile && BackupFormat.sha(File(path)) == hash, "原件发生变化，已停止切换") }
            progress("新库已验证，正在切换活动库；原件继续保留")
            fault("before-activation")
            val currentFiles=names.flatMap{name->listOf("","-wal","-shm","-journal").map{File(context.getDatabasePath(name).path+it)}.filter{it.isFile}}.map{it.absolutePath}.toSet()
            requireBackup(currentFiles==originalHashes.keys,"原件文件集合发生变化，未切换数据库")
            originalHashes.forEach { (path, hash) -> requireBackup(File(path).isFile && BackupFormat.sha(File(path)) == hash, "原件发生变化，已停止切换") }
            val conflictSha=ConflictPreservation.install(context,newName,decoded.conflicts)
            ActiveDatabase.activate(context, newName,conflictSha)
            if(request.has("mergeSourceDataSha256"))names.forEach{ActiveDatabase.retire(context,it,newName)}
            fault("after-activation")
            val receipt = JSONObject().put("format", 1).put("activatedDatabase", newName).put("tasks", decoded.manifest.counts.getValue("tasks")).put("originalFiles", originals.size).put("readableRecords", readable).put("originalHashesUnchanged", true)
            ActiveDatabase.writeAtomic(AtomicFile(File(directory, "completed-$id.json")), receipt.toString().toByteArray(Charsets.UTF_8))
            requestFile(context).delete() // Only the operation marker; all originals, seals, inputs and work copies remain.
            RescueResult(originals.size, readable, decoded.manifest.counts.getValue("tasks"), newName)
        } catch (e: BackupFailure) { throw e } catch (e: CancellationException) { throw e } catch (e: Exception) {
            if (BackupDiskSpace.isFull(e)) throw StorageSpaceFailure("空间不足，救援未完成。原件和恢复计划已保留，释放空间后可以重试。")
            throw BackupFailure("救援未能验证完成，原件与封存资料已保留；未以空库替代").apply{initCause(e)}
        }
        finally { leases.asReversed().forEach{it.close()} }
    }
    private data class Inspection(val summary: JSONObject, val guards: File?, val alarm: ReminderAlarmEntity?)
    private fun inspectCopy(database: File, directory: File): Inspection {
        val summary = JSONObject().put("sourceCopy", database.name).put("integrityOk", false).put("reindexAttempted", false).put("pageRewriteAttempted", false).put("pageRewriteSucceeded", false).put("readableRecords", 0L).put("partial", true)
        var db: SQLiteDatabase? = null; var readable = 0L; var alarm: ReminderAlarmEntity? = null; var guards: File? = null
        try {
            requireBackup(database.isFile && database.canonicalFile.parentFile == directory.canonicalFile)
            val opened = SQLiteDatabase.openDatabase(database.absolutePath, null, SQLiteDatabase.OPEN_READWRITE, DatabaseErrorHandler { /* Working copy only; preserve it for further inspection too. */ })
            db = opened
            fun integrity(): Boolean = try { opened.rawQuery("PRAGMA integrity_check", null).use { it.moveToFirst() && it.getString(0) == "ok" && !it.moveToNext() } } catch (_: Exception) { false }
            var healthy = integrity()
            if (!healthy) {
                summary.put("reindexAttempted", true); try { opened.execSQL("REINDEX") } catch (_: Exception) { }
                summary.put("pageRewriteAttempted", true)
                try { opened.execSQL("VACUUM INTO ?", arrayOf(File(directory, "pages-${uuid()}.db").absolutePath)); summary.put("pageRewriteSucceeded", true) } catch (_: Exception) { }
                healthy = integrity()
            }
            summary.put("integrityOk", healthy)
            val salvage = File(directory, "readable-${uuid()}.json")
            salvage.outputStream().buffered().writer(Charsets.UTF_8).use { stream -> JsonWriter(stream).use { w ->
                w.beginObject().name("partialExtractionOnly").value(true).name("tables").beginArray()
                for (table in BackupSchema.tablesFor(if(opened.version>=6)6 else 5)) {
                    w.beginObject().name("name").value(table.name).name("rows").beginArray()
                    try { opened.rawQuery(table.selectSql, null).use { c -> while (readable < BackupFormat.MAX_ROWS && c.moveToNext()) {
                        val row = table.read(c); w.beginArray(); row.forEach { value -> when (value) { null -> w.nullValue(); is Long -> w.value(value); is String -> w.value(value); else -> throw BackupFailure("副本数据类型不受支持") } }; w.endArray(); readable++
                    } } } catch (_: Exception) { }
                    w.endArray().endObject()
                }; w.endArray().endObject()
            } }
            val guardFile = File(directory, "delivery-guards-${uuid()}.json")
            guardFile.outputStream().buffered().writer(Charsets.UTF_8).use { stream -> JsonWriter(stream).use { w ->
                w.beginArray()
                try { opened.rawQuery("SELECT taskId,date,deliveredAt,status FROM reminder_deliveries WHERE status!='FAILED' ORDER BY taskId,date", null).use { c -> var n=0L;while(n++<BackupFormat.MAX_ROWS&&c.moveToNext()){val row=BackupSchema.table("reminder_deliveries").read(c);w.beginArray().value(row[0] as String).value(row[1] as Long).value(row[2] as Long).value(row[3] as String).endArray()} } } catch (_: Exception) { }
                w.endArray()
            } }; guards = guardFile
            try { opened.rawQuery(BackupSchema.table("reminder_alarm").selectSql, null).use { c -> if(c.moveToFirst()){val row=BackupSchema.table("reminder_alarm").read(c);alarm=ReminderAlarmEntity(taskId=row[1] as String,date=LocalDate.ofEpochDay(row[2] as Long),dueAt=row[3] as Long,token=row[4] as String,state=row[5] as String,detail=row[6] as String)} } } catch (_: Exception) { }
            summary.put("partial", !healthy)
        } catch (_: Exception) { /* There may be no readable page. A valid external backup is still kept separate. */ }
        finally { db?.close() }
        summary.put("readableRecords", readable); return Inspection(summary, guards, alarm)
    }
}
