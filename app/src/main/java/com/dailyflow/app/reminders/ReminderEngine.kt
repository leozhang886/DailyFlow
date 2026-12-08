package com.dailyflow.app.reminders

import androidx.room.withTransaction
import com.dailyflow.app.data.DailyFlowDatabase
import java.time.*
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

interface ReminderScheduler {
    fun schedule(alarm: ReminderAlarmEntity, atMillis: Long = alarm.dueAt): String
    fun cancel(alarm: ReminderAlarmEntity)
}
interface ReminderNotifier {
    fun allowed(): Boolean
    fun post(plan: ReminderPlan)
    fun cancel(key: ReminderKey)
}

/** One coordinator per app process serializes commits, reconciliation and broadcast delivery. */
class ReminderEngine(private val db: DailyFlowDatabase, private val scheduler: ReminderScheduler,
    private val notifier: ReminderNotifier, private val clock: Clock = Clock.systemDefaultZone(),
    private val zone: () -> ZoneId = { ZoneId.systemDefault() }, private val repair: (Boolean) -> Unit = {},
    private val recoverRestore: suspend () -> Boolean = { false }, private val accessAllowed: () -> Boolean = { true }) {
    private val mutex = Mutex()
    private val dao get() = db.reminderDao()
    suspend fun <T> exclusive(block: suspend () -> T): T = withContext(Dispatchers.IO) { mutex.withLock { check(accessAllowed()) { "数据库已进入安全救援流程" }; block() } }
    suspend fun <T> mutate(block: suspend () -> T): T = withContext(Dispatchers.IO) { mutex.withLock {
        check(accessAllowed()) { "数据库已进入安全救援流程" }
        val result = block()
        safeReconcile()
        result
    } }
    suspend fun reconcile(beforeReconcile: suspend () -> Boolean = { true }) = withContext(Dispatchers.IO) {
        mutex.withLock { if (accessAllowed() && beforeReconcile()) safeReconcile() }
    }
    suspend fun fire(taskId: String, date: LocalDate, token: String) = withContext(Dispatchers.IO) { mutex.withLock {
        if (!accessAllowed()) return@withLock
        val current = dao.alarm() ?: return@withLock
        if (current.state == "RESTORE_PENDING") { safeReconcile(); return@withLock }
        if (current.taskId != taskId || current.date != date || current.token != token) return@withLock
        if (current.dueAt > clock.millis()) { safeReconcile(); return@withLock }
        try {
            dispatch(current)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { persistFailure(current, "ERROR", "提醒处理失败，将自动重试") }
    }
    }
    /** Reconcile and inspect the durable result under the same coordinator lock. */
    suspend fun retrySynchronizationReport(syncProgress: (ReminderAlarmEntity?) -> String? = { null }, performRetry:Boolean=true): ReminderSyncOutcome = withContext(Dispatchers.IO) { mutex.withLock {
        if (!accessAllowed()) return@withLock ReminderSyncOutcome(ReminderSyncStatus.FAILED,failed=1,message="数据库已进入安全阻断，未执行提醒同步")
        try {
            val before=dao.alarm();val initial=snapshot()
            val attempted=if(performRetry && before!=null && before.state!="RESTORE_PENDING")initial.due(clock.instant(),zone(),before.date,before.dueAt).map{it.key}.toSet() else emptySet()
            if(performRetry)safeReconcile()
            val alarm=dao.alarm();val state=snapshot();val deliveries=state.deliveries.associateBy{ReminderKey(it.taskId,it.date)}
            var accepted=attempted.count{deliveries[it]?.status=="DELIVERED"}
            var failed=attempted.count{deliveries[it]?.status=="FAILED"}
            var pending=attempted.count{deliveries[it]?.status=="CLAIMED"}
            var reason=""
            val phase=syncProgress(alarm)
            when(alarm?.state) {
                "EXACT","INEXACT" -> accepted++
                "PLANNED" -> { pending++;reason="调度尚未确认，等待执行" }
                "RESTORE_PENDING" -> {
                    if(phase=="QUEUED"){accepted++;pending++;reason="桌面刷新已排队，等待系统执行"}
                    else {failed++;reason="恢复同步未完成，记录与数据已保留"}
                }
                "ERROR" -> {failed++;reason="系统调度失败，请重试"}
                "NOTIFY_ERROR" -> {if(failed==0)failed++;reason="部分通知处理失败，请重试"}
                "NOTIFICATIONS_BLOCKED" -> {failed++;reason="通知或渠道未授权，调度未完成"}
                null -> if(state.hasEnabled){failed++;reason="缺少可确认的持久调度结果"} else if(before!=null)accepted++
                else -> {failed++;reason="调度状态无法确认"}
            }
            val status=when {
                failed>0 && (accepted>0 || pending>0) -> ReminderSyncStatus.PARTIAL
                failed>0 -> ReminderSyncStatus.FAILED
                pending>0 -> ReminderSyncStatus.QUEUED
                alarm==null && accepted>0 -> ReminderSyncStatus.SYNCHRONIZED
                accepted>0 -> ReminderSyncStatus.ACCEPTED
                else -> ReminderSyncStatus.NOT_NEEDED
            }
            val message=when(status){
                ReminderSyncStatus.SYNCHRONIZED -> "已清理失效调度，无需投递新提醒"
                ReminderSyncStatus.ACCEPTED -> "系统已接受调度请求；不代表通知已送达"
                ReminderSyncStatus.NOT_NEEDED -> "无需同步提醒"
                else -> reason.ifBlank{"同步尚未完成"}
            }
            ReminderSyncOutcome(status,accepted,failed,pending,message,"${alarm?.token}:${alarm?.state}:$phase")
        }catch(e:CancellationException){throw e}
        catch(_:Exception){ReminderSyncOutcome(ReminderSyncStatus.FAILED,failed=1,message="无法确认持久同步结果，未报告完成；请保留数据并重试")}
    } }

    private suspend fun safeReconcile() {
        try {
            var current = dao.alarm()
            if (current?.state == "RESTORE_PENDING") {
                val completed = try { recoverRestore() } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { false }
                if (!completed) { runCatching { repair(true) }; return }
                current = dao.alarm()
            }
            if (current?.state in setOf("NOTIFY_ERROR", "ERROR") && current != null && current.dueAt <= clock.millis() && clock.millis() - current.dueAt <= LATE_WINDOW) dispatch(current)
            else reconcileLocked()
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            dao.alarm()?.let { if (it.state == "RESTORE_PENDING") runCatching { repair(true) } else persistFailure(it, "ERROR", "系统调度失败，将自动重试") }
        }
    }
    private suspend fun snapshot() = db.withTransaction { dao.snapshot() }
    private suspend fun persistFailure(alarm: ReminderAlarmEntity, state: String, message: String) {
        dao.saveAlarm(alarm.copy(state = state, detail = message))
        runCatching { repair(true) }
    }
    private suspend fun reconcileLocked(preservePending: Boolean = true) {
        val state = snapshot(); val old = dao.alarm()
        // Only records which have not already been canceled need another system cancel.
        for (delivery in state.deliveries.filter { it.status != "CANCELED" }) {
            val key = ReminderKey(delivery.taskId, delivery.date)
            if (state.plan(key, zone(), excludeSent = false) == null) {
                notifier.cancel(key)
                dao.saveDelivery(delivery.copy(status = "CANCELED"))
            }
        }
        if (!state.hasEnabled) {
            if (old != null) { scheduler.cancel(old); dao.clearAlarm(); runCatching { repair(false) } }
            return
        }
        runCatching { repair(true) }
        val now = clock.instant(); val zoneId = zone()
        // A known pending alarm may legally arrive late. Keep its token so an in-flight
        // broadcast remains valid; re-arm it instead of replacing it with a future cursor.
        if (preservePending && old != null && old.state in setOf("PLANNED", "EXACT", "INEXACT") &&
            old.dueAt <= now.toEpochMilli() && now.toEpochMilli() - old.dueAt <= LATE_WINDOW &&
            (old.taskId == MAINTENANCE || state.hasDue(now, zoneId, old.date, old.dueAt)) &&
            notifier.allowed()) {
            try {
                val mode = scheduler.schedule(old, (clock.millis() + 60_000).coerceAtMost(old.dueAt + LATE_WINDOW))
                dao.saveAlarm(old.copy(state = mode, detail = if (mode == "INEXACT") "未获精确闹钟授权，提醒可能延迟" else ""))
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { persistFailure(old, "ERROR", "系统闹钟未注册，将自动重试") }
            return
        }
        val next = state.next(now, zoneId)
        val maintenance = now.atZone(zoneId).toLocalDate().plusDays(1).atTime(0, 5).atZone(zoneId).toInstant().toEpochMilli()
        val selected = next?.takeIf { it.dueAt <= maintenance }
        val key = selected?.key ?: ReminderKey(MAINTENANCE, now.atZone(zoneId).toLocalDate().plusDays(1))
        val due = selected?.dueAt ?: maintenance
        val cursor = ReminderAlarmEntity(taskId = key.taskId, date = key.date, dueAt = due, token = UUID.randomUUID().toString())
        // Keep the old cursor until cancellation succeeds. Never lose the only cancel identity.
        if (old != null) scheduler.cancel(old)
        dao.saveAlarm(cursor)
        if (!notifier.allowed()) {
            dao.saveAlarm(cursor.copy(state = "NOTIFICATIONS_BLOCKED", detail = "通知或提醒渠道已关闭，设置已保留"))
            return
        }
        try {
            val mode = scheduler.schedule(cursor)
            dao.saveAlarm(cursor.copy(state = mode, detail = if (mode == "INEXACT") "未获精确闹钟授权，提醒可能延迟" else ""))
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { persistFailure(cursor, "ERROR", "系统闹钟未注册，将自动重试") }
    }
    private suspend fun dispatch(cursor: ReminderAlarmEntity) {
        val now = clock.instant()
        if (!notifier.allowed() || now.toEpochMilli() - cursor.dueAt > LATE_WINDOW) { reconcileLocked(); return }
        val state = snapshot()
        var failed: ReminderPlan? = null
        run {
            val from = cursor.date.coerceAtLeast(now.atZone(zone()).toLocalDate().minusDays(1))
            val due = state.due(now, zone(), from, cursor.dueAt)
            for (plan in due) {
                // Room and NotificationManager cannot commit atomically. Claim first to avoid duplicate alerts after process death.
                dao.saveDelivery(ReminderDeliveryEntity(plan.key.taskId, plan.key.date, clock.millis(), "CLAIMED"))
                try {
                    notifier.post(plan)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) {
                    dao.saveDelivery(ReminderDeliveryEntity(plan.key.taskId, plan.key.date, clock.millis(), "FAILED"))
                    if (failed == null) failed = plan
                    continue
                }
                // notify has returned. An acknowledgement failure must not turn an
                // accepted notification into a retryable FAILED record. The durable
                // CLAIMED record prevents replay and retains its cancellation identity.
                try {
                    dao.saveDelivery(ReminderDeliveryEntity(plan.key.taskId, plan.key.date, clock.millis(), "DELIVERED"))
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { /* Keep CLAIMED: delivery status remains uncertain. */ }
            }
        }
        if (failed != null) {
            val retry = cursor.copy(taskId = failed.key.taskId, date = failed.key.date, dueAt = failed.dueAt,
                token = UUID.randomUUID().toString(), state = "NOTIFY_ERROR", detail = "通知发送失败，将自动重试")
            scheduler.cancel(cursor); dao.saveAlarm(retry)
            runCatching { scheduler.schedule(retry, clock.millis() + 60_000) }
            runCatching { repair(true) }
        } else reconcileLocked(preservePending = false)
    }
    companion object {
        const val MAINTENANCE = "_dailyflow_reminder_maintenance_"
        const val LATE_WINDOW = 24 * 60 * 60 * 1000L
    }
}
