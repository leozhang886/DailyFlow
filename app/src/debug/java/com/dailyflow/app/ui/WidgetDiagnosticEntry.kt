package com.dailyflow.app.ui

import android.content.Intent
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.layout.fillMaxWidth
import com.dailyflow.app.widget.diagnostic.WidgetDiagnosticActivity

@Composable
internal fun WidgetDiagnosticEntry() {
    val context = LocalContext.current
    OutlinedButton(
        onClick = { context.startActivity(Intent(context, WidgetDiagnosticActivity::class.java)) },
        modifier = Modifier.fillMaxWidth(),
    ) { Text("Widget 诊断") }
}
