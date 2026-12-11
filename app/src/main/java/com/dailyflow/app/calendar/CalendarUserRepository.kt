package com.dailyflow.app.calendar

import android.content.Context
import androidx.room.withTransaction
import com.dailyflow.app.backup.ActiveDatabase
import com.dailyflow.app.backup.DatabaseFileLifecycle
import com.dailyflow.app.backup.DatabaseOpenSafety
import com.dailyflow.app.data.DailyFlowDatabase
import java.time.Clock
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

enum class PersonalDayMode(val role: CalendarWorkStatus?) {
    AS_WORKDAY(CalendarWorkStatus.WORK), AS_REST_DAY(CalendarWorkStatus.REST), CLEAR(null);

    companion object {
        fun fromStored(value: String?) = entries.firstOrNull { it.name == value }
    }
}

internal enum class HistoryAction(val target: String) {
    SET_PERSONAL_ROLE("PERSONAL_DAY"), CLEAR_PERSONAL_ROLE("PERSONAL_DAY"),
    FORCE_TASK_DAY("TASK_OCCURRENCE"), SKIP_TASK_DAY("TASK_OCCURRENCE"),
    CLEAR_TASK_EXCEPTION("TASK_OCCURRENCE"), EDIT_TASK_DAY("TASK_OCCURRENCE"),
    COMPLETE_TASK_DAY("TASK_OCCURRENCE"), UNDO_TASK_DAY("TASK_OCCURRENCE"),
}

internal object HistoryAdjustments {
    private const val MAX_PAYLOAD_BYTES = 16 * 1024

    private fun payload(target: String, value: JSONObject?): String =
        JSONObject().put("version", 1).put("targetKind", target)
            .put("value", value ?: JSONObject.NULL).toString()

    fun validPayload(serialized: String, target: String): Boolean {
        if (serialized.toByteArray(Charsets.UTF_8).size > MAX_PAYLOAD_BYTES) return false
        return runCatching {
            val json = JSONObject(serialized)
            val value = json.get("value")
            json.keys().asSequence().toSet() == setOf("version", "targetKind", "value") &&
                json.get("version") == 1 && json.get("targetKind") == target &&
                (value == JSONObject.NULL || value is JSONObject) && json.toString() == serialized
        }.getOrDefault(false)
    }

    suspend fun record(dao: CalendarUserDao, date: LocalDate, taskId: String?, action: HistoryAction,
                       before: JSONObject?, after: JSONObject?, timestamp: Long) {
        if (before?.toString() == after?.toString()) return
        val previous = payload(action.target, before)
        val next = payload(action.target, after)
        require((taskId == null) == (action.target == "PERSONAL_DAY") &&
            validPayload(previous, action.target) && validPayload(next, action.target)) { "历史调整记录无法完整保存" }
        dao.addEvent(HistoryAdjustmentEvent(UUID.randomUUID().toString(), MAINLAND_REGION, date, taskId,
            action.target, action.name, "USER_EXPLICIT", previous, next, timestamp))
    }
}

class CalendarUserRepository(
    private val database: DailyFlowDatabase,
    private val clock: Clock,
    private val context: Context? = null,
    private val fault: (String) -> Unit = {},
    private val reminderCoordinator: com.dailyflow.app.reminders.ReminderEngine? = null,
    private val afterCommit: suspend () -> Unit = {},
) {
    private val dao get() = database.calendarUserDao()
    fun observeDay(date: LocalDate) = dao.observeDay(date)

    suspend fun setDay(date: LocalDate, mode: PersonalDayMode, confirmPast: Boolean = false): Boolean =
        withContext(Dispatchers.IO) {
            require(date.year in 1..9999) { "日期超出支持范围" }
            val lease = context?.let(DatabaseFileLifecycle::acquire)
            val changed = try {
                val save: suspend () -> Boolean = { database.withTransaction {
                    val past = date < LocalDate.now(clock)
                    require(!past || confirmPast) { "历史日期需要明确确认" }
                    if (context != null) {
                        require(!ActiveDatabase.rescuePending(context) && !DatabaseOpenSafety.currentBlocked(context)) {
                            "数据库安全状态未确认"
                        }
                    }
                    val old = dao.day(date)
                    if (old?.mode == mode.name || (old == null && mode == PersonalDayMode.CLEAR))
                        return@withTransaction false
                    val revision = Math.addExact(old?.revision ?: 0, 1)
                    val now = clock.millis()
                    val next = PersonalDayOverride(MAINLAND_REGION, date, mode.name, "USER_EXPLICIT",
                        revision, revision, old?.createdAt ?: now, now)
                    dao.saveDay(next)
                    fault("override-written")
                    if (past) {
                        fun occurrence(row: PersonalDayOverride?) = row?.let {
                            JSONObject().put("mode", it.mode).put("revision", it.revision)
                        }
                        val action = if (mode == PersonalDayMode.CLEAR) HistoryAction.CLEAR_PERSONAL_ROLE else HistoryAction.SET_PERSONAL_ROLE
                        HistoryAdjustments.record(dao, date, null, action, occurrence(old), occurrence(next), now)
                    }
                    true
                } }
                if (reminderCoordinator == null) save() else reminderCoordinator.exclusive(save)
            } finally {
                lease?.close()
            }
            if (changed) {
                try { afterCommit() }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (_: Exception) { /* The committed revision will be retried on entry. */ }
            }
            changed
        }
}
