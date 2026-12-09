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
import androidx.compose.material3.Button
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
