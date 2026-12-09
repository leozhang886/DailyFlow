package com.dailyflow.app.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews
import com.dailyflow.app.DailyFlowApplication
import com.dailyflow.app.R
import com.dailyflow.app.calendar.CalendarWorkStatus
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

internal object K80NativeWidget {
    const val REFRESH = "com.dailyflow.app.WIDGET_K80_REFRESH"
    private val publication = Mutex()
    private val updateScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pages = mutableMapOf<Int, K80ListPage>()

    fun requestPage(context: Context, request: K80ListRequest, pending: BroadcastReceiver.PendingResult?) =
        requestPublication(context, request.widgetId, request, pending)

    fun requestRefresh(context: Context, id: Int, pending: BroadcastReceiver.PendingResult?) =
        requestPublication(context, id, null, pending)

    private fun requestPublication(
        context: Context, id: Int, page: K80ListRequest?, pending: BroadcastReceiver.PendingResult?,
    ) {
        val app = context.applicationContext
        updateScope.launch {
            try {
                withTimeout(8_000) { update(app, id, page) }
            } catch (_: TimeoutCancellationException) {
                K80RefreshTrace.record(app, "直接更新超时，转后台", id)
                WidgetUpdates.request(app)
            } catch (error: CancellationException) {
                throw error
            } catch (error: RuntimeException) {
                K80RefreshTrace.record(app, "直接更新失败，转后台", id, K80RefreshTrace.errorTypes(error))
                WidgetUpdates.request(app)
            } finally {
                pending?.finish()
            }
        }
    }

    suspend fun update(context: Context, id: Int, request: K80ListRequest? = null) = publication.withLock {
        if (!WidgetClickIntents.belongsToProvider(context, id) || id <= 0) return@withLock
        val app = context.applicationContext as DailyFlowApplication
        val today = LocalDate.now()
        K80RefreshTrace.record(app, "读取任务开始", id)
        val frame = checkNotNull(withTimeoutOrNull(4_000) {
            app.widgetStates.observeDate(today).first { !it.loading }
        }) { "Native widget snapshot timed out" }
        K80RefreshTrace.record(app, "任务读取完成", id,
            "日期 $today，任务 ${frame.tasks.size}，已完成 ${frame.completedCount}，" +
                "待确认 ${frame.pendingCalendarCount}，错误 ${frame.error}，阻断 ${frame.attention?.name ?: "无"}")
        val manager = AppWidgetManager.getInstance(context)
        if (pages.isNotEmpty()) {
            val provider = android.content.ComponentName(context, DailyTaskWidgetReceiver::class.java)
            pages.keys.retainAll(manager.getAppWidgetIds(provider).toSet())
        }
        val current = pages[id]?.takeIf { it.date == today }
        val position = when {
            request == null -> current?.start ?: 0
            request.widgetId != id || request.date != today -> return@withLock
            current == null -> 0 // The display cursor is rebuilt after an app process restart.
            !current.accepts(request) -> return@withLock
            else -> request.target
        }
        val result = render(context, id, frame, manager.getAppWidgetOptions(id), today, position,
            resetScroll = request != null)
        val page = result.page
        if (Build.VERSION.SDK_INT >= 31 && usesK80NativeWidget()) {
            val range = page?.let { "${it.start + 1}–${it.end}/${it.total}" } ?: "整批"
            K80RefreshTrace.record(app, "发送给系统", id,
                "$range，${K80LargeCollection.parcelBytes(result.views)} 字节，布局 ${result.views.layoutId}")
        }
        manager.updateAppWidget(id, result.views)
        K80RefreshTrace.record(app, "系统更新调用已返回", id)
        if (page == null) pages.remove(id) else pages[id] = page
        if (result.refreshService) WidgetTaskCollection.invalidate(context, id)
    }

    internal data class Publication(
        val views: RemoteViews, val refreshService: Boolean = false, val page: K80ListPage? = null,
    )

    internal fun render(
        context: Context, id: Int, frame: WidgetSnapshot, options: Bundle, today: LocalDate,
        position: Int = 0, resetScroll: Boolean = false,
        constrainLargeUpdates: Boolean = usesK80NativeWidget(),
    ): Publication {
        val healthy = !frame.loading && !frame.error && frame.attention == null
        val hasTasks = healthy && frame.tasks.isNotEmpty()
        val scale = context.resources.configuration.fontScale
        val narrow = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 240) < 240
        val compact = narrow || scale >= 2f
        val tightHeight = scale >= 2.5f && options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 280) < 260
        val showMetadata = !narrow && scale < 1.6f &&
            options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 280) >= 360
        // Give the host a fresh hierarchy on upgrade and empty-to-populated transitions.
        val layout = when {
            !usesK80NativeWidget() -> R.layout.widget_k80_native
            hasTasks -> R.layout.widget_k80_recovery_tasks
            else -> R.layout.widget_k80_recovery_status
        }
        val result = RemoteViews(context.packageName, layout)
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
            setViewVisibility(R.id.widget_k80_pager, View.GONE)
        }
        if (!hasTasks) return Publication(result)
        if (Build.VERSION.SDK_INT < 31) {
            return Publication(result, refreshService = WidgetTaskCollection.bind(
                result, context, id, showMetadata, frame.tasks, k80Compatibility = true, singleLayout = true,
            ))
        }
        if (WidgetTaskCollection.tryNativeInline(result, context, id, showMetadata, frame.tasks)) {
            return Publication(result)
        }
        // The regular collection is unchanged. Overflow on this Launcher is
        // sent in bounded pages so several hundred rows do not share an update.
        return if (constrainLargeUpdates) {
            K80LargeCollection.render(result, context, id, showMetadata, frame, position, resetScroll,
                budget = K80LargeCollection.K80_UPDATE_BUDGET, maxWholeRows = 128)
        } else {
            K80LargeCollection.render(result, context, id, showMetadata, frame, position, resetScroll)
        }
    }
}
