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
        val (id, command) = WidgetClickIntents.decode(context,intent) ?: return
        // INVALID_APPWIDGET_ID is used by GlanceRemoteViews outside a Launcher; the private receiver
        // is still protected by the OS and only the immutable app-created capability can invoke it.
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
