package com.dailyflow.app.backup

import android.app.NotificationManager
import android.content.Context
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.util.AtomicFile
import android.util.JsonWriter
import androidx.room.withTransaction
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.data.SchemaContracts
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
        return try {
            val request = readRequest(context)
            val names = request.getJSONArray("sourceNames")
            (0 until names.length()).any { names.getString(it) == name } || request.optString("activationName") == name
        }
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
        val partial = File(directory, "incoming-$id.partial")
        requireBackup(DatabaseFileLifecycle.absent(incoming) && DatabaseFileLifecycle.absent(partial))
        archive.inputStream().use { BackupFormat.copyBounded(it, partial) }
        requireBackup(DatabaseFileLifecycle.regular(partial) && partial.length() == preview.bytes &&
            BackupFormat.sha(partial) == preview.sha256, "保存恢复输入时内容发生变化")
        java.nio.file.Files.move(partial.toPath(), incoming.toPath())
        requireBackup(DatabaseFileLifecycle.regular(incoming) && BackupFormat.sha(incoming) == preview.sha256,
            "已保存恢复输入校验失败")
        val request = JSONObject().put("format", 1).put("id", id).put("archive", incoming.name).put("sha256", preview.sha256)
            .put("sourceNames", JSONArray(names)).put("targetSchema", SchemaContracts.currentVersion)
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
            requireBackup(request.optInt("targetSchema", 6) == SchemaContracts.currentVersion,
                "旧版恢复计划需按原版本处理，原件、待发布库和恢复计划已保留")
            val archiveName = request.getString("archive"); requireBackup(archiveName == "incoming-$id.dfbackup")
            val archive = File(directory, archiveName); requireBackup(DatabaseFileLifecycle.regular(archive) && BackupFormat.sha(archive) == request.getString("sha256"), "救援备份已损坏，原库保持不变")
            val names = (0 until request.getJSONArray("sourceNames").length()).map { request.getJSONArray("sourceNames").getString(it) }; requireBackup(names.isNotEmpty() && names.all(ActiveDatabase::validName))
            requireBackup(names.distinct()==names)
            names.sorted().forEach{leases.add(DatabaseLease.acquire(context,it))}
            val merge = request.has("mergeSourceDataSha256")
            fun originalGroup() = names.flatMap { name -> DatabaseFileLifecycle.group(context.getDatabasePath(name)) }
            val originals = originalGroup()
            requireBackup(originals.isNotEmpty() && originals.all(DatabaseFileLifecycle::regular), "原件身份或文件类型未确认")
            val originalHashes = originals.associate { it.absolutePath to BackupFormat.sha(it) }
            fun requireUnchangedOriginals() {
                val current = originalGroup()
                requireBackup(current.map { it.absolutePath }.toSet() == originalHashes.keys &&
                    current.all { DatabaseFileLifecycle.regular(it) && BackupFormat.sha(it) == originalHashes[it.absolutePath] },
                    "原件或旁文件在检查后发生变化，未切换数据库")
            }
            val existingPublication = RestorePublication.read(request)
            val previousSelection = if (merge) {
                requireBackup(names.size == 1, "合并恢复原库身份未确认")
                val selected = ActiveDatabase.readSelection(context)
                val previous = existingPublication?.previous ?: selected
                requireBackup(previous.name == names.single() && when {
                    existingPublication == null -> selected == previous
                    existingPublication.verified -> selected == existingPublication.target
                    else -> selected == previous || selected == existingPublication.target
                }, "活动数据库身份或旧计划发布状态无法确认，原件和恢复计划已保留")
                if (selected == previous) ActiveDatabase.verifyRetained(context, previous)
                WalEvidence.checkedWal(context.getDatabasePath(names.single()))
                previous
            } else null
            val totalBytes = originals.sumOf { it.length() }; requireBackup(totalBytes >= 0 && totalBytes < Long.MAX_VALUE / 3 && freeBytes() >= totalBytes * 2 + 96L * 1024 * 1024, "空间不足，原件未被覆盖，救援已停止")
            val baseline = JSONArray(originals.sortedBy { it.name }.map { file ->
                JSONObject().put("name", file.name).put("bytes", file.length())
                    .put("sha256", originalHashes.getValue(file.absolutePath))
            })
            if (request.has("sealBaseline")) {
                requireBackup(request.getJSONArray("sealBaseline").toString() == baseline.toString(),
                    "源文件组与中断前封存记录不同，原件和待恢复计划已保留")
            }
            val stablePrefix = "sealed-$id"
            fun sealFolder(name: String): File {
                requireBackup(name == stablePrefix || name.matches(Regex("${stablePrefix}-[0-9a-f]{32}")),
                    "封存目录身份无效")
                val folder = File(directory, name)
                requireBackup(folder.canonicalFile == File(directory.canonicalFile, name), "封存目录路径无效")
                return folder
            }
            var sealed = sealFolder(request.optString("sealDirectory", stablePrefix))
            progress("正在封存数据库原件、WAL与SHM")
            if (!request.optBoolean("sealed", false)) {
                // Keep incomplete generations for diagnosis. All attempts share the same request ID and input.
                if (DatabaseFileLifecycle.present(sealed)) sealed = sealFolder("$stablePrefix-${uuid()}")
                requireBackup(DatabaseFileLifecycle.absent(sealed), "无法分配独立封存目录")
                request.put("sealDirectory", sealed.name).put("sealBaseline", baseline)
                ActiveDatabase.writeAtomic(requestFile(context), request.toString().toByteArray(Charsets.UTF_8))
                fault("before-seal-create")
                requireBackup(sealed.mkdirs(), "无法创建封存目录")
                for (source in originals) {
                    currentCoroutineContext().ensureActive()
                    fault("seal-copy")
                    val target = File(sealed, source.name)
                    val temporary = File(sealed, source.name + ".partial")
                    requireBackup(DatabaseFileLifecycle.absent(temporary) && DatabaseFileLifecycle.absent(target))
                    source.inputStream().use { input ->
                        FileOutputStream(temporary).use { output -> input.copyTo(output, 16 * 1024); output.fd.sync() }
                    }
                    fault("seal-temporary-synced")
                    requireBackup(BackupFormat.sha(temporary) == originalHashes.getValue(source.absolutePath) &&
                        temporary.length() == source.length(), "临时封存文件校验失败")
                    fault("seal-member-verified")
                    requireBackup(temporary.renameTo(target), "已验证封存文件无法发布")
                    fault("seal-member-published")
                }
                val pointer = File(context.filesDir, "active-data.json")
                if (pointer.isFile) copyFile(pointer, File(sealed, "active-data.json"))
                requireUnchangedOriginals()
                val sealManifest = File(sealed, "sealed-manifest.json")
                DatabaseFileLifecycle.write(sealManifest, JSONObject().put("format", 1).put("files", baseline))
                fault("before-sealed-marker")
                request.put("sealed", true).put("sealManifestSha256", BackupFormat.sha(sealManifest))
                ActiveDatabase.writeAtomic(requestFile(context), request.toString().toByteArray(Charsets.UTF_8))
                fault("after-sealed-marker")
            }
            val manifest = File(sealed, "sealed-manifest.json")
            val sealedMetadata = DatabaseFileLifecycle.read(manifest)
            requireBackup(sealedMetadata.getInt("format") == 1)
            if (request.has("sealManifestSha256")) {
                requireBackup(BackupFormat.sha(manifest) == request.getString("sealManifestSha256"),
                    "完整封存清单校验失败")
            }
            val seal = sealedMetadata.getJSONArray("files")
            requireBackup((0 until seal.length()).map { seal.getJSONObject(it).getString("name") }.toSet() ==
                originals.map { it.name }.toSet() && seal.length() == originals.size, "封存文件集合不完整，未继续恢复")
            for (i in 0 until seal.length()) {
                val entry = seal.getJSONObject(i)
                val name = entry.getString("name")
                val original = originals.single { it.name == name }
                val copy = File(sealed, name)
                requireBackup(DatabaseFileLifecycle.regular(copy) && copy.length() == entry.getLong("bytes") &&
                    BackupFormat.sha(copy) == entry.getString("sha256") &&
                    originalHashes[original.absolutePath] == entry.getString("sha256"), "原件或封存副本发生变化，已停止")
            }
            val work = File(directory, "work-${uuid()}").apply { requireBackup(mkdirs()) }
            for (i in 0 until seal.length()) { val name = seal.getJSONObject(i).getString("name"); copyFile(File(sealed, name), File(work, name)) }
            val provedImage = if (merge) {
                val sealedMain = File(sealed, names.single())
                val wal = WalEvidence.checkedWal(sealedMain)
                val imageName = "dfcheck-${uuid()}.db"
                val image = context.getDatabasePath(imageName)
                WalEvidence.materialize(sealedMain, wal, image, freeBytes)
                // Inspect only the independently materialized image. Never give SQLite the original SHM.
                SQLiteDatabase.openDatabase(image.path, null, SQLiteDatabase.OPEN_READONLY, DatabaseErrorHandler {}).use { database ->
                    requireBackup(database.version == SchemaContracts.currentVersion, "恢复原库版本与准备阶段不一致")
                    database.rawQuery("SELECT identity_hash FROM room_master_table WHERE id=42", null).use {
                        requireBackup(it.moveToFirst() && it.getString(0) == com.dailyflow.app.data.SchemaContracts.currentIdentity &&
                            !it.moveToNext(), "恢复原库Room身份不匹配")
                    }
                }
                val source = DailyFlowDatabase.open(context, imageName)
                val data = File(work, "verified-source.json")
                try {
                    BackupSchema.checkDatabase(source.openHelper.readableDatabase)
                    BackupFormat.snapshot(source, data)
                } finally { source.close() }
                requireBackup(BackupFormat.sha(data) == request.getString("mergeSourceDataSha256"),
                    "原库与准备快照不一致，未切换；原件、快照和备份均已保留")
                fault("merge-source-verified")
                File(work, "verified-source.db").also { copyFile(image, it) }
            } else null
            progress("仅在工作副本进行完整性检查、数据页整理与可读记录提取")
            val attempts = if (provedImage != null) listOf(inspectCopy(provedImage, work))
                else names.map { inspectCopy(File(work, it), work) }
            val attemptFile = File(work, "inspection.json"); attemptFile.writeText(JSONArray(attempts.map { it.summary }).toString(), Charsets.UTF_8)
            val readable = attempts.sumOf { it.summary.getLong("readableRecords") }
            val coroutine = currentCoroutineContext()
            val decoded = BackupFormat.unpack(archive, File(work, "verified-backup")) { coroutine.ensureActive() }
            requireBackup(decoded.manifest.counts.filterKeys { it !in setOf("reminder_alarm", "reminder_deliveries") }.values.sum() > 0, "空备份不能替代损坏原库")
            requireBackup(request.has("mergeSourceDataSha256"),"此旧恢复计划没有当前历史合并校验，不能直接用备份替换原库。封存原件、备份及副本检查资料已保留，请先核验当前数据。")
            progress("正在从已验证备份建立独立新库")
            val prior = requireNotNull(previousSelection)
            val attachmentSha = decoded.manifest.conflictBundleSha256
            ConflictPreservation.verifyAttachment(decoded.conflicts, attachmentSha)
            // Leave any unpublished legacy candidate in place. Build its replacement under a fresh name.
            val newName = existingPublication?.target?.name ?: ("dailyflow-restored-" + uuid() + ".db")
            requireBackup(ActiveDatabase.validName(newName) && newName != "dailyflow.db")
            if (existingPublication == null) {
                requireBackup(!context.getDatabasePath(newName).exists()); val restored = DailyFlowDatabase.open(context, newName)
                try {
                    restored.withTransaction {
                        var importedAlarm:ReminderAlarmEntity?=null
                        BackupFormat.readRows(decoded.data, decoded.manifest) { table, row -> fault("insert:${table.name}"); if (table.name != "reminder_alarm") table.insert(restored.openHelper.writableDatabase, row)
                            else importedAlarm=ReminderAlarmEntity(taskId=row[1] as String,date=LocalDate.ofEpochDay(row[2] as Long),dueAt=row[3] as Long,token=row[4] as String,state=row[5] as String,detail=row[6] as String)
                        }
                        val calendarRevision=BackupSchema.calendarMaximum(restored.openHelper.readableDatabase)
                        val revision = RevisionReservations.reserve(context, java.time.Clock.systemUTC(), maxOf(RevisionReservations.maximum(restored.openHelper.readableDatabase),calendarRevision))
                        restored.openHelper.writableDatabase.execSQL("UPDATE calendar_years SET revision=?,pendingSyncRevision=?",arrayOf(revision,revision))
                        restored.openHelper.writableDatabase.execSQL("UPDATE personal_day_overrides SET revision=?,pendingSyncRevision=?", arrayOf(revision,revision))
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
                requireBackup(BackupFormat.sha(decoded.data) == decoded.manifest.dataSha256,
                    "生成新库期间暂存数据发生变化")
                leases.add(DatabaseLease.acquire(context, newName))
                RestorePublication.prepare(context, request, prior, newName, attachmentSha, decoded.manifest.counts.getValue("tasks"))
                ActiveDatabase.writeAtomic(requestFile(context), request.toString().toByteArray(Charsets.UTF_8))
            } else {
                leases.add(DatabaseLease.acquire(context, newName))
            }
            val publication = requireNotNull(RestorePublication.read(request))
            requireBackup(publication.target.conflictSha256 == attachmentSha &&
                decoded.archiveSha256 == request.getString("sha256"), "发布记录与固定的恢复输入不一致")
            val expectedTasks = decoded.manifest.counts.getValue("tasks")
            fun verifyInputAndOriginals() {
                requireBackup(DatabaseFileLifecycle.regular(archive) && BackupFormat.sha(archive) == request.getString("sha256"),
                    "恢复输入在验证后变化，恢复计划已保留")
                WalEvidence.checkedWal(context.getDatabasePath(prior.name))
                requireUnchangedOriginals()
            }

            // Publishing the pointer and verifying the opened database are separate durable phases.
            // An interruption after publication leaves the pending plan in place for readback.
            val selected = ActiveDatabase.readSelection(context)
            if (selected == prior && !publication.verified) {
                requireUnchangedOriginals()
                progress("新库已验证，正在切换活动库；原件继续保留")
                fault("before-activation")
                ConflictPreservation.install(context, newName, decoded.conflicts, attachmentSha, fault)
                fault("ready-to-publish")
                fault("before-pointer-write")
                requireBackup(ActiveDatabase.readSelection(context) == prior, "原活动指针在切换前变化")
                ActiveDatabase.verifyRetained(context, prior)
                verifyInputAndOriginals()
                publication.verifyFiles(context)
                ActiveDatabase.writeSelection(context, publication.target)
                fault("after-activation")
            } else {
                requireBackup(selected == publication.target, "恢复发布状态无法确认")
            }
            try {
                // All three leases span pointer publication, the native readback and the durable commit.
                publication.verifyOpened(context, expectedTasks, fault)
                fault("after-active-verification")
                verifyInputAndOriginals()
                publication.verifyFiles(context)
            } catch (failure: Exception) {
                if (!publication.verified && !ActiveDatabase.retired(context, prior.name) &&
                    runCatching { ActiveDatabase.readSelection(context) == publication.target }.getOrDefault(false)) {
                    try {
                        requireUnchangedOriginals()
                        publication.rollbackUnverified(context)
                    } catch (rollbackFailure: Exception) {
                        failure.addSuppressed(rollbackFailure)
                        throw BackupFailure("新库未验证，无法确认原指针回退；恢复计划和原件已保留").apply { initCause(failure) }
                    }
                }
                throw failure
            }

            // A failed or interrupted write of this record can be resolved from disk on the next start.
            if (!publication.verified) {
                request.getJSONObject("publication").put("verified", true)
                ActiveDatabase.writeAtomic(requestFile(context), request.toString().toByteArray(Charsets.UTF_8))
                requireBackup(RestorePublication.read(readRequest(context))?.verified == true, "新活动库验证记录未能读回")
            }
            fault("before-retirement")
            verifyInputAndOriginals()
            publication.verifyFiles(context)
            requireBackup(ActiveDatabase.readSelection(context) == publication.target, "活动数据库身份已变化")
            ActiveDatabase.retire(context, prior.name, newName)
            val receipt = JSONObject().put("format", 1).put("activatedDatabase", newName).put("tasks", expectedTasks)
                .put("originalFiles", originals.size).put("readableRecords", readable).put("originalHashesUnchanged", true)
            ActiveDatabase.writeAtomic(AtomicFile(File(directory, "completed-$id.json")), receipt.toString().toByteArray(Charsets.UTF_8))
            fault("before-request-cleanup")
            verifyInputAndOriginals()
            publication.verifyFiles(context)
            requireBackup(ActiveDatabase.selectedName(context) == newName, "已验证的活动库未能读回，恢复计划已保留")
            requestFile(context).delete() // Only the operation marker; originals, seals and inputs remain.
            requireBackup(!ActiveDatabase.rescuePending(context), "恢复完成凭据已写入，待恢复标记尚未清理")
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
                for (table in BackupSchema.tablesFor(opened.version)) {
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
            try {
                val alarmTable = BackupSchema.tablesFor(opened.version).single { it.name == "reminder_alarm" }
                opened.rawQuery(alarmTable.selectSql, null).use { c ->
                    if (c.moveToFirst()) {
                        val row = alarmTable.read(c)
                        alarm = ReminderAlarmEntity(taskId = row[1] as String, date = LocalDate.ofEpochDay(row[2] as Long),
                            dueAt = row[3] as Long, token = row[4] as String, state = row[5] as String, detail = row[6] as String)
                    }
                }
            } catch (_: Exception) { }
            summary.put("partial", !healthy)
        } catch (_: Exception) { /* There may be no readable page. A valid external backup is still kept separate. */ }
        finally { db?.close() }
        summary.put("readableRecords", readable); return Inspection(summary, guards, alarm)
    }
}
