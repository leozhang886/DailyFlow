package com.dailyflow.app.widget

import com.dailyflow.app.DailyFlowApplication
import com.dailyflow.app.backup.ActiveDatabase
import com.dailyflow.app.backup.DatabaseOpenSafety
import java.time.LocalDate
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

enum class WidgetAttention(val message: String) {
    RESTORE_PENDING("恢复后的系统同步尚未完成，请打开 App 继续同步"),
    SYNC_ERROR("提醒同步发生错误，请打开 App 的数据管理重试"),
    RECOVERY_REQUIRED("数据安全状态尚未确认，请打开 App 处理；原数据已保留")
}
internal val widgetBlockedAlarmStates = setOf("RESTORE_PENDING", "ERROR", "NOTIFY_ERROR", "NOTIFICATIONS_BLOCKED")

/** One transient subscription for all active Glance sessions. No stored task cache or permanent poller. */
@OptIn(ExperimentalCoroutinesApi::class)
class WidgetStateStore(private val app: DailyFlowApplication) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val invalidations = MutableStateFlow(0L)
    fun invalidate() { invalidations.update { it + 1 } }
    val states: SharedFlow<WidgetSnapshot> = invalidations.flatMapLatest {
        flow {
            while (true) {
                emit(LocalDate.now())
                delay((nextWidgetMidnight() - System.currentTimeMillis()).coerceAtLeast(1000L))
            }
        }.distinctUntilChanged().flatMapLatest(::observeDate)
    }.flowOn(Dispatchers.IO).shareIn(scope, SharingStarted.WhileSubscribed(0, 0), replay = 1)

    internal fun observeDate(day: LocalDate): Flow<WidgetSnapshot> = flow {
        emit(WidgetSnapshot(day, loading = true))
        if (ActiveDatabase.rescuePending(app) || DatabaseOpenSafety.currentBlocked(app)) {
            emit(WidgetSnapshot(day, attention = WidgetAttention.RECOVERY_REQUIRED)); return@flow
        }
        val db = app.database
        emitAll(combine(db.reminderDao().observeAlarm(), app.databaseIssue) { alarm, _ -> alarm }.flatMapLatest { alarm ->
            val attention = when {
                ActiveDatabase.rescuePending(app) || DatabaseOpenSafety.currentBlocked(app) -> WidgetAttention.RECOVERY_REQUIRED
                alarm?.state == "RESTORE_PENDING" -> if (app.backups.synchronizationState().recoveryRequired)
                    WidgetAttention.RECOVERY_REQUIRED else WidgetAttention.RESTORE_PENDING
                alarm?.state in widgetBlockedAlarmStates -> WidgetAttention.SYNC_ERROR
                else -> null
            }
            if (attention != null) flowOf(WidgetSnapshot(day, attention = attention))
            else combine(app.repository.observeDecisionDay(day), app.taskOrder.sort) { tasks, sort ->
                if (ActiveDatabase.rescuePending(app) || DatabaseOpenSafety.currentBlocked(app))
                    WidgetSnapshot(day, attention = WidgetAttention.RECOVERY_REQUIRED)
                else widgetSnapshot(day, tasks, sort ?: com.dailyflow.app.domain.TaskSort.MANUAL)
            }
        })
    }.catch { e ->
        if (e is CancellationException) throw e
        emit(WidgetSnapshot(day, error = true, attention = WidgetAttention.RECOVERY_REQUIRED))
    }.flowOn(Dispatchers.IO)
}
