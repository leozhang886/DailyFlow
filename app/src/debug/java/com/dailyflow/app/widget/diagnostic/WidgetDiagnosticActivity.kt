package com.dailyflow.app.widget.diagnostic

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.TextButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.dailyflow.app.BuildConfig
import com.dailyflow.app.DailyFlowApplication
import com.dailyflow.app.widget.usesK80NativeWidget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import com.dailyflow.app.widget.K80RefreshTrace
import com.dailyflow.app.widget.WidgetUpdates

class WidgetDiagnosticActivity : ComponentActivity() {
    private var revision by mutableIntStateOf(0)

    override fun onResume() {
        super.onResume()
        revision++
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            var report by remember { mutableStateOf("正在读取日志…") }
            val scope = rememberCoroutineScope()
            var confirmSeed by remember { mutableStateOf(false) }
            var fixtureBusy by remember { mutableStateOf(false) }
            var fixtureResult by remember { mutableStateOf("") }
            val fixture = remember { WidgetLargeListFixture(application as DailyFlowApplication) }

            fun runFixture(seed: Boolean) {
                fixtureBusy = true
                scope.launch {
                    try {
                        fixtureResult = withContext(Dispatchers.IO) {
                            if (seed) "已生成 ${fixture.seed()} 条测试任务，尾项编号 500。"
                            else fixture.clear().let { "已清理 ${it.deleted} 条测试任务，保留 ${it.retained} 条已编辑的记录。" }
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        fixtureResult = "测试操作未完成。请先确认数据库状态，然后尝试清理测试批次。"
                    } finally {
                        fixtureBusy = false
                    }
                }
            }
            LaunchedEffect(revision) { report = readReport() }
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) {
                    Column(
                        Modifier.safeDrawingPadding().padding(20.dp).fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("Widget 诊断", style = MaterialTheme.typography.headlineSmall)
                        Text("先在桌面添加「DailyFlow 诊断」。请记下 A、B、C 各区是否显示。报告不会包含你的任务标题或备注。")
                        Button(onClick = {
                            scope.launch {
                                report = readReport()
                                val clip = ClipData.newPlainText("DailyFlow Widget 诊断", report)
                                clip.description.extras = PersistableBundle().apply {
                                    putBoolean("android.content.extra.IS_SENSITIVE", true)
                                }
                                getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
                                Toast.makeText(this@WidgetDiagnosticActivity, "已复制诊断报告", Toast.LENGTH_SHORT).show()
                            }
                        }, modifier = Modifier.fillMaxWidth()) { Text("复制诊断报告") }
                        OutlinedButton(onClick = {
                            WidgetDiagnosticProvider.refresh(this@WidgetDiagnosticActivity)
                            scope.launch {
                                delay(1_000)
                                revision++
                            }
                        }, modifier = Modifier.fillMaxWidth()) { Text("刷新诊断 Widget") }
                        if (usesK80NativeWidget()) {
                            OutlinedButton(onClick = {
                                scope.launch {
                                    withContext(Dispatchers.IO) {
                                        K80RefreshTrace.record(this@WidgetDiagnosticActivity, "App 内直接刷新开始")
                                        val result = try {
                                            withTimeoutOrNull(8_000) {
                                                WidgetUpdates.refreshAll(this@WidgetDiagnosticActivity)
                                                "App 内直接刷新结束"
                                            } ?: "App 内直接刷新超时"
                                        } catch (error: CancellationException) {
                                            throw error
                                        } catch (error: Exception) {
                                            "App 内直接刷新失败 · ${K80RefreshTrace.errorTypes(error)}"
                                        }
                                        K80RefreshTrace.record(this@WidgetDiagnosticActivity, result)
                                    }
                                    revision++
                                }
                            }, modifier = Modifier.fillMaxWidth()) { Text("直接刷新正式 Widget") }
                            OutlinedButton(onClick = { confirmSeed = true }, enabled = !fixtureBusy,
                                modifier = Modifier.fillMaxWidth()) { Text("生成 500 条 Widget 测试任务") }
                            OutlinedButton(onClick = { runFixture(false) }, enabled = !fixtureBusy,
                                modifier = Modifier.fillMaxWidth()) { Text("清理本轮 Widget 测试任务") }
                            if (fixtureResult.isNotEmpty()) Text(fixtureResult)
                            if (confirmSeed) {
                                AlertDialog(onDismissRequest = { confirmSeed = false },
                                    title = { Text("生成一次性测试任务？") },
                                    text = { Text("将在今天添加 500 条带测试标记的任务。验证完后在此清理本轮生成的任务。") },
                                    confirmButton = {
                                        TextButton(onClick = { confirmSeed = false; runFixture(true) }) { Text("生成") }
                                    },
                                    dismissButton = { TextButton(onClick = { confirmSeed = false }) { Text("取消") } })
                            }
                        }
                        SelectionContainer(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                            Text(report, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }

    private suspend fun readReport(): String = withContext(Dispatchers.IO) {
        val ids = WidgetDiagnosticProvider.ids(this@WidgetDiagnosticActivity)
        buildString {
            appendLine("DailyFlow ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT} · ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("默认桌面 ${launcherDescription()}")
            appendLine("请附上实际观察 A 静态 / B 固定集合 / C 真实任务。")
            appendLine("以下只记录 App 侧提交和服务返回，屏幕绘制需要实际观察。")
            appendLine()
            if (usesK80NativeWidget()) {
                appendLine("正式 Widget 刷新记录")
                appendLine(K80RefreshTrace.report(this@WidgetDiagnosticActivity).ifBlank { "尚无刷新记录" })
                appendLine()
            }
            append(WidgetDiagnosticJournal.from(this@WidgetDiagnosticActivity).report(ids))
        }
    }

    @Suppress("DEPRECATION")
    private fun launcherDescription(): String = try {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val app = packageManager.resolveActivity(home, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
            ?.activityInfo?.packageName
        if (app.isNullOrBlank() || app == "android") "无法识别"
        else "$app ${packageManager.getPackageInfo(app, 0).versionName.orEmpty()}"
    } catch (_: Exception) {
        "无法识别"
    }
}
