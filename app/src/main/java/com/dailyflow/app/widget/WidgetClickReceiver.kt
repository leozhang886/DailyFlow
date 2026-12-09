package com.dailyflow.app.widget

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.appwidget.AppWidgetManager
import com.dailyflow.app.domain.TaskOccurrence
import java.time.LocalDate
import kotlinx.coroutines.*

/** All identity fields are in data, not extras; a row moving never retargets an older PendingIntent. */
object WidgetClickIntents {
    const val COMPLETE = "com.dailyflow.app.WIDGET_COMPLETE_SNAPSHOT"
    // Keep the original action value so cached completion PendingIntents still work.
    private const val ROW_CLICK = "com.dailyflow.app.WIDGET_COMPLETE_ROW"
    private const val ROW_IDENTITY = "dailyflow.widget.rowIdentity"
    private const val DETAIL_WIDGET_ID = "dailyflow.widget.detailWidgetId"

    private fun templateUri(id: Int) = Uri.Builder().scheme("dailyflow").authority("widget-row")
        .appendPath(id.toString()).build()

    internal fun rowTemplate(context: Context, id: Int): Intent = Intent(context, WidgetClickReceiver::class.java)
        .setAction(ROW_CLICK).setPackage(context.packageName).setData(templateUri(id))

    internal fun rowFillIn(context: Context, id: Int, task: TaskOccurrence): Intent =
        Intent().putExtra(ROW_IDENTITY, intent(context, id, task).dataString)

    internal fun detailFillIn(id: Int, task: TaskOccurrence): Intent = Intent()
        .putExtra(DETAIL_WIDGET_ID, id)
        .putExtra(WidgetNavigation.TASK_ID, task.taskId)
        .putExtra(WidgetNavigation.DATE, task.date.toString())

    private fun rowWidgetId(context: Context, request: Intent): Int? {
        if (request.action != ROW_CLICK || request.component != ComponentName(context, WidgetClickReceiver::class.java) ||
            request.`package` != context.packageName) return null
        val id = request.data?.lastPathSegment?.toIntOrNull()?.takeIf { it > 0 } ?: return null
        return id.takeIf { request.data == templateUri(it) }
    }

    internal fun decodeRowDetail(context: Context, request: Intent): Pair<Int, Intent>? {
        val id = rowWidgetId(context, request) ?: return null
        if (request.hasExtra(ROW_IDENTITY) || request.getIntExtra(DETAIL_WIDGET_ID, -1) != id) return null
        val taskId = request.getStringExtra(WidgetNavigation.TASK_ID) ?: return null
        val today = LocalDate.now()
        if (request.getStringExtra(WidgetNavigation.DATE) != today.toString()) return null
        val detail = WidgetNavigation.detailIntent(context, taskId, today)
        return if (WidgetNavigation.destination(detail) != null) id to detail else null
    }

    internal fun decodeRow(context: Context, request: Intent): Pair<Int, WidgetCommand>? {
        val id = rowWidgetId(context, request) ?: return null
        if (request.hasExtra(DETAIL_WIDGET_ID)) return null
        val proof = request.getStringExtra(ROW_IDENTITY)?.takeIf { it.length <= 1024 } ?: return null
        val canonical = Intent(request).setAction(COMPLETE).setData(Uri.parse(proof))
        return decode(context, canonical)?.takeIf { it.first == id && it.second.decisionStamp != null }
    }
    fun intent(context: Context, widgetId: Int, task: TaskOccurrence) = intent(context, widgetId,
        task.widgetCommand())
    internal fun intent(context: Context, widgetId: Int, command: WidgetCommand): Intent {
        require(widgetId >= 0 && validWidgetCommand(command))
        val data = Uri.Builder().scheme("dailyflow").authority("widget-completion")
            .appendPath(widgetId.toString()).appendPath(command.taskId).appendPath(command.date.toString())
            .appendPath(command.revision.toString()).appendPath(if(command.expected)"1" else "0")
            .appendPath(if(command.target)"1" else "0")
            .apply { command.decisionStamp?.let { appendPath(it) } }.build()
        return Intent(context, WidgetClickReceiver::class.java).setAction(COMPLETE).setPackage(context.packageName).setData(data)
    }
    internal fun decode(context: Context, intent: Intent): Pair<Int, WidgetCommand>? = try {
        require(intent.action == COMPLETE && intent.component == ComponentName(context, WidgetClickReceiver::class.java))
        require(intent.`package` == context.packageName)
        val uri = requireNotNull(intent.data); require(uri.toString().length <= 1024 && uri.scheme == "dailyflow" && uri.authority == "widget-completion")
        require(uri.query == null && uri.fragment == null)
        val p = uri.pathSegments;require(p.size == 6 || p.size == 7)
        val widgetId = p[0].toInt();require(widgetId >= 0)
        require(p[4] in setOf("0","1") && p[5] in setOf("0","1"))
        val command = WidgetCommand(p[1],LocalDate.parse(p[2]),p[4]=="1",p[3].toLong(),p[5]=="1",p.getOrNull(6))
        require(validWidgetCommand(command) && uri == intent(context,widgetId,command).data)
        widgetId to command
    } catch (_: Exception) { null }
    internal fun belongsToProvider(context: Context, id: Int): Boolean = id == AppWidgetManager.INVALID_APPWIDGET_ID ||
        AppWidgetManager.getInstance(context).getAppWidgetInfo(id)?.provider == ComponentName(context, DailyTaskWidgetReceiver::class.java)
}

class WidgetClickReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val detail = try { WidgetClickIntents.decodeRowDetail(context, intent) }
        catch (_: RuntimeException) { null }
        if (detail != null) {
            val (id, destination) = detail
            if (WidgetClickIntents.belongsToProvider(context, id)) {
                context.startActivity(destination.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            return
        }
        val decoded = try {
            WidgetClickIntents.decode(context,intent) ?: WidgetClickIntents.decodeRow(context, intent)
        } catch (_: RuntimeException) { null }
        val (id, command) = decoded ?: return
        // The collection template is bound to an existing instance. The legacy immutable
        // format remains supported so installed widgets can refresh during an upgrade.
        if (!WidgetClickIntents.belongsToProvider(context,id)) return
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try { withTimeout(8000) { performWidgetCommand(context,command) } }
            catch (_: TimeoutCancellationException) { runCatching { WidgetUpdates.request(context) } }
            catch (e: CancellationException) { throw e }
            finally { pending.finish() }
        }
    }
}
