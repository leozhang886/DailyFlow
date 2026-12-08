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
internal data class PreparedImport(val preview: ImportPreview, val archive: File, val unpacked: UnpackedBackup, val stage: DailyFlowDatabase, val databaseName: String)

/** App-scoped operation mutex plus the existing reminder coordinator protect every commit. */
class BackupManager(private val context: Context, private val liveDatabase: () -> DailyFlowDatabase,
    private val engine: () -> ReminderEngine, private val synchronizer: () -> RestoreSynchronizer,
    private val documents: BackupDocuments = AndroidBackupDocuments(context), private val clock: Clock = Clock.systemDefaultZone(),
    private val availableBytes: () -> Long = { BackupDiskSpace.available(context) }, private val fault: (String) -> Unit = {}) {
    private val mutex = Mutex()
    val directory = File(context.filesDir, "data-backups").apply { mkdirs() }
    private val work = File(context.cacheDir, "backup-work").apply { mkdirs() }
    private var prepared: PreparedImport? = null
    private fun id() = UUID.randomUUID().toString().replace("-", "")
    private suspend fun <T> operation(block: suspend () -> T): T = withContext(Dispatchers.IO) { mutex.withLock {
        try { block() } catch (e: BackupFailure) { throw e } catch (e: CancellationException) { throw e } catch (_: Exception) { throw BackupFailure("文件或数据库操作失败；未验证的操作不会显示成功") }
        finally { cleanupWork() }
    } }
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
    }
    private fun space(required: Long = 8L * 1024 * 1024) { requireBackup(availableBytes() >= required, "可用空间不足，未替换当前数据，旧备份已保留") }
    private suspend fun staged(archive: File, check: () -> Unit, progress: (BackupProgress) -> Unit = {}): PreparedImport {
        val token = id(); val folder = File(work, "read-$token"); val unpacked = BackupFormat.unpack(archive, folder, check)
        space(unpacked.data.length() * 2 + 8L * 1024 * 1024)
        val name = "dfbackup-stage-$token.db"; requireBackup(!context.getDatabasePath(name).exists()); val db = DailyFlowDatabase.open(context, name)
        try {
            var rows = 0L
            db.withTransaction { BackupFormat.readRows(unpacked.data, unpacked.manifest, check) { table, row -> table.insert(db.openHelper.writableDatabase, row); rows++; if (rows % 100L == 0L) progress(BackupProgress("正在验证记录与关联", rows)) }; BackupSchema.checkDatabase(db.openHelper.writableDatabase) }
            return PreparedImport(ImportPreview(token, unpacked.manifest, archive.length(), unpacked.archiveSha256), archive, unpacked, db, name)
        } catch (e: Exception) { db.close(); context.deleteDatabase(name); throw e }
    }
    private fun closeStage(p: PreparedImport) {
        p.stage.close(); requireBackup(p.databaseName.matches(Regex("dfbackup-stage-[0-9a-f]{32}\\.db"))); context.deleteDatabase(p.databaseName)
        val folder = p.unpacked.data.parentFile!!
        requireBackup(folder.parentFile?.canonicalFile == work.canonicalFile && folder.name.matches(Regex("read-[0-9a-f]{32}")))
        BackupFormat.entryNames.forEach { File(folder, it).delete() }; folder.delete()
    }
    suspend fun discardPreview() = operation { prepared?.let { closeStage(it); if (it.archive.parentFile?.canonicalFile == work.canonicalFile && it.archive.name.startsWith("input-")) it.archive.delete() }; prepared = null }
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
    suspend fun requestRescue(token: String, confirmedTwice: Boolean, replaceFailed: Boolean = false) = operation {
        requireBackup(confirmedTwice, "救援恢复需要二次确认"); val p = current(token)
        val coordinator = try { engine() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        if (coordinator != null && !ActiveDatabase.rescuePending(context) && !DatabaseOpenSafety.currentBlocked(context)) coordinator.exclusive { DamageRescue.queue(context, p.archive, p.preview, replaceFailed) }
        else DamageRescue.queue(context, p.archive, p.preview, replaceFailed)
    }
    suspend fun preview(uri: Uri, progress: (BackupProgress) -> Unit = {}): ImportPreview = operation {
        progress(BackupProgress("正在读取并校验备份")); val coroutine = currentCoroutineContext(); val check = { coroutine.ensureActive() }; space()
        val archive = File(work, "input-${id()}.dfbackup")
        documents.read(uri).use { BackupFormat.copyBounded(it, archive, checkCancel = check) }
        val next = staged(archive, check, progress); prepared?.let(::closeStage); prepared = next
        progress(BackupProgress("校验完成，等待选择导入方式", next.preview.manifest.total)); next.preview
    }
    suspend fun previewInternal(file: File, progress: (BackupProgress) -> Unit = {}): ImportPreview = operation {
        requireBackup(file.parentFile?.canonicalFile == directory.canonicalFile && file.name.endsWith(".dfbackup") && file.isFile)
        val coroutine = currentCoroutineContext(); progress(BackupProgress("正在校验恢复前快照")); val archive = File(work, "input-${id()}.dfbackup")
        file.inputStream().use { BackupFormat.copyBounded(it, archive, checkCancel = { coroutine.ensureActive() }) }
        val next = staged(archive, { coroutine.ensureActive() }, progress); prepared?.let(::closeStage); prepared = next; next.preview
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
        recentSnapshots().drop(3).forEach { it.delete() }; return target
    }
    suspend fun merge(token: String, progress: (BackupProgress) -> Unit = {}): ImportResult = operation {
        val p = current(token); val coroutine = currentCoroutineContext(); val check = { coroutine.ensureActive() }; var result: ImportResult
        result = engine().exclusive {
            requireBackup(synchronizer().ready(), "上次恢复同步尚未完成"); val db = liveDatabase(); val marker = synchronizer().create(false)
            progress(BackupProgress("正在合并数据", cancellable = false))
            db.withTransaction {
                val merged = mergeRows(p.stage.openHelper.readableDatabase, db.openHelper.writableDatabase, check)
                db.reminderDao().saveAlarm(marker); fault("before-commit"); merged
            }
        }
        finishCommitted(result, progress)
    }
    suspend fun restore(token: String, confirmedTwice: Boolean, progress: (BackupProgress) -> Unit = {}): ImportResult = operation {
        requireBackup(confirmedTwice, "完整恢复需要二次确认"); val p = current(token); val coroutine = currentCoroutineContext(); val check = { coroutine.ensureActive() }
        val result = engine().exclusive {
            requireBackup(synchronizer().ready(), "上次恢复同步尚未完成"); val db = liveDatabase(); preRestoreSnapshot(db, check, progress); check()
            val marker = synchronizer().create(true, resumeAlarm = resumableAlarm(p)); progress(BackupProgress("正在事务中完整恢复", cancellable = false))
            db.withTransaction {
                // A backup may predate an already accepted notification. Preserve that
                // monotonic safety information instead of rolling it back into a replay.
                val existing = db.reminderDao().deliveries().filter { it.status != "FAILED" }
                val revision = RevisionReservations.reserve(context, clock, RevisionReservations.maximum(db.openHelper.readableDatabase), RevisionReservations.maximum(p.stage.openHelper.readableDatabase))
                for (table in BackupSchema.tables.asReversed()) { check(); fault("delete:${table.name}"); db.openHelper.writableDatabase.execSQL("DELETE FROM `${table.name}`") }
                var added = 0L
                for (table in BackupSchema.tables.filter { it.name != "reminder_alarm" }) p.stage.openHelper.readableDatabase.query(table.selectSql).use { c -> while (c.moveToNext()) { check(); fault("insert:${table.name}"); table.insert(db.openHelper.writableDatabase, table.read(c)); added++ } }
                var retained = 0L
                val imported = db.reminderDao().deliveries().associateBy { it.taskId to it.date }
                existing.forEach { row -> if (imported[row.taskId to row.date] != row) { db.reminderDao().saveDelivery(row); retained++ } }
                fault("update:tasks"); db.openHelper.writableDatabase.execSQL("UPDATE tasks SET stateRevision=?", arrayOf(revision))
                db.reminderDao().saveAlarm(marker); BackupSchema.checkDatabase(db.openHelper.writableDatabase); fault("before-commit")
                ImportResult(added, 0, 0, p.preview.manifest.counts.getValue("reminder_alarm"), safetyLedgerRetained = retained)
            }
        }
        finishCommitted(result, progress)
    }
    private suspend fun finishCommitted(result: ImportResult, progress: (BackupProgress) -> Unit): ImportResult {
        return try {
            progress(BackupProgress("数据已提交，正在同步提醒与小组件", cancellable = false)); fault("after-commit")
            val outcome=engine().retrySynchronizationReport(synchronizer()::pendingState)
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
        val categories = BackupSchema.table("categories"); val tasks = BackupSchema.table("tasks"); val children = BackupSchema.tables.filter { it.name !in setOf("categories", "tasks", "reminder_alarm") }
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
