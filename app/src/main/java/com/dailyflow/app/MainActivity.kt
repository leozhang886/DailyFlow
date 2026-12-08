package com.dailyflow.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dailyflow.app.ui.DailyViewModel
import com.dailyflow.app.ui.DayUiState
import java.time.format.DateTimeFormatter
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val repository = (application as DailyFlowApplication).repository
        val model = ViewModelProvider(this, DailyViewModel.Factory(repository))[DailyViewModel::class.java]
        setContent {
            MaterialTheme(colorScheme = lightColorScheme(primary = Color(0xFF2563EB))) {
                val state by model.state.collectAsStateWithLifecycle()
                DailyScreen(state, model::previousDay, model::today, model::nextDay) { task, done -> model.setCompleted(task, done) }
            }
        }
    }
}

@Composable
fun DailyScreen(state: DayUiState, previous: () -> Unit, today: () -> Unit, next: () -> Unit,
                complete: (com.dailyflow.app.domain.TaskOccurrence, Boolean) -> Unit) {
    Surface(Modifier.fillMaxSize(), color = Color(0xFFF7F9FC)) {
        Column(Modifier.fillMaxSize().systemBarsPadding().padding(24.dp)) {
            Text("DailyFlow", style = MaterialTheme.typography.headlineLarge)
            Spacer(Modifier.height(24.dp))
            Text(state.date.format(DateTimeFormatter.ofPattern("yyyy年M月d日 EEEE", Locale.SIMPLIFIED_CHINESE)),
                style = MaterialTheme.typography.titleLarge)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = previous) { Text("前一天") }
                TextButton(onClick = today) { Text("今天") }
                TextButton(onClick = next) { Text("后一天") }
            }
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (state.tasks.isEmpty()) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Text("这一天暂无任务", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(state.tasks, key = { it.taskId + ":" + it.date }) { task ->
                        Card {
                            Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = task.completed, onCheckedChange = { complete(task, it) })
                                Column {
                                    Text(task.title, textDecoration = if (task.completed) TextDecoration.LineThrough else TextDecoration.None)
                                    if (task.note.isNotEmpty()) Text(task.note, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
