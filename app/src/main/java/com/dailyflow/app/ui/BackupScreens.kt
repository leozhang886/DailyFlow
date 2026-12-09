package com.dailyflow.app.ui

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.dailyflow.app.DailyFlowApplication
import com.dailyflow.app.backup.*
import java.io.File
import java.time.LocalDate
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.collect

internal val LocalOpenDataSettings = staticCompositionLocalOf<() -> Unit> { {} }
data class BackupScreenState(val busy:Boolean=false,val phase:String="",val records:Long=0,val cancellable:Boolean=true,
    val preview:ImportPreview?=null,val currentCounts:Map<String,Long>?=null,val unreadable:Boolean=false,
    val receipt:BackupReceipt?=null,val result:ImportResult?=null,val error:String?=null,val message:String?=null,
    val retainedInputs: List<File> = emptyList(), val snapshots:List<File> = emptyList(),val rescueRequested:Boolean=false,val syncOutcome:com.dailyflow.app.reminders.ReminderSyncOutcome?=null,
    val restoreSyncPending:Boolean=false,val syncRecoveryRequired:Boolean=false)

internal data class StorageScreenState(val report: StorageReport? = null, val loading: Boolean = false, val message: String? = null)

class BackupViewModel(private val manager:BackupManager):ViewModel() {
    private val storageMutable = MutableStateFlow(StorageScreenState())
    internal val storage = storageMutable.asStateFlow()
    private var storageJob: Job? = null

    internal fun refreshStorage() = storageAction {
        val report = manager.storageReport()
        storageMutable.update { it.copy(report = report) }
    }

    internal fun exportStorage(uri: Uri) = storageAction {
        manager.exportStorageReport(uri)
        storageMutable.update { it.copy(message = "诊断清单已保存") }
    }

    private fun storageAction(action: suspend () -> Unit) {
        if (storageJob?.isActive == true) return
        storageJob = viewModelScope.launch {
            storageMutable.update { it.copy(loading = true, message = null) }
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (e: BackupFailure) { storageMutable.update { it.copy(message = e.explanation) } }
            catch (_: Exception) { storageMutable.update { it.copy(message = "存储统计或清单写入未完成") } }
            finally { storageMutable.update { it.copy(loading = false) } }
        }
    }

    private val mutable=MutableStateFlow(BackupScreenState());val state:StateFlow<BackupScreenState> = mutable.asStateFlow()
    private var operation:Job?=null
    private var syncObserver:Job?=null
    private var syncEpoch=0L
    private fun applySynchronization(old:BackupScreenState,current:BackupSynchronizationState):BackupScreenState {
        val outcome=current.outcome
        val message=if(old.message==null || old.message==old.syncOutcome?.message)outcome.message else old.message
        return old.copy(syncOutcome=outcome,message=message,restoreSyncPending=current.restorePending,syncRecoveryRequired=current.recoveryRequired,rescueRequested=old.rescueRequested||current.activationPending,
            result=old.result?.let{if(it.activationPending)it else it.copy(synchronizationPending=!outcome.completed,syncOutcome=outcome)})
    }
    private fun observeSynchronization(){
        if(syncObserver?.isActive==true)return
        val epoch=++syncEpoch
        syncObserver=viewModelScope.launch{
            try{manager.synchronizationUpdates().collect{current->mutable.update{old->if(epoch==syncEpoch&&!old.busy)applySynchronization(old,current) else old}}}
            catch(e:CancellationException){throw e}catch(_:Exception){if(epoch==syncEpoch)mutable.update{it.copy(error="同步状态读取失败，未确认完成")}}
        }
    }
    init { refreshRecent();observeSynchronization() }
    private fun refreshRecent() = viewModelScope.launch {
        val (snapshots, inputs) = withContext(Dispatchers.IO) { manager.recentSnapshots() to manager.retainedInputs() }
        mutable.update { it.copy(snapshots = snapshots, retainedInputs = inputs) }
    }
    private fun progress(p:BackupProgress){mutable.update{it.copy(phase=p.stage,records=p.records,cancellable=p.cancellable)}}
    private fun launch(block:suspend()->Unit){
        val old=mutable.value;if(old.busy||!mutable.compareAndSet(old,old.copy(busy=true,error=null,message=null,receipt=null,result=null,phase="正在准备",cancellable=true)))return
        // Invalidate reads started before this operation; its final state is read afresh.
        syncEpoch++;syncObserver?.cancel();syncObserver=null
        operation=viewModelScope.launch{
            try{block()}catch(_:CancellationException){mutable.update{it.copy(message="操作已取消；如果数据已提交，后续启动会继续核对系统同步")}}
            catch(e:BackupFailure){mutable.update{it.copy(error=e.explanation)}}catch(_:Exception){mutable.update{it.copy(error="操作未能确认完成，请保留原文件并重试")}}
            finally{withContext(NonCancellable){
                val current=manager.synchronizationState()
                mutable.update{applySynchronization(it,current).copy(busy=false,cancellable=true)}
                refreshRecent();if(viewModelScope.isActive)observeSynchronization()
            }}
        }
    }
    private fun preparePreview(message: String, prepare: suspend () -> ImportPreview) = launch {
        mutable.update { it.copy(preview=null,currentCounts=null,unreadable=false) }
        val preview = prepare()
        val counts = try { manager.liveCounts() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        mutable.update { it.copy(preview=preview,currentCounts=counts,unreadable=counts==null,message=message) }
    }
    fun preview(uri:Uri) = preparePreview("文件完整性与数据关联校验通过，请选择操作方式") { manager.preview(uri,::progress) }
    fun previewInternal(file:File) = preparePreview("内部备份校验通过") { manager.previewInternal(file,::progress) }
    fun export(uri:Uri)=launch {val receipt=manager.export(uri,::progress);mutable.update{it.copy(receipt=receipt,message="备份已写入，目标文件读回校验通过")}}
    fun merge() { val token=mutable.value.preview?.token?:return;launch {val result=manager.merge(token,::progress);mutable.update{it.copy(result=result,syncOutcome=result.syncOutcome,rescueRequested=result.activationPending,message="合并候选已验证保存，等待关闭并重新打开应用完成恢复；当前数据库和备份均已保留。")}} }
    fun restore(confirmedTwice:Boolean){val token=mutable.value.preview?.token?:return;launch {val result=manager.restore(token,confirmedTwice,::progress);mutable.update{it.copy(result=result,syncOutcome=result.syncOutcome,rescueRequested=result.activationPending,message="恢复候选已验证保存，等待关闭并重新打开应用完成恢复；当前数据库和备份均已保留。")}}}
    fun requestRescue(confirmedTwice:Boolean,replaceFailed:Boolean=false){val token=mutable.value.preview?.token?:return;launch {manager.requestRescue(token,confirmedTwice,replaceFailed);mutable.update{it.copy(rescueRequested=true,message="救援计划已保存。关闭并重新打开应用后，先封存原库，再检查工作副本和恢复新库")}}}
    fun retrySync(){if(!mutable.value.syncRecoveryRequired)launch{manager.retrySynchronizationResult()}}
    fun cancel(){if(mutable.value.busy&&mutable.value.cancellable){mutable.update{it.copy(phase="正在取消")};operation?.cancel()}}
    class Factory(private val manager:BackupManager):ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST") override fun <T:ViewModel> create(modelClass:Class<T>):T=BackupViewModel(manager) as T
    }
}

@Composable
internal fun BackupSettingsHost(app:DailyFlowApplication?,content: @Composable () -> Unit){
    var open by rememberSaveable{mutableStateOf(false)}
    CompositionLocalProvider(LocalOpenDataSettings provides {open=true}){content()}
    if(open&&app!=null){
        val model:BackupViewModel=viewModel(factory=BackupViewModel.Factory(app.backups));val state by model.state.collectAsState()
        val calendarModel:CalendarDataViewModel=viewModel(factory=CalendarDataViewModel.Factory(app.calendars,app.contentResolver))
        val calendarState by calendarModel.state.collectAsState()
        var page by rememberSaveable{mutableIntStateOf(0)}
        val back:()->Unit={if(!state.busy&&!calendarState.busy){if(page==3)page=1 else if(page>0)page-- else open=false}}
        Dialog(onDismissRequest=back,properties=DialogProperties(usePlatformDefaultWidth=false,decorFitsSystemWindows=false)){
            BackHandler {back()}
            Surface(Modifier.fillMaxSize(),color=MaterialTheme.colorScheme.background){
                if(page==3)CalendarDataPanel(calendarModel,back) else if(page==2)BackupPanel(state,model,back) else PageFrame {Column(Modifier.fillMaxSize().safeDrawingPadding().padding(20.dp),verticalArrangement=Arrangement.spacedBy(16.dp)){
                    TextButton(onClick=back){Text("返回")};Text(if(page==0)"设置" else "数据管理",style=MaterialTheme.typography.headlineSmall)
                    NoticeCard("任务与备份只在本地处理。备份包含个人内容，请妥善保存。")
                    Button(onClick={page++},modifier=Modifier.fillMaxWidth().heightIn(min=48.dp).testTag(if(page==0)"openDataManagement" else "openBackupRestore")){Text(if(page==0)"数据管理" else "数据备份与恢复")}
                    if(page==0)WidgetDiagnosticEntry()
                    if(page==1)OutlinedButton(onClick={page=3},modifier=Modifier.fillMaxWidth().heightIn(min=48.dp).testTag("openCalendarData")){Text("年度日历数据")}
                }}
            }
        }
    }
}

@Composable
fun BackupPanel(state:BackupScreenState,model:BackupViewModel,onBack:()->Unit,rescueMode:Boolean=false){
    val export=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")){uri->uri?.let(model::export)}
    val pick=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){uri->uri?.let(model::preview)}
    var storageOpen by rememberSaveable { mutableStateOf(false) }
    val previewToken = state.preview?.token
    var confirm by rememberSaveable(previewToken){mutableIntStateOf(0)};var rescue by rememberSaveable(previewToken){mutableStateOf(false)}
    PageFrame{Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),verticalArrangement=Arrangement.spacedBy(12.dp)){
        TextButton(onClick=onBack,enabled=!state.busy){Text("返回")};Text("数据备份与恢复",style=MaterialTheme.typography.headlineSmall)
        NoticeCard("备份文件包含任务、备注和历史，未加密。请选择可信的保存位置，不要随意分享；应用不会自动上传。")
        Button(onClick={export.launch("DailyFlow-${LocalDate.now()}.dfbackup")},enabled=!state.busy&&!state.rescueRequested&&!rescueMode&&!state.restoreSyncPending&&!state.syncRecoveryRequired,modifier=Modifier.fillMaxWidth().heightIn(min=48.dp).testTag("backupExport")){Text("立即备份")}
        OutlinedButton(onClick={pick.launch(arrayOf("application/octet-stream","application/zip","application/vnd.dailyflow.backup"))},enabled=!state.busy&&!state.rescueRequested,modifier=Modifier.fillMaxWidth().heightIn(min=48.dp).testTag("backupPick")){Text("从文件导入")}
        if(state.busy){LinearProgressIndicator(Modifier.fillMaxWidth());Text(state.phase,modifier=Modifier.testTag("backupProgress"));if(state.records>0)Text("已处理 ${state.records} 条记录");if(state.cancellable)TextButton(onClick=model::cancel){Text("取消操作")}}
        state.error?.let{NoticeCard(it,error=true)};state.message?.let{NoticeCard(it,error=(state.syncOutcome?.failed ?: 0)>0)}
        state.syncOutcome?.let{
            if(state.message!=it.message)NoticeCard(it.message,error=it.failed>0)
            if(state.restoreSyncPending)NoticeCard("数据库数据已提交，提醒或小组件同步尚未完成。继续系统同步不会重新替换数据库。")
            Text("同步处理：已受理 ${it.accepted}，失败 ${it.failed}，待处理 ${it.pending}",modifier=Modifier.testTag("backupSyncOutcome"))
            if(!it.completed)OutlinedButton(onClick=model::retrySync,enabled=!state.busy&&!state.syncRecoveryRequired,modifier=Modifier.testTag("backupSyncRetry")){Text(if(state.restoreSyncPending)"继续系统同步" else "重试系统同步")}
        }
        state.receipt?.let{r->Text("文件大小：${r.bytes} 字节\n备份时间：${r.createdAt}\n数据记录：${r.records}\n完整性校验：通过",modifier=Modifier.testTag("backupReceipt"))}
        state.preview?.let{p->
            HorizontalDivider();SectionTitle("导入前预览")
            val c=p.manifest.counts
            Text("备份时间：${p.manifest.createdAt}\n原应用版本：${p.manifest.appVersion}\n备份格式：${p.manifest.backupFormatVersion}，数据库：v${p.manifest.databaseSchemaVersion}\n任务：${c["tasks"]}\n完成状态记录：${c["task_day_states"]}\n重复系列：${c["recurrence_rules"]}，规则版本：${c["recurrence_versions"]}\n提醒配置：${c["reminder_rules"]}，单日提醒：${c["reminder_overrides"]}\n校验与兼容性：通过",modifier=Modifier.testTag("backupPreview"))
            Text("已安装年份：${c["calendar_years"]?:0L}，年度版本：${c["calendar_datasets"]?:0L}，完成内容快照：${c["completed_occurrence_snapshots"]?:0L}")
            if(p.manifest.databaseSchemaVersion==5)NoticeCard("此旧版备份不含年度日历数据。恢复时保留当前已安装年度，未导入年份仍按未知处理；旧历史仍保留其可读取的内容，无法还原未记录的原始内容。")
            if(state.unreadable||state.syncRecoveryRequired)NoticeCard("当前数据库或恢复记录无法安全确认，常规恢复已禁用。救援会先封存原数据库及WAL、SHM，只在副本上检查，不用空数据库替代原件。",error=true)
            OutlinedButton(onClick=model::merge,enabled=!state.busy&&!state.unreadable&&!state.rescueRequested&&!rescueMode&&!state.restoreSyncPending&&!state.syncRecoveryRequired,modifier=Modifier.fillMaxWidth().testTag("backupMerge")){Text("合并导入（保留当前数据）")}
            Button(onClick={rescue=state.unreadable||state.syncRecoveryRequired||rescueMode;confirm=1},enabled=!state.busy&&!state.rescueRequested&&(!state.restoreSyncPending||state.syncRecoveryRequired),colors=ButtonDefaults.buttonColors(containerColor=MaterialTheme.colorScheme.error),modifier=Modifier.fillMaxWidth().testTag("backupRestore")){Text(if(state.unreadable||state.syncRecoveryRequired||rescueMode)"封存原件并救援恢复" else "完整恢复（替换当前数据）")}
            Text("完整恢复会先保存可验证的当前快照。已接受通知的去重信息不会倒退，旧提醒不会因恢复旧备份而盲目重发。")
        }
        state.result?.let{r->Text("新增 ${r.added}，已存在 ${r.existing}，冲突 ${r.conflicts}，跳过 ${r.skipped}，失败 ${r.failed}\n保留通知去重记录 ${r.safetyLedgerRetained}",modifier=Modifier.testTag("backupImportResult"));r.explanations.take(20).forEach{Text(it)};if(r.synchronizationPending&&!r.activationPending)OutlinedButton(onClick=model::retrySync,enabled=!state.busy&&!state.syncRecoveryRequired){Text("重试提醒与小组件同步")}}
        if(state.rescueRequested)Button(onClick={android.os.Process.killProcess(android.os.Process.myPid())},modifier=Modifier.fillMaxWidth().testTag("backupRescueRestart")){Text("关闭应用，重新打开后救援")}
        HorizontalDivider();SectionTitle("恢复前快照","仅保存在应用内部，已验证快照全部保留；原件和冲突证据不自动清理")
        if(state.snapshots.isEmpty())Text("暂无恢复前快照")
        state.snapshots.forEachIndexed{i,file->OutlinedButton(onClick={model.previewInternal(file)},enabled=!state.busy&&!state.rescueRequested,modifier=Modifier.fillMaxWidth()){Text("查看快照 ${i+1} · ${file.length()} 字节")}}
        if (state.retainedInputs.isNotEmpty()) {
            SectionTitle("保留的导入备份", "切换预览后仍可重新选择")
            state.retainedInputs.forEachIndexed { index, file ->
                OutlinedButton(onClick = { model.previewInternal(file) }, enabled = !state.busy && !state.rescueRequested,
                    modifier = Modifier.fillMaxWidth()) { Text("查看保留的备份 ${index + 1} · ${file.length()} 字节") }
            }
        }
        OutlinedButton(onClick = { storageOpen = true }, modifier = Modifier.fillMaxWidth().testTag("storageOpen")) {
            Text("存储占用与保护记录")
        }
        SectionTitle("备份说明");Text("任务、规则、单日例外、历史内容快照、分类、年度日历及来源版本、提醒配置与投递状态一并备份；不包含系统句柄和可重建缓存。同一身份内容冲突时，当前版本继续活动，备份原文和双方来源隔离保留并随备份保存，不重复调度。内部快照会随卸载被删除，请使用立即备份保存到应用外。救援未完成时不要卸载或清除应用数据。")
    }}
    if (storageOpen) StorageDetails(model, state.busy) { storageOpen = false }
    if(confirm>0)AlertDialog(onDismissRequest={confirm=0},title={Text(if(confirm==1)"确认合并恢复范围" else "最后确认")},text={Column{
        if(rescue)Text("将先封存损坏数据库及可能存在的WAL、SHM。修复只在副本进行；从已验证备份建立新库，验证不通过就停止。需要关闭并重新打开应用。")
        else{Text("将保留当前独有任务和历史，导入备份独有记录。冲突时当前版本继续活动，备份版本隔离保留。新库验证通过后才切换，通知去重信息保守保留。当前任务 ${state.currentCounts?.get("tasks")?:"未知"}，完成状态 ${state.currentCounts?.get("task_day_states")?:"未知"}。")
            Text("恢复前会自动生成并验证当前数据快照，任何一步失败都不会直接清空后留下半恢复数据。")}
        if(confirm==2)Text("请确认所选备份时间和内容正确。此操作不会把备份自动上传。")
    }},confirmButton={Button(onClick={if(confirm==1)confirm=2 else{confirm=0;if(rescue)model.requestRescue(true,rescueMode) else model.restore(true)}},modifier=Modifier.testTag(if(confirm==1)"backupRestoreNext" else "backupRestoreConfirm")){Text(if(confirm==1)"继续核对" else if(rescue)"保存救援计划" else "确认安全合并恢复")}},dismissButton={TextButton(onClick={confirm=0}){Text("取消")}})
}


@Composable
private fun StorageDetails(model: BackupViewModel, backupBusy: Boolean, close: () -> Unit) {
    val state by model.storage.collectAsState()
    val report = state.report
    val diagnostics = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) {
        it?.let(model::exportStorage)
    }
    LaunchedEffect(backupBusy) { if (!backupBusy) model.refreshStorage() }
    AlertDialog(onDismissRequest = close, title = { Text("存储占用与保护记录") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (backupBusy || report?.operationLocked == true) {
                Text("数据操作正在执行或文件锁不可用。统计待重新核对。", Modifier.testTag("storageBusy"))
            }
            if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (report != null && !report.operationLocked) {
                val labels = listOf(
                    StorageClass.NORMAL_SEALS to "正常封存（符合条件时自动整理）",
                    StorageClass.PROTECTED to "受保护的恢复材料和备份",
                    StorageClass.ISOLATED to "来源或状态待核对的隔离文件",
                    StorageClass.ACTIVE to "连接占用或租约待核对",
                    StorageClass.RECORDS to "校验和清理记录"
                )
                for ((category, label) in labels) {
                    val groups = report.groups.filter { it.category == category }
                    Text("$label · ${groups.size} 组 · ${groups.sumOf { it.bytes }} 字节",
                        Modifier.testTag("storage-${category.name}"))
                }
                if (!report.complete) Text("部分路径无法核对，当前数量和占用为已读到的下限。")
                val cleanup = report.lastCleanup
                Text(if (cleanup == null) "暂无已核验的安全整理记录" else {
                    val whenDone = java.time.Instant.ofEpochMilli(cleanup.completedAt)
                        .atZone(java.time.ZoneId.systemDefault()).toLocalDateTime().withNano(0)
                    "最近一次安全整理 · $whenDone · ${cleanup.bytes} 字节" + if (cleanup.resumed) "（重启后核验完成）" else ""
                }, Modifier.testTag("storageLastCleanup"))
            }
            if (report?.lowSpace == true) Text("剩余空间偏低。请保留恢复证据，并释放设备上的其他空间。",
                Modifier.testTag("storageLowSpace"), color = MaterialTheme.colorScheme.error)
            Text("隔离文件可能包含独有数据，需人工核对。可以保存诊断清单；清单只含容量、类别和状态。先将正常备份保存到应用外，待核对期间保留应用数据。")
            state.message?.let { Text(it) }
            OutlinedButton(onClick = model::refreshStorage, enabled = !state.loading && !backupBusy,
                modifier = Modifier.testTag("storageRefresh")) { Text("刷新统计") }
            OutlinedButton(onClick = { diagnostics.launch("DailyFlow-storage-diagnostics.json") },
                enabled = !state.loading && !backupBusy && report?.operationLocked == false,
                modifier = Modifier.testTag("storageDiagnostic")) { Text("保存诊断清单") }
        }
    }, confirmButton = { TextButton(onClick = close) { Text("关闭") } })
}
