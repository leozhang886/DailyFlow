package com.dailyflow.app.widget

import android.content.Context
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.*
import androidx.glance.action.*
import androidx.glance.appwidget.*
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.action.actionSendBroadcast
import androidx.glance.layout.*
import androidx.glance.text.*
import androidx.glance.semantics.contentDescription
import androidx.glance.semantics.semantics
import androidx.glance.color.ColorProvider
import com.dailyflow.app.DailyFlowApplication
import com.dailyflow.app.R
import com.dailyflow.app.domain.TaskOccurrence
import java.time.LocalDate
import kotlin.math.floor

private val ink = ColorProvider(day = Color(0xFF172033), night = Color(0xFFF1F5F9))
private val muted = ColorProvider(day = Color(0xFF475569), night = Color(0xFFCBD5E1))
private val surface = ColorProvider(day = Color(0xFFF5F7FF), night = Color(0xFF182131))
private val accent = ColorProvider(day = Color(0xFF2454C5), night = Color(0xFFAAC7FF))

class DailyTaskWidget : GlanceAppWidget(errorUiLayout = R.layout.widget_error) {
    override val sizeMode = SizeMode.Responsive(setOf(DpSize(180.dp, 200.dp), DpSize(240.dp, 280.dp), DpSize(320.dp, 380.dp), DpSize(420.dp, 520.dp)))
    override val stateDefinition = null
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val snapshots = (context.applicationContext as DailyFlowApplication).widgetStates.states
        provideContent {
            val state by snapshots.collectAsState(WidgetSnapshot(LocalDate.now(), loading = true))
            DailyWidgetContent(state)
        }
    }
}

@Composable
internal fun DailyWidgetContent(state: WidgetSnapshot, today: LocalDate = LocalDate.now()) {
    val context = LocalContext.current
    val size = LocalSize.current
    val scale = context.resources.configuration.fontScale
    val compact = size.width.value < 240
    val shortDate = compact || size.height.value < 260
    val layout = widgetLayoutPolicy(size.width.value, size.height.value, scale)
    val widgetId = runCatching { GlanceAppWidgetManager(context).getAppWidgetId(LocalGlanceId.current) }.getOrDefault(0)
    val showMetadata = !compact && size.height.value >= 360 && scale < 1.6f
    val measure = WidgetTextLayout(context)
    val widthPx = measure.px(size.width.value) - 2 * measure.px(12f)
    val heightPx = measure.px(size.height.value) - 2 * measure.px(12f)
    val headerWidth = widthPx - measure.px(48f)
    val fullDate = state.date.toString()
    val sameYear = state.date.year == today.year
    val compactDateLabel = if (sameYear) "${state.date.monthValue}/${state.date.dayOfMonth}" else fullDate
    val date = if (shortDate) compactDateLabel else fullDate
    val compactDateLines = if (sameYear) 1 else 2
    val dateLines = if (shortDate) compactDateLines else 2
    val headerDate = measure.measure(date, layout.dateFontSize, headerWidth, dateLines, bold = true)
    val brandHeight = if (layout.showBrand) measure.measure("DailyFlow", 12f, headerWidth, 1).heightPx else 0
    val headerHeight = maxOf(measure.px(48f), brandHeight + headerDate.heightPx)
    val attention = state.attention != null || state.error
    val healthy = !state.loading && !attention
    val compactCompletion = state.allCompleted && scale > 1f
    val footerHeight = measure.px(layout.footerHeight)
    val shortOpen = if (scale >= 2.5f) "打开全部" else "打开 App"
    fun footer(text: String) = measure.measure(text, 12f, widthPx, 2)
    fun fitsFooter(text: WidgetMeasuredText) = text.complete && text.heightPx <= footerHeight
    val statusFooter = when {
        attention && scale < 2.5f -> footer("打开 App 处理").takeIf(::fitsFooter)
        state.allCompleted && !compactCompletion -> footer("今日任务已完成 · 打开 App").takeIf(::fitsFooter)
        else -> null
    }
    val safeFooter = listOf(shortOpen, "打开全部", "打开")
        .asSequence().map(::footer).firstOrNull(::fitsFooter) ?: footer("打开")
    val reservedFooter = measure.heightDp(maxOf(footerHeight, safeFooter.heightPx))
    val baseSpace = heightPx - measure.px(reservedFooter) - measure.px(4f)
    val statusMessage = when {
        state.loading -> "正在加载今日任务…"
        state.attention != null -> state.attention.message
        state.error -> "暂时无法读取任务，请点刷新重试"
        state.tasks.isEmpty() && state.pendingCalendarCount == 0 -> "今天暂无任务，点此打开 App 添加"
        else -> null
    }
    val shortStatus = when {
        state.loading -> "加载中…"
        state.attention == WidgetAttention.RESTORE_PENDING -> "待同步"
        attention -> "需处理"
        else -> "暂无任务"
    }
    val progressHeight = measure.px(2f) + measure.px(4f)
    val pending = state.pendingCalendarCount
    val pendingSummary = if (pending == 0) null else {
        val count = "${state.completedCount}/${state.tasks.size}"
        listOf("$count · 待确认 $pending", "$count\n待确认 $pending", "$count\n待确认", "待确认")
            .asSequence().map { measure.measure(it, 13f, widthPx, 2) }.first { it.complete || it.text == "待确认" }
    }
    val normalSummary = when {
        healthy && pendingSummary != null -> pendingSummary
        state.loading -> measure.measure(shortStatus, 13f, widthPx, 1)
        attention -> measure.measure("计数暂不可用", 13f, widthPx, 1)
        compactCompletion || (state.allCompleted && statusFooter == null) -> measure.measure("全部完成", 13f, widthPx, 1)
        else -> taskCountLabel(state.completedCount, state.tasks.size, layout.showBrand, compact && scale >= 2f, measure, widthPx)
    }
    val statusBody = statusMessage?.let { measure.measure(it, 14f, widthPx, 8) }
        ?.takeIf { it.complete && it.heightPx <= baseSpace - headerHeight - normalSummary.heightPx - if (healthy) progressHeight else 0 }
    val summary = if (statusMessage != null && (statusBody == null || !normalSummary.complete)) {
        measure.measure(shortStatus, 13f, widthPx, 1)
    } else {
        normalSummary
    }
    val showHeader = headerDate.complete && headerHeight + summary.heightPx <= baseSpace
    val compactFooterGap = 2.dp
    fun compactFooter(padding: Float): Pair<WidgetMeasuredText, WidgetMeasuredText> {
        val width = measure.px(size.width.value) - 2 * measure.px(padding)
        fun pair(action: String): Pair<WidgetMeasuredText, WidgetMeasuredText> {
            val open = measure.measure(action, 12f, width, 1)
            val dateWidth = width - open.textWidthPx - measure.px(compactFooterGap.value)
            val label = measure.measure(compactDateLabel, 12f, dateWidth, compactDateLines)
            return label to open
        }
        return listOfNotNull(statusFooter?.text, safeFooter.text, "打开 App", "打开").distinct()
            .asSequence().map(::pair).firstOrNull { (label, open) -> label.complete && open.complete }
            ?: pair("打开")
    }
    val paddedFooter = if (showHeader) null else compactFooter(4f)
    val horizontalPadding = when {
        paddedFooter == null -> 12.dp
        paddedFooter.first.complete -> 4.dp
        else -> 0.dp
    }
    val compactFooter = if (paddedFooter?.first?.complete == false) compactFooter(0f) else paddedFooter
    val footerSize = compactFooter?.let { (label, open) ->
        maxOf(reservedFooter, measure.heightDp(maxOf(label.heightPx, open.heightPx)))
    } ?: reservedFooter
    // A two-line date may need the space otherwise used for decorative margins.
    val verticalPadding = if (footerSize > reservedFooter) {
        val occupied = measure.heightDp(summary.heightPx + measure.px(footerSize))
        floor((size.height.value - occupied) / 2f).coerceIn(0f, 12f)
    } else 12f
    val afterText = measure.px(size.height.value) - 2 * measure.px(verticalPadding) -
        measure.px(footerSize) - summary.heightPx - if (showHeader) headerHeight else 0
    val sectionGap = if (afterText >= measure.px(4f)) 4.dp else 0.dp
    val afterSummary = afterText - measure.px(sectionGap.value)
    val showProgress = healthy && progressHeight <= afterSummary
    val contentSpace = afterSummary - if (showProgress) progressHeight else 0
    val dateContext = state.calendar?.let { calendar ->
        listOfNotNull(
            calendar.holidayName?.takeIf { calendar.statutoryHoliday == true }?.let { "法定节日 $it" },
            when (calendar.personalWorkStatus) {
                com.dailyflow.app.calendar.CalendarWorkStatus.WORK -> "个人工作日"
                com.dailyflow.app.calendar.CalendarWorkStatus.REST -> "个人休息日"
                else -> null
            },
        ).joinToString(" · ")
    }.orEmpty()
    val dateContextLine = if (healthy && showMetadata && dateContext.isNotBlank())
        measure.measure(dateContext, 11f, widthPx, 1).takeIf { it.complete && it.heightPx + measure.px(48f) <= contentSpace }
    else null
    val rowSpace = contentSpace - (dateContextLine?.heightPx ?: 0)
    val rows = if (statusMessage == null) {
        measureTaskRows(state.tasks, layout, showMetadata, measure, headerWidth, rowSpace)
    } else {
        emptyList()
    }
    val hidden = state.tasks.size - rows.size
    val footerLabel = statusFooter ?: when {
        scale >= 2.5f || attention || state.allCompleted || hidden <= 0 -> safeFooter
        !layout.showBrand && scale > 1f -> footer("打开全部").takeIf(::fitsFooter) ?: safeFooter
        else -> {
            val label = if (layout.showBrand) "还有 $hidden 项 · 打开全部" else "打开全部 · ${state.tasks.size} 项"
            footer(label).takeIf(::fitsFooter) ?: footer("打开全部").takeIf(::fitsFooter) ?: safeFooter
        }
    }
    val dateSemantics = GlanceModifier.semantics {
        contentDescription = if (dateContext.isBlank()) fullDate else "$fullDate · $dateContext"
    }
    val openAction = GlanceModifier.clickable(actionStartActivity(WidgetNavigation.homeIntent(context)))
        .semantics { contentDescription = if (attention) "打开 App 处理" else footerLabel.text }
    Column(GlanceModifier.fillMaxSize().appWidgetBackground().background(surface)
        .padding(horizontal = horizontalPadding, vertical = verticalPadding.dp)) {
        if (showHeader) Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(GlanceModifier.defaultWeight().clickable(actionStartActivity(WidgetNavigation.homeIntent(context)))) {
                if(layout.showBrand)Text("DailyFlow", style = TextStyle(color = accent, fontSize = 12.sp))
                Text(date, modifier = dateSemantics, maxLines = dateLines,
                    style = TextStyle(color = ink, fontSize = layout.dateFontSize.sp, fontWeight = FontWeight.Bold))
            }
            Box(GlanceModifier.size(48.dp).clickable(actionRunCallback<RefreshWidgetAction>()), contentAlignment = Alignment.Center) {
                Image(provider=ImageProvider(R.drawable.ic_widget_refresh),contentDescription="刷新今日任务",modifier=GlanceModifier.size(24.dp),colorFilter=ColorFilter.tint(accent))
            }
        }
        Text(summary.text, maxLines = summary.lines, style = TextStyle(color = muted, fontSize = 13.sp))
        if (showProgress) {
            Spacer(GlanceModifier.height(2.dp))
            LinearProgressIndicator(progress = state.progress, modifier = GlanceModifier.fillMaxWidth().height(4.dp), color = accent, backgroundColor = muted)
        }
        if (sectionGap.value > 0f) Spacer(GlanceModifier.height(sectionGap))
        dateContextLine?.let { Text(it.text, maxLines = 1, style = TextStyle(color = muted, fontSize = 11.sp)) }
        Column(GlanceModifier.fillMaxWidth().defaultWeight()) {
            if (statusBody != null && statusBody.heightPx <= rowSpace) {
                Text(statusBody.text, maxLines = statusBody.lines,
                modifier = GlanceModifier.fillMaxWidth().clickable(actionStartActivity(WidgetNavigation.homeIntent(context))),
                style = TextStyle(color = if(attention) ink else muted, fontSize = 14.sp))
            } else if (rows.isNotEmpty()) {
                Column(GlanceModifier.fillMaxWidth()) { rows.forEach { row ->
                val task = row.task
                Row(GlanceModifier.fillMaxWidth().height(row.heightDp.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(GlanceModifier.size(48.dp).clickable(actionSendBroadcast(WidgetClickIntents.intent(context, widgetId, task)))
                        .semantics { contentDescription = (if (task.completed) "撤销完成：" else "完成：")+task.title },
                        contentAlignment = Alignment.Center) {
                        Image(provider=ImageProvider(if(task.completed)R.drawable.ic_widget_done else R.drawable.ic_widget_empty),contentDescription=null,modifier=GlanceModifier.size(26.dp),colorFilter=ColorFilter.tint(accent))
                    }
                    Column(GlanceModifier.defaultWeight().fillMaxHeight().clickable(actionStartActivity(WidgetNavigation.detailIntent(context, task.taskId, task.date))).padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(row.title, maxLines = row.lines,
                            style = TextStyle(color = if (task.completed) muted else ink, fontSize = 14.sp))
                        if(row.metadata.isNotEmpty()) Text(row.metadata, maxLines = 1, style = TextStyle(color = muted, fontSize = 11.sp))
                    }
                }
            } }
            }
        }
        if (compactFooter == null) {
            Text(
                footerLabel.text,
                modifier = GlanceModifier.fillMaxWidth().height(reservedFooter.dp).then(openAction),
                style = TextStyle(color = accent, fontSize = 12.sp),
                maxLines = footerLabel.lines,
            )
        } else {
            val (dateLabel, openLabel) = compactFooter
            Row(GlanceModifier.fillMaxWidth().height(footerSize.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(dateLabel.text, modifier = GlanceModifier.defaultWeight().then(dateSemantics),
                    style = TextStyle(color = ink, fontSize = 12.sp), maxLines = dateLabel.lines)
                Spacer(GlanceModifier.width(compactFooterGap))
                Text(openLabel.text, modifier = GlanceModifier.fillMaxHeight().then(openAction),
                    style = TextStyle(color = accent, fontSize = 12.sp), maxLines = openLabel.lines)
            }
        }
    }
}

private fun taskCountLabel(
    completed: Int,
    total: Int,
    showBrand: Boolean,
    compact: Boolean,
    measure: WidgetTextLayout,
    widthPx: Int,
): WidgetMeasuredText {
    val ratio = "$completed / $total"
    val preferred = if (compact) ratio else if (showBrand) "已完成 $ratio" else "完成 $ratio"
    for (label in listOf(preferred, ratio, "$completed/$total").distinct()) {
        val measured = measure.measure(label, 13f, widthPx, 1)
        if (measured.complete) return measured
    }
    val wrapped = measure.measure("$completed/\n$total", 13f, widthPx, 2)
    if (wrapped.complete) return wrapped
    return measure.measure("$completed/$total", 13f, widthPx, 4)
}

private data class WidgetTaskRow(
    val task: TaskOccurrence,
    val title: String,
    val lines: Int,
    val metadata: String,
    val heightDp: Float,
)

private fun measureTaskRows(
    tasks: List<TaskOccurrence>,
    policy: WidgetLayoutPolicy,
    showMetadata: Boolean,
    measure: WidgetTextLayout,
    widthPx: Int,
    spacePx: Int,
): List<WidgetTaskRow> = buildList {
    var remaining = spacePx
    for (task in tasks.take(policy.visibleRows)) {
        if (remaining < measure.px(48f)) break
        val title = (if (task.completed) "已完成 · " else "") + task.title
        val metadata = if (showMetadata) widgetTaskMetadata(task) else ""
        val metaHeight = if (metadata.isEmpty()) 0 else measure.measure(metadata, 11f, widthPx, 1).heightPx
        var lines = if (showMetadata) 1 else policy.titleLines
        fun rowHeight(lines: Int): Float {
            val height = measure.measure(title, 14f, widthPx, lines).heightPx + metaHeight + 2 * measure.px(2f)
            return maxOf(48f, measure.heightDp(height))
        }
        var height = rowHeight(lines)
        if (isEmpty() && measure.px(height) > remaining && lines > 1) {
            lines = 1
            height = rowHeight(lines)
        }
        if (measure.px(height) > remaining) break
        add(WidgetTaskRow(task, title, lines, metadata, height))
        remaining -= measure.px(height)
    }
}

internal fun widgetTaskMetadata(task: com.dailyflow.app.domain.TaskOccurrence): String = buildList {
    if(task.priority == com.dailyflow.app.domain.Priority.HIGH) add("高优先级")
    task.reminder?.takeIf { it.enabled }?.let {
        val day = when { it.offsetDays < 0 -> "提前${-it.offsetDays}天 "; it.offsetDays > 0 -> "延后${it.offsetDays}天 "; else -> "" }
        add("提醒 " + day + "%02d:%02d".format(java.util.Locale.ROOT, it.minute / 60, it.minute % 60))
    }
}.joinToString(" · ")

class DailyTaskWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = DailyTaskWidget()
    override fun onUpdate(context: Context, manager: android.appwidget.AppWidgetManager, ids: IntArray) {
        super.onUpdate(context, manager, ids); WidgetUpdates.schedule(context)
    }
    override fun onEnabled(context: Context) { super.onEnabled(context); WidgetUpdates.schedule(context) }
    override fun onDisabled(context: Context) { super.onDisabled(context); WidgetUpdates.cancel(context) }
}
