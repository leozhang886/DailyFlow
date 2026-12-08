package com.dailyflow.app.backup

import android.util.JsonReader
import android.util.JsonToken
import android.util.JsonWriter
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.reminders.*
import java.io.File
import java.io.FileOutputStream
import java.time.Clock
import java.time.LocalDate
import java.util.UUID

/** Journal first, then RESTORE_PENDING in the same transaction as imported rows. */
class RestoreSynchronizer(private val db: DailyFlowDatabase, private val directory: File,
    private val scheduler: ReminderScheduler, private val notifier: ReminderNotifier,
    private val refreshWidgets: () -> Unit = {}, private val clock: Clock = Clock.systemDefaultZone(),
    private val queueWidgets: ((String)->Unit)? = null, private val widgetsNeeded: ()->Boolean = { true }) {
    init { requireBackup(directory.exists() || directory.mkdirs()) }
    suspend fun create(fullRestore: Boolean, oldAlarmOverride: ReminderAlarmEntity? = null, extraCancel: List<ReminderKey> = emptyList(), resumeAlarm: ReminderAlarmEntity? = null): ReminderAlarmEntity {
        val old = oldAlarmOverride ?: db.reminderDao().alarm(); requireBackup(old?.state != "RESTORE_PENDING", "上次恢复同步尚未完成，请先重试同步")
        val id = UUID.randomUUID().toString().replace("-", ""); val file = File(directory, "sync-$id.json")
        requireBackup(!file.exists())
        file.outputStream().buffered().writer(Charsets.UTF_8).use { stream -> JsonWriter(stream).use { w ->
            w.beginObject().name("format").value(2L).name("id").value(id).name("full").value(fullRestore).name("oldAlarm")
            if (old == null) w.nullValue() else { w.beginObject().name("taskId").value(old.taskId).name("date").value(old.date.toEpochDay()).name("dueAt").value(old.dueAt).name("token").value(old.token).name("state").value(old.state).name("detail").value(old.detail).endObject() }
            w.name("resumeAlarm")
            if (resumeAlarm == null) w.nullValue() else { w.beginObject().name("taskId").value(resumeAlarm.taskId).name("date").value(resumeAlarm.date.toEpochDay()).name("dueAt").value(resumeAlarm.dueAt).name("token").value(resumeAlarm.token).name("state").value(resumeAlarm.state).name("detail").value(resumeAlarm.detail).endObject() }
            w.name("cancel").beginArray()
            if (fullRestore) db.openHelper.readableDatabase.query("SELECT taskId,date FROM reminder_deliveries ORDER BY taskId,date").use { c ->
                var count = 0L; while (c.moveToNext()) { requireBackup(++count <= BackupFormat.MAX_ROWS); w.beginArray().value(c.getString(0)).value(c.getLong(1)).endArray() }
            }
            if (fullRestore) extraCancel.forEach { key -> w.beginArray().value(key.taskId).value(key.date.toEpochDay()).endArray() }
            w.endArray().endObject()
        } }
        FileOutputStream(file, true).use { it.fd.sync() }
        val token = "$id.${BackupFormat.sha(file)}"
        return ReminderAlarmEntity(taskId = "_dailyflow_restore_sync_", date = LocalDate.now(clock), dueAt = clock.millis(), token = token, state = "RESTORE_PENDING", detail = "数据已提交，提醒与小组件同步待完成")
    }
    internal fun journalVerified(marker: ReminderAlarmEntity): Boolean {
        val parts = marker.token.split('.')
        if (parts.size != 2 || !parts[0].matches(Regex("[0-9a-f]{32}")) || !parts[1].matches(Regex("[0-9a-f]{64}"))) return false
        val file = File(directory, "sync-${parts[0]}.json")
        return file.isFile && file.length() <= BackupFormat.MAX_DATA && BackupFormat.sha(file) == parts[1]
    }
    suspend fun ready(): Boolean {
        val marker = db.reminderDao().alarm() ?: return true
        if (marker.state != "RESTORE_PENDING") return true
        return try { finish(marker) }
        catch(e:kotlinx.coroutines.CancellationException){throw e}
        catch(e:Exception){try{SyncProgress.write(directory,marker.token,"FAILED")}catch(_:Exception){};throw e}
    }
    internal fun pendingState(marker:ReminderAlarmEntity?):String? = if(marker?.state=="RESTORE_PENDING")try{SyncProgress.read(directory,marker.token)}catch(_:Exception){"FAILED"} else null
    private suspend fun finish(marker:ReminderAlarmEntity):Boolean {
        val parts = marker.token.split('.'); requireBackup(parts.size == 2 && parts[0].matches(Regex("[0-9a-f]{32}")) && parts[1].matches(Regex("[0-9a-f]{64}")), "恢复同步记录无效，已保留当前数据")
        val file = File(directory, "sync-${parts[0]}.json")
        requireBackup(journalVerified(marker), "恢复同步记录缺失或损坏，已保留当前数据")
        var full = false; var old: ReminderAlarmEntity? = null; var resume: ReminderAlarmEntity? = null
        JsonReader(file.bufferedReader(Charsets.UTF_8)).use { r ->
            fun alarm(): ReminderAlarmEntity? {
                if (r.peek() == JsonToken.NULL) { r.nextNull(); return null }
                r.beginObject(); requireBackup(r.nextName() == "taskId"); val id = r.nextString(); requireBackup(r.nextName() == "date"); val date = LocalDate.ofEpochDay(r.nextLong()); requireBackup(r.nextName() == "dueAt"); val due = r.nextLong(); requireBackup(r.nextName() == "token"); val token = r.nextString(); requireBackup(r.nextName() == "state"); val state = r.nextString(); requireBackup(r.nextName() == "detail"); val detail = r.nextString(); requireBackup(!r.hasNext()); r.endObject()
                return ReminderAlarmEntity(taskId = id, date = date, dueAt = due, token = token, state = state, detail = detail)
            }
            r.beginObject(); requireBackup(r.nextName() == "format"); val format = r.nextInt(); requireBackup(format in 1..2)
            requireBackup(r.nextName() == "id" && r.nextString() == parts[0]); requireBackup(r.nextName() == "full"); full = r.nextBoolean(); requireBackup(r.nextName() == "oldAlarm"); old = alarm()
            if (format == 2) { requireBackup(r.nextName() == "resumeAlarm"); resume = alarm(); requireBackup(full || resume == null) }
            requireBackup(r.nextName() == "cancel"); r.beginArray(); var count = 0L
            while (r.hasNext()) { requireBackup(++count <= BackupFormat.MAX_ROWS); r.beginArray(); val id = r.nextString(); val date = LocalDate.ofEpochDay(r.nextLong()); requireBackup(!r.hasNext()); r.endArray(); requireBackup(full); notifier.cancel(ReminderKey(id, date)) }
            r.endArray(); requireBackup(!r.hasNext()); r.endObject(); requireBackup(r.peek() == JsonToken.END_DOCUMENT)
        }
        if (full) old?.let(scheduler::cancel)
        if(queueWidgets!=null && widgetsNeeded()) {
            if(SyncProgress.read(directory,marker.token)!="COMPLETE") {
                SyncProgress.write(directory,marker.token,"QUEUED")
                queueWidgets.invoke(marker.token)
                return false
            }
        } else refreshWidgets()
        // Only after idempotent side effects succeed may the durable marker disappear.
        if (!full && old != null) db.reminderDao().saveAlarm(old!!) else if (full && resume != null) db.reminderDao().saveAlarm(resume!!) else db.reminderDao().clearAlarm()
        file.delete() // An undeletable orphan is harmless; it is never replayed without its DB marker.
        return true
    }
    companion object {
        fun acknowledgeWidgets(directory:File,token:String,success:Boolean) { SyncProgress.write(directory,token,if(success)"COMPLETE" else "FAILED") }
    }
}
