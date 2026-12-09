package com.dailyflow.app.widget

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.glance.GlanceId
import androidx.glance.action.*
import androidx.glance.appwidget.action.ActionCallback
import com.dailyflow.app.DailyFlowApplication
import com.dailyflow.app.MainActivity
import com.dailyflow.app.domain.TaskOccurrence
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object WidgetActions {
    internal const val DECISION_PROTOCOL = 3
    val format = ActionParameters.Key<Int>("completionFormat")
    val taskId = ActionParameters.Key<String>("taskId")
    val date = ActionParameters.Key<String>("date")
    val expected = ActionParameters.Key<Boolean>("expected")
    val revision = ActionParameters.Key<Long>("revision")
    val target = ActionParameters.Key<Boolean>("target")
    val stamp = ActionParameters.Key<String>("decisionStamp")
    fun parameters(task: TaskOccurrence) = actionParametersOf(format to DECISION_PROTOCOL, taskId to task.taskId,
        date to task.date.toString(), expected to task.completed, revision to task.stateRevision,
        target to !task.completed, stamp to (task.decisionStamp ?: ""))
    fun command(params: ActionParameters): WidgetCommand? = try {
        require(params[format] == DECISION_PROTOCOL)
        WidgetCommand(requireNotNull(params[taskId]), LocalDate.parse(requireNotNull(params[date])),
            requireNotNull(params[expected]), requireNotNull(params[revision]), requireNotNull(params[target]),
            requireNotNull(params[stamp])).also { require(validWidgetCommand(it)) }
    } catch (_: Exception) { null }
}

class CompleteWidgetAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val command = WidgetActions.command(parameters)
        performWidgetCommand(context, command)
    }
}

internal suspend fun performWidgetCommand(context: Context, command: WidgetCommand?) {
        val result = withContext(Dispatchers.IO) {
            try {
                val app = context.applicationContext as DailyFlowApplication
                if (command?.decisionStamp == null) WidgetActionResult.STALE else WidgetController(app.repository).execute(command)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { WidgetActionResult.FAILED }
        }
        val text = when (result) {
            WidgetActionResult.EXPIRED -> "日期已变化，已刷新今日任务"
            WidgetActionResult.STALE -> "任务状态已更新，请在刷新后操作"
            WidgetActionResult.MISSING -> "任务已删除或移动，已刷新"
            WidgetActionResult.FAILED -> "未能确认保存，请打开 App 检查数据与系统同步状态"
            WidgetActionResult.APPLIED -> null
        }
        if (text != null) showWidgetMessage(context,text)
        // Refresh every placed instance, including stale clicks which did not write anything.
        refreshAfterAction(context)
}
class RefreshWidgetAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        refreshAfterAction(context)
    }
}
object WidgetNavigation {
    const val TASK_ID = "dailyflow.widget.taskId"
    const val DATE = "dailyflow.widget.date"
    fun homeIntent(context: Context) = Intent(context, MainActivity::class.java)
        .setData(Uri.parse("dailyflow://widget/today"))
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    fun detailIntent(context: Context, id: String, date: LocalDate) = Intent(context, MainActivity::class.java)
        .setData(Uri.Builder().scheme("dailyflow").authority("widget").appendPath("task").appendPath(id).appendPath(date.toString()).build())
        .putExtra(TASK_ID, id).putExtra(DATE, date.toString())
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    fun destination(intent: Intent): Pair<String, LocalDate>? = try {
        val id = requireNotNull(intent.getStringExtra(TASK_ID)); require(id.isNotBlank() && id.length <= 100 && id.none { it.isISOControl() })
        val day = LocalDate.parse(requireNotNull(intent.getStringExtra(DATE)))
        require(day.year in 1..9999)
        require(intent.data == detailIntentForValidation(id,day))
        id to day
    } catch (_: Exception) { null }
}

private fun detailIntentForValidation(id:String,date:LocalDate): Uri = Uri.Builder().scheme("dailyflow").authority("widget").appendPath("task").appendPath(id).appendPath(date.toString()).build()

private suspend fun refreshAfterAction(context: Context) {
    try { WidgetUpdates.refreshAll(context) }
    catch (e: kotlinx.coroutines.CancellationException) { throw e }
    catch (e: Exception) {
        android.util.Log.w("DailyFlowWidget", "Refresh deferred")
        try { WidgetUpdates.request(context) } catch (_: Exception) { }
        showWidgetMessage(context,"刷新暂时失败，请点刷新重试")
    }
}

private fun showWidgetMessage(context:Context,text:String) {
    // Android UI work must use the actual main Looper, including concurrent broadcast callbacks.
    android.os.Handler(android.os.Looper.getMainLooper()).post {
        Toast.makeText(context.applicationContext,text,Toast.LENGTH_SHORT).show()
    }
}
