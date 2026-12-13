package com.dailyflow.app.data

import androidx.room.withTransaction
import com.dailyflow.app.calendar.CalendarClassification
import com.dailyflow.app.calendar.CalendarRepository
import com.dailyflow.app.calendar.CalendarDecisionSnapshot
import com.dailyflow.app.calendar.HistoryAction
import com.dailyflow.app.calendar.HistoryAdjustments
import com.dailyflow.app.reminders.ReminderRepository
import com.dailyflow.app.reminders.ReminderDeviceClock
import com.dailyflow.app.domain.*
import java.time.Clock
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import org.json.JSONObject

class RoomTaskRepository internal constructor(
    private val database: DailyFlowDatabase,
    private val clock: Clock,
    private val allowCalendarRuleWrites: Boolean,
    private val weekDateEvents: Flow<Unit>,
    private val calendarFixture: ((LocalDate) -> CalendarClassification)? = null,
) : TaskRepository {
    internal constructor(database: DailyFlowDatabase, clock: Clock, allowCalendarRuleWrites: Boolean,
        calendarFixture: ((LocalDate) -> CalendarClassification)? = null,
    ) : this(database, clock, allowCalendarRuleWrites, flowOf(Unit), calendarFixture)

    constructor(database: DailyFlowDatabase, clock: Clock = ReminderDeviceClock()) : this(database, clock, false)

    override val calendarRuleEditingEnabled get() = allowCalendarRuleWrites
    private val dao = database.taskDao()
    private val reminders = ReminderRepository(database, clock)
    private val calendars = CalendarRepository(database, clock)

    private suspend fun calendarDecision(date: LocalDate): CalendarDecisionSnapshot =
        calendars.decisionCalendars(setOf(date.year), listOfNotNull(database.calendarUserDao().day(date)),
            calendarFixture).day(date)

    private suspend fun resolveDay(rows: List<DailyTaskRow>, date: LocalDate,
        snapshot: CalendarDecisionSnapshot? = null,
        today: LocalDate = LocalDate.now(clock),
    ): List<TaskOccurrence> {
        val zone = clock.zone
        val calendar = if (date >= today && rows.any { it.rule?.frequency?.usesCalendar == true })
            snapshot ?: calendarDecision(date) else null
        return rows.mapNotNull { row ->
            val rule = row.rule?.toDomain()
            val decision = occurrenceDecision(row.task, date, today, zone, rule, row.ruleAnchor,
                occurrenceOverride(row.exceptionId != null, row.exceptionDeleted, row.exceptionOccurrenceMode),
                row.exceptionId != null, row.dayCompleted == true, calendar.takeIf { rule?.frequency?.usesCalendar == true },
                row.titleOverride, row.noteOverride, row.scheduledMinuteOverride, row.timeOverridden, row.priorityOverride)
            if (decision.qualification == OccurrenceQualification.NO_MATCH) return@mapNotNull null
            TaskOccurrence(row.task.id,date,if(row.dayCompleted==true)row.completedTitle?:row.titleOverride?:row.task.title else row.titleOverride?:row.task.title,
            if(row.dayCompleted==true)row.completedNote?:row.noteOverride?:row.task.note else row.noteOverride?:row.task.note,
            row.dayCompleted?:false,row.rule!=null,row.exceptionId!=null,
            if(row.dayCompleted==true && row.completedTitle!=null)row.completedMinute else if(row.timeOverridden==true)row.scheduledMinuteOverride else row.task.scheduledMinute,
            row.completedPriority?.takeIf{row.dayCompleted==true}?.let{Priority.entries[it]}?:row.priorityOverride?:row.task.priority,rule,row.task.stateRevision,
            row.task.sortOrder,row.task.createdAt,
            row.reminderEnabled?.let { ReminderSetting(it, row.reminderMinute ?: 480, row.reminderOffset ?: 0) }, row.reminderDeliveryStatus,row.completedAt.takeIf{row.dayCompleted==true},if(row.dayCompleted==true)row.historyContentOrigin?:"LEGACY_CURRENT" else null,
                qualification = decision.qualification, decisionStamp = decision.stamp)
        }
    }

    private fun dayCandidates(date: LocalDate) = combine(
        dao.observeDayCandidates(date), dao.observeCalendarSignal(), dao.observePersonalDateSignal(date),
    ) { candidates, _, _ -> candidates }

    override fun observeDecisionDay(date: LocalDate): Flow<DecisionDay> =
        dayCandidates(date).map {
            database.withTransaction {
                val calendar = calendarDecision(date)
                DecisionDay(resolveDay(dao.getDayCandidates(date), date, calendar), calendar.classification)
            }
        }.distinctUntilChanged()

    override fun observeWeek(monday: LocalDate): Flow<List<WeekDaySummary>> = combine(
        dao.observePlanningSignal(), dao.observeCalendarSignal(), dao.observePersonalDateSignal(monday),
        weekLocalDates(clock, weekDateEvents),
    ) { _, _, _, today -> today }.map { today ->
        // Room invalidates these signals even when the resulting counts stay unchanged.
        today to database.withTransaction {
            val dates = (0L..6L).map(monday::plusDays)
            val weeklyCalendars = calendars.decisionCalendars(
                dates.map { it.year }.toSet(),
                database.calendarUserDao().days(monday, dates.last()),
                calendarFixture,
            )
            dates.map { date ->
                val calendar = weeklyCalendars.day(date)
                DecisionDay(resolveDay(dao.getDayCandidates(date), date, calendar, today), calendar.classification)
                    .weekSummary(date)
            }
        }
    }.distinctUntilChanged()
        // Emit at midnight even if the totals match, so the view also moves its today marker.
        .map { (_, days) -> days }

    override fun observePlannedDay(date: LocalDate): Flow<List<TaskOccurrence>> {
        return dayCandidates(date).map { candidates ->
                if (candidates.any { it.rule?.frequency?.usesCalendar == true }) {
                    database.withTransaction { resolveDay(dao.getDayCandidates(date), date) }
                } else resolveDay(candidates, date)
            }.distinctUntilChanged()
    }

    override fun observeDay(date: LocalDate): Flow<List<TaskOccurrence>> =
        observePlannedDay(date).map { rows -> rows.filter { it.qualification == OccurrenceQualification.MATCH } }.distinctUntilChanged()

    override fun observeSeries(): Flow<List<SeriesSummary>> = dao.observePlanningSignal().map {
        database.withTransaction { dao.allSeries().map { task -> SeriesSummary(task.id,task.title,task.startDate,
            requireNotNull(dao.rule(task.id)).toDomain(),task.stateRevision,dao.versions(task.id).map { RuleChange(it.effectiveFrom,it.toDomain()) }) } }
    }.distinctUntilChanged()
    override fun observeExceptions(taskId: String): Flow<List<TaskException>> = dao.observeExceptions(taskId)
        .map { rows -> rows.map { TaskException(it.taskId,it.date,it.deleted,it.titleOverride) } }.distinctUntilChanged()
    override fun observeHistory(from: LocalDate,to: LocalDate): Flow<List<TaskOccurrence>> {
        require(to>=from && java.time.temporal.ChronoUnit.DAYS.between(from,to)<31) { "历史查询范围为 1—31 天" }
        return dao.observePlanningSignal().map { database.withTransaction {
            val result=mutableListOf<TaskOccurrence>();var day=from
            while(day<=to) { result.addAll(resolveDay(dao.getDayCandidates(day),day).filter { it.qualification == OccurrenceQualification.MATCH });if(day==to)break;day=day.plusDays(1) }
            result
        } }.distinctUntilChanged()
    }
    override suspend fun changeRecurrence(taskId: String, effectiveFrom: LocalDate, rule: RecurrenceRule,
        expectedRevision: Long, today: () -> LocalDate) =
        saveRecurrence(taskId, effectiveFrom, rule, expectedRevision, today, previous = null)

    override suspend fun rescheduleRecurrence(taskId: String, previous: RuleChange, effectiveFrom: LocalDate,
        rule: RecurrenceRule, expectedRevision: Long, today: () -> LocalDate) =
        saveRecurrence(taskId, effectiveFrom, rule, expectedRevision, today, previous)

    private suspend fun saveRecurrence(taskId: String, effectiveFrom: LocalDate, rule: RecurrenceRule,
        expectedRevision: Long, today: () -> LocalDate, previous: RuleChange?) = database.withTransaction {
        requireCalendarWriteSupport(rule)
        val task = requireNotNull(dao.task(taskId)) { "任务不存在" }
        requireNotNull(dao.rule(taskId)) { "仅重复任务可修改规则" }
        val currentDate = today()
        require(effectiveFrom >= currentDate && effectiveFrom >= task.startDate) { "生效日不得早于今天或系列开始日" }
        require(rule.untilDate == null || rule.untilDate >= effectiveFrom) { "结束日不得早于生效日" }
        require(task.stateRevision == expectedRevision) { "数据已变化，请重新打开规则页面" }
        require(task.stoppedFrom == null) { "系列已结束" }
        require(rule.frequency != Frequency.MONTHLY_PAUSED &&
            dao.version(taskId, currentDate)?.frequency != Frequency.MONTHLY_PAUSED) { "请先恢复该月系列" }
        require(!rule.frequency.isMonthly || effectiveFrom.year in 1..9999) { "生效年份不受支持" }
        if (previous != null) {
            val saved = dao.version(taskId, previous.effectiveFrom)
            require(previous.effectiveFrom > currentDate && saved?.effectiveFrom == previous.effectiveFrom &&
                saved.toDomain() == previous.rule) { "预约规则已改变，请刷新后重试" }
            dao.deleteVersion(taskId, previous.effectiveFrom)
        }
        dao.deleteFutureVersions(taskId, effectiveFrom)
        insertRuleVersion(taskId, effectiveFrom, rule)
        bumpRevision(task)
    }

    override suspend fun setMonthlyPaused(taskId: String, paused: Boolean, expectedRevision: Long): Boolean =
        database.withTransaction {
            val now = LocalDate.now(clock)
            val task = requireNotNull(dao.task(taskId)) { "任务不存在" }
            require(now.year in 1..9999 && task.startDate <= now && task.stoppedFrom == null) { "系列尚未开始或已终止" }
            val active = (dao.version(taskId, now)?.toDomain() ?: dao.rule(taskId)?.toDomain())
            require(active != null && active.frequency.isMonthly) { "仅当前月重复系列支持暂停或恢复" }
            require(active.untilDate == null || active.untilDate >= now) { "系列已过结束日" }
            val target = if (paused) Frequency.MONTHLY_PAUSED else Frequency.MONTHLY
            if (active.frequency == target) return@withTransaction false
            require(task.stateRevision == expectedRevision) { "数据已变化，请刷新后重试" }
            val future = dao.versions(taskId).firstOrNull { it.effectiveFrom > now }
            require(future == null) { "请先处理 ${future?.effectiveFrom} 的预约规则" }
            dao.deleteVersion(taskId, now)
            insertRuleVersion(taskId, now, active.copy(frequency = target))
            bumpRevision(task)
            true
        }

    override suspend fun endMonthlySeries(taskId: String, expectedRevision: Long) = database.withTransaction {
        val task = requireNotNull(dao.task(taskId)) { "任务不存在" }
        val today = LocalDate.now(clock)
        val frequency = dao.version(taskId, today)?.frequency ?: dao.rule(taskId)?.frequency
        require(frequency?.isMonthly == true && task.stoppedFrom == null) { "月系列已经终止或已换为其他规则" }
        require(task.stateRevision == expectedRevision) { "数据已变化，请刷新后重试" }
        preserveCompletedContent(taskId)
        stopSeries(task, today)
    }

    private suspend fun stopSeries(task: TaskEntity, boundary: LocalDate) {
        dao.updateTask(task.copy(stoppedFrom = task.stoppedFrom?.let { minOf(it, boundary) } ?: boundary,
            stateRevision = Math.addExact(task.stateRevision, 1), updatedAt = clock.millis()))
    }

    private suspend fun insertRuleVersion(taskId: String, date: LocalDate, rule: RecurrenceRule) {
        val entity = RecurrenceRuleEntity.from(taskId, rule)
        dao.insertVersion(RecurrenceVersionEntity(taskId, date, entity.frequency, entity.interval,
            entity.weekdayMask, entity.untilDate, entity.monthDay, entity.monthOfYear, entity.missingDayPolicy,
            entity.calendarRegion))
    }

    override suspend fun recoverException(taskId: String,date: LocalDate,restoreDeleted: Boolean) = database.withTransaction {
        val task=requireNotNull(dao.task(taskId)) { "任务不存在" }
        preserveCompletedContent(taskId)
        val exception=requireNotNull(dao.exception(taskId,date)) { "该日例外已变化，请刷新" }
        require(exception.deleted==restoreDeleted) { "该日例外已变化，请刷新" }
        if(restoreDeleted)dao.saveException(exception.copy(deleted=false,updatedAt=clock.millis(),
            occurrenceMode=exception.occurrenceMode?.let { OccurrenceOverride.FORCE.name }))
        else dao.deleteException(taskId,date)
        recordTaskHistory(taskId, date, if (restoreDeleted) HistoryAction.FORCE_TASK_DAY else HistoryAction.CLEAR_TASK_EXCEPTION,
            exceptionValue(exception), exceptionValue(dao.exception(taskId, date)))
        bumpRevision(task)
    }

    suspend fun setOccurrenceOverride(taskId: String, date: LocalDate, mode: OccurrenceOverride,
                                      confirmPast: Boolean = false): Boolean = database.withTransaction {
        require(date.year in 1..9999 && (date >= LocalDate.now(clock) || confirmPast)) { "历史日期需要明确确认" }
        val task = requireNotNull(dao.task(taskId)) { "任务不存在" }
        require(dao.rule(taskId) != null && date >= task.startDate &&
            (task.stoppedFrom == null || date < task.stoppedFrom)) { "该日期不在重复系列的活动范围" }
        require(dao.dayState(taskId, date)?.completed != true) { "已完成记录受保护" }
        val old = dao.exception(taskId, date)
        if (occurrenceOverride(old != null, old?.deleted, old?.occurrenceMode) == mode) return@withTransaction false
        val value = (old ?: TaskExceptionEntity(taskId, date, updatedAt = 0)).copy(
            deleted = mode == OccurrenceOverride.SKIP, occurrenceMode = mode.name, updatedAt = clock.millis())
        if (mode == OccurrenceOverride.FOLLOW_RULE && value.titleOverride == null && value.noteOverride == null &&
            !value.timeOverridden && value.priorityOverride == null && database.reminderDao().override(taskId, date) == null) {
            dao.deleteException(taskId, date)
        } else dao.saveException(value)
        val action = when (mode) {
            OccurrenceOverride.FORCE -> HistoryAction.FORCE_TASK_DAY
            OccurrenceOverride.SKIP -> HistoryAction.SKIP_TASK_DAY
            OccurrenceOverride.FOLLOW_RULE -> HistoryAction.CLEAR_TASK_EXCEPTION
        }
        recordTaskHistory(taskId, date, action, exceptionValue(old), exceptionValue(dao.exception(taskId, date)))
        bumpRevision(task)
        true
    }

    private fun exceptionValue(row: TaskExceptionEntity?): JSONObject? = row?.let {
        JSONObject().put("mode", occurrenceOverride(true, it.deleted, it.occurrenceMode).name)
            .put("title", it.titleOverride ?: JSONObject.NULL).put("note", it.noteOverride ?: JSONObject.NULL)
            .put("timeOverridden", it.timeOverridden).put("minute", it.scheduledMinuteOverride ?: JSONObject.NULL)
            .put("priority", it.priorityOverride?.name ?: JSONObject.NULL)
    }

    private suspend fun completionValue(taskId: String, date: LocalDate): JSONObject? {
        val fact = dao.dayState(taskId, date)
        val saved = database.calendarDao().completed(taskId, date)
        if (fact == null && saved == null) return null
        return JSONObject().put("completed", fact?.completed == true)
            .put("completedAt", saved?.completedAt ?: fact?.updatedAt ?: JSONObject.NULL)
            .put("title", saved?.title ?: JSONObject.NULL).put("note", saved?.note ?: JSONObject.NULL)
            .put("minute", saved?.scheduledMinute ?: JSONObject.NULL).put("priority", saved?.priority ?: JSONObject.NULL)
            .put("capturedAt", saved?.capturedAt ?: JSONObject.NULL).put("origin", saved?.origin ?: JSONObject.NULL)
            .put("calendarDatasetId", saved?.calendarDatasetId ?: JSONObject.NULL)
    }

    private suspend fun editorialValue(taskId: String, date: LocalDate): JSONObject? {
        val task = dao.task(taskId) ?: return null
        val day = dao.exception(taskId, date)
        val reminder = database.reminderDao().override(taskId, date)
        val value = JSONObject().put("date", date.toString())
            .put("title", day?.titleOverride ?: task.title)
            .put("note", day?.noteOverride ?: task.note)
            .put("minute", (if (day?.timeOverridden == true) day.scheduledMinuteOverride else task.scheduledMinute) ?: JSONObject.NULL)
            .put("priority", (day?.priorityOverride ?: task.priority).name)
        if (reminder != null) value.put("reminder", JSONObject().put("enabled", reminder.enabled)
            .put("minute", reminder.minute).put("offsetDays", reminder.offsetDays))
        return value
    }

    private suspend fun recordTaskHistory(taskId: String, date: LocalDate, action: HistoryAction,
                                          before: JSONObject?, after: JSONObject?) {
        if (date < LocalDate.now(clock)) {
            HistoryAdjustments.record(database.calendarUserDao(), date, taskId, action, before, after, clock.millis())
        }
    }
    private suspend fun bumpRevision(task: TaskEntity) {
        check(task.stateRevision<Long.MAX_VALUE)
        dao.updateTask(task.copy(stateRevision=task.stateRevision+1,updatedAt=clock.millis()))
    }
    private suspend fun occurrenceValid(id: String,date: LocalDate): Boolean {
        val task=dao.task(id)?:return false
        val ex=dao.exception(id,date)
        val version=dao.version(id,date)
        val rule=version?.toDomain()?:dao.rule(id)?.toDomain()
        val zone = clock.zone
        val today = clock.instant().atZone(zone).toLocalDate()
        val calendar = if (date >= today && rule?.frequency?.usesCalendar == true) calendarDecision(date) else null
        return occurrenceDecision(task, date, today, zone, rule, version?.effectiveFrom ?: task.startDate,
            occurrenceOverride(ex != null, ex?.deleted, ex?.occurrenceMode), ex != null,
            dao.dayState(id, date)?.completed == true, calendar).qualification == OccurrenceQualification.MATCH
    }

    private fun requireCalendarWriteSupport(rule: RecurrenceRule?) {
        require(rule?.frequency?.usesCalendar != true || calendarRuleEditingEnabled) {
            "日历重复规则将在数据保护升级后开放保存"
        }
    }

    override suspend fun create(title: String, note: String, date: LocalDate, rule: RecurrenceRule?): String =
        createTask(TaskDraft(title, note, date, rule = rule))

    override suspend fun createTask(draft: TaskDraft): String {
        requireCalendarWriteSupport(draft.rule)
        require(draft.rule?.frequency != Frequency.MONTHLY_PAUSED) { "不能创建已暂停的系列" }
        draft.validate()
        val id = UUID.randomUUID().toString()
        database.withTransaction {
            val now = clock.millis()
            val highest = dao.maximumSortOrder()
            val position = if (highest == Long.MAX_VALUE) {
                val existing = dao.tasksForOrdering()
                existing.forEachIndexed { index, row -> if (row.sortOrder != index.toLong()) dao.updateSortOrder(row.id, index.toLong()) }
                existing.size.toLong()
            } else highest?.plus(1) ?: 0L
            dao.insertTask(TaskEntity(id, draft.title.trim(), draft.note, draft.date, createdAt = now, updatedAt = now,
                scheduledMinute = draft.scheduledMinute, priority = draft.priority, sortOrder = position))
            draft.rule?.let { dao.insertRule(RecurrenceRuleEntity.from(id, it)) }
            if (draft.reminder?.enabled == true) reminders.save(id, draft.date, EditScope.SERIES, draft.rule != null, draft.reminder)
        }
        return id
    }

    override suspend fun moveTask(taskId: String, neighbourId: String, expectedOrder: Long, expectedNeighbourOrder: Long): Boolean =
        database.withTransaction {
            if (taskId == neighbourId) return@withTransaction false
            val task = dao.task(taskId) ?: return@withTransaction false
            val neighbour = dao.task(neighbourId) ?: return@withTransaction false
            require(task.sortOrder == expectedOrder && neighbour.sortOrder == expectedNeighbourOrder) { "顺序已变化，请刷新后重试" }
            if (task.sortOrder != neighbour.sortOrder) {
                dao.updateSortOrder(task.id, neighbour.sortOrder)
                dao.updateSortOrder(neighbour.id, task.sortOrder)
            } else {
                // Historical tasks may all have position zero. Resolve ties once without changing any other column.
                val rows = dao.tasksForOrdering().toMutableList()
                val a = rows.indexOfFirst { it.id == taskId }; val b = rows.indexOfFirst { it.id == neighbourId }
                java.util.Collections.swap(rows, a, b)
                rows.forEachIndexed { index, row -> if (row.sortOrder != index.toLong()) dao.updateSortOrder(row.id, index.toLong()) }
            }
            true
        }

    private suspend fun draftRule(taskId: String, date: LocalDate, scope: EditScope): RecurrenceRule? {
        val initial = dao.rule(taskId)?.toDomain()
        val version = dao.version(taskId, date)?.toDomain()
        return if (scope == EditScope.SINGLE || initial?.frequency?.isMonthly == true ||
            version?.frequency?.isMonthly == true) version ?: initial else initial
    }

    override suspend fun loadDraft(taskId: String, date: LocalDate, scope: EditScope): TaskDraft? = database.withTransaction {
        val task = dao.task(taskId) ?: return@withTransaction null
        requireOccurrence(taskId, date)
        val rule = draftRule(taskId, date, scope)
        val single = scope == EditScope.SINGLE && rule != null
        val exception = if (single) dao.exception(taskId, date) else null
        TaskDraft(exception?.titleOverride ?: task.title, exception?.noteOverride ?: task.note,
            if (single) date else task.startDate,
            if (exception?.timeOverridden == true) exception.scheduledMinuteOverride else task.scheduledMinute,
            exception?.priorityOverride ?: task.priority, rule, reminder = reminders.setting(taskId, date, scope, rule != null))
    }

    override suspend fun updateTask(taskId: String, occurrenceDate: LocalDate, draft: TaskDraft, scope: EditScope) = database.withTransaction {
        val historical = scope == EditScope.SINGLE && occurrenceDate < LocalDate.now(clock)
        val before = if (historical) editorialValue(taskId, occurrenceDate) else null
        preserveCompletedContent(taskId)
        draft.validate(allowOutOfRuleDate = scope == EditScope.SINGLE)
        requireOccurrence(taskId, occurrenceDate)
        val task = requireNotNull(dao.task(taskId))
        val rule = draftRule(taskId, occurrenceDate, scope)
        if(rule==null && draft.date!=task.startDate)require(!hasProtectedHistory(taskId)) { "已完成历史的原始日期受保护，请新建任务或保留原日期" }
        val currentReminder = reminders.setting(taskId, occurrenceDate, scope, rule != null)
        require(draft.rule == rule) { "本阶段不修改既有重复规则" }
        if (rule != null) require(draft.date == if (scope == EditScope.SINGLE) occurrenceDate else task.startDate) { "重复任务日期在本阶段保持固定" }
        if (rule != null && scope == EditScope.SINGLE) {
            val previous = dao.exception(taskId, occurrenceDate) ?: TaskExceptionEntity(taskId, occurrenceDate, updatedAt = 0)
            dao.saveException(previous.copy(titleOverride = draft.title.trim(), noteOverride = draft.note,
                updatedAt = clock.millis(), scheduledMinuteOverride = draft.scheduledMinute, timeOverridden = true,
                priorityOverride = draft.priority))
        } else {
            val oldState = if (rule == null && draft.date != task.startDate) dao.dayState(taskId, task.startDate) else null
            dao.updateTask(task.copy(title = draft.title.trim(), note = draft.note, startDate = draft.date,
                scheduledMinute = draft.scheduledMinute, priority = draft.priority, updatedAt = clock.millis()))
            if (oldState != null) {
                dao.deleteDayState(taskId, task.startDate)
                dao.saveDayState(oldState.copy(date = draft.date, updatedAt = clock.millis()))
            }
        }
        if (draft.reminderEdited || (draft.reminder != null && draft.reminder != currentReminder))
            reminders.save(taskId, if (rule != null && scope == EditScope.SINGLE) occurrenceDate else draft.date, scope, rule != null, draft.reminder,
                preserveMonthlyOffset = rule?.frequency?.isMonthly == true)
        if (historical) recordTaskHistory(taskId, occurrenceDate, HistoryAction.EDIT_TASK_DAY,
            before, editorialValue(taskId, if (rule == null) draft.date else occurrenceDate))
    }

    private fun hasProtectedHistory(taskId:String):Boolean=database.openHelper.readableDatabase.query(
        "SELECT 1 FROM completed_occurrence_snapshots WHERE taskId=? UNION ALL SELECT 1 FROM task_day_states WHERE taskId=? LIMIT 1",arrayOf(taskId,taskId)).use{it.moveToFirst()}
    private fun preserveCompletedContent(taskId:String) = com.dailyflow.app.backup.CompletedHistory.captureLegacy(database.openHelper.writableDatabase,taskId)
    private suspend fun requireOccurrence(id: String, date: LocalDate) {
        require(occurrenceValid(id,date)) { "该日期没有有效任务" }
    }

    override suspend fun setCompleted(taskId: String, date: LocalDate, completed: Boolean) = database.withTransaction {
        requireOccurrence(taskId, date)
        if ((dao.dayState(taskId, date)?.completed ?: false) == completed) return@withTransaction
        val past = date < LocalDate.now(clock)
        if (past) preserveCompletedContent(taskId)
        val before = if (past) completionValue(taskId, date) else null
        writeCompletion(taskId, date, completed)
        if (past) recordTaskHistory(taskId, date, if (completed) HistoryAction.COMPLETE_TASK_DAY else HistoryAction.UNDO_TASK_DAY,
            before, completionValue(taskId, date))
    }

    override suspend fun completeFromSnapshot(taskId: String, date: LocalDate, expectedCompleted: Boolean,
        expectedRevision: Long, target: Boolean, today: () -> LocalDate): CompletionResult = database.withTransaction {
        if (date != today()) return@withTransaction CompletionResult.EXPIRED
        val task = dao.task(taskId) ?: return@withTransaction CompletionResult.MISSING
        val frequency = dao.version(taskId, date)?.frequency ?: dao.rule(taskId)?.frequency
        // Old widget snapshots have no calendar or personal-day generation proof.
        if (frequency?.usesCalendar == true || frequency?.isMonthly == true) return@withTransaction CompletionResult.STALE
        if (!occurrenceValid(taskId,date)) return@withTransaction CompletionResult.MISSING
        val actual = dao.dayState(taskId, date)?.completed ?: false
        if (task.stateRevision != expectedRevision || actual != expectedCompleted || target == expectedCompleted)
            return@withTransaction CompletionResult.STALE
        writeCompletion(taskId, date, target)
        CompletionResult.APPLIED
    }

    override suspend fun completeFromDecision(taskId: String, date: LocalDate, expectedCompleted: Boolean,
        expectedRevision: Long, target: Boolean, stamp: String, today: () -> LocalDate): CompletionResult =
        database.withTransaction {
            if (date != today()) return@withTransaction CompletionResult.EXPIRED
            if (dao.task(taskId) == null) return@withTransaction CompletionResult.MISSING
            val row = dao.getDayCandidates(date).firstOrNull { it.task.id == taskId }
                ?: return@withTransaction CompletionResult.MISSING
            val fresh = resolveDay(listOf(row), date).singleOrNull() ?: return@withTransaction CompletionResult.STALE
            if (fresh.decisionStamp != stamp || fresh.qualification != OccurrenceQualification.MATCH ||
                fresh.stateRevision != expectedRevision || fresh.completed != expectedCompleted || target == expectedCompleted)
                return@withTransaction CompletionResult.STALE
            if (date != today()) return@withTransaction CompletionResult.EXPIRED
            writeCompletion(taskId, date, target)
            CompletionResult.APPLIED
        }

    private suspend fun writeCompletion(taskId: String, date: LocalDate, completed: Boolean) {
        val actual = dao.dayState(taskId, date)?.completed ?: false
        if (actual == completed) return
        if(!completed)preserveCompletedContent(taskId)
        val task = requireNotNull(dao.task(taskId))
        check(task.stateRevision < Long.MAX_VALUE) { "State revision exhausted" }
        if (completed) {
            val row=dao.getDayCandidates(date).first{it.task.id==taskId}
            val at=clock.millis()
            database.calendarDao().saveCompleted(com.dailyflow.app.calendar.CompletedOccurrenceSnapshot(taskId,date,
                row.titleOverride?:task.title,row.noteOverride?:task.note,
                if(row.timeOverridden==true)row.scheduledMinuteOverride else task.scheduledMinute,
                (row.priorityOverride?:task.priority).ordinal,at,at,"CAPTURED",
                if (row.rule?.frequency?.usesCalendar == true && date >= LocalDate.now(clock))
                    calendarDecision(date).verifiedStoredDatasetId else database.calendarDao().day(date)?.datasetId))
            dao.saveDayState(TaskDayStateEntity(taskId, date, true, at))
        }
        else dao.deleteDayState(taskId, date)
        val frequency = dao.version(taskId, date)?.frequency ?: dao.rule(taskId)?.frequency
        dao.updateTask(task.copy(stateRevision = task.stateRevision + 1,
            updatedAt = if (!completed && frequency?.isMonthly == true) clock.millis() else task.updatedAt))
    }

    override suspend fun updateContent(taskId: String, date: LocalDate, title: String, note: String, scope: EditScope) = database.withTransaction {
        val historical = scope == EditScope.SINGLE && date < LocalDate.now(clock)
        val before = if (historical) editorialValue(taskId, date) else null
        preserveCompletedContent(taskId)
        val cleanTitle = title.trim()
        validateContent(cleanTitle, note)
        val task = requireNotNull(dao.task(taskId)) { "任务不存在" }
        if (scope == EditScope.SINGLE) requireOccurrence(taskId, date)
        if (scope == EditScope.SERIES || dao.rule(taskId) == null) {
            dao.updateTask(task.copy(title = cleanTitle, note = note, updatedAt = clock.millis()))
        } else {
            val previous = dao.exception(taskId, date)
            dao.saveException((previous ?: TaskExceptionEntity(taskId, date, updatedAt = clock.millis())).copy(
                titleOverride = cleanTitle, noteOverride = note, updatedAt = clock.millis()))
        }
        if (historical) recordTaskHistory(taskId, date, HistoryAction.EDIT_TASK_DAY, before, editorialValue(taskId, date))
    }

    override suspend fun delete(taskId: String, date: LocalDate, scope: EditScope) = database.withTransaction {
        val existing=requireNotNull(dao.task(taskId)) { "任务不存在" }
        preserveCompletedContent(taskId)
        if (scope == EditScope.SERIES || dao.rule(taskId) == null) {
            if (scope == EditScope.SINGLE) requireOccurrence(taskId, date)
            val historical = scope == EditScope.SINGLE && date < LocalDate.now(clock)
            val before = if (historical) editorialValue(taskId, date) else null
            if(dao.rule(taskId)!=null || hasProtectedHistory(taskId)) {
                stopSeries(existing, LocalDate.now(clock))
            } else dao.deleteTask(taskId)
            if (historical) recordTaskHistory(taskId, date, HistoryAction.SKIP_TASK_DAY, before, null)
        } else {
            requireOccurrence(taskId, date)
            require(dao.dayState(taskId,date)?.completed!=true) { "已完成记录受保护，请先明确撤销完成" }
            val before = dao.exception(taskId, date)
            dao.saveException(TaskExceptionEntity(taskId, date, deleted = true, updatedAt = clock.millis(),
                occurrenceMode = OccurrenceOverride.SKIP.name))
            dao.deleteDayState(taskId, date)
            recordTaskHistory(taskId, date, HistoryAction.SKIP_TASK_DAY, exceptionValue(before),
                exceptionValue(dao.exception(taskId, date)))
        }
    }
}
