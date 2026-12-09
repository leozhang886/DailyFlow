package com.dailyflow.app.backup

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.reminders.ReminderEngine
import com.dailyflow.app.reminders.snapshot
import com.dailyflow.app.reminders.ReminderSyncOutcome
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.*

interface BackupDocuments {
    fun read(uri: Uri): InputStream
    fun write(uri: Uri): OutputStream
}
class AndroidBackupDocuments(private val context: Context) : BackupDocuments {
    override fun read(uri: Uri) = context.contentResolver.openInputStream(uri) ?: throw BackupFailure("无法重新读取所选文件")
    override fun write(uri: Uri) = context.contentResolver.openOutputStream(uri, "wt") ?: throw BackupFailure("无法写入所选位置")
}
data class BackupProgress(val stage: String, val records: Long = 0, val cancellable: Boolean = true)
data class BackupReceipt(val bytes: Long, val createdAt: String, val records: Long, val sha256: String)
data class ImportPreview(val token: String, val manifest: BackupManifest, val bytes: Long, val sha256: String)
data class ImportResult(val added: Long, val existing: Long, val conflicts: Long, val skipped: Long, val failed: Long = 0,
    val conflictGroups: Long = 0, val explanations: List<String> = emptyList(), val safetyLedgerRetained: Long = 0, val synchronizationPending: Boolean = false, val syncOutcome:ReminderSyncOutcome?=null, val activationPending:Boolean=false)
data class BackupSynchronizationState(val outcome: ReminderSyncOutcome, val restorePending: Boolean = false, val recoveryRequired: Boolean = false, val activationPending:Boolean=false)
internal data class PreparedImport(val preview: ImportPreview, val archive: File, val unpacked: UnpackedBackup, val stage: DailyFlowDatabase, val files: StageFileLifecycle)

/** App-scoped operation mutex plus the existing reminder coordinator protect every commit. */
class BackupManager(private val context: Context, private val liveDatabase: () -> DailyFlowDatabase,
    private val engine: () -> ReminderEngine, private val synchronizer: () -> RestoreSynchronizer,
    private val documents: BackupDocuments = AndroidBackupDocuments(context), private val clock: Clock = Clock.systemDefaultZone(),
    private val availableBytes: () -> Long = { BackupDiskSpace.available(context) }, private val fault: (String) -> Unit = {}) {
    private val mutex = Mutex()
    val directory = File(context.filesDir, "data-backups").apply { mkdirs() }
    private val work = File(context.cacheDir, "backup-work/${id()}")
    private val closedStages = mutableMapOf<String, Boolean>()
    private var prepared: PreparedImport? = null
    private fun id() = UUID.randomUUID().toString().replace("-", "")
    private suspend fun <T> operation(block: suspend (DatabaseLease) -> T): T = withContext(Dispatchers.IO) { mutex.withLock {
        DatabaseFileLifecycle.acquire(context).use { lease ->
            var spaceFailure = false
            try {
                requireBackup(work.isDirectory || work.mkdirs())
                block(lease)
            } catch (e: BackupFailure) {
                spaceFailure = BackupDiskSpace.isFull(e)
                throw e
            }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                spaceFailure = BackupDiskSpace.isFull(e)
                if (spaceFailure) throw StorageSpaceFailure(BackupDiskSpace.BACKUP_MESSAGE)
                throw BackupFailure("文件或数据库操作失败；未验证的操作不会显示成功")
            }
            finally {
                cleanupWork()
                if (spaceFailure) closedStages.clear() else cleanupClosedStages()
            }
        }
    } }
    private fun cleanupClosedStages() {
        if (closedStages.isEmpty()) return
        try {
            val db = liveDatabase()
            val name = db.openHelper.databaseName
            if (name != null && db.isOpen) {
                DatabaseFileLifecycle.withHealthyDatabase(context, name, db.openHelper.readableDatabase) {
                    StageFileLifecycle.scan(context, name, allowRemoval = true, only = closedStages.keys,
                        discardCommitted = closedStages.filterValues { it }.keys, fault = fault)
                }
            }
        } catch (_: Exception) { }
        finally { closedStages.clear() }
    }
    private fun cleanupWork() {
        val kept = listOfNotNull(prepared?.archive?.absolutePath, prepared?.unpacked?.data?.parentFile?.absolutePath).toSet()
        work.listFiles()?.forEach { file ->
            if (file.absolutePath !in kept && file.parentFile?.canonicalFile == work.canonicalFile) {
                if (file.isFile && file.name.matches(Regex("(input|export|readback)-[0-9a-f]{32}\\.dfbackup|data-[0-9a-f]{32}\\.json"))) file.delete()
                else if (file.isDirectory && file.name.matches(Regex("(read|verify)-[0-9a-f]{32}"))) {
                    BackupFormat.extendedEntryNames.forEach { File(file, it).delete() }; file.delete()
                }
            }
        }
        work.delete()
    }
    private fun space(required: Long = BackupDiskSpace.RESERVE) {
        if (availableBytes() < required) throw StorageSpaceFailure(BackupDiskSpace.BACKUP_MESSAGE)
    }
    private fun verifyDocument(uri: Uri, expectedBytes: Long, expectedHash: String): Boolean {
        documents.read(uri).use { input ->
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(16 * 1024)
            var remaining = expectedBytes
            while (remaining > 0) {
                val length = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (length <= 0) return false
                digest.update(buffer, 0, length)
                remaining -= length
            }
            return input.read() == -1 && digest.digest().joinToString("") { "%02x".format(it) } == expectedHash
        }
    }

    private suspend fun staged(archive: File, check: () -> Unit, progress: (BackupProgress) -> Unit = {},
        keepArchive: Boolean = false): PreparedImport {
        val token = id()
        val source = try { ActiveDatabase.selectedName(context) } catch (_: BackupFailure) { null }
        val unpackFolder = File(work, "read-$token")
        val decoded = BackupFormat.unpack(archive, unpackFolder, check)
        space(decoded.data.length() * 2 + 8L * 1024 * 1024)
        val files = StageFileLifecycle.create(context, source, token, decoded.archiveSha256)
        requireBackup(unpackFolder.renameTo(files.input))
        val unpacked = decoded.copy(data = File(files.input, decoded.data.name), conflicts=decoded.conflicts?.let{File(files.input,it.name)})
        requireBackup(DatabaseFileLifecycle.group(context.getDatabasePath(files.name)).isEmpty())
        val db = DailyFlowDatabase.open(context, files.name)
        try {
            var rows = 0L
            db.withTransaction {
                fault("stage-created")
                files.bindInput(unpacked)
                BackupFormat.readRows(unpacked.data, unpacked.manifest, check) { table, row ->
                    table.insert(db.openHelper.writableDatabase, row)
                    if (++rows == 1L) fault("stage-first-row")
                    if (rows % 100L == 0L) progress(BackupProgress("正在验证记录与关联", rows))
                }
            }
            files.transition(StagePhase.VALIDATING)
            fault("stage-written")
            BackupSchema.checkDatabase(db.openHelper.readableDatabase)
            files.transition(StagePhase.READY)
            fault("stage-ready")
            val preview = ImportPreview(token, unpacked.manifest, archive.length(), unpacked.archiveSha256)
            val recoveryArchive = if (keepArchive) preserveArchive(archive, preview, check) else archive
            return PreparedImport(preview, recoveryArchive, unpacked, db, files)
        } catch (e: Exception) {
            db.close()
            try { files.attestClosed(discardRequested = false) } catch (_: Exception) { }
            throw e
        }
    }
    private fun closeStage(p: PreparedImport, discardCommitted: Boolean = false) {
        val discardDuplicate = discardCommitted && p.files.committed
        p.stage.close()
        val eligible = try { p.files.attestClosed(discardRequested = true) } catch (_: Exception) { false }
        fault("stage-before-cleanup")
        if (eligible) closedStages[p.files.name] = discardDuplicate
    }
    private fun clearPrepared(discardCommitted: Boolean = false) {
        val previous = prepared ?: return
        prepared = null
        closeStage(previous, discardCommitted)
    }
    internal suspend fun storageReport(): StorageReport = withContext(Dispatchers.IO) {
        StorageInventory.read(context, availableBytes())
    }

    internal suspend fun exportStorageReport(uri: Uri) = withContext(Dispatchers.IO) {
        val report = StorageInventory.read(context, availableBytes())
        requireBackup(!report.operationLocked, "正在处理其他数据操作，请稍后重新导出清单")
        val bytes = report.diagnostics().toString(2).toByteArray(Charsets.UTF_8)
        documents.write(uri).use { it.write(bytes) }
        val hash = bytes.inputStream().use(BackupFormat::digest)
        requireBackup(verifyDocument(uri, bytes.size.toLong(), hash), "诊断清单写入后未通过读回校验")
    }

    suspend fun discardPreview() = operation { clearPrepared(discardCommitted = true) }
    suspend fun liveCounts(): Map<String, Long> = operation { engine().exclusive { liveDatabase().withTransaction {
        val sql = liveDatabase().openHelper.readableDatabase; BackupSchema.checkDatabase(sql)
        BackupSchema.tables.associate { table -> table.name to sql.query("SELECT count(*) FROM `${table.name}`").use { it.moveToFirst(); it.getLong(0) } }
    } } }
    private fun synchronizationBlocked(db: DailyFlowDatabase): Boolean = ActiveDatabase.rescuePending(context) ||
        db.openHelper.databaseName?.let { DatabaseOpenSafety.blocked(context, it) } == true
    private fun blockedSynchronization() = BackupSynchronizationState(ReminderSyncOutcome(
        com.dailyflow.app.reminders.ReminderSyncStatus.FAILED, failed = 1,
        message = "数据库安全状态尚未确认，已停止系统同步。请保留应用数据，关闭并重新打开应用进入安全救援流程。"), recoveryRequired = true)
    suspend fun retrySynchronizationResult():ReminderSyncOutcome = operation {
        val current = synchronizationState()
        if (current.recoveryRequired) current.outcome
        else engine().retrySynchronizationReport(synchronizer()::pendingState)
    }
    /** Reads durable state only; entering the page never replays a restore or schedules work. */
    suspend fun synchronizationState(): BackupSynchronizationState = withContext(Dispatchers.IO) {
        try {
            if(DamageRescue.mergePending(context)) return@withContext BackupSynchronizationState(ReminderSyncOutcome(
                com.dailyflow.app.reminders.ReminderSyncStatus.QUEUED,pending=1,
                message="合并候选与恢复计划已保存，尚未切换数据库。请关闭并重新打开应用，完成原件封存与最终核验。"),recoveryRequired=true,activationPending=true)
            if (ActiveDatabase.rescuePending(context) || synchronizationBlocked(liveDatabase())) return@withContext blockedSynchronization()
            var restoring = false
            var invalidJournal = false
            val outcome = engine().retrySynchronizationReport({ alarm ->
                restoring = alarm?.state == "RESTORE_PENDING"
                if (restoring) invalidJournal = !synchronizer().journalVerified(requireNotNull(alarm))
                synchronizer().pendingState(alarm)
            }, performRetry = false)
            // A failed DAO read may have activated the safety block inside the helper.
            if (synchronizationBlocked(liveDatabase()) || (outcome.generation == null && outcome.failed > 0)) blockedSynchronization()
            else if (invalidJournal) BackupSynchronizationState(ReminderSyncOutcome(
                com.dailyflow.app.reminders.ReminderSyncStatus.FAILED, failed = 1,
                message = "恢复同步记录缺失或校验失败，当前数据已保留。请保留备份与恢复记录，选择已验证备份进入安全救援；不要重复替换当前数据库。"), restorePending = true, recoveryRequired = true)
            else BackupSynchronizationState(outcome, restorePending = restoring)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { blockedSynchronization() }
    }
    fun synchronizationUpdates():Flow<BackupSynchronizationState> = flow {
        val initial = synchronizationState(); emit(initial)
        if (!initial.recoveryRequired) emitAll(liveDatabase().reminderDao().observeAlarm().map { synchronizationState() })
    }.flowOn(Dispatchers.IO)
    suspend fun retrySynchronization(): Boolean = retrySynchronizationResult().completed
    suspend fun requestRescue(token: String, confirmedTwice: Boolean, replaceFailed: Boolean = false) {
        requireBackup(confirmedTwice,"救援恢复需要二次确认")
        requireBackup(!replaceFailed,"已有故障计划和原件必须保留；请重试已保存的计划，不能直接用另一备份替换")
        // New user policy requires a readable, identified current graph before merging a backup.
        // A corrupt/unknown source cannot be silently bypassed through the legacy rescue button.
        prepareMergedRestore(token,{})
    }
    private val recoveryInputs get() = StageFileLifecycle.retainedArchiveDirectory(context)

    fun retainedInputs(): List<File> = recoveryInputs.listFiles().orEmpty()
        .filter { it.name.matches(Regex("[0-9a-f]{64}\\.dfbackup")) &&
            runCatching { DatabaseFileLifecycle.regular(it) }.getOrDefault(false) }
        .sortedByDescending { it.lastModified() }

    private fun preserveArchive(archive: File, preview: ImportPreview, check: () -> Unit): File {
        requireBackup(StageFileLifecycle.ownsRetainedArchiveDirectory(context, recoveryInputs))
        requireBackup(recoveryInputs.isDirectory || recoveryInputs.mkdirs())
        val target = File(recoveryInputs, preview.sha256 + ".dfbackup")
        fun verified(file: File) = DatabaseFileLifecycle.regular(file) &&
            file.length() == preview.bytes && BackupFormat.sha(file) == preview.sha256
        if (!DatabaseFileLifecycle.present(target)) {
            space(preview.bytes + BackupDiskSpace.RESERVE)
            val temporary = File.createTempFile("retaining-", ".partial", recoveryInputs)
            try {
                archive.inputStream().use { BackupFormat.copyBounded(it, temporary, checkCancel = check) }
                requireBackup(verified(temporary), "内部恢复输入校验失败，原备份已保留")
                fault("preview-before-input-publish")
                java.nio.file.Files.move(temporary.toPath(), target.toPath())
            } finally {
                temporary.delete() // Only this disposable copy. Never unlink an existing recovery input.
            }
        }
        requireBackup(verified(target), "内部恢复输入无法验证，请保留原备份")
        return target
    }

    suspend fun preservedConflicts():List<PreservedConflict> = withContext(Dispatchers.IO) {
        val bundle=ConflictPreservation.active(context,liveDatabase().openHelper.databaseName) ?: return@withContext emptyList()
        val records=ConflictPreservation.validate(bundle)
        (0 until records.length()).map{i->val row=records.getJSONObject(i);PreservedConflict(row.getString("id"),row.getString("scope"),row.getString("reason"),row.getString("createdAt"),row.getJSONObject("current").getString("manifest").substringBefore('.'),row.getJSONObject("incoming").getString("manifest").substringBefore('.'))}
    }

    suspend fun preview(uri: Uri, progress: (BackupProgress) -> Unit = {}): ImportPreview = operation {
        clearPrepared()
        progress(BackupProgress("正在读取并校验备份")); val coroutine = currentCoroutineContext(); val check = { coroutine.ensureActive() }; space()
        val archive = File(work, "input-${id()}.dfbackup")
        documents.read(uri).use { BackupFormat.copyBounded(it, archive, checkCancel = check) }
        val next = staged(archive, check, progress, keepArchive = true); prepared = next
        progress(BackupProgress("校验完成，等待选择导入方式", next.preview.manifest.total)); next.preview
    }
    suspend fun previewInternal(file: File, progress: (BackupProgress) -> Unit = {}): ImportPreview = operation {
        clearPrepared()
        requireBackup(file in retainedInputs() || file in recentSnapshots())
        val retained = file.parentFile == recoveryInputs
        if (retained) requireBackup(BackupFormat.sha(file) == file.nameWithoutExtension, "内部恢复输入已变化")
        val coroutine = currentCoroutineContext(); progress(BackupProgress("正在校验恢复前快照")); val archive = File(work, "input-${id()}.dfbackup")
        file.inputStream().use { BackupFormat.copyBounded(it, archive, checkCancel = { coroutine.ensureActive() }) }
        val next = staged(archive, { coroutine.ensureActive() }, progress, keepArchive = true); prepared = next; next.preview
    }
    private suspend fun createSnapshot(db: DailyFlowDatabase, destination: File, check: () -> Unit, progress: (BackupProgress) -> Unit): BackupManifest {
        space(); val data = File(work, "data-${id()}.json"); fault("snapshot-start")
        val counts = BackupFormat.snapshot(db, data, check) { _, rows -> progress(BackupProgress("正在生成一致数据快照", rows)) }
        check(); val manifest = BackupFormat.pack(data, destination, counts, Instant.now(clock), conflicts=ConflictPreservation.active(context,db.openHelper.databaseName)); val validated = staged(destination, check)
        try { requireBackup(validated.preview.manifest == manifest) } finally { closeStage(validated) }
        data.delete(); return manifest
    }
    suspend fun export(uri: Uri, progress: (BackupProgress) -> Unit = {}): BackupReceipt = operation {
        val coroutine = currentCoroutineContext(); val check = { coroutine.ensureActive() }; progress(BackupProgress("正在准备备份"))
        val file = File(work, "export-${id()}.dfbackup")
        space(); val data = File(work, "data-${id()}.json")
        val counts = engine().exclusive {
            requireBackup(synchronizer().ready(), "上次恢复的系统同步未完成"); fault("snapshot-start")
            BackupFormat.snapshot(liveDatabase(), data, check) { _, rows -> progress(BackupProgress("正在生成一致数据快照", rows)) }
        }
        check(); val manifest = BackupFormat.pack(data, file, counts, Instant.now(clock), conflicts=ConflictPreservation.active(context,liveDatabase().openHelper.databaseName))
        val validation = staged(file, check); try { requireBackup(validation.preview.manifest == manifest) } finally { closeStage(validation) }
        progress(BackupProgress("正在写入所选位置", manifest.total)); fault("document-write")
        documents.write(uri).use { output -> file.inputStream().use { input -> val buffer = ByteArray(16 * 1024); while (true) { check(); val size = input.read(buffer); if (size < 0) break; output.write(buffer, 0, size) }; output.flush() } }
        progress(BackupProgress("正在重新读取并校验目标文件", manifest.total)); val readback = File(work, "readback-${id()}.dfbackup")
        documents.read(uri).use { BackupFormat.copyBounded(it, readback, checkCancel = check) }
        requireBackup(BackupFormat.sha(file) == BackupFormat.sha(readback), "目标文件读回校验失败，不能确认备份成功")
        val verified = BackupFormat.unpack(readback, File(work, "verify-${id()}"), check); requireBackup(verified.manifest == manifest)
        BackupReceipt(readback.length(), manifest.createdAt, manifest.total, verified.archiveSha256)
    }
    private fun current(token: String): PreparedImport {
        val p = prepared; requireBackup(p != null && p.preview.token == token, "预览已失效，请重新选择备份")
        requireBackup(BackupFormat.sha(p!!.archive) == p.preview.sha256 && BackupFormat.sha(p.unpacked.data) == p.preview.manifest.dataSha256, "预览后备份内容发生变化，请重新校验")
        requireBackup(p.files.checkedInput() == p.preview.manifest, "预览附件已变化，请保留原备份并重新校验")
        BackupSchema.checkDatabase(p.stage.openHelper.readableDatabase); return p
    }
    fun recentSnapshots(): List<File> = directory.listFiles()?.filter { it.isFile && it.name.matches(Regex("DailyFlow-pre-restore-[0-9]+-[0-9a-f]{32}\\.dfbackup")) }?.sortedByDescending { it.name } ?: emptyList()
    private suspend fun preRestoreSnapshot(db: DailyFlowDatabase, check: () -> Unit, progress: (BackupProgress) -> Unit): File {
        progress(BackupProgress("正在保存恢复前快照"))
        val previous = recentSnapshots().mapNotNull { it.name.removePrefix("DailyFlow-pre-restore-").substringBefore('-').toLongOrNull() }.maxOrNull() ?: 0L
        requireBackup(previous < Long.MAX_VALUE)
        val sequence = maxOf(clock.millis(), previous + 1)
        val target = File(directory, "DailyFlow-pre-restore-${sequence.toString().padStart(20, '0')}-${id()}.dfbackup"); requireBackup(!target.exists())
        val partial = File(directory, target.name + ".partial")
        try { createSnapshot(db, partial, check, progress); requireBackup(partial.renameTo(target), "恢复前快照无法提交，未替换当前数据") }
        catch (e: Exception) { partial.delete(); throw e }
        // Merge recovery keeps every verified preimage. No previous recovery evidence is pruned here.
        return target
    }
    suspend fun merge(token: String, progress: (BackupProgress) -> Unit = {}): ImportResult = prepareMergedRestore(token, progress)
    suspend fun restore(token: String, confirmedTwice: Boolean, progress: (BackupProgress) -> Unit = {}): ImportResult {
        requireBackup(confirmedTwice, "恢复需要二次确认")
        return prepareMergedRestore(token,progress)
    }
    /** A durable preparation, not a completed restore. The existing cold-start path owns switching. */
    private suspend fun prepareMergedRestore(token:String,progress:(BackupProgress)->Unit):ImportResult = operation { lease ->
        val p=current(token);val coroutine=currentCoroutineContext();val check={coroutine.ensureActive()}
        engine().exclusive {
            requireBackup(!ActiveDatabase.rescuePending(context) && synchronizer().ready(),"上次恢复尚未完成")
            val db=liveDatabase();val name=db.openHelper.databaseName
            requireBackup(name!=null && ActiveDatabase.validName(name) && ActiveDatabase.selectedName(context)==name,"无法确认当前数据库身份，恢复已停止")
            val sourcePath=context.getDatabasePath(name!!)
            requireBackup(db.openHelper.readableDatabase.path==sourcePath.path,"恢复必须使用已确认的持久数据库")
            val job=File(context.filesDir,"backup-merge/${id()}");requireBackup(job.mkdirs())
            var candidate:DailyFlowDatabase?=null
            var readyArchive:File?=null;var readyManifest:BackupManifest?=null;var sourceDataHash:String?=null
            try {
                val result=db.withTransaction {
                    val sql=db.openHelper.writableDatabase
                    BackupSchema.checkDatabase(sql)
                    requireBackup(!DatabaseOpenSafety.blocked(context,name),"数据库安全状态未确认")
                    space(DatabaseFileLifecycle.group(sourcePath).sumOf{it.length()}*3+BackupDiskSpace.RESERVE)
                    // Windows may deny byte reads of live SQLite files. A verified logical
                    // preimage protects preparation; cold-start rescue seals all original bytes
                    // and checks their materialized logical identity before any activation.
                    val snapshot=preRestoreSnapshot(db,check,progress)
                    val current=BackupFormat.unpack(snapshot,File(job,"current"),check)
                    val preserve=ConflictPreservation.Builder(File(job,"conflict-blobs"),listOfNotNull(current.conflicts,p.unpacked.conflicts),Instant.now(clock))
                    val left=preserve.source(current.data,File(current.data.parentFile,"manifest.json"))
                    val right=preserve.source(p.unpacked.data,File(p.unpacked.data.parentFile,"manifest.json"))
                    val nextName="dfbackup-merge-${id()}.db"
                    requireBackup(DatabaseFileLifecycle.groupAbsent(context.getDatabasePath(nextName)),"候选路径已存在，未覆盖已有工作文件")
                    val next=DailyFlowDatabase.open(context,nextName);candidate=next
                    progress(BackupProgress("正在独立副本中保留历史、合并记录和隔离冲突",cancellable=false))
                    val result=next.withTransaction {
                        val target=next.openHelper.writableDatabase
                        BackupFormat.readRows(current.data,current.manifest,check){table,row->table.insert(target,row)}
                        val merged=mergeRows(p.stage.openHelper.readableDatabase,target,check){scope,reason->preserve.conflict(scope,reason,left,right)}
                        // Isolation must not roll back evidence that a notification was already accepted.
                        // This is a non-scheduling tombstone, never a second active task graph.
                        val currentDeliveries=next.reminderDao().deliveries().associateBy{it.taskId to it.date}
                        for(delivery in p.stage.reminderDao().deliveries().filter{it.status!="FAILED"}) {
                            val current=currentDeliveries[delivery.taskId to delivery.date]
                            if(current==null || current.status=="FAILED")next.reminderDao().saveDelivery(delivery.copy(status="CANCELED"))
                        }
                        val ledger=BackupSchema.table("reminder_deliveries")
                        val retained=db.reminderDao().deliveries().count{row->row.status!="FAILED" && find(p.stage.openHelper.readableDatabase,ledger,listOf(row.taskId,row.date.toEpochDay(),row.deliveredAt,row.status))!=listOf(row.taskId,row.date.toEpochDay(),row.deliveredAt,row.status)}.toLong()
                        if(next.reminderDao().alarm()==null)resumableAlarm(p)?.let{next.reminderDao().saveAlarm(it)}
                        val revision=RevisionReservations.reserve(context,clock,maxOf(RevisionReservations.maximum(target),calendarMaximum(target)),maxOf(RevisionReservations.maximum(p.stage.openHelper.readableDatabase),calendarMaximum(p.stage.openHelper.readableDatabase)))
                        fault("update:tasks");target.execSQL("UPDATE tasks SET stateRevision=?",arrayOf(revision))
                        target.execSQL("UPDATE calendar_years SET revision=?,pendingSyncRevision=?",arrayOf(revision,revision))
                        target.execSQL("UPDATE personal_day_overrides SET revision=?,pendingSyncRevision=?", arrayOf(revision,revision))
                        CompletedHistory.requirePreserved(sql,target,check)
                        BackupSchema.checkDatabase(target);fault("before-commit");merged.copy(safetyLedgerRetained=retained)
                    }
                    fault("merge-candidate-committed")
                    next.close();candidate=null
                    // A real second Room open verifies the committed candidate, not just its return value.
                    val reopened=DailyFlowDatabase.open(context,nextName)
                    val mergedData=File(job,"merged.json")
                    val counts=try {BackupSchema.checkDatabase(reopened.openHelper.readableDatabase);BackupFormat.snapshot(reopened,mergedData,check)} finally{reopened.close()}
                    val bundle=preserve.finish(File(job,"conflicts.zip"))
                    val archive=File(job,"merged.dfbackup")
                    val manifest=BackupFormat.pack(mergedData,archive,counts,Instant.now(clock),conflicts=bundle)
                    val verified=BackupFormat.unpack(archive,File(job,"verified-merged"),check)
                    requireBackup(verified.manifest==manifest)
                    // Do not discard the original input or pre-restore snapshot. The queued archive is an
                    // additional validated union, and originals remain untouched until and after activation.
                    fault("merge-before-queue")
                    readyArchive=archive;readyManifest=manifest;sourceDataHash=current.manifest.dataSha256
                    DatabaseFileLifecycle.write(File(job,"prepared.json"),org.json.JSONObject().put("source",name).put("incomingSha256",p.preview.sha256).put("mergedSha256",BackupFormat.sha(archive)).put("snapshot",snapshot.name).put("activationPending",true))
                    result.copy(synchronizationPending=true,activationPending=true)
                }
                // Room must finish its read transaction before publishing the freeze marker;
                // Room also asks its helper about transaction state after native END.
                // The application coordinator and cross-instance operation lease are still held.
                val archive=requireNotNull(readyArchive);val manifest=requireNotNull(readyManifest)
                DamageRescue.queueWithLease(context,archive,ImportPreview(id(),manifest,archive.length(),BackupFormat.sha(archive)),false,lease,sourceDataSha256=sourceDataHash)
                result
            } catch(e:BackupFailure){throw e}
            catch(e:CancellationException){throw e}
            catch(e:Exception){
                if(BackupDiskSpace.isFull(e))throw StorageSpaceFailure(BackupDiskSpace.BACKUP_MESSAGE)
                throw BackupFailure("独立合并候选未能验证，原库与输入已保留").apply{initCause(e)}
            }
            finally {candidate?.close()}
        }
    }
    private fun finishStageCommit(p: PreparedImport) {
        fault("stage-after-live-commit")
        try { p.files.transition(StagePhase.COMMITTED) } catch (_: Exception) { /* Durable DB marker remains authoritative. */ }
        fault("stage-committed")
    }
    private suspend fun finishCommitted(result: ImportResult, progress: (BackupProgress) -> Unit): ImportResult {
        return try {
            progress(BackupProgress("数据已提交，正在同步提醒与小组件", cancellable = false)); fault("after-commit")
            val outcome=engine().retrySynchronizationReport(synchronizer()::pendingState)
            (context.applicationContext as? com.dailyflow.app.DailyFlowApplication)?.let { app ->
                try { com.dailyflow.app.calendar.CalendarSync.requestPending(app) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { /* Pending generations survive; startup retries enqueue. */ }
            }
            result.copy(synchronizationPending = !outcome.completed,syncOutcome=outcome)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { result.copy(synchronizationPending = true) }
    }
    private suspend fun resumableAlarm(p: PreparedImport): com.dailyflow.app.reminders.ReminderAlarmEntity? {
        val alarm = p.stage.reminderDao().alarm() ?: return null
        val late = clock.millis() - alarm.dueAt
        if (alarm.state !in setOf("PLANNED", "EXACT", "INEXACT", "ERROR", "NOTIFY_ERROR") || alarm.dueAt > clock.millis() || late !in 0..ReminderEngine.LATE_WINDOW) return null
        val zone = clock.zone
        val now = clock.instant()
        val snapshot = com.dailyflow.app.reminders.reminderSnapshot(
            p.stage, com.dailyflow.app.calendar.CalendarRepository(p.stage, clock), now, zone,
        )
        if (alarm.taskId != ReminderEngine.MAINTENANCE &&
            snapshot.plan(com.dailyflow.app.reminders.ReminderKey(alarm.taskId, alarm.date), zone,
                today = now.atZone(zone).toLocalDate())?.dueAt != alarm.dueAt) return null
        return alarm.copy(token = UUID.randomUUID().toString(), state = "PLANNED", detail = "", decisionStamp = null)
    }
    private fun calendarMaximum(db: SupportSQLiteDatabase): Long = BackupSchema.calendarMaximum(db)
    private fun find(db: SupportSQLiteDatabase, table: BackupTable, row: List<Any?>): List<Any?>? {
        val where = table.keys.joinToString(" AND ") { "`$it`=?" }; val args = table.keys.map { key -> row[table.columns.indexOfFirst { it.name == key }] }.toTypedArray()
        return db.query("SELECT ${table.columnSql} FROM `${table.name}` WHERE $where", args).use { if (it.moveToFirst()) table.read(it) else null }
    }
    private fun rowsFor(db: SupportSQLiteDatabase, table: BackupTable, id: String, row: (List<Any?>) -> Unit) {
        db.query("SELECT ${table.columnSql} FROM `${table.name}` WHERE taskId=? ORDER BY ${table.keys.joinToString(",") { "`$it`" }}", arrayOf(id)).use { c -> while (c.moveToNext()) row(table.read(c)) }
    }
    private fun mergeRows(source: SupportSQLiteDatabase, target: SupportSQLiteDatabase, check: () -> Unit, quarantine:(String,String)->Unit): ImportResult {
        var added = 0L; var existing = 0L; var conflictRows = 0L; var skipped = 0L; var groups = 0L; val notices = mutableListOf<String>(); val badCategories = mutableSetOf<String>()
        var reserved: Long? = null
        val categories = BackupSchema.table("categories")
        val tasks = BackupSchema.table("tasks")
        val taskTableNames = setOf("recurrence_rules", "recurrence_versions", "task_day_states", "task_exceptions",
            "reminder_rules", "reminder_overrides", "reminder_deliveries", "completed_occurrence_snapshots")
        val children = BackupSchema.tables.filter { it.name in taskTableNames }
        val badDatasets=mutableSetOf<String>()
        val datasets=BackupSchema.table("calendar_datasets")
        source.query(datasets.selectSql).use {c->while(c.moveToNext()) {
            val row=datasets.read(c);val id=row[0] as String
            val versionConflict=target.query("SELECT datasetId FROM calendar_datasets WHERE region=? AND year=? AND dataVersion=? AND datasetId!=?",arrayOf(row[1],row[2],row[3],id)).use{it.moveToFirst()}
            if(versionConflict) {badDatasets.add(id);quarantine("calendar_datasets:$id","同年度同版本包含不同内容");groups++;conflictRows++;skipped++}
        }}
        val calendarTables = listOf("calendar_datasets", "calendar_days", "calendar_years").map(BackupSchema::table)
        for(table in calendarTables)source.query(table.selectSql).use{c->while(c.moveToNext()){
            check();val row=table.read(c)
            val datasetId=row[table.columns.indexOfFirst{it.name==if(table.name=="calendar_years")"activeDatasetId" else "datasetId"}] as String
            if(datasetId in badDatasets) {skipped++;continue}
            val old=find(target,table,row)
            if(old==null){
                val inserted=if(table.name=="calendar_years") {
                    val revision=reserved?:RevisionReservations.reserve(context,clock,maxOf(RevisionReservations.maximum(target),calendarMaximum(target)),maxOf(RevisionReservations.maximum(source),calendarMaximum(source))).also{reserved=it}
                    row.mapIndexed{i,value->if(table.columns[i].name in setOf("revision","pendingSyncRevision"))revision else value}
                }else row
                table.insert(target,inserted);added++
            } else {
                val ignored=when(table.name){"calendar_datasets"->setOf("importedAt","archiveSha256","reviewStatus");"calendar_years"->setOf("revision","pendingSyncRevision");else->emptySet()}
                if(old.filterIndexed{i,_->table.columns[i].name !in ignored}!=row.filterIndexed{i,_->table.columns[i].name !in ignored}) {
                    quarantine("${table.name}:$datasetId","年度日历内容或活动版本冲突，当前版本继续活动");conflictRows++;skipped++;groups++
                } else existing++
            }
        }}
        for (table in listOf("personal_day_overrides", "history_adjustment_events").map(BackupSchema::table)) {
            source.query(table.selectSql).use { cursor ->
                while (cursor.moveToNext()) {
                    check()
                    val row = table.read(cursor)
                    val old = find(target, table, row)
                    val personal = table.name == "personal_day_overrides"
                    if (old == null) {
                        fault("insert:${table.name}")
                        table.insert(target, row)
                        added++
                    } else if (if (personal) old[2] == row[2] && old[3] == row[3] else old == row) {
                        existing++
                    } else {
                        val identity = if (personal) "${row[0]}:${row[1]}" else row[0] as String
                        quarantine("${table.name}:$identity", if (personal)
                            "同日期个人安排冲突，保留当前安排" else "同历史事件标识内容冲突，保留当前事件")
                        conflictRows++
                        skipped++
                        groups++
                    }
                }
            }
        }
        source.query(categories.selectSql).use { c -> while (c.moveToNext()) { check(); val row = categories.read(c); val old = find(target, categories, row)
            when { old == null -> { fault("insert:categories"); categories.insert(target, row); added++ }; old == row -> existing++; else -> { conflictRows++; skipped++; groups++; badCategories.add(row[0] as String); quarantine("categories:${row[0]}","同分类标识内容不同"); if (notices.size < 100) notices.add("分类标识冲突，相关任务不会覆盖当前分类") } }
        } }
        source.query(tasks.selectSql).use { c -> while (c.moveToNext()) {
            check(); val root = tasks.read(c); val id = root[0] as String; val old = find(target, tasks, root)
            val revisionIndex = tasks.columns.indexOfFirst { it.name == "stateRevision" }
            var bad = old != null && old.filterIndexed { i, _ -> i != revisionIndex } != root.filterIndexed { i, _ -> i != revisionIndex }
            if (root[4] in badCategories) bad = true
            var graphSize = 1L
            children.forEach { table -> rowsFor(source, table, id) { row ->
                check();graphSize++;val current=find(target,table,row)
                if(current!=null && current!=row)bad=true
                if(table.name=="completed_occurrence_snapshots" && row.last() in badDatasets)bad=true
                // Legacy databases may have no undo tombstone. For an existing task/date,
                // absent state still means currently incomplete; an old completion conflicts.
                if(old!=null && current==null && table.name=="task_day_states" && row[2]==1L)bad=true
                // An absent day-state can be an explicit undo: the immutable completed
                // snapshot still identifies that occurrence. It is not a backup-only task.
                if(old!=null && current==null && table.name in setOf("task_day_states","task_exceptions","completed_occurrence_snapshots")) {
                    val date=row[table.columns.indexOfFirst{it.name=="date"}]
                    val protected=target.query("SELECT 1 FROM completed_occurrence_snapshots WHERE taskId=? AND date=? UNION ALL SELECT 1 FROM task_day_states WHERE taskId=? AND date=? AND completed=1 LIMIT 1",arrayOf(id,date,id,date)).use{it.moveToFirst()}
                    if(protected)bad=true
                }
            } }
            if(old!=null) for(ruleName in listOf("recurrence_rules","recurrence_versions","reminder_rules")) {
                val rule=BackupSchema.table(ruleName);val a=mutableListOf<List<Any?>>();val b=mutableListOf<List<Any?>>()
                rowsFor(source,rule,id){a.add(it)};rowsFor(target,rule,id){b.add(it)};if(a!=b)bad=true
            }
            if (bad) { quarantine("tasks:$id","同任务标识的内容、完成历史或关联配置冲突，备份任务图已隔离"); conflictRows += graphSize; skipped += graphSize; groups++; if (notices.size < 100) notices.add("任务标识或关联数据冲突，备份任务及关联原文已隔离保存，当前版本继续活动") }
            else {
                val beforeAdded = added
                if (old == null) { fault("insert:tasks"); tasks.insert(target, root); added++ } else existing++
                children.forEach { table -> rowsFor(source, table, id) { row -> check(); if (find(target, table, row) == null) { fault("insert:${table.name}"); table.insert(target, row); added++ } else existing++ } }
                if (added > beforeAdded) {
                    val revision = reserved ?: RevisionReservations.reserve(context, clock, RevisionReservations.maximum(target), RevisionReservations.maximum(source)).also { reserved = it }
                    fault("update:tasks"); target.execSQL("UPDATE tasks SET stateRevision=? WHERE id=?", arrayOf(revision, id))
                }
            }
        } }
        // Delivery tombstones intentionally have no task FK. Keep their separate identity.
        val ledger = BackupSchema.table("reminder_deliveries")
        source.query("SELECT ${ledger.columnSql} FROM reminder_deliveries WHERE taskId NOT IN (SELECT id FROM tasks) ORDER BY taskId,date").use { c -> while (c.moveToNext()) {
            check(); val row = ledger.read(c); val old = find(target, ledger, row)
            when { old == null -> { fault("insert:reminder_deliveries"); ledger.insert(target, row); added++ }; old == row -> existing++; else -> { quarantine("reminder_deliveries:${row[0]}:${row[1]}","通知账本冲突，保留当前去重保护"); conflictRows++; skipped++; groups++; if (notices.size < 100) notices.add("提醒去重记录冲突，保留当前记录") } }
        } }
        source.query("SELECT count(*) FROM reminder_alarm").use { it.moveToFirst(); skipped += it.getLong(0) }
        BackupSchema.checkDatabase(target); return ImportResult(added, existing, conflictRows, skipped, conflictGroups = groups, explanations = notices)
    }
}
