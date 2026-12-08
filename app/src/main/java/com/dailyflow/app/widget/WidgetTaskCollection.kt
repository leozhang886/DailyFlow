package com.dailyflow.app.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.view.View
import android.widget.RemoteViews
import android.widget.RemoteViewsService
import androidx.glance.GlanceId
import androidx.glance.appwidget.GlanceAppWidgetManager
import com.dailyflow.app.DailyFlowApplication
import com.dailyflow.app.R
import java.time.LocalDate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

internal object WidgetTaskCollection {
    fun adapterIntent(context: Context, id: Int, metadata: Boolean): Intent =
        Intent(context, WidgetTaskListService::class.java).setData(Uri.Builder().scheme("dailyflow")
            .authority("widget-collection").appendPath(id.toString()).appendPath(if (metadata) "detailed" else "compact").build())

    @Suppress("DEPRECATION") // On-demand rows keep total collection data out of the update Binder transaction.
    fun views(context: Context, id: Int, metadata: Boolean): RemoteViews =
        RemoteViews(context.packageName, R.layout.widget_task_list).apply {
            setRemoteAdapter(R.id.widget_task_list, adapterIntent(context, id, metadata))
            val mutable = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val template = PendingIntent.getBroadcast(context, 0, WidgetClickIntents.rowTemplate(context, id),
                PendingIntent.FLAG_UPDATE_CURRENT or mutable)
            setPendingIntentTemplate(R.id.widget_task_list, template)
        }

    @Suppress("DEPRECATION")
    fun invalidate(context: Context, glanceId: GlanceId) {
        val id = runCatching { GlanceAppWidgetManager(context).getAppWidgetId(glanceId) }.getOrNull() ?: return
        invalidate(context, id)
    }

    @Suppress("DEPRECATION")
    fun invalidate(context: Context, id: Int) {
        if (id > 0) AppWidgetManager.getInstance(context).notifyAppWidgetViewDataChanged(id, R.id.widget_task_list)
    }
}

/** Android binds a factory for each widget and layout style. Rows are rendered only when requested. */
class WidgetTaskListService : RemoteViewsService() {
    override fun onGetViewFactory(intent: Intent): RemoteViewsFactory {
        val parts = intent.data?.pathSegments.orEmpty()
        val id = parts.firstOrNull()?.toIntOrNull() ?: AppWidgetManager.INVALID_APPWIDGET_ID
        return WidgetTaskListFactory(applicationContext, id, parts.getOrNull(1) == "detailed")
    }
}

internal class WidgetTaskListFactory(
    private val context: Context,
    private val id: Int,
    private val metadata: Boolean,
    private val load: suspend () -> WidgetSnapshot? = {
        (context.applicationContext as DailyFlowApplication).widgetStates.observeDate(LocalDate.now()).first { !it.loading }
    },
) : RemoteViewsService.RemoteViewsFactory {
    @Volatile private var tasks = emptyList<com.dailyflow.app.domain.TaskOccurrence>()

    override fun onCreate() = Unit
    override fun onDataSetChanged() {
        tasks = try {
            if (id <= 0 || !WidgetClickIntents.belongsToProvider(context, id)) emptyList()
            else runBlocking { withTimeoutOrNull(5_000) { load() } }?.let { frame ->
                if (frame.attention == null && !frame.error) frame.tasks else emptyList()
            }.orEmpty()
        } catch (_: RuntimeException) { emptyList() }
    }
    override fun onDestroy() { tasks = emptyList() }
    override fun getCount(): Int = tasks.size
    override fun getViewTypeCount(): Int = 1
    override fun getLoadingView(): RemoteViews? = null
    override fun hasStableIds(): Boolean = true
    override fun getItemId(position: Int): Long = tasks.getOrNull(position)?.let { task ->
        val uuid = runCatching { java.util.UUID.fromString(task.taskId) }.getOrNull()
        if (uuid != null) uuid.mostSignificantBits xor uuid.leastSignificantBits
        else task.taskId.fold(1125899906842597L) { value, c -> value * 31 + c.code }
    } ?: android.widget.AdapterView.INVALID_ROW_ID

    override fun getViewAt(position: Int): RemoteViews? {
        val task = tasks.getOrNull(position) ?: return null
        return RemoteViews(context.packageName, R.layout.widget_task_list_row).apply {
            setTextViewText(R.id.widget_task_title, task.title)
            setImageViewResource(R.id.widget_task_check, if (task.completed) R.drawable.ic_widget_done else R.drawable.ic_widget_empty)
            setContentDescription(R.id.widget_task_check, (if (task.completed) "撤销完成：" else "完成：") + task.title)
            if (task.decisionStamp != null) setOnClickFillInIntent(R.id.widget_task_check, WidgetClickIntents.rowFillIn(context, id, task))
            val details = if (metadata) widgetTaskMetadata(task) else ""
            setViewVisibility(R.id.widget_task_metadata, if (details.isBlank()) View.GONE else View.VISIBLE)
            setTextViewText(R.id.widget_task_metadata, details)
        }
    }
}
