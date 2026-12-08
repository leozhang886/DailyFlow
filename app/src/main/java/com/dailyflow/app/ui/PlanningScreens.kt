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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dailyflow.app.domain.*
import java.time.*

@OptIn(ExperimentalMaterial3Api::class,ExperimentalLayoutApi::class)
@Composable
fun PlanningScreen(planner:PlanningViewModel,openTask:(TaskOccurrence)->Unit){
    val state by planner.state.collectAsStateWithLifecycle()
    val series by planner.series.collectAsStateWithLifecycle()
    val exceptions by planner.exceptions.collectAsStateWithLifecycle()
    val history by planner.history.collectAsStateWithLifecycle()
    val month by planner.historyMonth.collectAsStateWithLifecycle()
    var effectivePicker by rememberSaveable {mutableStateOf(false)}
    var untilPicker by rememberSaveable {mutableStateOf(false)}
    BackHandler {planner.back()}
    Scaffold(topBar={TopAppBar(title={Text(when(state.page){PlanningPage.RULE->"编辑重复规则";PlanningPage.EXCEPTIONS->"单日例外";PlanningPage.HISTORY->"历史记录";else->"重复管理"})},navigationIcon={TextButton(onClick=planner::back,enabled=!state.busy){Text("返回")}})},
        bottomBar={if(state.page==PlanningPage.RULE)Surface{Button(onClick=planner::confirmRule,enabled=!state.busy&&state.form?.dirty==true,modifier=Modifier.fillMaxWidth().navigationBarsPadding().imePadding().padding(16.dp).testTag("previewRule")){Text("检查并保存规则")}}}){padding->
        Column(Modifier.padding(padding).fillMaxSize().padding(horizontal=20.dp)){
            state.error?.let{Text(it,color=MaterialTheme.colorScheme.error)}
            state.message?.let{Text(it,color=MaterialTheme.colorScheme.primary)}
            when(state.page){
                PlanningPage.MANAGE->{
                    Text("规则按生效日期修改；内容编辑仍沿用明确的单次/系列范围。",Modifier.padding(vertical=12.dp))
                    LoadingState(series,planner::retry)
                    if(!series.loading&&!series.error&&series.items.isEmpty())Text("暂无重复任务，可在新建任务时选择每天或每周。")
                    LazyColumn(verticalArrangement=Arrangement.spacedBy(12.dp),contentPadding=PaddingValues(bottom=20.dp)){
                        items(series.items,key={it.taskId}){s->Card(Modifier.fillMaxWidth()){Column(Modifier.padding(16.dp)){
                            Text(s.title,style=MaterialTheme.typography.titleMedium)
                            Text("初始规则："+ruleLabel(s.rule),style=MaterialTheme.typography.bodySmall)
                            s.changes.forEach {Text(it.effectiveFrom.toString()+" 起："+ruleLabel(it.rule),style=MaterialTheme.typography.bodySmall)}
                            Row{TextButton(onClick={planner.openRule(s)},modifier=Modifier.testTag("rule_"+s.taskId)){Text("编辑规则")};TextButton(onClick={planner.openExceptions(s)},modifier=Modifier.testTag("exceptions_"+s.taskId)){Text("单日例外")}}
                        }}}
                    }
                }
                PlanningPage.RULE->state.form?.let{form->
                    val settings=form.settings
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(14.dp)){
                        Text(form.series.title,style=MaterialTheme.typography.titleLarge)
                        Text("保留生效日前历史；生效日起替换未来规则。已完成实例和单日例外保留。",color=MaterialTheme.colorScheme.primary)
                        OutlinedButton(onClick={effectivePicker=true},enabled=!state.busy,modifier=Modifier.fillMaxWidth().testTag("effectiveDate")){Text("从 "+settings.effectiveFrom+" 起生效")}
                        Row(horizontalArrangement=Arrangement.spacedBy(10.dp)){Frequency.entries.forEach{f->FilterChip(selected=settings.frequency==f,onClick={planner.frequency(f)},enabled=!state.busy,label={Text(if(f==Frequency.DAILY)"每天" else "每周")})}}
                        OutlinedTextField(value=settings.intervalText,onValueChange=planner::interval,label={Text(if(settings.frequency==Frequency.DAILY)"间隔天数（1—365）" else "间隔周数（1—365）")},singleLine=true,enabled=!state.busy,modifier=Modifier.fillMaxWidth().testTag("ruleInterval"))
                        if(settings.frequency==Frequency.WEEKLY)FlowRow(horizontalArrangement=Arrangement.spacedBy(6.dp)){DayOfWeek.entries.forEach{d->FilterChip(selected=d in settings.weekdays,onClick={planner.weekday(d)},enabled=!state.busy,label={Text(weekdayLabel(d))})}}
                        OutlinedButton(onClick={untilPicker=true},enabled=!state.busy,modifier=Modifier.fillMaxWidth().testTag("ruleUntil")){Text("结束日期："+(settings.untilDate?.toString()?:"不设结束"))}
                        if(settings.untilDate!=null)TextButton(onClick={planner.until(null)},enabled=!state.busy){Text("清除结束日期")}
                        Text("新的间隔以生效日所在日/周为起点。每周至少选一天。保存前会再次确认，取消不会写库。",style=MaterialTheme.typography.bodySmall)
                        Spacer(Modifier.height(16.dp))
                    }
                }
                PlanningPage.EXCEPTIONS->{
                    Text(state.exceptionSeries?.title.orEmpty(),style=MaterialTheme.typography.titleLarge,modifier=Modifier.padding(vertical=12.dp))
                    LoadingState(exceptions,planner::retry)
                    if(!exceptions.loading&&!exceptions.error&&exceptions.items.isEmpty())Text("没有单日修改或删除记录。")
                    LazyColumn(verticalArrangement=Arrangement.spacedBy(10.dp)){items(exceptions.items,key={it.date}){e->Card(Modifier.fillMaxWidth()){Column(Modifier.padding(16.dp)){
                        Text(e.date.toString()+if(e.deleted)" · 已单次删除" else " · 单日例外")
                        e.title?.let{Text(it)}
                        TextButton(onClick={planner.requestRecovery(e)},enabled=!state.busy,modifier=Modifier.testTag("recover_"+e.date)){Text(if(e.deleted)"恢复这一天的任务" else "清除这一天的修改")}
                    }}}}
                }
                PlanningPage.HISTORY->{
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween){TextButton(onClick={planner.moveMonth(-1)},enabled=month.year>1||month.monthValue>1){Text("上个月")};Text(month.toString(),Modifier.padding(top=12.dp));TextButton(onClick={planner.moveMonth(1)},enabled=month<YearMonth.now()){Text("下个月")}}
                    Text("查看今天之前的每日清单；规则已分段，完成状态按日期保留。",style=MaterialTheme.typography.bodySmall)
                    LoadingState(history,planner::retry)
                    if(!history.loading&&!history.error&&history.items.isEmpty())Text("这个月暂无历史任务。")
                    LazyColumn(verticalArrangement=Arrangement.spacedBy(8.dp),contentPadding=PaddingValues(bottom=20.dp)){
                        items(history.items,key={it.taskId+":"+it.date}){task->Card(Modifier.fillMaxWidth().clickable{openTask(task)}.testTag("history_"+task.taskId+"_"+task.date)){Column(Modifier.padding(14.dp)){
                            Text(task.date.toString()+" · "+if(task.completed)"已完成" else "未完成",style=MaterialTheme.typography.labelMedium)
                            Text(task.title);Text(timeLabel(task.scheduledMinute)+" · "+priorityLabel(task.priority),style=MaterialTheme.typography.bodySmall)
                        }}}
                    }
                }
                null->Unit
            }
        }
    }
    state.form?.let{form->
        if(effectivePicker)CalendarDialog(form.settings.effectiveFrom,{effectivePicker=false}){planner.effectiveDate(it);effectivePicker=false}
        if(untilPicker)CalendarDialog(form.settings.untilDate?:form.settings.effectiveFrom,{untilPicker=false}){planner.until(it);untilPicker=false}
        if(state.confirmRule)AlertDialog(onDismissRequest=planner::dismissConfirm,title={Text("确认更改未来规则？")},text={Column{Text(form.series.title);Text(form.settings.effectiveFrom.toString()+" 起："+ruleLabel(form.settings.validatedRule()));Text("替换该日及以后的规则版本；生效日前不改。已有完成和例外保留。")}},confirmButton={TextButton(onClick=planner::saveRule,enabled=!state.busy,modifier=Modifier.testTag("saveRule")){Text(if(state.busy)"保存中…" else "确认保存")}},dismissButton={TextButton(onClick=planner::dismissConfirm,enabled=!state.busy){Text("取消")}})
    }
    state.confirmRecovery?.let{e->AlertDialog(onDismissRequest=planner::dismissConfirm,title={Text(if(e.deleted)"恢复这一天？" else "清除单日修改？")},text={Text(e.date.toString()+if(e.deleted)"：恢复任务为未完成；原单次删除已移除的完成记录无法恢复。" else "：恢复当前该日规则内容。若规则不含这天且没有完成记录，清单中将不再显示；已有完成状态保留。")},confirmButton={TextButton(onClick=planner::recover,enabled=!state.busy,modifier=Modifier.testTag("confirmRecovery")){Text("确认恢复")}},dismissButton={TextButton(onClick=planner::dismissConfirm,enabled=!state.busy){Text("取消")}})}
    if(state.discard)AlertDialog(onDismissRequest=planner::keepDraft,title={Text("放弃未保存的规则？")},confirmButton={TextButton(onClick=planner::discard,modifier=Modifier.testTag("discardRule")){Text("放弃修改")}},dismissButton={TextButton(onClick=planner::keepDraft){Text("继续编辑")}})
}
@Composable private fun <T> LoadingState(value:PlanningList<T>,retry:()->Unit){if(value.loading)LinearProgressIndicator(Modifier.fillMaxWidth());if(value.error)Row{Text("无法读取，请重试",color=MaterialTheme.colorScheme.error);TextButton(onClick=retry){Text("重试")}}}
