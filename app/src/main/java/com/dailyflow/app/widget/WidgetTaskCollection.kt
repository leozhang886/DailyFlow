package com.dailyflow.app.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Parcel
import android.view.View
import android.widget.RemoteViews
import android.widget.RemoteViewsService
import androidx.glance.GlanceId
import androidx.glance.appwidget.GlanceAppWidgetManager
import com.dailyflow.app.BuildConfig
import com.dailyflow.app.DailyFlowApplication
import com.dailyflow.app.R
import com.dailyflow.app.domain.TaskOccurrence
import java.time.LocalDate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

internal fun shouldUseK80CompatibilityService(
    debug: Boolean,
    sdk: Int,
    manufacturer: String,
    model: String,
): Boolean = debug && sdk == 37 && manufacturer.equals("Xiaomi", ignoreCase = true) && model == "24122RKC7C"

internal fun usesK80NativeWidget(): Boolean = shouldUseK80CompatibilityService(
    BuildConfig.DEBUG, Build.VERSION.SDK_INT, Build.MANUFACTURER, Build.MODEL,
)

internal object WidgetTaskCollection {
    fun adapterIntent(context: Context, id: Int, metadata: Boolean, k80Compatibility: Boolean = false): Intent {
        val uri = Uri.Builder().scheme("dailyflow").authority("widget-collection")
            .appendPath(id.toString()).appendPath(if (metadata) "detailed" else "compact")
        if (k80Compatibility) {
            // Keep this test delivery separate from any adapter the launcher cached before the update.
            uri.appendQueryParameter("transport", "k80-android17")
        }
        return Intent(context, WidgetTaskListService::class.java).setData(uri.build())
    }

    fun views(
        context: Context,
        id: Int,
        metadata: Boolean,
        tasks: List<TaskOccurrence> = emptyList(),
        k80Compatibility: Boolean = usesK80NativeWidget(),
        @androidx.annotation.LayoutRes rootLayout: Int = R.layout.widget_task_list,
    ): RemoteViews = RemoteViews(context.packageName, rootLayout).apply {
        bind(this, context, id, metadata, tasks, k80Compatibility)
    }

    /** Returns true when the publication needs a service-backed collection refresh. */
    @Suppress("DEPRECATION") // Keep all rows accessible when a collection exceeds the inline budget.
    fun bind(
        views: RemoteViews,
        context: Context,
        id: Int,
        metadata: Boolean,
        tasks: List<TaskOccurrence>,
        k80Compatibility: Boolean,
        singleLayout: Boolean = false,
    ): Boolean {
        val inline = (singleLayout || !k80Compatibility) && Build.VERSION.SDK_INT >= 31 && id > 0 &&
            WidgetInlineCollection.bind(views, context, id, metadata, tasks, singleLayout)
        if (!inline) {
            views.setRemoteAdapter(R.id.widget_task_list, adapterIntent(context, id, metadata, k80Compatibility))
        }
        bindRowTemplate(views, context, id)
        return !inline
    }

    @androidx.annotation.RequiresApi(31)
    fun tryNativeInline(
        views: RemoteViews, context: Context, id: Int, metadata: Boolean, tasks: List<TaskOccurrence>,
    ): Boolean {
        if (!WidgetInlineCollection.bind(views, context, id, metadata, tasks, singleLayout = true)) return false
        bindRowTemplate(views, context, id)
        return true
    }

    @androidx.annotation.RequiresApi(31)
    fun bindNativePage(
        views: RemoteViews, context: Context, id: Int, metadata: Boolean, tasks: List<TaskOccurrence>,
    ) {
        views.setRemoteAdapter(R.id.widget_task_list, WidgetInlineCollection.build(context, id, metadata, tasks))
        bindRowTemplate(views, context, id)
    }

    private fun bindRowTemplate(views: RemoteViews, context: Context, id: Int) {
        val mutable = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val template = PendingIntent.getBroadcast(context, 0, WidgetClickIntents.rowTemplate(context, id),
            PendingIntent.FLAG_UPDATE_CURRENT or mutable)
        views.setPendingIntentTemplate(R.id.widget_task_list, template)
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

@androidx.annotation.RequiresApi(31)
private object WidgetInlineCollection {
    // SizeMode.Exact may package more than one layout into the same Binder update.
    private const val UPDATE_BUDGET = 256 * 1024
    // Bound work on the Glance worker before measuring the parcel. Larger lists still use every row.
    private const val MAX_EAGER_ROWS = 128

    @Suppress("DEPRECATION")
    fun bind(
        views: RemoteViews,
        context: Context,
        id: Int,
        metadata: Boolean,
        tasks: List<TaskOccurrence>,
        singleLayout: Boolean,
    ): Boolean {
        if (tasks.isEmpty() || tasks.size > MAX_EAGER_ROWS) return false
        val budget = if (singleLayout) UPDATE_BUDGET else {
            val options = AppWidgetManager.getInstance(context).getAppWidgetOptions(id)
            val sizes = options.getParcelableArrayList<android.util.SizeF>(AppWidgetManager.OPTION_APPWIDGET_SIZES)
            UPDATE_BUDGET / (sizes?.size ?: 0).coerceAtLeast(2)
        }
        val collection = build(context, id, metadata, tasks)
        val parcel = Parcel.obtain()
        try {
            collection.writeToParcel(parcel, 0)
            if (parcel.dataSize() > budget) return false
            views.setRemoteAdapter(R.id.widget_task_list, collection)
            return true
        } finally {
            parcel.recycle()
        }
    }

    fun build(context: Context, id: Int, metadata: Boolean, tasks: List<TaskOccurrence>): RemoteViews.RemoteCollectionItems {
        val builder = RemoteViews.RemoteCollectionItems.Builder().setHasStableIds(false).setViewTypeCount(1)
        tasks.forEachIndexed { position, task ->
            builder.addItem(position.toLong(), widgetTaskRow(context, id, metadata, task))
        }
        return builder.build()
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
    @Volatile private var tasks = emptyList<TaskOccurrence>()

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
    // Android's Long ID cannot represent every task ID and occurrence date without collisions.
    // Positions are valid only for the current snapshot. Clicks carry the full occurrence identity.
    override fun hasStableIds(): Boolean = false
    override fun getItemId(position: Int): Long =
        if (position in tasks.indices) position.toLong() else android.widget.AdapterView.INVALID_ROW_ID

    override fun getViewAt(position: Int): RemoteViews? =
        tasks.getOrNull(position)?.let { widgetTaskRow(context, id, metadata, it) }
}

private fun widgetTaskRow(context: Context, id: Int, metadata: Boolean, task: TaskOccurrence): RemoteViews =
    RemoteViews(context.packageName, R.layout.widget_task_list_row).apply {
        setTextViewText(R.id.widget_task_title, task.title)
        setOnClickFillInIntent(R.id.widget_task_title, WidgetClickIntents.detailFillIn(id, task))
        setImageViewResource(R.id.widget_task_check, if (task.completed) R.drawable.ic_widget_done else R.drawable.ic_widget_empty)
        setContentDescription(R.id.widget_task_check, (if (task.completed) "撤销完成：" else "完成：") + task.title)
        if (task.decisionStamp != null) setOnClickFillInIntent(R.id.widget_task_check, WidgetClickIntents.rowFillIn(context, id, task))
        val details = if (metadata) widgetTaskMetadata(task) else ""
        setViewVisibility(R.id.widget_task_metadata, if (details.isBlank()) View.GONE else View.VISIBLE)
        setTextViewText(R.id.widget_task_metadata, details)
    }
