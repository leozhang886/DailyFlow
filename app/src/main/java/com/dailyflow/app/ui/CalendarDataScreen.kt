package com.dailyflow.app.ui

import android.content.ContentResolver
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.*
import com.dailyflow.app.calendar.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

data class InstalledCalendar(val year:CalendarYearEntity,val dataset:CalendarDatasetEntity)
data class CalendarDataState(val busy:Boolean=false,val preview:CalendarPreview?=null,val error:String?=null,val message:String?=null)
class CalendarDataViewModel(private val repository:CalendarRepository,private val resolver:ContentResolver):ViewModel() {
    private val mutable=MutableStateFlow(CalendarDataState());val state=mutable.asStateFlow()
    fun observePersonalDay(date: LocalDate) = repository.personal.observeDay(date)
    fun savePersonalDay(date: LocalDate, mode: PersonalDayMode, confirmPast: Boolean) = operation {
        val changed = repository.personal.setDay(date, mode, confirmPast)
        mutable.value = state.value.copy(message = if (changed) "个人日期安排已保存。" else "该日期安排保持原样。")
    }
    val installed=repository.years.map{years->years.map{InstalledCalendar(it,checkNotNull(repository.dataset(it.activeDatasetId)))}}
        .flowOn(Dispatchers.IO).map{PlanningList(it,false)}.catch{emit(PlanningList(loading=false,error=true))}
        .stateIn(viewModelScope,SharingStarted.WhileSubscribed(5000),PlanningList())
    private fun operation(block:suspend()->Unit){if(state.value.busy)return;mutable.value=state.value.copy(busy=true,error=null,message=null)
        viewModelScope.launch {try{block()}catch(e:CancellationException){throw e}catch(e:CalendarFailure){mutable.value=state.value.copy(error=e.message)}
            catch(_:Exception){mutable.value=state.value.copy(error="年度数据操作未能确认完成，请检查当前已安装年份；原文件保留。")}
            finally{mutable.value=state.value.copy(busy=false)}}
    }
    fun preview(uri:Uri)=operation {
        mutable.value=state.value.copy(preview=null)
        val next=withContext(Dispatchers.IO){val input=resolver.openInputStream(uri)?:throw CalendarFailure("无法读取所选本地文件");repository.preview(input)}
        mutable.value=state.value.copy(preview=next)
    }
    fun previewBuiltIn(year: Int) = operation {
        mutable.value = state.value.copy(preview = null)
        mutable.value = state.value.copy(preview = repository.previewBuiltIn(year))
    }
    fun confirm(sourceConfirmed:Boolean){val p=state.value.preview?:return;operation {
        val result=repository.import(p.token,sourceConfirmed)
        mutable.value=state.value.copy(preview=null,message=if(!result.changed)"相同年度版本已安装，数据未重复写入。" else "年度数据已提交，提醒与桌面同步待系统处理。")
    }}
    fun discard(){if(!state.value.busy)mutable.value=state.value.copy(preview=null,error=null)}
    class Factory(private val repository:CalendarRepository,private val resolver:ContentResolver):ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST") override fun <T:ViewModel> create(modelClass:Class<T>):T=CalendarDataViewModel(repository,resolver) as T
    }
}

@Composable
internal fun CalendarDataPanel(model:CalendarDataViewModel,onBack:()->Unit) {
    val state by model.state.collectAsState();val installed by model.installed.collectAsState()
    var confirmed by rememberSaveable(state.preview?.token){mutableStateOf(false)}
    val pick=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){uri->uri?.let(model::preview)}
    PageFrame {Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),verticalArrangement=Arrangement.spacedBy(14.dp)){
        TextButton(onClick=onBack,enabled=!state.busy){Text("返回数据管理")}
        Text("年度日历数据",style=MaterialTheme.typography.headlineSmall)
        Text("仅从本地文件导入。未安装或未确认的年份显示未知，不按星期猜测调休。")
        Button(onClick={pick.launch(arrayOf("application/json","text/plain","application/octet-stream"))},enabled=!state.busy,modifier=Modifier.fillMaxWidth().heightIn(min=48.dp).testTag("calendarPick")){Text("选择年度日历文件")}
        for (year in CalendarPackageImports.builtInYears.sorted()) {
            OutlinedButton(onClick = { model.previewBuiltIn(year) }, enabled = !state.busy,
                modifier = Modifier.testTag("builtInCalendar" + year)) { Text("预览内置 " + year + " 年日历") }
        }
        if(state.busy)LinearProgressIndicator(Modifier.fillMaxWidth())
        state.error?.let{NoticeCard(it,error=true)};state.message?.let{NoticeCard(it)}
        PersonalDayPanel(model, state.busy)
        state.preview?.let{p->
            val reviewed = p.verification.source == CalendarSourceConfirmation.BUILTIN_REVIEWED
            Card(Modifier.fillMaxWidth()){Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)){
                Text("导入预览：${p.calendar.year}年",style=MaterialTheme.typography.titleLarge)
                Text("版本：${p.calendar.dataVersion}；日期：${p.calendar.days.size}天；变化：${p.changedDays}天")
                if(p.previous!=null)Text("此年份已有数据；确认后切换版本，旧版本和历史保留。")
                CalendarSources(p.calendar.sourceRefs)
                Text("内容校验码：${p.datasetId}")
                Text("校验码只证明内容完整，不能代替核对官方来源。")
                if (reviewed) Text("内置来源与文件已通过校验，当前为预览。")
                else Row{Checkbox(checked=confirmed,onCheckedChange={confirmed=it},enabled=!state.busy,modifier=Modifier.testTag("calendarConfirmSource"));Text("我已核对来源和年度安排",Modifier.padding(top=12.dp))}
                Button(onClick={model.confirm(confirmed)},enabled=(reviewed||confirmed)&&!state.busy,modifier=Modifier.testTag("calendarImport")){Text("确认导入")}
                TextButton(onClick=model::discard,enabled=!state.busy){Text("取消预览")}
            }}
        }
        Text("已安装年份",style=MaterialTheme.typography.titleLarge)
        if(installed.loading)LinearProgressIndicator(Modifier.fillMaxWidth())
        if(installed.error)NoticeCard("年份列表读取失败，请返回后重试。",error=true)
        if(!installed.loading&&!installed.error&&installed.items.isEmpty())Text("尚未安装年度数据，日期类型为未知。")
        installed.items.forEach{item->Card(Modifier.fillMaxWidth()){Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){
            Text("${item.year.year}年 · ${item.dataset.dataVersion}",style=MaterialTheme.typography.titleMedium)
            Text("导入时间："+Instant.ofEpochMilli(item.dataset.importedAt).atZone(ZoneId.systemDefault()).toLocalDateTime())
            if(item.dataset.reviewStatus=="SYNTHETIC")NoticeCard("合成测试数据：正式日期判断保持未知。",error=true)
            if(item.year.pendingSyncRevision!=null)Text("系统同步待处理；数据已保留。")
            CalendarSources(remember(item.dataset.sourceRefsJson){runCatching{CalendarFormat.decodeSources(item.dataset.sourceRefsJson)}.getOrDefault(emptyList())})
        }}}
    }}
}

@Composable
private fun PersonalDayPanel(model: CalendarDataViewModel, busy: Boolean) {
    var dayText by rememberSaveable { mutableStateOf(LocalDate.now().toString()) }
    var datePicker by rememberSaveable { mutableStateOf(false) }
    var pastAction by rememberSaveable { mutableStateOf<String?>(null) }
    val date = remember(dayText) { LocalDate.parse(dayText) }
    val value by remember(date) { model.observePersonalDay(date) }.collectAsState(initial = null)

    fun title(mode: PersonalDayMode) = when (mode) {
        PersonalDayMode.AS_WORKDAY -> "个人工作日"
        PersonalDayMode.AS_REST_DAY -> "个人休息日"
        PersonalDayMode.CLEAR -> "遵循官方分类"
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("个人日期安排", style = MaterialTheme.typography.titleMedium)
            Text(dayText + " · " + title(PersonalDayMode.fromStored(value?.mode) ?: PersonalDayMode.CLEAR))
            Text("只调整工作日和休息日资格。官方假期与法定节日标记独立保留。")
            TextButton(onClick = { datePicker = true }, enabled = !busy, modifier = Modifier.testTag("personalCalendarPick")) {
                Text("选择日期")
            }
            for (mode in PersonalDayMode.entries) {
                TextButton(
                    onClick = {
                        if (date < LocalDate.now()) pastAction = mode.name
                        else model.savePersonalDay(date, mode, confirmPast = false)
                    },
                    enabled = !busy,
                    modifier = Modifier.testTag("personalCalendar" + mode.name),
                ) { Text(title(mode)) }
            }
        }
    }
    if (datePicker) CalendarDialog(date, { datePicker = false }) {
        dayText = it.toString(); datePicker = false
    }
    PersonalDayMode.fromStored(pastAction)?.let { mode ->
        AlertDialog(
            onDismissRequest = { pastAction = null },
            title = { Text("调整过去日期？") },
            text = { Text(dayText + " · " + title(mode) + "。系统会保存此次调整和原有完成历史。") },
            confirmButton = { TextButton(onClick = {
                pastAction = null
                model.savePersonalDay(date, mode, confirmPast = true)
            }) { Text("确认调整") } },
            dismissButton = { TextButton(onClick = { pastAction = null }) { Text("取消") } },
        )
    }
}

@Composable private fun CalendarSources(sources:List<CalendarSource>){sources.forEach{s->
    Text(s.title);Text(s.issuer+" · "+s.documentNumber+" · "+s.publishedOn);Text(s.url)
}}
