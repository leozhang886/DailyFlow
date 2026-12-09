package com.dailyflow.app.widget.diagnostic

import android.util.AtomicFile
import androidx.room.withTransaction
import com.dailyflow.app.DailyFlowApplication
import com.dailyflow.app.backup.ActiveDatabase
import com.dailyflow.app.backup.DatabaseOpenSafety
import com.dailyflow.app.data.TaskEntity
import com.dailyflow.app.domain.Priority
import com.dailyflow.app.widget.K80RefreshTrace
import com.dailyflow.app.widget.WidgetUpdates
import com.dailyflow.app.widget.widgetBlockedAlarmStates
import java.io.File
import java.io.FileNotFoundException
import java.time.LocalDate
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** Debug-only fixtures. A receipt exists before any Room write and identifies only fixture rows. */
internal class WidgetLargeListFixture(private val app: DailyFlowApplication) {
    private val receipt = AtomicFile(File(app.noBackupFilesDir, "widget-round3-large-list-fixture.json"))

    suspend fun seed(day: LocalDate = LocalDate.now()): Int = lock.withLock {
        val name = checkedDatabaseName()
        check(read() == null) { "已有测试批次，请先清理。" }
        val batch = Batch(UUID.randomUUID().toString(), day, name, System.currentTimeMillis())
        val stream = receipt.startWrite()
        try {
            stream.write(batch.encode().toByteArray(Charsets.UTF_8))
            receipt.finishWrite(stream)
        } catch (error: Exception) {
            receipt.failWrite(stream)
            throw error
        }
        val database = app.database
        database.withTransaction {
            check(checkedDatabaseName() == batch.database)
            check(database.reminderDao().alarm()?.state !in widgetBlockedAlarmStates) { "请先完成数据恢复或同步。" }
            val dao = database.taskDao()
            val base = dao.maximumSortOrder() ?: -1L
            for (index in 1..COUNT) {
                dao.insertTask(TaskEntity(batch.id(index), batch.title(index), batch.note, day,
                    sortOrder = Math.addExact(base, index.toLong()), createdAt = batch.createdAt, updatedAt = batch.createdAt))
            }
        }
        K80RefreshTrace.record(app, "合成导入已提交", detail = "条数 $COUNT")
        WidgetUpdates.request(app)
        COUNT
    }

    suspend fun clear(): Cleanup = lock.withLock {
        val batch = read() ?: return@withLock Cleanup(0, 0)
        check(checkedDatabaseName() == batch.database) { "活动数据库已更换，请保留测试回执。" }
        val database = app.database
        val result = database.withTransaction {
            check(checkedDatabaseName() == batch.database)
            check(database.reminderDao().alarm()?.state !in widgetBlockedAlarmStates) { "请先完成数据恢复或同步。" }
            val dao = database.taskDao()
            var deleted = 0
            var retained = 0
            for (index in 1..COUNT) {
                val id = batch.id(index)
                val row = dao.task(id) ?: continue
                if (row.title == batch.title(index) && row.note == batch.note && row.startDate == batch.date &&
                    row.createdAt == batch.createdAt && row.categoryId == null && row.scheduledMinute == null &&
                    row.stoppedFrom == null && row.priority == Priority.NORMAL &&
                    dao.rule(id) == null && database.reminderDao().rule(id) == null) {
                    dao.deleteTask(id)
                    deleted++
                } else {
                    retained++
                }
            }
            Cleanup(deleted, retained)
        }
        if (result.retained == 0) receipt.delete()
        WidgetUpdates.request(app)
        result
    }

    private fun checkedDatabaseName(): String {
        check(!ActiveDatabase.rescuePending(app) && !DatabaseOpenSafety.currentBlocked(app)) { "数据库安全状态未确认。" }
        return ActiveDatabase.selectedName(app)
    }

    private fun read(): Batch? {
        val data = try {
            receipt.readFully()
        } catch (error: FileNotFoundException) {
            if (receipt.baseFile.exists()) throw error
            return null
        }
        val value = JSONObject(data.toString(Charsets.UTF_8))
        val token = value.getString("token")
        require(UUID.fromString(token).toString() == token)
        return Batch(token, LocalDate.parse(value.getString("date")),
            value.getString("database"), value.getLong("createdAt"))
    }

    internal data class Cleanup(val deleted: Int, val retained: Int)

    private data class Batch(val token: String, val date: LocalDate, val database: String, val createdAt: Long) {
        val note get() = "DailyFlow Widget audit-fix1 synthetic $token"
        fun id(index: Int) = UUID.nameUUIDFromBytes("$token/$index".toByteArray(Charsets.UTF_8)).toString()
        fun title(index: Int) = "Widget 测试 ${token.take(6)} · %03d".format(Locale.ROOT, index)
        fun encode() = JSONObject().put("token", token).put("date", date.toString())
            .put("database", database).put("createdAt", createdAt).toString()
    }

    companion object {
        const val COUNT = 500
        private val lock = Mutex()
    }
}
