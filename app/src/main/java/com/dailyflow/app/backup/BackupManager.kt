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
    val conflictGroups: Long = 0, val explanations: List<String> = emptyList(), val safetyLedgerRetained: Long = 0, val synchronizationPending: Boolean = false, val syncOutcome:ReminderSyncOutcome?=null)
data class BackupSynchronizationState(val outcome: ReminderSyncOutcome, val restorePending: Boolean = false, val recoveryRequired: Boolean = false)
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
                    BackupFormat.entryNames.forEach { File(file, it).delete() }; file.delete()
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
        val unpacked = decoded.copy(data = File(files.input, decoded.data.name))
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
    suspend fun requestRescue(token: String, confirmedTwice: Boolean, replaceFailed: Boolean = false) = operation { lease ->
        requireBackup(confirmedTwice, "救援恢复需要二次确认"); val p = current(token)
        val coordinator = try { engine() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        if (coordinator != null && !ActiveDatabase.rescuePending(context) && !DatabaseOpenSafety.currentBlocked(context)) coordinator.exclusive { DamageRescue.queueWithLease(context, p.archive, p.preview, replaceFailed, lease) }
        else DamageRescue.queueWithLease(context, p.archive, p.preview, replaceFailed, lease)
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
        check(); val manifest = BackupFormat.pack(data, destination, counts, Instant.now(clock)); val validated = staged(destination, check)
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
        check(); val manifest = BackupFormat.pack(data, file, counts, Instant.now(clock))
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
        // Old snapshots are untouched until the newly written file has been fully validated.
        val protected = StageFileLifecycle.protectedSnapshots(context)
        if (protected != null) recentSnapshots().drop(3).filterNot { it.name in protected }.forEach { it.delete() }
        return target
    }
    suspend fun merge(token: String, progress: (BackupProgress) -> Unit = {}): ImportResult = operation {
        val p = current(token); val coroutine = currentCoroutineContext(); val check = { coroutine.ensureActive() }; var result: ImportResult
        result = engine().exclusive {
            requireBackup(synchronizer().ready(), "上次恢复同步尚未完成"); val db = liveDatabase(); val marker = synchronizer().create(false)
            progress(BackupProgress("正在合并数据", cancellable = false))
            p.files.transition(StagePhase.COMMITTING, marker.token)
            db.withTransaction {
                val merged = mergeRows(p.stage.openHelper.readableDatabase, db.openHelper.writableDatabase, check)
                db.reminderDao().saveAlarm(marker); fault("before-commit"); merged
            }
        }
        finishStageCommit(p)
        finishCommitted(result, progress)
    }
    suspend fun restore(token: String, confirmedTwice: Boolean, progress: (BackupProgress) -> Unit = {}): ImportResult = operation {
        requireBackup(confirmedTwice, "完整恢复需要二次确认"); val p = current(token); val coroutine = currentCoroutineContext(); val check = { coroutine.ensureActive() }
        val result = engine().exclusive {
            requireBackup(synchronizer().ready(), "上次恢复同步尚未完成"); val db = liveDatabase(); CompletedHistory.requirePreserved(db.openHelper.readableDatabase,p.stage.openHelper.readableDatabase,check)
            val snapshot = preRestoreSnapshot(db, check, progress); check()
            val marker = synchronizer().create(true, resumeAlarm = resumableAlarm(p)); progress(BackupProgress("正在事务中完整恢复", cancellable = false))
            p.files.transition(StagePhase.COMMITTING, marker.token, snapshot)
            db.withTransaction {
                CompletedHistory.requirePreserved(db.openHelper.readableDatabase,p.stage.openHelper.readableDatabase,check)
                // A backup may predate an already accepted notification. Preserve that
                // monotonic safety information instead of rolling it back into a replay.
                val existing = db.reminderDao().deliveries().filter { it.status != "FAILED" }
                val revision = RevisionReservations.reserve(context, clock, maxOf(RevisionReservations.maximum(db.openHelper.readableDatabase),calendarMaximum(db.openHelper.readableDatabase)), maxOf(RevisionReservations.maximum(p.stage.openHelper.readableDatabase),calendarMaximum(p.stage.openHelper.readableDatabase)))
                for (table in BackupSchema.tables.asReversed()) { check(); fault("delete:${table.name}"); db.openHelper.writableDatabase.execSQL("DELETE FROM `${table.name}`") }
                var added = 0L
                for (table in BackupSchema.tables.filter { it.name != "reminder_alarm" }) p.stage.openHelper.readableDatabase.query(table.selectSql).use { c -> while (c.moveToNext()) { check(); fault("insert:${table.name}"); table.insert(db.openHelper.writableDatabase, table.read(c)); added++ } }
                var retained = 0L
                val imported = db.reminderDao().deliveries().associateBy { it.taskId to it.date }
                existing.forEach { row -> if (imported[row.taskId to row.date] != row) { db.reminderDao().saveDelivery(row); retained++ } }
                fault("update:tasks"); db.openHelper.writableDatabase.execSQL("UPDATE tasks SET stateRevision=?", arrayOf(revision))
                db.openHelper.writableDatabase.execSQL("UPDATE calendar_years SET revision=?,pendingSyncRevision=?",arrayOf(revision,revision))
                db.reminderDao().saveAlarm(marker); BackupSchema.checkDatabase(db.openHelper.writableDatabase); fault("before-commit")
                ImportResult(added, 0, 0, p.preview.manifest.counts.getValue("reminder_alarm"), safetyLedgerRetained = retained)
            }
        }
        finishStageCommit(p)
        finishCommitted(result, progress)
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
            if(context.applicationContext is com.dailyflow.app.DailyFlowApplication && liveDatabase().calendarDao().pendingYears().isNotEmpty()) {
                try{com.dailyflow.app.calendar.CalendarSync.request(context)}catch(_:Exception){/* Pending generation survives; onResume retries enqueue. */}
            }
            result.copy(synchronizationPending = !outcome.completed,syncOutcome=outcome)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { result.copy(synchronizationPending = true) }
    }
    private suspend fun resumableAlarm(p: PreparedImport): com.dailyflow.app.reminders.ReminderAlarmEntity? {
        val alarm = p.stage.reminderDao().alarm() ?: return null
        val late = clock.millis() - alarm.dueAt
        if (alarm.state !in setOf("PLANNED", "EXACT", "INEXACT", "ERROR", "NOTIFY_ERROR") || alarm.dueAt > clock.millis() || late !in 0..ReminderEngine.LATE_WINDOW) return null
        val snapshot = p.stage.reminderDao().snapshot()
        if (alarm.taskId != ReminderEngine.MAINTENANCE && snapshot.plan(com.dailyflow.app.reminders.ReminderKey(alarm.taskId, alarm.date), clock.zone)?.dueAt != alarm.dueAt) return null
        return alarm.copy(token = UUID.randomUUID().toString(), state = "PLANNED", detail = "")
    }
    private fun calendarMaximum(db:SupportSQLiteDatabase):Long=db.query("SELECT COALESCE(MAX(revision),0) FROM calendar_years").use{it.moveToFirst();it.getLong(0)}
    private fun find(db: SupportSQLiteDatabase, table: BackupTable, row: List<Any?>): List<Any?>? {
        val where = table.keys.joinToString(" AND ") { "`$it`=?" }; val args = table.keys.map { key -> row[table.columns.indexOfFirst { it.name == key }] }.toTypedArray()
        return db.query("SELECT ${table.columnSql} FROM `${table.name}` WHERE $where", args).use { if (it.moveToFirst()) table.read(it) else null }
    }
    private fun rowsFor(db: SupportSQLiteDatabase, table: BackupTable, id: String, row: (List<Any?>) -> Unit) {
        db.query("SELECT ${table.columnSql} FROM `${table.name}` WHERE taskId=? ORDER BY ${table.keys.joinToString(",") { "`$it`" }}", arrayOf(id)).use { c -> while (c.moveToNext()) row(table.read(c)) }
    }
    private fun mergeRows(source: SupportSQLiteDatabase, target: SupportSQLiteDatabase, check: () -> Unit): ImportResult {
        var added = 0L; var existing = 0L; var conflictRows = 0L; var skipped = 0L; var groups = 0L; val notices = mutableListOf<String>(); val badCategories = mutableSetOf<String>()
        var reserved: Long? = null
        val categories = BackupSchema.table("categories"); val tasks = BackupSchema.table("tasks"); val children = BackupSchema.tables.filter { it.name !in setOf("categories", "tasks", "reminder_alarm", "calendar_datasets", "calendar_days", "calendar_years") }
        for(table in BackupSchema.tables.filter{it.name.startsWith("calendar_")})source.query(table.selectSql).use{c->while(c.moveToNext()){
            check();val row=table.read(c);val old=find(target,table,row)
            if(old==null){
                val inserted=if(table.name=="calendar_years") {
                    val revision=reserved?:RevisionReservations.reserve(context,clock,maxOf(RevisionReservations.maximum(target),calendarMaximum(target)),maxOf(RevisionReservations.maximum(source),calendarMaximum(source))).also{reserved=it}
                    row.mapIndexed{i,value->if(table.columns[i].name in setOf("revision","pendingSyncRevision"))revision else value}
                }else row
                table.insert(target,inserted);added++
            } else {
                val ignored=when(table.name){"calendar_datasets"->setOf("importedAt","archiveSha256","reviewStatus");"calendar_years"->setOf("revision","pendingSyncRevision");else->emptySet()}
                requireBackup(old.filterIndexed{i,_->table.columns[i].name !in ignored}==row.filterIndexed{i,_->table.columns[i].name !in ignored},"年度日历版本冲突，合并已回滚；请先明确选择年度版本");existing++
            }
        }}
        source.query(categories.selectSql).use { c -> while (c.moveToNext()) { check(); val row = categories.read(c); val old = find(target, categories, row)
            when { old == null -> { fault("insert:categories"); categories.insert(target, row); added++ }; old == row -> existing++; else -> { conflictRows++; skipped++; groups++; badCategories.add(row[0] as String); if (notices.size < 100) notices.add("分类标识冲突，相关任务不会覆盖当前分类") } }
        } }
        source.query(tasks.selectSql).use { c -> while (c.moveToNext()) {
            check(); val root = tasks.read(c); val id = root[0] as String; val old = find(target, tasks, root)
            val revisionIndex = tasks.columns.indexOfFirst { it.name == "stateRevision" }
            var bad = old != null && old.filterIndexed { i, _ -> i != revisionIndex } != root.filterIndexed { i, _ -> i != revisionIndex }
            if (root[4] in badCategories) bad = true
            var graphSize = 1L
            children.forEach { table -> rowsFor(source, table, id) { row -> check(); graphSize++; val current = find(target, table, row); if (current != null && current != row) bad = true } }
            if (bad) { conflictRows += graphSize; skipped += graphSize; groups++; if (notices.size < 100) notices.add("任务标识或关联数据冲突，已跳过该任务及其关联记录，未覆盖当前数据") }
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
            when { old == null -> { fault("insert:reminder_deliveries"); ledger.insert(target, row); added++ }; old == row -> existing++; else -> { conflictRows++; skipped++; groups++; if (notices.size < 100) notices.add("提醒去重记录冲突，保留当前记录") } }
        } }
        source.query("SELECT count(*) FROM reminder_alarm").use { it.moveToFirst(); skipped += it.getLong(0) }
        BackupSchema.checkDatabase(target); return ImportResult(added, existing, conflictRows, skipped, conflictGroups = groups, explanations = notices)
    }
}
