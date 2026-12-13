package com.dailyflow.app.reminders

import androidx.room.withTransaction
import com.dailyflow.app.calendar.CalendarRepository
import com.dailyflow.app.data.decisionHash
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
    private val calendars = CalendarRepository(db, clock)
    suspend fun <T> exclusive(block: suspend () -> T): T = withContext(Dispatchers.IO) { mutex.withLock { check(accessAllowed()) { "数据库已进入安全救援流程" }; block() } }
    suspend fun <T> mutate(block: suspend () -> T): T = withContext(Dispatchers.IO) { mutex.withLock {
        check(accessAllowed()) { "数据库已进入安全救援流程" }
        val result = block()
        safeReconcile(drainOrphanedBatch = true)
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

    private suspend fun safeReconcile(drainOrphanedBatch: Boolean = false) {
        try {
            var current = dao.alarm()
            if (current?.state == "RESTORE_PENDING") {
                val completed = try { recoverRestore() } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { false }
                if (!completed) { runCatching { repair(true) }; return }
                current = dao.alarm()
            }
            if (current?.state in setOf("NOTIFY_ERROR", "ERROR") && current != null && current.dueAt <= clock.millis() && clock.millis() - current.dueAt <= LATE_WINDOW) dispatch(current, retryOnFreshCursor = true)
            else reconcileLocked(drainOrphanedBatch = drainOrphanedBatch)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            dao.alarm()?.let { if (it.state == "RESTORE_PENDING") runCatching { repair(true) } else persistFailure(it, "ERROR", "系统调度失败，将自动重试") }
        }
    }
    private suspend fun snapshot() = reminderSnapshot(db, calendars, clock.instant(), zone())

    private fun ReminderAlarmEntity.matches(state: ReminderSnapshot, zone: ZoneId, today: LocalDate): Boolean {
        if (decisionStamp == null) return false
        if (taskId == MAINTENANCE) return decisionStamp == maintenanceStamp(date, dueAt, zone)
        val plan = state.plan(ReminderKey(taskId, date), zone, today = today)
        return plan?.dueAt == dueAt && plan.decisionStamp == decisionStamp
    }

    private fun maintenanceStamp(date: LocalDate, dueAt: Long, zone: ZoneId) =
        decisionHash("maintenance-2d", date, dueAt, zone.id)
    private suspend fun persistFailure(alarm: ReminderAlarmEntity, state: String, message: String) {
        dao.saveAlarm(alarm.copy(state = state, detail = message))
        runCatching { repair(true) }
    }
    private suspend fun reconcileLocked(preservePending: Boolean = true, drainOrphanedBatch: Boolean = false) {
        val state = snapshot(); val old = dao.alarm()
        val now = clock.instant(); val zoneId = zone()
        val today = now.atZone(zoneId).toLocalDate()
        // Only records which have not already been canceled need another system cancel.
        for (delivery in state.deliveries.filter { it.status != "CANCELED" }) {
            val key = ReminderKey(delivery.taskId, delivery.date)
            if (state.plan(key, zoneId, excludeSent = false, today = today) == null) {
                notifier.cancel(key)
                dao.saveDelivery(delivery.copy(status = "CANCELED"))
            }
        }
        if (!state.hasEnabled) {
            if (old != null) { scheduler.cancel(old); dao.clearAlarm(); runCatching { repair(false) } }
            return
        }
        runCatching { repair(true) }
        // A known pending alarm may legally arrive late. Keep its token so an in-flight
        // broadcast remains valid; re-arm it instead of replacing it with a future cursor.
        if (preservePending && old != null && old.state in setOf("PLANNED", "EXACT", "INEXACT") &&
            old.dueAt <= now.toEpochMilli() && now.toEpochMilli() - old.dueAt <= LATE_WINDOW &&
            old.matches(state, zoneId, today) &&
            notifier.allowed()) {
            try {
                val mode = scheduler.schedule(old, (clock.millis() + 60_000).coerceAtMost(old.dueAt + LATE_WINDOW))
                dao.saveAlarm(old.copy(state = mode, detail = if (mode == "INEXACT") "未获精确闹钟授权，提醒可能延迟" else ""))
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { persistFailure(old, "ERROR", "系统闹钟未注册，将自动重试") }
            return
        }
        // Reissue an eligible overdue occurrence under fresh proof. A stale broadcast never posts it.
        val overdue = old?.takeIf { it.dueAt <= now.toEpochMilli() && now.toEpochMilli() - it.dueAt <= LATE_WINDOW }
            ?.let { state.due(now, zoneId, it.date, it.dueAt).firstOrNull() }
        val maintenanceDate = today.plusDays(1)
        val maintenance = maintenanceDate.atTime(0, 5).atZone(zoneId).toInstant().toEpochMilli()
        val next = overdue ?: state.next(now, zoneId, through = maintenance)
        val selected = next?.takeIf { it.dueAt <= maintenance }
        val key = selected?.key ?: ReminderKey(MAINTENANCE, maintenanceDate)
        val due = selected?.dueAt ?: maintenance
        val stamp = selected?.decisionStamp ?: maintenanceStamp(key.date, due, zoneId)
        val cursor = ReminderAlarmEntity(taskId = key.taskId, date = key.date, dueAt = due,
            token = UUID.randomUUID().toString(), decisionStamp = stamp)
        // Keep the old cursor until cancellation succeeds. Never lose the only cancel identity.
        if (old != null) scheduler.cancel(old)
        dao.saveAlarm(cursor)
        if (!notifier.allowed()) {
            dao.saveAlarm(cursor.copy(state = "NOTIFICATIONS_BLOCKED", detail = "通知或提醒渠道已关闭，设置已保留"))
            return
        }
        try {
            val mode = scheduler.schedule(cursor, due.coerceAtLeast(clock.millis() + 1))
            dao.saveAlarm(cursor.copy(state = mode, detail = if (mode == "INEXACT") "未获精确闹钟授权，提醒可能延迟" else ""))
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { persistFailure(cursor, "ERROR", "系统闹钟未注册，将自动重试"); return }
        // A mutation can remove a due batch's owner. Run the remaining eligible alarm under its new token.
        if (drainOrphanedBatch && overdue != null && old?.decisionStamp != null &&
            old.taskId != MAINTENANCE && old.taskId != cursor.taskId &&
            state.plan(ReminderKey(old.taskId, old.date), zoneId, excludeSent = false, today = today) == null)
            dispatch(cursor)
    }
    private suspend fun dispatch(cursor: ReminderAlarmEntity, retryOnFreshCursor: Boolean = false) {
        val now = clock.instant()
        if (!notifier.allowed() || now.toEpochMilli() - cursor.dueAt > LATE_WINDOW) { reconcileLocked(); return }
        val zoneId = zone()
        val today = now.atZone(zoneId).toLocalDate()
        val state = snapshot()
        if (!cursor.matches(state, zoneId, today)) {
            reconcileLocked(preservePending = false)
            // A retry can outlive one member of a failed batch. Retry survivors with the new token.
            if (retryOnFreshCursor) {
                val fresh = dao.alarm()
                if (fresh != null && fresh.token != cursor.token && fresh.dueAt <= clock.millis() &&
                    fresh.state in setOf("EXACT", "INEXACT")) dispatch(fresh)
            }
            return
        }
        var failed: ReminderPlan? = null
        run {
            val from = cursor.date.coerceAtLeast(today.minusDays(1))
            val due = state.due(now, zoneId, from, cursor.dueAt)
            for (plan in due) {
                // Commit the claim before the system call so a killed process cannot replay an accepted notification.
                val claimedAt = clock.millis()
                val claimed = db.withTransaction {
                    if (!accessAllowed() || dao.alarm()?.token != cursor.token ||
                        !isCurrent(plan, zoneId, excludeSent = true)) return@withTransaction false
                    dao.saveDelivery(ReminderDeliveryEntity(plan.key.taskId, plan.key.date, claimedAt, "CLAIMED"))
                    true
                }
                if (!claimed) continue
                var postedToSystem = false
                try {
                    val posted = db.withTransaction {
                        if (!accessAllowed() || dao.alarm()?.token != cursor.token ||
                            !isCurrent(plan, zoneId, excludeSent = false) || !notifier.allowed()) return@withTransaction false
                        notifier.post(plan)
                        postedToSystem = true
                        true
                    }
                    if (!posted) {
                        dao.releaseUnpostedClaim(plan.key.taskId, plan.key.date, claimedAt)
                        continue
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) {
                    // The transaction may fail during commit, after NotificationManager accepted it.
                    if (postedToSystem) continue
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
                decisionStamp = failed.decisionStamp,
                token = UUID.randomUUID().toString(), state = "NOTIFY_ERROR", detail = "通知发送失败，将自动重试")
            scheduler.cancel(cursor); dao.saveAlarm(retry)
            runCatching { scheduler.schedule(retry, clock.millis() + 60_000) }
            runCatching { repair(true) }
        } else reconcileLocked(preservePending = false)
    }
    private suspend fun isCurrent(plan: ReminderPlan, expectedZone: ZoneId, excludeSent: Boolean): Boolean {
        val activeZone = zone()
        if (activeZone != expectedZone || clock.millis() < plan.dueAt || clock.millis() - plan.dueAt > LATE_WINDOW)
            return false
        val today = clock.instant().atZone(activeZone).toLocalDate()
        val fresh = snapshot().plan(plan.key, activeZone, excludeSent, today)
        return fresh?.decisionStamp == plan.decisionStamp
    }

    companion object {
        const val MAINTENANCE = "_dailyflow_reminder_maintenance_"
        const val LATE_WINDOW = 24 * 60 * 60 * 1000L
    }
}
