package com.dailyflow.app.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews
import com.dailyflow.app.DailyFlowApplication
import com.dailyflow.app.R
import com.dailyflow.app.calendar.CalendarWorkStatus
import java.time.LocalDate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

internal object K80NativeWidget {
    const val REFRESH = "com.dailyflow.app.WIDGET_K80_REFRESH"
    private val publication = Mutex()

    suspend fun update(context: Context, id: Int) = publication.withLock {
        if (!WidgetClickIntents.belongsToProvider(context, id) || id <= 0) return@withLock
        val app = context.applicationContext as DailyFlowApplication
        val today = LocalDate.now()
        val frame = checkNotNull(withTimeoutOrNull(4_000) {
            app.widgetStates.observeDate(today).first { !it.loading }
        }) { "Native widget snapshot timed out" }
        val manager = AppWidgetManager.getInstance(context)
        val publication = render(context, id, frame, manager.getAppWidgetOptions(id), today)
        manager.updateAppWidget(id, publication.views)
        if (publication.refreshService) WidgetTaskCollection.invalidate(context, id)
    }

    internal data class Publication(val views: RemoteViews, val refreshService: Boolean)

    internal fun render(context: Context, id: Int, frame: WidgetSnapshot, options: Bundle, today: LocalDate): Publication {
        val healthy = !frame.loading && !frame.error && frame.attention == null
        val hasTasks = healthy && frame.tasks.isNotEmpty()
        val scale = context.resources.configuration.fontScale
        val narrow = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 240) < 240
        val compact = narrow || scale >= 2f
        val tightHeight = scale >= 2.5f && options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 280) < 260
        val showMetadata = !narrow && scale < 1.6f &&
            options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 280) >= 360
        val result = RemoteViews(context.packageName, R.layout.widget_k80_native)
        // Submit the same snapshot for the header and collection in a single top-level update.
        val refreshService = hasTasks && WidgetTaskCollection.bind(
            result, context, id, showMetadata, frame.tasks, k80Compatibility = true, singleLayout = true,
        )

        val date = frame.date
        val weekday = "周" + listOf("一", "二", "三", "四", "五", "六", "日")[date.dayOfWeek.value - 1]
        val dateText = when {
            compact && date.year == today.year -> "${date.monthValue}/${date.dayOfMonth}"
            compact -> "${date.year}\n${date.monthValue}/${date.dayOfMonth}"
            else -> "$date $weekday"
        }
        val ratio = "${frame.completedCount}/${frame.tasks.size}"
        val summary = when {
            frame.loading -> "加载中…"
            !healthy -> "计数暂不可用"
            compact -> ratio
            frame.pendingCalendarCount > 0 -> "$ratio · 待确认 ${frame.pendingCalendarCount}"
            else -> "已完成 ${frame.completedCount} / ${frame.tasks.size}"
        }
        val status = when {
            frame.loading -> "正在加载今日任务…"
            frame.attention != null -> frame.attention.message
            frame.error -> "暂时无法读取任务，请点刷新重试"
            frame.pendingCalendarCount > 0 -> "有待确认的日历任务"
            else -> "今天暂无任务"
        }
        val calendarText = if (healthy && showMetadata) frame.calendar?.let { calendar ->
            listOfNotNull(
                calendar.holidayName?.takeIf { calendar.statutoryHoliday == true }?.let { "法定节日 $it" },
                when (calendar.personalWorkStatus) {
                    CalendarWorkStatus.WORK -> "个人工作日"
                    CalendarWorkStatus.REST -> "个人休息日"
                    else -> null
                },
            ).joinToString(" · ")
        }.orEmpty() else ""

        val home = PendingIntent.getActivity(context, id, WidgetNavigation.homeIntent(context),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val refresh = PendingIntent.getBroadcast(context, id,
            Intent(context, DailyTaskWidgetReceiver::class.java).setAction(REFRESH)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        result.apply {
            setTextViewText(R.id.widget_k80_date, dateText)
            setContentDescription(R.id.widget_k80_date, "$date $weekday")
            setTextViewText(R.id.widget_k80_summary, summary)
            if (compact && healthy && frame.pendingCalendarCount > 0) {
                setContentDescription(R.id.widget_k80_summary, "$summary · 待确认 ${frame.pendingCalendarCount}")
            }
            if (compact) setTextViewTextSize(R.id.widget_k80_date, android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
            setViewVisibility(R.id.widget_k80_open, if (tightHeight && hasTasks) View.GONE else View.VISIBLE)
            setTextViewText(R.id.widget_k80_status, status)
            setViewVisibility(R.id.widget_k80_status, if (hasTasks) View.GONE else View.VISIBLE)
            setViewVisibility(R.id.widget_task_list, if (hasTasks) View.VISIBLE else View.GONE)
            setTextViewText(R.id.widget_k80_calendar, calendarText)
            setViewVisibility(R.id.widget_k80_calendar, if (calendarText.isEmpty()) View.GONE else View.VISIBLE)
            setProgressBar(R.id.widget_k80_progress, frame.tasks.size.coerceAtLeast(1), frame.completedCount, false)
            setViewVisibility(R.id.widget_k80_progress, if (hasTasks) View.VISIBLE else View.GONE)
            setOnClickPendingIntent(R.id.widget_k80_refresh, refresh)
            setOnClickPendingIntent(R.id.widget_k80_date, home)
            setOnClickPendingIntent(R.id.widget_k80_open, home)
        }
        return Publication(result, refreshService)
    }
}
