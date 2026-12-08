package com.dailyflow.app.widget

import com.dailyflow.app.domain.*
import java.time.Clock
import java.time.LocalDate
import java.time.ZonedDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/** Only transient display data. Room remains the sole source of task completion. */
data class WidgetSnapshot(val date: LocalDate, val tasks: List<TaskOccurrence> = emptyList(), val error: Boolean = false, val loading: Boolean = false,
    val attention: WidgetAttention? = null, val pendingCalendarCount: Int = 0,
    val calendar: com.dailyflow.app.calendar.CalendarClassification? = null) {
    val completedCount get() = tasks.count { it.completed }
    val progress get() = if (tasks.isEmpty()) 0f else completedCount.toFloat() / tasks.size
    val allCompleted get() = pendingCalendarCount == 0 && tasks.isNotEmpty() && completedCount == tasks.size
}
data class WidgetCommand(val taskId: String, val date: LocalDate, val expected: Boolean, val revision: Long,
    val target: Boolean, val decisionStamp: String? = null)
internal fun TaskOccurrence.widgetCommand() = WidgetCommand(taskId, date, completed, stateRevision, !completed, decisionStamp)
internal fun widgetSnapshot(date: LocalDate, day: DecisionDay, sort: TaskSort = TaskSort.MANUAL) = WidgetSnapshot(
    date, organizeTasks(day.tasks.filter { it.qualification == OccurrenceQualification.MATCH }, TaskListOptions(sort = sort)),
    pendingCalendarCount = day.tasks.count { it.qualification == OccurrenceQualification.PENDING }, calendar = day.calendar,
)
enum class WidgetActionResult { APPLIED, STALE, EXPIRED, MISSING, FAILED }
class WidgetController(private val repository: TaskRepository, private val clock: Clock = Clock.systemDefaultZone()) {
    suspend fun snapshot(): WidgetSnapshot {
        val date = LocalDate.now(clock)
        return try { widgetSnapshot(date, DecisionDay(repository.observeDay(date).first())) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { WidgetSnapshot(date, error = true) }
    }
    suspend fun execute(command: WidgetCommand): WidgetActionResult {
        if (command.date != LocalDate.now(clock)) return WidgetActionResult.EXPIRED
        if (!validWidgetCommand(command)) return WidgetActionResult.STALE
        return try {
            val result = if (command.decisionStamp == null) {
                repository.completeFromSnapshot(command.taskId, command.date, command.expected, command.revision, command.target) { LocalDate.now(clock) }
            } else {
                repository.completeFromDecision(command.taskId, command.date, command.expected, command.revision,
                    command.target, command.decisionStamp) { LocalDate.now(clock) }
            }
            when (result) {
                CompletionResult.APPLIED -> WidgetActionResult.APPLIED
                CompletionResult.STALE -> WidgetActionResult.STALE
                CompletionResult.MISSING -> WidgetActionResult.MISSING
                CompletionResult.EXPIRED -> WidgetActionResult.EXPIRED
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { WidgetActionResult.FAILED }
    }
}
internal fun validWidgetCommand(command: WidgetCommand) = command.revision >= 0 && command.taskId.isNotBlank() &&
    command.taskId.length <= 100 && command.taskId.none { it.isISOControl() } && command.date.year in 1..9999 &&
    command.target != command.expected && (command.decisionStamp == null || validWidgetStamp.matches(command.decisionStamp))
private val validWidgetStamp = Regex("[0-9a-f]{64}")
fun nextWidgetMidnight(clock: Clock = Clock.systemDefaultZone()): Long =
    LocalDate.now(clock).plusDays(1).atStartOfDay(clock.zone).toInstant().toEpochMilli()

/** One unavailable instance must not prevent refreshing the other placed widgets. */
suspend fun <T> refreshWidgetInstances(ids: List<T>, update: suspend (T) -> Unit) {
    var failure: Exception? = null
    for (id in ids) try { update(id) }
    catch (e: CancellationException) { throw e }
    catch (e: Exception) { failure = e }
    failure?.let { throw it }
}
