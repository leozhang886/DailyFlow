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
import java.time.ZoneId

data class InstalledCalendar(val year:CalendarYearEntity,val dataset:CalendarDatasetEntity)
data class CalendarDataState(val busy:Boolean=false,val preview:CalendarPreview?=null,val error:String?=null,val message:String?=null)
class CalendarDataViewModel(private val repository:CalendarRepository,private val resolver:ContentResolver):ViewModel() {
    private val mutable=MutableStateFlow(CalendarDataState());val state=mutable.asStateFlow()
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
        if(state.busy)LinearProgressIndicator(Modifier.fillMaxWidth())
        state.error?.let{NoticeCard(it,error=true)};state.message?.let{NoticeCard(it)}
        state.preview?.let{p->
            Card(Modifier.fillMaxWidth()){Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)){
                Text("导入预览：${p.calendar.year}年",style=MaterialTheme.typography.titleLarge)
                Text("版本：${p.calendar.dataVersion}；日期：${p.calendar.days.size}天；变化：${p.changedDays}天")
                if(p.previous!=null)Text("此年份已有数据；确认后切换版本，旧版本和历史保留。")
                CalendarSources(p.calendar.sourceRefs)
                Text("内容校验码：${p.datasetId}")
                Text("校验码只证明内容完整，不能代替核对官方来源。")
                Row{Checkbox(checked=confirmed,onCheckedChange={confirmed=it},enabled=!state.busy,modifier=Modifier.testTag("calendarConfirmSource"));Text("我已核对来源和年度安排",Modifier.padding(top=12.dp))}
                Button(onClick={model.confirm(confirmed)},enabled=confirmed&&!state.busy,modifier=Modifier.testTag("calendarImport")){Text("确认导入")}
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
@Composable private fun CalendarSources(sources:List<CalendarSource>){sources.forEach{s->
    Text(s.title);Text(s.issuer+" · "+s.documentNumber+" · "+s.publishedOn);Text(s.url)
}}
