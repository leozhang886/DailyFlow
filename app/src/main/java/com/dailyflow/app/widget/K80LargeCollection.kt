package com.dailyflow.app.widget

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Parcel
import android.view.View
import android.widget.RemoteViews
import androidx.annotation.RequiresApi
import com.dailyflow.app.R
import java.time.LocalDate
import java.util.UUID

internal data class K80ListRequest(val widgetId: Int, val date: LocalDate, val token: String, val target: Int) {
    private fun uri() = Uri.Builder().scheme("dailyflow").authority("widget-page")
        .appendPath(widgetId.toString()).appendPath(date.toString()).appendPath(token)
        .appendPath(target.toString()).build()

    fun intent(context: Context) = Intent(context, DailyTaskWidgetReceiver::class.java).setAction(ACTION).setData(uri())

    companion object {
        const val ACTION = "com.dailyflow.app.WIDGET_K80_PAGE"
        private val tokenPattern = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

        fun decode(context: Context, intent: Intent): K80ListRequest? {
            if (intent.action != ACTION || intent.component != ComponentName(context, DailyTaskWidgetReceiver::class.java)) {
                return null
            }
            val data = intent.data ?: return null
            if (data.toString().length > 150) return null
            val parts = data.pathSegments
            if (parts.size != 4 || !tokenPattern.matches(parts[2])) return null
            val id = parts[0].toIntOrNull()?.takeIf { it > 0 } ?: return null
            val date = runCatching { LocalDate.parse(parts[1]) }.getOrNull() ?: return null
            val target = parts[3].toIntOrNull()?.takeIf { it >= 0 } ?: return null
            val result = K80ListRequest(id, date, parts[2], target)
            return result.takeIf { data == it.uri() && WidgetClickIntents.belongsToProvider(context, id) }
        }
    }
}

internal data class K80ListPage(
    val date: LocalDate,
    val token: String,
    val start: Int,
    val end: Int,
    val total: Int,
) {
    val previous get() = (start - 1).takeIf { it >= 0 }
    val next get() = end.takeIf { it < total }
    fun accepts(request: K80ListRequest): Boolean =
        date == request.date && token == request.token && (request.target == previous || request.target == next)
}

@RequiresApi(31)
internal object K80LargeCollection {
    // Limit the entire update, with headroom for the shared Binder transaction buffer.
    const val UPDATE_BUDGET = 640 * 1024
    const val K80_UPDATE_BUDGET = 320 * 1024
    private const val MAX_WHOLE_TRIAL_ROWS = 768
    private const val PAGE_ROWS = 128

    fun render(
        base: RemoteViews,
        context: Context,
        id: Int,
        metadata: Boolean,
        frame: WidgetSnapshot,
        position: Int,
        resetScroll: Boolean,
        budget: Int = UPDATE_BUDGET,
        maxWholeRows: Int = MAX_WHOLE_TRIAL_ROWS,
    ): K80NativeWidget.Publication {
        val tasks = frame.tasks
        fun content(start: Int, end: Int, page: K80ListPage?) = RemoteViews(base).apply {
            WidgetTaskCollection.bindNativePage(this, context, id, metadata, tasks.subList(start, end))
            if (page != null) showPager(context, id, page)
            if (resetScroll) setScrollPosition(R.id.widget_task_list, 0)
        }

        if (tasks.size <= maxWholeRows) {
            val full = content(0, tasks.size, null)
            if (parcelBytes(full) <= budget) return K80NativeWidget.Publication(full)
        }

        val token = UUID.randomUUID().toString()
        val index = position.coerceIn(0, tasks.lastIndex)
        var start = index / PAGE_ROWS * PAGE_ROWS
        var end = start + minOf(PAGE_ROWS, tasks.size - start)
        while (true) {
            val page = K80ListPage(frame.date, token, start, end, tasks.size)
            val views = content(start, end, page)
            // Reserve the same scroll-reset action for both rebuilds and navigation.
            val measured = if (resetScroll) views else RemoteViews(views).apply {
                setScrollPosition(R.id.widget_task_list, 0)
            }
            if (parcelBytes(measured) <= budget) return K80NativeWidget.Publication(views, page = page)
            check(end - start > 1) { "A widget row exceeds the update budget" }
            val middle = start + (end - start) / 2
            if (index < middle) end = middle else start = middle
        }
    }

    internal fun parcelBytes(views: RemoteViews): Int {
        val parcel = Parcel.obtain()
        return try {
            views.writeToParcel(parcel, 0)
            parcel.dataSize()
        } finally {
            parcel.recycle()
        }
    }

    private fun RemoteViews.showPager(context: Context, id: Int, page: K80ListPage) {
        setViewVisibility(R.id.widget_k80_pager, View.VISIBLE)
        // The range replaces the footer only on paged lists to preserve the scrolling viewport.
        setViewVisibility(R.id.widget_k80_open, View.GONE)
        setTextViewText(R.id.widget_k80_range, context.getString(
            R.string.widget_k80_task_range, page.start + 1, page.end, page.total,
        ))
        fun button(viewId: Int, target: Int?) {
            setViewVisibility(viewId, if (target == null) View.INVISIBLE else View.VISIBLE)
            val intent = target?.let { K80ListRequest(id, page.date, page.token, it).intent(context) }
            val pending = intent?.let {
                PendingIntent.getBroadcast(context, id, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
            }
            setOnClickPendingIntent(viewId, pending)
        }
        button(R.id.widget_k80_previous, page.previous)
        button(R.id.widget_k80_next, page.next)
    }
}
