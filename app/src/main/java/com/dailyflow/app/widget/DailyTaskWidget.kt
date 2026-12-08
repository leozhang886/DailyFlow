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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import java.time.LocalDate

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
internal fun DailyWidgetContent(state: WidgetSnapshot) {
    val context = LocalContext.current
    val compact = LocalSize.current.width.value < 240
    val shortDate = compact || LocalSize.current.height.value < 260
    val layout = widgetLayoutPolicy(LocalSize.current.width.value,LocalSize.current.height.value,context.resources.configuration.fontScale)
    val widgetId = runCatching { GlanceAppWidgetManager(context).getAppWidgetId(LocalGlanceId.current) }.getOrDefault(0)
    val showMetadata = !compact && LocalSize.current.height.value >= 360 && context.resources.configuration.fontScale < 1.6f
    val limit = layout.visibleRows
    val scale = context.resources.configuration.fontScale
    // Bound status copy by the same budget that reserves the footer. At small sizes
    // the summary carries the status, rather than clipping a second copy of it.
    val statusMessage = when {
        state.loading -> "正在加载今日任务…"
        state.attention != null -> state.attention.message
        state.error -> "暂时无法读取任务，请点刷新重试"
        state.tasks.isEmpty() -> "今天暂无任务，点此打开 App 添加"
        else -> null
    }
    val statusLines = statusMessage?.let {
        // Leave one extra line for punctuation/word wrapping rather than ellipsizing status.
        kotlin.math.ceil(it.length * 14f * scale / (LocalSize.current.width.value - 24f).coerceAtLeast(1f)).toInt().coerceAtLeast(1) + 1
    } ?: 0
    val showStatusBody = statusMessage != null && statusLines * (14f * scale * 1.4f + 2f) <= layout.bodyHeight
    val compactCompletion = state.allCompleted && scale > 1f
    Column(GlanceModifier.fillMaxSize().appWidgetBackground().background(surface).padding(12.dp)) {
        Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(GlanceModifier.defaultWeight().clickable(actionStartActivity(WidgetNavigation.homeIntent(context)))) {
                if(layout.showBrand)Text("DailyFlow", style = TextStyle(color = accent, fontSize = 12.sp))
                Text(if(shortDate && context.resources.configuration.fontScale>=2.5f)"${state.date.dayOfMonth}日" else if(shortDate)"%02d/%02d".format(java.util.Locale.ROOT,state.date.monthValue,state.date.dayOfMonth) else state.date.toString(), maxLines = if(shortDate)1 else 2, style = TextStyle(color = ink, fontSize = layout.dateFontSize.sp, fontWeight = FontWeight.Bold))
            }
            Box(GlanceModifier.size(48.dp).clickable(actionRunCallback<RefreshWidgetAction>()), contentAlignment = Alignment.Center) {
                Image(provider=ImageProvider(R.drawable.ic_widget_refresh),contentDescription="刷新今日任务",modifier=GlanceModifier.size(24.dp),colorFilter=ColorFilter.tint(accent))
            }
        }
        Text(when { state.loading -> "加载中…"; !showStatusBody && (state.error || state.attention!=null) -> if(state.attention==WidgetAttention.RESTORE_PENDING)"待同步" else "需处理"; state.error || state.attention != null -> "计数暂不可用"; !showStatusBody && state.tasks.isEmpty() -> "暂无任务"; compactCompletion -> "全部完成"; compact && context.resources.configuration.fontScale >= 2 -> "${state.completedCount} / ${state.tasks.size}"; else -> if(!layout.showBrand)"完成 "+state.completedCount+" / "+state.tasks.size else "已完成 "+state.completedCount+" / "+state.tasks.size }, maxLines = 1, style = TextStyle(color = muted, fontSize = 13.sp))
        if (!state.loading && !state.error && state.attention == null) {
            Spacer(GlanceModifier.height(2.dp))
            LinearProgressIndicator(progress = state.progress, modifier = GlanceModifier.fillMaxWidth().height(4.dp), color = accent, backgroundColor = muted)
        }
        Spacer(GlanceModifier.height(4.dp))
        Column(GlanceModifier.fillMaxWidth().defaultWeight()) {
            when {
            statusMessage != null -> if(showStatusBody) Text(statusMessage, maxLines = statusLines,
                modifier = GlanceModifier.fillMaxWidth().clickable(actionStartActivity(WidgetNavigation.homeIntent(context))),
                style = TextStyle(color = if(state.error || state.attention != null) ink else muted, fontSize = 14.sp))
            else -> Column(GlanceModifier.fillMaxWidth()) { state.tasks.take(limit).forEach { task ->
                Row(GlanceModifier.fillMaxWidth().height(layout.rowHeight.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(GlanceModifier.size(48.dp).clickable(actionSendBroadcast(WidgetClickIntents.intent(context, widgetId, task)))
                        .semantics { contentDescription = (if (task.completed) "撤销完成：" else "完成：")+task.title },
                        contentAlignment = Alignment.Center) {
                        Image(provider=ImageProvider(if(task.completed)R.drawable.ic_widget_done else R.drawable.ic_widget_empty),contentDescription=null,modifier=GlanceModifier.size(26.dp),colorFilter=ColorFilter.tint(accent))
                    }
                    Column(GlanceModifier.defaultWeight().fillMaxHeight().clickable(actionStartActivity(WidgetNavigation.detailIntent(context, task.taskId, task.date))).padding(vertical = 5.dp)) {
                        Text((if (task.completed) "已完成 · " else "")+task.title, maxLines = if(showMetadata)1 else layout.titleLines,
                            style = TextStyle(color = if (task.completed) muted else ink, fontSize = 14.sp))
                        if(showMetadata) widgetTaskMetadata(task).takeIf { it.isNotEmpty() }?.let { Text(it, maxLines = 1, style = TextStyle(color = muted, fontSize = 11.sp)) }
                    }
                }
            } }
            }
        }
        Box(GlanceModifier.fillMaxWidth().height(layout.footerHeight.dp).clickable(actionStartActivity(WidgetNavigation.homeIntent(context))),contentAlignment=Alignment.CenterStart) {
            Text(when {
                context.resources.configuration.fontScale>=2.5f -> "打开全部"
                state.attention != null || state.error -> "打开 App 处理"
                compactCompletion -> "打开 App"
                state.allCompleted -> "今日任务已完成 · 打开 App"
                state.tasks.size <= limit -> "打开 App"
                !layout.showBrand && scale>1f -> "打开全部"
                !layout.showBrand -> "打开全部 · "+state.tasks.size+" 项"
                else -> "还有 "+(state.tasks.size-limit)+" 项 · 打开全部"
            }, style=TextStyle(color=accent,fontSize=12.sp),maxLines=2)
        }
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
