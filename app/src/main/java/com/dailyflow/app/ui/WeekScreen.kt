package com.dailyflow.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dailyflow.app.calendar.CalendarClassification
import com.dailyflow.app.calendar.CalendarDayType
import com.dailyflow.app.calendar.CalendarWorkStatus
import com.dailyflow.app.domain.WeekDaySummary
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

internal val weekDateRange = LocalDate.of(1, 1, 1)..LocalDate.of(9999, 12, 31)

internal fun mondayOf(date: LocalDate): LocalDate = date.minusDays((date.dayOfWeek.value - 1).toLong())

data class WeekUiState(
    val monday: LocalDate? = null,
    val today: LocalDate? = null,
    val days: List<WeekDaySummary> = emptyList(),
    val selected: LocalDate? = null,
    val loading: Boolean = false,
    val readFailed: Boolean = false,
)

private val weekDayFormat = DateTimeFormatter.ofPattern("M月d日 EEEE", Locale.SIMPLIFIED_CHINESE)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun WeekScreen(model: DailyViewModel) {
    val week by model.weekState.collectAsStateWithLifecycle()
    val saveFailed by model.weekSaveFailed.collectAsStateWithLifecycle()
    BackHandler { model.closeWeek() }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text("周视图", style = MaterialTheme.typography.titleLarge) },
                navigationIcon = {
                    TextButton(onClick = model::closeWeek, modifier = Modifier.testTag("closeWeek")) { Text("返回") }
                },
            )
        },
    ) { padding ->
        PageFrame(Modifier.padding(padding).consumeWindowInsets(padding)) {
            LazyColumn(
                modifier = Modifier.fillMaxSize().testTag("weekList"),
                contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item("weekNavigation") {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        week.monday?.let { monday ->
                            Text(
                                "%s 至 %s".format(monday, monday.plusDays(6)),
                                modifier = Modifier.testTag("weekRange"),
                                style = MaterialTheme.typography.titleMedium,
                            )
                        }
                        FlowRow {
                            TextButton(
                                onClick = model::previousWeek,
                                enabled = week.monday?.isAfter(mondayOf(weekDateRange.start)) == true,
                                modifier = Modifier.testTag("previousWeek"),
                            ) { Text("上一周") }
                            TextButton(onClick = model::currentWeek, modifier = Modifier.testTag("currentWeek")) { Text("回本周") }
                            TextButton(
                                onClick = model::nextWeek,
                                enabled = week.monday?.isBefore(mondayOf(weekDateRange.endInclusive)) == true,
                                modifier = Modifier.testTag("nextWeek"),
                            ) { Text("下一周") }
                        }
                        Text("统计全部任务。待确认事项单独计数。", style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (saveFailed) item("weekSaveError") {
                    NoticeCard("本周浏览位置未保存", error = true, action = {
                        TextButton(onClick = model::retryWeekSave) { Text("重试保存") }
                    })
                }
                when {
                    week.readFailed -> item("weekError") {
                        NoticeCard("无法读取本周任务", error = true, action = {
                            TextButton(onClick = model::retryWeek) { Text("重试加载") }
                        })
                    }
                    week.loading || week.monday == null -> item("weekLoading") {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                            Text("正在读取本周任务")
                        }
                    }
                    else -> items(week.days, key = { it.date.toEpochDay() }) { day ->
                        WeekDayCard(day, day.date == week.today, day.date == week.selected) { model.openWeekDay(day.date) }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WeekDayCard(day: WeekDaySummary, today: Boolean, selected: Boolean, open: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Card(
        onClick = open,
        enabled = day.date in weekDateRange,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("weekDay_%s".format(day.date)),
        border = if (today) BorderStroke(1.dp, colors.primary) else null,
        colors = if (selected) CardDefaults.cardColors(
            containerColor = colors.secondaryContainer,
            contentColor = colors.onSecondaryContainer,
        ) else CardDefaults.cardColors(containerColor = colors.surface, contentColor = colors.onSurface),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(day.date.format(weekDayFormat), style = MaterialTheme.typography.titleMedium)
            val labels = calendarLabels(day.calendar)
            if (today || selected || labels.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (today) StatusPill("今天", emphasis = true)
                    if (selected) StatusPill("当前日清单")
                    labels.forEach { StatusPill(it) }
                }
            }
            Text("已完成 %d / %d".format(day.completed, day.total), style = MaterialTheme.typography.bodyMedium)
            if (day.total > 0) {
                LinearProgressIndicator(progress = { day.completed.toFloat() / day.total }, modifier = Modifier.fillMaxWidth())
            }
            if (day.pending > 0) Text("待确认 %d 项".format(day.pending), style = MaterialTheme.typography.bodyMedium)
        }
    }
}

private fun calendarLabels(calendar: CalendarClassification?): List<String> {
    if (calendar == null) return emptyList()
    return buildList {
        add(when (calendar.personalWorkStatus) {
            CalendarWorkStatus.WORK -> "个人工作日"
            CalendarWorkStatus.REST -> "个人休息日"
            else -> when (calendar.type) {
                CalendarDayType.MAKEUP_WORKDAY -> "补班日"
                CalendarDayType.ADJUSTED_REST_DAY -> "调休休息日"
                else -> when (calendar.effectiveWorkStatus) {
                    CalendarWorkStatus.WORK -> "工作日"
                    CalendarWorkStatus.REST -> "休息日"
                    CalendarWorkStatus.UNKNOWN -> "日历待确认"
                }
            }
        })
        if (calendar.statutoryHoliday == true) add("法定节日")
        if (calendar.inHolidayPeriod == true) add(calendar.holidayName ?: "官方假期")
    }
}
