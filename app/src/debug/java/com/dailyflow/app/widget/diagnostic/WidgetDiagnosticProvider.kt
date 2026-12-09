package com.dailyflow.app.widget.diagnostic

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Parcel
import android.widget.RemoteViews
import androidx.annotation.RequiresApi
import com.dailyflow.app.DailyFlowApplication
import com.dailyflow.app.R
import com.dailyflow.app.widget.WidgetSnapshot
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

class WidgetDiagnosticProvider : AppWidgetProvider() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_REFRESH) {
            enqueue(context, ids(context), "manual")
        } else {
            super.onReceive(context, intent)
        }
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) =
        enqueue(context, ids, "provider")

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) =
        enqueue(context, intArrayOf(id), "resize")

    private fun enqueue(context: Context, ids: IntArray, reason: String) {
        if (ids.isEmpty()) return
        val app = context.applicationContext
        val pending = goAsync()
        scope.launch {
            try {
                withTimeoutOrNull(7_500) {
                    deliveryLock.withLock { publishDiagnostics(app, ids, reason) }
                }
            } finally {
                pending?.finish()
            }
        }
    }

    companion object {
        private const val ACTION_REFRESH = "com.dailyflow.app.widget.DIAGNOSTIC_REFRESH"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val deliveryLock = Mutex()

        internal fun component(context: Context) = ComponentName(context, WidgetDiagnosticProvider::class.java)
        internal fun ids(context: Context): IntArray = AppWidgetManager.getInstance(context).getAppWidgetIds(component(context))
        internal fun refresh(context: Context) {
            context.sendBroadcast(Intent(context, WidgetDiagnosticProvider::class.java).setAction(ACTION_REFRESH))
        }
    }
}

@Suppress("DEPRECATION") // The fixed control deliberately exercises the service adapter.
internal suspend fun publishDiagnostics(context: Context, ids: IntArray, reason: String) {
    val manager = AppWidgetManager.getInstance(context)
    val journal = WidgetDiagnosticJournal.from(context)
    val samples = ids.distinct()
        .filter { it > 0 && manager.getAppWidgetInfo(it)?.provider == WidgetDiagnosticProvider.component(context) }
        .map { journal.begin(it, reason) }
    if (samples.isEmpty()) return
    val date = LocalDate.now()
    samples.forEach { journal.trace(it, DiagnosticProbe.REAL, DiagnosticEvent.SNAPSHOT_READ) }
    var reasonIfMissing = "timeout"
    val frame = try {
        diagnosticSnapshot(context, date)
    } catch (error: Exception) {
        if (error is CancellationException) throw error
        reasonIfMissing = "read_error"
        samples.forEach { journal.trace(it, DiagnosticProbe.REAL, DiagnosticEvent.ERROR, detail = error.javaClass.simpleName) }
        null
    }
    samples.forEach { sample ->
        val snapshotEvent = when {
            frame == null && reasonIfMissing == "timeout" -> DiagnosticEvent.SNAPSHOT_TIMEOUT
            frame == null || frame.error || frame.attention != null -> DiagnosticEvent.SNAPSHOT_BLOCKED
            else -> DiagnosticEvent.SNAPSHOT_READY
        }
        journal.trace(sample, DiagnosticProbe.REAL, snapshotEvent, frame?.tasks?.size, frame?.attention?.name)
        try {
            var panel = try {
                diagnosticPanel(context, sample, frame, date, reasonIfMissing)
            } catch (error: RuntimeException) {
                journal.trace(sample, DiagnosticProbe.REAL, DiagnosticEvent.ERROR, detail = error.javaClass.simpleName)
                diagnosticPanel(context, sample, null, date, "build_error")
            }
            journal.trace(sample, DiagnosticProbe.PANEL, DiagnosticEvent.REMOTE_VIEWS_BUILT, detail = "static")
            journal.trace(sample, DiagnosticProbe.FIXED, DiagnosticEvent.REMOTE_VIEWS_BUILT, 5, DiagnosticTransport.SERVICE.name)
            journal.trace(sample, DiagnosticProbe.REAL, DiagnosticEvent.REMOTE_VIEWS_BUILT, frame?.tasks?.size, panel.real.name)
            panel.inlineParcelBytes?.let {
                journal.trace(sample, DiagnosticProbe.REAL, DiagnosticEvent.PAYLOAD_BYTES, it)
            }
            try {
                manager.updateAppWidget(sample.widgetId, panel.views)
            } catch (error: RuntimeException) {
                if (panel.real == DiagnosticTransport.NONE) throw error
                journal.trace(sample, DiagnosticProbe.PANEL, DiagnosticEvent.ERROR,
                    detail = "combined_submit_" + error.javaClass.simpleName)
                panel = diagnosticPanel(context, sample, null, date, "submit_error")
                manager.updateAppWidget(sample.widgetId, panel.views)
            }
            journal.trace(sample, DiagnosticProbe.PANEL, DiagnosticEvent.UPDATE_SUBMITTED, detail = panel.real.name)
            manager.notifyAppWidgetViewDataChanged(sample.widgetId, R.id.diagnostic_fixed)
            journal.trace(sample, DiagnosticProbe.FIXED, DiagnosticEvent.REFRESH_REQUESTED)
            if (panel.real == DiagnosticTransport.SERVICE) {
                manager.notifyAppWidgetViewDataChanged(sample.widgetId, R.id.diagnostic_real)
                journal.trace(sample, DiagnosticProbe.REAL, DiagnosticEvent.REFRESH_REQUESTED)
            }
        } catch (error: RuntimeException) {
            journal.trace(sample, DiagnosticProbe.PANEL, DiagnosticEvent.ERROR, detail = error.javaClass.simpleName)
        }
    }
}

internal suspend fun diagnosticSnapshot(context: Context, date: LocalDate): WidgetSnapshot? =
    withTimeoutOrNull(3_000) {
        (context.applicationContext as DailyFlowApplication).widgetStates.observeDate(date).first { !it.loading }
    }

internal const val DIAGNOSTIC_INLINE_BYTE_BUDGET = 128 * 1024
internal data class DiagnosticPanel(
    val views: RemoteViews,
    val real: DiagnosticTransport,
    val inlineParcelBytes: Int?,
)

@Suppress("DEPRECATION")
internal fun diagnosticPanel(
    context: Context,
    sample: DiagnosticSample,
    frame: WidgetSnapshot?,
    date: LocalDate,
    missingReason: String = "timeout",
): DiagnosticPanel {
    val views = RemoteViews(context.packageName, R.layout.widget_diagnostic_panel)
    views.setOnClickPendingIntent(R.id.diagnostic_open, PendingIntent.getActivity(
        context, sample.widgetId, Intent(context, WidgetDiagnosticActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    ))
    views.setTextViewText(R.id.diagnostic_fixed_label, "B · 固定集合（应有 5 条）")
    views.setRemoteAdapter(R.id.diagnostic_fixed, diagnosticServiceIntent(context, sample, DiagnosticProbe.FIXED))
    val status = when {
        frame == null -> when (missingReason) {
            "timeout" -> "读取超时"
            "build_error" -> "列表构建失败"
            "submit_error" -> "列表提交失败"
            else -> "读取失败"
        }
        frame.error || frame.attention != null -> "当前不可读"
        else -> "${frame.tasks.size} 条"
    }
    var real = DiagnosticTransport.NONE
    var inlineParcelBytes: Int? = null
    if (frame != null && !frame.error && frame.attention == null && frame.tasks.isNotEmpty()) {
        if (Build.VERSION.SDK_INT >= 31) inlineParcelBytes = DiagnosticInlineRows.bind(views, context, frame)
        real = if (inlineParcelBytes != null && inlineParcelBytes <= DIAGNOSTIC_INLINE_BYTE_BUDGET) {
            DiagnosticTransport.INLINE
        } else {
            views.setRemoteAdapter(R.id.diagnostic_real, diagnosticServiceIntent(context, sample, DiagnosticProbe.REAL))
            DiagnosticTransport.SERVICE
        }
    }
    val transport = when (real) {
        DiagnosticTransport.NONE -> ""
        DiagnosticTransport.INLINE -> " · 直传"
        DiagnosticTransport.SERVICE -> " · 服务"
    }
    views.setTextViewText(R.id.diagnostic_real_label, "C · $date · $status$transport")
    return DiagnosticPanel(views, real, inlineParcelBytes)
}

@RequiresApi(31)
private object DiagnosticInlineRows {
    private const val MAX_ROWS = 128

    @Suppress("DEPRECATION")
    fun bind(views: RemoteViews, context: Context, frame: WidgetSnapshot): Int? {
        if (frame.tasks.size > MAX_ROWS) return null
        val builder = RemoteViews.RemoteCollectionItems.Builder().setHasStableIds(false).setViewTypeCount(1)
        frame.tasks.forEachIndexed { index, task ->
            builder.addItem(index.toLong(), diagnosticRow(context, task.title))
        }
        val items = builder.build()
        val parcel = Parcel.obtain()
        try {
            items.writeToParcel(parcel, 0)
            val bytes = parcel.dataSize()
            if (bytes <= DIAGNOSTIC_INLINE_BYTE_BUDGET) views.setRemoteAdapter(R.id.diagnostic_real, items)
            return bytes
        } finally {
            parcel.recycle()
        }
    }
}

internal fun diagnosticServiceIntent(context: Context, sample: DiagnosticSample, probe: DiagnosticProbe): Intent =
    Intent(context, WidgetDiagnosticService::class.java).setData(Uri.Builder().scheme("dailyflow")
        .authority("widget-diagnostic").appendPath(sample.widgetId.toString()).appendPath(sample.token)
        .appendPath(probe.name).build())

internal fun diagnosticRow(context: Context, title: String): RemoteViews =
    RemoteViews(context.packageName, R.layout.widget_diagnostic_row).apply {
        setTextViewText(R.id.diagnostic_row_title, title)
    }
