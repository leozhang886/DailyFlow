package com.dailyflow.app.widget.diagnostic

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.widget.AdapterView
import android.widget.RemoteViews
import android.widget.RemoteViewsService
import java.time.LocalDate
import kotlinx.coroutines.runBlocking

class WidgetDiagnosticService : RemoteViewsService() {
    override fun onCreate() {
        super.onCreate()
        WidgetDiagnosticJournal.from(this).trace(null, DiagnosticProbe.PANEL, DiagnosticEvent.SERVICE_CREATED)
    }

    override fun onGetViewFactory(intent: Intent): RemoteViewsFactory {
        val parts = intent.data?.takeIf { it.scheme == "dailyflow" && it.authority == "widget-diagnostic" }
            ?.pathSegments.orEmpty()
        val id = parts.getOrNull(0)?.toIntOrNull()
        val token = parts.getOrNull(1)?.takeIf { it.matches(Regex("[0-9a-f-]{16}")) }
        val probe = DiagnosticProbe.entries.firstOrNull { it != DiagnosticProbe.PANEL && it.name == parts.getOrNull(2) }
        val valid = parts.size == 3 && id != null && id > 0 && token != null && probe != null &&
            AppWidgetManager.getInstance(this).getAppWidgetInfo(id)?.provider == WidgetDiagnosticProvider.component(this)
        val sample = if (valid) DiagnosticSample(requireNotNull(id), requireNotNull(token)) else null
        val journal = WidgetDiagnosticJournal.from(this)
        journal.trace(sample, probe ?: DiagnosticProbe.PANEL,
            if (valid) DiagnosticEvent.FACTORY_REQUESTED else DiagnosticEvent.ERROR,
            detail = if (valid) null else "invalid_adapter_identity")
        return WidgetDiagnosticFactory(applicationContext, sample, probe ?: DiagnosticProbe.PANEL)
    }
}

internal class WidgetDiagnosticFactory(
    private val context: Context,
    private val sample: DiagnosticSample?,
    private val probe: DiagnosticProbe,
) : RemoteViewsService.RemoteViewsFactory {
    private val journal = WidgetDiagnosticJournal.from(context)
    @Volatile private var titles: List<String> = emptyList()

    private fun log(event: DiagnosticEvent, value: Int? = null, detail: String? = null) =
        journal.trace(sample, probe, event, value, detail)

    override fun onCreate() {
        log(DiagnosticEvent.FACTORY_CREATED)
    }

    override fun onDataSetChanged() {
        titles = try {
            when {
                sample == null -> emptyList()
                probe == DiagnosticProbe.FIXED -> (1..5).map { "COLLECTION TEST 0$it" }
                else -> loadRealRows()
            }
        } catch (error: RuntimeException) {
            log(DiagnosticEvent.ERROR, detail = error.javaClass.simpleName)
            emptyList()
        }
        log(DiagnosticEvent.FACTORY_REFRESHED, titles.size)
    }

    private fun loadRealRows(): List<String> {
        log(DiagnosticEvent.SNAPSHOT_READ)
        val frame = runBlocking { diagnosticSnapshot(context, LocalDate.now()) }
        if (frame == null) {
            log(DiagnosticEvent.SNAPSHOT_TIMEOUT)
            return emptyList()
        }
        if (frame.error || frame.attention != null) {
            log(DiagnosticEvent.SNAPSHOT_BLOCKED, detail = frame.attention?.name)
            return emptyList()
        }
        log(DiagnosticEvent.SNAPSHOT_READY, frame.tasks.size)
        return frame.tasks.map { it.title }
    }

    override fun getCount(): Int = titles.size.also { log(DiagnosticEvent.GET_COUNT, it) }
    override fun getViewTypeCount() = 1
    override fun hasStableIds() = false
    override fun getItemId(position: Int) = if (position in titles.indices) position.toLong() else AdapterView.INVALID_ROW_ID
    override fun getLoadingView(): RemoteViews? = null

    override fun getViewAt(position: Int): RemoteViews? {
        log(DiagnosticEvent.ROW_REQUESTED, position)
        val title = titles.getOrNull(position)
        if (title == null) {
            log(DiagnosticEvent.ROW_MISSING, position)
            return null
        }
        return try {
            diagnosticRow(context, title).also { log(DiagnosticEvent.ROW_RETURNED, position) }
        } catch (error: RuntimeException) {
            log(DiagnosticEvent.ERROR, position, error.javaClass.simpleName)
            null
        }
    }

    override fun onDestroy() {
        titles = emptyList()
        log(DiagnosticEvent.FACTORY_DESTROYED)
    }
}
