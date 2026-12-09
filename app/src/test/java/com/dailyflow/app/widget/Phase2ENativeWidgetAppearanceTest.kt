package com.dailyflow.app.widget

import android.Manifest
import android.os.Build
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.view.View
import android.widget.TextView
import com.dailyflow.app.R
import com.dailyflow.app.domain.Frequency
import com.dailyflow.app.domain.RecurrenceRule
import com.dailyflow.app.domain.Priority
import com.dailyflow.app.domain.ReminderSetting
import com.dailyflow.app.domain.TaskDraft
import java.time.LocalDate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35], qualifiers = "w411dp-h891dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class Phase2ENativeWidgetAppearanceTest : Round3PressureAudit() {
    @Test fun nativeRowsUseTheirOwnThemeKeepMetadataAndAccuratelyDescribeUndo() = runBlocking<Unit> {
        if (Build.VERSION.SDK_INT >= 33) shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val date = LocalDate.now()
        val title = "合成 Widget 长标题 " + "用于验证行样式".repeat(8)
        val id = app.repository.createTask(TaskDraft(title=title, date=date,
            priority=Priority.HIGH, rule=RecurrenceRule(Frequency.DAILY), reminder=ReminderSetting(true, 615, 0)))
        app.repository.setCompleted(id, date, true)
        val snapshot = app.widgetStates.observeDate(date).first { !it.loading }
        assertNull(snapshot.attention)
        assertEquals(id, snapshot.tasks.single().taskId)
        val host = shadowOf(AppWidgetManager.getInstance(app))
        val info = AppWidgetProviderInfo().apply {
            provider = ComponentName(app, DailyTaskWidgetReceiver::class.java)
            initialLayout = R.layout.widget_loading
        }
        host.addInstalledProvider(info)
        host.addBoundWidget(1771, info)
        val service = Robolectric.buildService(WidgetTaskListService::class.java).create()
        try {
            for ((qualifiers, rgb) in listOf("notnight" to 0xFF172033.toInt(), "night" to 0xFFF1F5F9.toInt())) {
                RuntimeEnvironment.setQualifiers("w411dp-h891dp-$qualifiers-mdpi")
                for (detailed in listOf(true,false)) {
                    val rows = service.get().onGetViewFactory(WidgetTaskCollection.adapterIntent(app,1771,detailed))
                    try {
                        rows.onCreate()
                        rows.onDataSetChanged()
                        assertEquals(1, rows.count)
                        assertFalse(rows.hasStableIds())
                        val row = requireNotNull(rows.getViewAt(0)).apply(app, null)
                        row.measure(View.MeasureSpec.makeMeasureSpec(220, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
                        row.layout(0, 0, 220, row.measuredHeight)
                        val label = row.findViewById<TextView>(R.id.widget_task_title)
                        val metadata = row.findViewById<TextView>(R.id.widget_task_metadata)
                        val check = row.findViewById<View>(R.id.widget_task_check)
                        assertEquals(title,label.text.toString())
                        assertEquals(rgb,label.currentTextColor)
                        assertTrue(label.lineCount >= 2)
                        assertEquals("撤销完成："+title, check.contentDescription.toString())
                        assertTrue(check.width >= 48 && check.height >= 48)
                        assertEquals(if (detailed) View.VISIBLE else View.GONE, metadata.visibility)
                        assertEquals(if (detailed) "高优先级 · 提醒 10:15" else "",metadata.text.toString())
                    } finally { rows.onDestroy() }
                }
            }
        } finally { service.destroy() }
    }
}
