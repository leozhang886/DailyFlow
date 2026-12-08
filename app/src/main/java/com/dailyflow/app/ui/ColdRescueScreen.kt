package com.dailyflow.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.dailyflow.app.DailyFlowApplication
import com.dailyflow.app.backup.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun LowSpaceDatabaseScreen(
    message: String = BackupDiskSpace.OPEN_MESSAGE,
    title: String = "任务数据库暂时无法打开",
    retryLabel: String = "重试打开数据库",
    onLater: (() -> Unit)? = null,
    retry: (suspend () -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.safeDrawingPadding().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, style = MaterialTheme.typography.headlineSmall)
            NoticeCard(error ?: message, error = true)
            if (retry != null) Button(enabled = !busy, onClick = {
                busy = true
                scope.launch {
                    try { retry() }
                    catch (e: CancellationException) { throw e }
                    catch (e: BackupFailure) { error = e.explanation }
                    catch (_: Exception) { error = "数据库仍未能验证打开，原件已保留。" }
                    finally { busy = false }
                }
            }) { Text(if (busy) "正在核对" else retryLabel) }
            if (onLater != null) TextButton(enabled = !busy, onClick = onLater) { Text("稍后处理") }
        }
    }
}

@Composable
fun ColdRescueScreen(app:DailyFlowApplication,coldStart:Boolean,initialError:String?,onReload:()->Unit,onStop:()->Unit){
    var phase by remember{mutableStateOf("等待安全检查")};var busy by remember{mutableStateOf(false)}
    var error by remember{mutableStateOf(initialError)};var result by remember{mutableStateOf<RescueResult?>(null)};var attempt by remember{mutableIntStateOf(0)}
    val model:BackupViewModel=viewModel(factory=BackupViewModel.Factory(app.backups));val state by model.state.collectAsState()
    LaunchedEffect(attempt){
        if(ActiveDatabase.rescuePending(app)){
            busy=true
            try{result=DamageRescue.perform(app,coldStart,{phase=it});error=null}
            catch(e:CancellationException){throw e}catch(e:BackupFailure){error=e.explanation}catch(_:Exception){error="救援未能验证完成，原件保留，不会创建空库替代"}
            finally{busy=false}
        }
    }
    BackHandler(enabled=busy){}
    Surface(Modifier.fillMaxSize(),color=MaterialTheme.colorScheme.background){Column(Modifier.fillMaxSize().safeDrawingPadding(),verticalArrangement=Arrangement.spacedBy(12.dp)){
        Text("数据安全救援",Modifier.padding(horizontal=20.dp,vertical=12.dp),style=MaterialTheme.typography.headlineSmall)
        if(busy){LinearProgressIndicator(Modifier.fillMaxWidth());Text(phase,Modifier.padding(20.dp));Text("原件只做字节封存；检查和恢复在副本进行。请勿卸载或清除应用数据。",Modifier.padding(20.dp))}
        else if(result!=null){val r=result!!;NoticeCard("已从所选备份建立并验证新库，任务 ${r.tasksRestored} 条；原始文件 ${r.originalFilesPreserved} 个已封存，副本可读记录 ${r.readableRecords} 条。原库未覆盖，部分提取资料未盲目混入新库。",Modifier.padding(horizontal=20.dp));Button(onClick=onReload,modifier=Modifier.padding(20.dp).fillMaxWidth()){Text("打开恢复后的数据")}}
        else{
            error?.let{NoticeCard(it,Modifier.padding(horizontal=20.dp),error=true)}
            if(ActiveDatabase.rescuePending(app)&&!coldStart)Button(onClick={android.os.Process.killProcess(android.os.Process.myPid())},modifier=Modifier.padding(horizontal=20.dp).fillMaxWidth()){Text("关闭应用，重新打开后救援")}
            else if(ActiveDatabase.rescuePending(app))TextButton(onClick={attempt++},modifier=Modifier.padding(horizontal=20.dp)){Text("重试已保存的救援计划")}
            Box(Modifier.weight(1f)){BackupPanel(state,model,onStop,rescueMode=true)}
        }
    }}
}
