package com.dailyflow.app.backup

import androidx.sqlite.db.SupportSQLiteDatabase
import android.database.Cursor
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest

internal object CompletedHistory {
    private val protectedQuery="""SELECT c.taskId,c.date,c.title,c.note,c.scheduledMinute,c.priority,c.completedAt,c.capturedAt,c.origin,c.calendarDatasetId,COALESCE(s.completed,0)
        FROM completed_occurrence_snapshots c LEFT JOIN task_day_states s ON s.taskId=c.taskId AND s.date=c.date
        UNION ALL SELECT s.taskId,s.date,COALESCE(e.titleOverride,t.title),COALESCE(e.noteOverride,t.note),
        CASE WHEN e.timeOverridden=1 THEN e.scheduledMinuteOverride ELSE t.scheduledMinute END,
        COALESCE(e.priorityOverride,t.priority),s.updatedAt,0,'LEGACY_CURRENT',NULL,1
        FROM task_day_states s JOIN tasks t ON t.id=s.taskId LEFT JOIN task_exceptions e ON e.taskId=s.taskId AND e.date=s.date
        WHERE s.completed=1 AND NOT EXISTS(SELECT 1 FROM completed_occurrence_snapshots c WHERE c.taskId=s.taskId AND c.date=s.date)"""
    private fun fingerprint(c:Cursor):ByteArray {
        val bytes=ByteArrayOutputStream()
        DataOutputStream(bytes).use{out->for(i in 0..9)when(c.getType(i)) {
            Cursor.FIELD_TYPE_NULL->out.writeByte(0)
            Cursor.FIELD_TYPE_INTEGER->{out.writeByte(1);out.writeLong(c.getLong(i))}
            Cursor.FIELD_TYPE_STRING->{val text=c.getString(i);requireBackup(text.length<=BackupFormat.MAX_STRING,"历史字段超过保护上限");val encoded=text.toByteArray(Charsets.UTF_8);out.writeByte(2);out.writeInt(encoded.size);out.write(encoded)}
            else->throw BackupFailure("历史字段类型未确认，恢复已停止")
        }}
        return MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray())
    }
    /** Conservative preflight: a restore may never silently erase or replace known history. */
    fun requirePreserved(current:SupportSQLiteDatabase,incoming:SupportSQLiteDatabase,check:()->Unit) {
        val source=mutableMapOf<Pair<String,Long>,Pair<ByteArray,Boolean>>()
        incoming.query(protectedQuery).use{c->while(c.moveToNext()){
            check();requireBackup(source.size<BackupFormat.MAX_ROWS,"历史保护数量超过安全上限")
            source[c.getString(0) to c.getLong(1)]=fingerprint(c) to (c.getInt(10)==1)
        }}
        current.query(protectedQuery).use{c->while(c.moveToNext()){
            check();val candidate=source[c.getString(0) to c.getLong(1)]
            requireBackup(candidate!=null && MessageDigest.isEqual(candidate.first,fingerprint(c)) && (c.getInt(10)!=1 || candidate.second),
                "备份缺少当前受保护历史或内容存在冲突，恢复已停止。请保留两份数据，先合并或选择包含完整历史的备份。")
        }}
    }
    fun captureLegacy(db:SupportSQLiteDatabase,taskId:String) {
        db.execSQL("""INSERT OR IGNORE INTO completed_occurrence_snapshots(taskId,date,title,note,scheduledMinute,priority,completedAt,capturedAt,origin,calendarDatasetId)
            SELECT s.taskId,s.date,COALESCE(e.titleOverride,t.title),COALESCE(e.noteOverride,t.note),
            CASE WHEN e.timeOverridden=1 THEN e.scheduledMinuteOverride ELSE t.scheduledMinute END,
            COALESCE(e.priorityOverride,t.priority),s.updatedAt,0,'LEGACY_CURRENT',NULL
            FROM task_day_states s JOIN tasks t ON t.id=s.taskId LEFT JOIN task_exceptions e ON e.taskId=s.taskId AND e.date=s.date WHERE s.completed=1 AND s.taskId=?""",arrayOf(taskId))
    }
}
