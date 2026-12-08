package com.dailyflow.app.widget

import android.app.AlarmManager
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.res.Configuration
import android.os.Build
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.ListView
import android.widget.RemoteViews
import android.widget.TextView
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.glance.LocalGlanceId
import androidx.glance.appwidget.ExperimentalGlanceRemoteViewsApi
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.GlanceRemoteViews
import com.dailyflow.app.R
import com.dailyflow.app.data.RoomTaskRepository
import com.dailyflow.app.domain.EditScope
import java.time.LocalDate
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35], qualifiers = "w411dp-h891dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(ExperimentalGlanceRemoteViewsApi::class)
class WidgetPressureRefreshTest : Round3PressureAudit() {
    private val date get() = LocalDate.now()
    private suspend fun snapshot() = app.widgetStates.observeDate(date).first { !it.loading }
    private fun nodes(v: View): List<View> = listOf(v) + if (v is ViewGroup) {
        (0 until v.childCount).flatMap { nodes(v.getChildAt(it)) }
    } else emptyList()

    @Test fun compactAt300Percent() = check(240, 280, 3f, 7291)
    @Test fun compactAt100Percent() = check(240, 280, 1f, 7292)
    @Test fun smallAt100Percent() = check(180, 200, 1f, 7293)
    @Test fun largeAt100Percent() = check(420, 520, 1f, 7294)

    private fun check(width: Int, height: Int, scale: Float, id: Int) = runBlocking<Unit> {
        val ids = (1..12).map { app.repository.create("合成任务 $it", "", date, null) }
        val raw = RoomTaskRepository(app.database)
        val first = snapshot().tasks
        assertTrue(raw.moveTask(ids[2], ids[1], first[2].sortOrder, first[1].sortOrder))
        val baseline = snapshot()
        val expectedOrder = listOf(ids[0], ids[2], ids[1]) + ids.drop(3)
        assertEquals(expectedOrder, baseline.tasks.map { it.taskId })
        val info = AppWidgetProviderInfo().apply {
            provider = ComponentName(app, DailyTaskWidgetReceiver::class.java)
            initialLayout = R.layout.widget_loading
        }
        val manager = app.getSystemService(AppWidgetManager::class.java)
        shadowOf(manager).addInstalledProvider(info)
        shadowOf(manager).addBoundWidget(id, info)
        @Suppress("DEPRECATION")
        val metrics = android.util.DisplayMetrics().apply {
            setTo(app.resources.displayMetrics)
            scaledDensity = density * scale
        }
        @Suppress("DEPRECATION")
        app.resources.updateConfiguration(Configuration(app.resources.configuration).apply { fontScale = scale }, metrics)
        fun measure(v: View) {
            v.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            v.layout(0, 0, width, height)
        }
        ClockWorkFixture(app).use {
            val host = AppWidgetHostView(app).apply { setAppWidget(id, info) }
            val glance = GlanceAppWidgetManager(app).getGlanceIdBy(id)
            val shell = GlanceRemoteViews().compose(app, DpSize(width.dp, height.dp)) {
                CompositionLocalProvider(LocalGlanceId provides glance) { DailyWidgetContent(baseline, date) }
            }.remoteViews.apply(app, host) as ViewGroup
            measure(shell)
            val list = shell.findViewById<ListView>(R.id.widget_task_list)
            assertTrue(list.height >= 48)
            assertTrue(nodes(shell).any { it.contentDescription?.toString() == date.toString() })
            val icon = nodes(shell).filterIsInstance<ImageView>().single { it.contentDescription == "刷新今日任务" }
            assertEquals(icon.width, icon.height)
            assertTrue(icon.width > 0)
            val button = generateSequence(icon as View) { it.parent as? View }.first { it.isClickable }
            val rect = android.graphics.Rect(0, 0, button.width, button.height)
            shell.offsetDescendantRectToMyCoords(button, rect)
            assertTrue(android.graphics.Rect(0, 0, width, height).contains(rect))
            assertTrue(rect.width() >= 48 && rect.height() >= 48)
            val listBounds = android.graphics.Rect(0, 0, list.width, list.height)
            shell.offsetDescendantRectToMyCoords(list, listBounds)
            assertFalse(android.graphics.Rect.intersects(rect, listBounds))
            val service = Robolectric.buildService(WidgetTaskListService::class.java).create()
            val factory = service.get().onGetViewFactory(WidgetTaskCollection.adapterIntent(app, id, true))
            try {
                factory.onCreate()
                factory.onDataSetChanged()
                assertEquals("合成任务 12", title(factory.getViewAt(11)!!.apply(app, null)))
                val updatedTitle = "合成长标题 " + "滚动后仍能读取".repeat(12)
                raw.updateContent(ids.last(), date, updatedTitle, "", EditScope.SINGLE)
                val alarm = shadowOf(app.getSystemService(AlarmManager::class.java))
                fun hasBoundaryAlarm() = alarm.scheduledAlarms.any { pending ->
                    pending.operation?.let { shadowOf(it).savedIntent.action } == WidgetUpdates.MIDNIGHT
                }
                assertFalse(hasBoundaryAlarm())
                assertTrue(button.performClick())
                await { hasBoundaryAlarm() }
                assertNull(shadowOf(app).nextStartedActivity)
                // Host bridge for the Launcher-side adapter reload and collection-child flag.
                factory.onDataSetChanged()
                assertEquals(ids.size, factory.count)
                assertFalse(factory.hasStableIds())
                assertEquals(expectedOrder, snapshot().tasks.map { it.taskId })
                expectedOrder.forEachIndexed { index, rowId ->
                    val text = title(factory.getViewAt(index)!!.apply(app, null))
                    assertEquals(if (rowId == ids.last()) updatedTitle else "合成任务 " + (ids.indexOf(rowId) + 1), text)
                }
                list.adapter = object : BaseAdapter() {
                    override fun getCount() = factory.count
                    override fun getItem(position: Int) = position
                    override fun getItemId(position: Int) = factory.getItemId(position)
                    override fun hasStableIds() = factory.hasStableIds()
                    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                        factory.getViewAt(position)!!.let { row ->
                            markCollectionChild(row)
                            row.apply(app, parent)
                        }
                }
                measure(shell)
                fun last(): View {
                    repeat(100) { list.scrollListBy(35) }
                    assertEquals(11, list.lastVisiblePosition)
                    assertTrue(list.firstVisiblePosition > 0)
                    return list.getChildAt(list.childCount - 1).also { row -> assertEquals(updatedTitle, title(row)) }
                }
                val row = last()
                val box = row.findViewById<View>(R.id.widget_task_check)
                assertEquals("完成：$updatedTitle", box.contentDescription)
                assertTrue(box.performClick())
                await { app.database.taskDao().dayState(ids.last(), date)?.completed == true }
                assertEquals(1, snapshot().completedCount)
                assertNull(shadowOf(app).nextStartedActivity)

                factory.onDataSetChanged()
                (list.adapter as BaseAdapter).notifyDataSetChanged()
                measure(shell)
                val refreshed = last()
                val undo = refreshed.findViewById<View>(R.id.widget_task_check)
                assertEquals("撤销完成：$updatedTitle", undo.contentDescription)
                assertTrue(undo.performClick())
                await { app.database.taskDao().dayState(ids.last(), date)?.completed != true }
                assertEquals(0, snapshot().completedCount)
                assertNull(shadowOf(app).nextStartedActivity)

                assertTrue(refreshed.findViewById<View>(R.id.widget_task_title).performClick())
                await {
                    val intent = shadowOf(app).nextStartedActivity
                    if (intent == null) false else {
                        assertEquals(ids.last() to date, WidgetNavigation.destination(intent))
                        true
                    }
                }
                val final = snapshot()
                assertEquals(expectedOrder, final.tasks.map { task -> task.taskId })
                assertTrue(final.tasks.none { task -> task.completed })
                println("Widget actual callback and collection validated API "+Build.VERSION.SDK_INT+" "+width+"x"+height+" scale="+scale+" tasks="+final.tasks.size+" scroll="+list.lastVisiblePosition)
            } finally {
                factory.onDestroy()
                service.destroy()
            }
        }
    }

    private fun title(row: View) = row.findViewById<TextView>(R.id.widget_task_title).text.toString()

    private suspend fun await(condition: suspend () -> Boolean) = withTimeout(8_000) {
        while (!condition()) {
            shadowOf(Looper.getMainLooper()).idle()
            delay(20)
        }
    }

    private fun markCollectionChild(row: RemoteViews) {
        if (Build.VERSION.SDK_INT == 28) {
            RemoteViews::class.java.getDeclaredMethod("setIsWidgetCollectionChild", Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(row, true)
        } else {
            val flag = RemoteViews::class.java.getDeclaredField("FLAG_WIDGET_IS_COLLECTION_CHILD").getInt(null)
            RemoteViews::class.java.getDeclaredMethod("addFlags", Int::class.javaPrimitiveType).invoke(row, flag)
        }
    }
}

