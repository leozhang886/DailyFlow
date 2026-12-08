package com.dailyflow.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dailyflow.app.domain.*
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DailyFlowApp(model: DailyViewModel, planner: PlanningViewModel) {
    val planning by planner.state.collectAsStateWithLifecycle()
    if(planning.page!=null) { PlanningScreen(planner) { planner.closeAll(); model.selectDate(it.date); model.openDetails(it) };return }
    val day by model.state.collectAsStateWithLifecycle()
    val ui by model.interaction.collectAsStateWithLifecycle()
    val pending by model.completionPending.collectAsStateWithLifecycle()
    var calendar by rememberSaveable { mutableStateOf(false) }
    val snack = remember { SnackbarHostState() }
    LaunchedEffect(ui.message) { ui.message?.let { snack.showSnackbar(it); model.clearMessage() } }
    BackHandler(enabled = ui.page != TaskPage.LIST || ui.editPrompt != null || ui.deletePrompt != null) { model.requestBack() }
    Scaffold(
        topBar = { TopAppBar(title = { Text(when(ui.page) {
            TaskPage.LIST -> "DailyFlow"; TaskPage.DETAILS -> "任务详情"
            TaskPage.EDITOR -> if(ui.editor?.taskId == null) "新建任务" else "编辑任务"
        }) }, navigationIcon = { if(ui.page != TaskPage.LIST) TextButton(onClick = model::requestBack, enabled = !ui.busy) { Text("返回") } }) },
        snackbarHost = { SnackbarHost(snack) },
        floatingActionButton = { if(ui.page == TaskPage.LIST) ExtendedFloatingActionButton(onClick = model::newTask,
            text = { Text("新建任务") }, icon = { Text("+", fontSize = 26.sp) }, modifier = Modifier.testTag("newTask")) },
        bottomBar = { if(ui.page == TaskPage.EDITOR) Surface(tonalElevation = 2.dp) {
            Row(Modifier.fillMaxWidth().navigationBarsPadding().imePadding().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = model::requestBack, enabled = !ui.busy, modifier = Modifier.weight(1f)) { Text("取消") }
                Button(onClick = model::saveEditor, enabled = !ui.busy, modifier = Modifier.weight(2f).testTag("saveTask")) { Text(if(ui.busy) "保存中…" else "保存任务") }
            }
        } }
    ) { padding ->
        when(ui.page) {
            TaskPage.LIST -> Column(Modifier.padding(padding)) { Row(Modifier.fillMaxWidth().padding(horizontal=16.dp)) { TextButton(onClick=planner::openManage,modifier=Modifier.testTag("openPlanning")){Text("重复管理")};TextButton(onClick=planner::openHistory,modifier=Modifier.testTag("openHistory")){Text("历史记录")} };DayList(day,pending,Modifier.weight(1f),model,{calendar=true}) }
            TaskPage.DETAILS -> {
                val initial = ui.detail
                val live = day.tasks.firstOrNull { it.taskId == initial?.taskId && it.date == initial?.date } ?: initial
                live?.let { TaskDetails(it, ui, it.taskId+":"+it.date in pending, Modifier.padding(padding), model) }
            }
            TaskPage.EDITOR -> ui.editor?.let { TaskEditor(it, ui, Modifier.padding(padding), model) }
        }
    }
    if(calendar) CalendarDialog(day.date, { calendar = false }) { model.selectDate(it); calendar = false }
    ActionDialogs(ui, model)
}

@Composable
private fun DayList(day: DayUiState, pending: Set<String>, modifier: Modifier, model: DailyViewModel, calendar: () -> Unit) {
    Column(modifier.fillMaxSize().padding(horizontal = 20.dp)) {
        TextButton(onClick = calendar, modifier = Modifier.testTag("listDatePicker")) {
            Text(day.date.format(DateTimeFormatter.ofPattern("yyyy年M月d日 EEEE", Locale.SIMPLIFIED_CHINESE)), style = MaterialTheme.typography.titleLarge)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = model::previousDay, enabled = day.date > LocalDate.of(1,1,1)) { Text("前一天") }
            TextButton(onClick = model::today) { Text("今天") }
            TextButton(onClick = model::nextDay, enabled = day.date < LocalDate.of(9999,12,31)) { Text("后一天") }
        }
        day.error?.let { error -> Row(verticalAlignment = Alignment.CenterVertically) {
            Text(error, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
            if(day.readFailed) TextButton(onClick = model::retryDay) { Text("重试加载") }
            else TextButton(onClick = model::dismissActionError) { Text("关闭提示") }
        } }
        if(day.loading) Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        else if(day.readFailed) Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { Text("暂时无法加载任务，请重试加载。") }
        else if(day.tasks.isEmpty()) Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("这一天暂无任务", style = MaterialTheme.typography.titleMedium)
                Text("添加一件想完成的事吧", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            Text("共 "+day.tasks.size+" 项 · 已完成 "+day.tasks.count { it.completed }+" 项", style = MaterialTheme.typography.labelLarge)
            Spacer(Modifier.height(12.dp))
            LazyColumn(contentPadding = PaddingValues(bottom = 100.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(day.tasks, key = { it.taskId+":"+it.date }) { task ->
                    Card(Modifier.fillMaxWidth().testTag("task_"+task.taskId)) {
                        Row(Modifier.fillMaxWidth().clickable { model.openDetails(task) }.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = task.completed, enabled = task.taskId+":"+task.date !in pending,
                                onCheckedChange = { model.setCompleted(task,it) }, modifier = Modifier.semantics { contentDescription = (if(task.completed) "撤销完成：" else "完成：")+task.title })
                            Column(Modifier.weight(1f)) {
                                Text(task.title, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                    textDecoration = if(task.completed) TextDecoration.LineThrough else TextDecoration.None)
                                Text(timeLabel(task.scheduledMinute)+" · "+priorityLabel(task.priority)+"优先级"+(if(task.recurring) " · 重复" else ""), style = MaterialTheme.typography.bodySmall)
                                if(task.note.isNotBlank()) Text(task.note, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TaskDetails(task: TaskOccurrence, ui: TaskInteractionState, pending: Boolean, modifier: Modifier, model: DailyViewModel) {
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(task.title, style = MaterialTheme.typography.headlineMedium)
        Text(task.date.toString()+" · "+timeLabel(task.scheduledMinute), style = MaterialTheme.typography.titleMedium)
        Text("优先级："+priorityLabel(task.priority)); Text("重复："+ruleLabel(task.recurrence))
        Text(if(task.completed) "状态：已完成" else "状态：未完成")
        if(task.overridden) Text("已针对这一天单独修改", color = MaterialTheme.colorScheme.primary)
        Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(16.dp)) { Text("备注", fontWeight = FontWeight.Bold); Text(task.note.ifEmpty { "暂无备注" }) } }
        ui.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Button(onClick = { model.setCompleted(task,!task.completed) }, enabled = !ui.busy && !pending, modifier = Modifier.fillMaxWidth().testTag("detailCompletion")) { Text(if(task.completed) "撤销完成" else "标记完成") }
        OutlinedButton(onClick = { model.requestEdit(task) }, enabled = !ui.busy && !pending, modifier = Modifier.fillMaxWidth().testTag("editTask")) { Text("编辑任务") }
        OutlinedButton(onClick = { model.requestDelete(task) }, enabled = !ui.busy && !pending, modifier = Modifier.fillMaxWidth().testTag("deleteTask"),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("删除任务") }
        if(ui.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TaskEditor(editor: EditorState, ui: TaskInteractionState, modifier: Modifier, model: DailyViewModel) {
    var datePicker by rememberSaveable { mutableStateOf(false) }
    var timePicker by rememberSaveable { mutableStateOf(false) }
    val draft = editor.draft
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if(editor.taskId != null && draft.rule != null) Card {
            Text(if(editor.scope == EditScope.SINGLE) "仅修改 "+editor.occurrenceDate+"，其他日期不受影响。" else "正在修改整个系列，包含过去与未来；已有单日覆盖仍优先。",
                Modifier.padding(12.dp), color = if(editor.scope == EditScope.SERIES) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
        }
        OutlinedTextField(value = draft.title, onValueChange = model::setTitle, label = { Text("任务标题（必填）") }, singleLine = true,
            enabled = !ui.busy, modifier = Modifier.fillMaxWidth().testTag("taskTitle"), supportingText = { Text(draft.title.trim().length.toString()+" / 200") })
        OutlinedTextField(value = draft.note, onValueChange = model::setNote, label = { Text("备注") }, minLines = 3, maxLines = 6,
            enabled = !ui.busy, modifier = Modifier.fillMaxWidth().testTag("taskNote"), supportingText = { Text(draft.note.length.toString()+" / 4000") })
        OutlinedButton(onClick = { datePicker = true }, enabled = !ui.busy && !editor.dateLocked, modifier = Modifier.fillMaxWidth().testTag("editorDate")) { Text("日期："+draft.date) }
        if(editor.dateLocked) Text("此页修改内容；间隔、周几及结束日期请到重复管理修改。", style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = { timePicker = true }, enabled = !ui.busy, modifier = Modifier.fillMaxWidth().testTag("editorTime")) { Text("时间："+timeLabel(draft.scheduledMinute)) }
        Text("优先级", style = MaterialTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Priority.entries.forEach { priority -> FilterChip(selected = draft.priority == priority, onClick = { model.setPriority(priority) }, enabled = !ui.busy,
                label = { Text(priorityLabel(priority)) }, modifier = Modifier.testTag("priority_"+priority.name)) }
        }
        Text("重复", style = MaterialTheme.typography.titleSmall)
        if(editor.taskId == null) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(null,Frequency.DAILY,Frequency.WEEKLY).forEach { mode -> FilterChip(selected = draft.rule?.frequency == mode,
                    onClick = { model.setNewRepeat(mode) }, enabled = !ui.busy,
                    label = { Text(when(mode) { null -> "不重复"; Frequency.DAILY -> "每天"; Frequency.WEEKLY -> "每周" }) }) }
            }
            if(draft.rule?.frequency == Frequency.WEEKLY) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                DayOfWeek.entries.forEach { day -> FilterChip(selected = day in draft.rule.weekdays, onClick = { model.toggleWeekday(day) }, enabled = !ui.busy, label = { Text(weekdayLabel(day)) }) }
            }
        } else Text(ruleLabel(draft.rule))
        editor.validationError?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("validationError")) }
        ui.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Spacer(Modifier.height(12.dp))
    }
    if(datePicker) CalendarDialog(draft.date, { datePicker = false }) { model.setEditorDate(it); datePicker = false }
    if(timePicker) ClockDialog(draft.scheduledMinute, { timePicker = false }) { model.setTime(it); timePicker = false }
}
