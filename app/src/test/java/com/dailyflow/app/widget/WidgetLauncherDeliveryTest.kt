package com.dailyflow.app.widget

import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.os.Parcel
import android.os.Looper
import android.view.View
import android.view.ViewGroup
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
import com.dailyflow.app.domain.Frequency
import com.dailyflow.app.domain.RecurrenceRule
import java.time.LocalDate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(ExperimentalGlanceRemoteViewsApi::class)
class WidgetLauncherDeliveryTest : Round3PressureAudit() {
    private val today get() = LocalDate.now()

    private fun bind(id: Int): AppWidgetHostView {
        val info = AppWidgetProviderInfo().apply {
            provider = ComponentName(app, DailyTaskWidgetReceiver::class.java)
            initialLayout = R.layout.widget_loading
        }
        val manager = shadowOf(AppWidgetManager.getInstance(app))
        manager.addInstalledProvider(info)
        manager.addBoundWidget(id, info)
        return AppWidgetHostView(app).apply { setAppWidget(id, info) }
    }

    private fun View.texts(): List<String> = when (this) {
        is TextView -> listOf(text.toString())
        is ViewGroup -> (0 until childCount).flatMap { getChildAt(it).texts() }
        else -> emptyList()
    }

    private suspend fun state(date: LocalDate = today) = app.widgetStates.observeDate(date).first { !it.loading }

    private suspend fun render(state: WidgetSnapshot, id: Int, host: AppWidgetHostView = bind(id)): View {
        val glance = GlanceAppWidgetManager(app).getGlanceIdBy(id)
        val payload = GlanceRemoteViews().compose(app, DpSize(300.dp, 440.dp)) {
            CompositionLocalProvider(LocalGlanceId provides glance) { DailyWidgetContent(state, today) }
        }.remoteViews
        val parcel = Parcel.obtain()
        val delivered = try {
            payload.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            RemoteViews.CREATOR.createFromParcel(parcel)
        } finally { parcel.recycle() }
        return delivered.apply(app, host)
    }

    // This host does not complete a RemoteViewsService bind. No factory or adapter is injected.
    @Test fun WIDGET_BLANK_01_fiveRowsArriveWithTheHealthySummary() = runBlocking {
        (1..5).forEach { app.repository.create("合成任务 $it", "", today) }
        val frame = state()
        assertEquals(5, frame.tasks.size)
        val shell = render(frame, 8201)
        assertTrue(shell.texts().any { it.contains("0 / 5") || it.contains("0/5") })
        val adapter = shell.findViewById<ListView>(R.id.widget_task_list).adapter
        assertEquals("Rows must be in the published update when the legacy connection does not complete", 5, adapter?.count ?: 0)
        assertFalse(adapter.hasStableIds())
        assertEquals("合成任务 5", adapter.getView(4, null, shell.findViewById<ListView>(R.id.widget_task_list))
            .findViewById<TextView>(R.id.widget_task_title).text.toString())
    }

    private fun laidOutList(shell: View): ListView {
        shell.measure(View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(440, View.MeasureSpec.EXACTLY))
        shell.layout(0, 0, 300, 440)
        return requireNotNull(shell.findViewById(R.id.widget_task_list))
    }

    @Test fun WIDGET_BLANK_02_countsScrollAndTailWithoutAFactory() = runBlocking {
        val id = 8202
        val repo = RoomTaskRepository(app.database)
        val host = bind(id)
        val empty = render(state(), id, host)
        assertNull(empty.findViewById<View>(R.id.widget_task_list))
        assertTrue(empty.texts().any { "暂无任务" in it })
        var created = 0
        for (count in listOf(1, 2, 5, 20, 64)) {
            ((created + 1)..count).forEach { repo.create("任务 $it", "", today) }
            created = count
            val list = laidOutList(render(state(), id, host))
            assertEquals("Published collection for $count tasks", count, list.adapter?.count ?: 0)
            assertFalse(list.adapter.hasStableIds())
            if (count >= 20) {
                repeat(100) { list.scrollListBy(48) }
                assertEquals(count - 1, list.lastVisiblePosition)
                assertEquals("任务 $count", list.getChildAt(list.childCount - 1)
                    .findViewById<TextView>(R.id.widget_task_title).text.toString())
            }
        }
    }

    @Test fun WIDGET_BLANK_03_inlineClicksRouteToTheTaskAndRefreshCompletion() = runBlocking<Unit> {
        val id = 8203
        val item = RoomTaskRepository(app.database).create("直接操作的合成任务", "", today)
        val host = bind(id)
        suspend fun row() = laidOutList(render(state(), id, host)).getChildAt(0)
        suspend fun awaitCompleted(expected: Boolean) = withTimeout(8_000) {
            while ((app.database.taskDao().dayState(item, today)?.completed == true) != expected) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(20)
            }
        }
        val first = row()
        assertTrue(first.findViewById<View>(R.id.widget_task_title).performClick())
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(item to today, WidgetNavigation.destination(requireNotNull(shadowOf(app).nextStartedActivity)))
        val check = first.findViewById<View>(R.id.widget_task_check)
        assertTrue(check.performClick())
        awaitCompleted(true)
        assertNull(shadowOf(app).nextStartedActivity)
        assertEquals(1, state().completedCount)
        assertTrue(check.performClick())
        val undo = row().findViewById<View>(R.id.widget_task_check)
        assertTrue(undo.contentDescription.toString().startsWith("撤销完成"))
        assertTrue(undo.performClick())
        awaitCompleted(false)
        assertNull(shadowOf(app).nextStartedActivity)
        assertEquals(0, state().completedCount)
    }

    @Test fun WIDGET_BLANK_04_refreshDateRuleAndWidgetInstanceUseCurrentRows() = runBlocking {
        val repo = RoomTaskRepository(app.database)
        val id = 8204
        val secondId = 8205
        val tomorrow = today.plusDays(1)
        val recurring = repo.create("每日任务", "", today, RecurrenceRule(Frequency.DAILY))
        val toDelete = repo.create("将删除", "", today)
        val firstHost = bind(id)
        val secondHost = bind(secondId)
        assertEquals(2, laidOutList(render(state(), id, firstHost)).adapter.count)
        assertEquals(1, laidOutList(render(state(tomorrow), secondId, secondHost)).adapter.count)
        val series = repo.observeSeries().first().single { it.taskId == recurring }
        repo.changeRecurrence(recurring, today, RecurrenceRule(Frequency.WEEKLY, weekdays = setOf(today.dayOfWeek)),
            series.revision)
        repo.delete(toDelete, today, EditScope.SINGLE)
        assertEquals(1, laidOutList(render(state(), id, firstHost)).adapter.count)
        val next = render(state(tomorrow), secondId, secondHost)
        assertNull(next.findViewById<View>(R.id.widget_task_list))
        assertTrue(next.texts().any { "暂无任务" in it })
        assertEquals(listOf(recurring), repo.observeDay(today).first().map { it.taskId })
    }

    @Test fun WIDGET_BLANK_05_largeDatasetKeepsTheEntireLegacyCollection() = runBlocking {
        val id = 8206
        val repo = RoomTaskRepository(app.database)
        (1..129).forEach { repo.create("大列表 $it", "", today) }
        val list = laidOutList(render(state(), id))
        assertEquals(0, list.adapter?.count ?: 0)
        val service = Robolectric.buildService(WidgetTaskListService::class.java).create().get()
        val factory = service.onGetViewFactory(WidgetTaskCollection.adapterIntent(app, id, false))
        try {
            factory.onCreate()
            factory.onDataSetChanged()
            assertEquals(129, factory.count)
            assertFalse(factory.hasStableIds())
            assertEquals("大列表 129", factory.getViewAt(128)!!.apply(app, null)
                .findViewById<TextView>(R.id.widget_task_title).text.toString())
        } finally { factory.onDestroy() }
    }

    @Config(sdk = [28])
    @Test fun WIDGET_BLANK_06_legacyHostKeepsFiveRowsAndRecreatesFactory() = runBlocking {
        val id = 8207
        val repo = RoomTaskRepository(app.database)
        val keys = (1..5).map { repo.create("旧版任务 $it", "", today) }
        val shell = render(state(), id)
        assertTrue(shell.texts().any { it.contains("0 / 5") || it.contains("0/5") })
        assertNotNull(shell.findViewById<View>(R.id.widget_task_list))
        val service = Robolectric.buildService(WidgetTaskListService::class.java).create().get()
        val intent = WidgetTaskCollection.adapterIntent(app, id, true)
        val first = service.onGetViewFactory(intent)
        first.onCreate()
        first.onDataSetChanged()
        assertEquals(5, first.count)
        first.onDestroy()
        repo.delete(keys.last(), today, EditScope.SINGLE)
        val recreated = service.onGetViewFactory(intent)
        try {
            recreated.onCreate()
            recreated.onDataSetChanged()
            assertEquals(4, recreated.count)
            assertFalse(recreated.hasStableIds())
        } finally { recreated.onDestroy() }
    }

    @Test fun WIDGET_K80_01_compatibilityMatchesOnlyTheObservedDebugConfiguration() {
        assertTrue(shouldUseK80CompatibilityService(true, 37, "Xiaomi", "24122RKC7C"))
        assertFalse(shouldUseK80CompatibilityService(false, 37, "Xiaomi", "24122RKC7C"))
        assertFalse(shouldUseK80CompatibilityService(true, 36, "Xiaomi", "24122RKC7C"))
        assertFalse(shouldUseK80CompatibilityService(true, 38, "Xiaomi", "24122RKC7C"))
        assertFalse(shouldUseK80CompatibilityService(true, 37, "Xiaomi", "24122RKC7G"))
        assertFalse(shouldUseK80CompatibilityService(true, 37, "Another Manufacturer", "24122RKC7C"))
    }

    @Test fun WIDGET_K80_02_compatibilityUsesTheOriginalFactoryAndFreshRows() = runBlocking<Unit> {
        val id = 8208
        val repo = RoomTaskRepository(app.database)
        val first = repo.create("Synthetic original widget 1", "", today)
        val second = repo.create("Synthetic original widget 2", "", today)
        val frame = state()
        assertEquals(listOf(first, second), frame.tasks.map { it.taskId })
        val host = bind(id)
        val direct = WidgetTaskCollection.views(app, id, false, frame.tasks)
            .apply(app, host).findViewById<ListView>(R.id.widget_task_list)
        assertEquals(2, direct.adapter?.count)
        val compatibility = WidgetTaskCollection.views(app, id, false, frame.tasks, k80Compatibility = true)
            .apply(app, host).findViewById<ListView>(R.id.widget_task_list)
        assertEquals(0, compatibility.adapter?.count ?: 0)

        val legacy = WidgetTaskCollection.adapterIntent(app, id, false)
        val request = WidgetTaskCollection.adapterIntent(app, id, false, k80Compatibility = true)
        assertEquals(legacy.component, request.component)
        assertEquals(legacy.data?.pathSegments, request.data?.pathSegments)
        assertNotEquals(legacy.data, request.data)
        assertEquals("k80-android17", request.data?.getQueryParameter("transport"))

        val service = Robolectric.buildService(WidgetTaskListService::class.java).create().get()
        val factory = service.onGetViewFactory(request)
        fun title(position: Int) = requireNotNull(factory.getViewAt(position)).apply(app, null)
            .findViewById<TextView>(R.id.widget_task_title).text.toString()
        try {
            factory.onCreate()
            factory.onDataSetChanged()
            assertFalse(factory.hasStableIds())
            assertEquals(2, factory.count)
            assertEquals("Synthetic original widget 1", title(0))
            assertEquals("Synthetic original widget 2", title(1))
            repo.delete(first, today, EditScope.SINGLE)
            factory.onDataSetChanged()
            assertEquals(1, factory.count)
            assertEquals("Synthetic original widget 2", title(0))
            assertNull(factory.getViewAt(1))
        } finally {
            factory.onDestroy()
        }
    }
}
