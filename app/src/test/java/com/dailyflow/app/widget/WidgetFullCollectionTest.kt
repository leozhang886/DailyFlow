package com.dailyflow.app.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Looper
import android.os.Parcel
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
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
import com.dailyflow.app.calendar.PersonalDayMode
import com.dailyflow.app.domain.*
import com.dailyflow.app.ui.DailyViewModel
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
class WidgetFullCollectionTest : Round3PressureAudit() {
    private val today get() = LocalDate.now()

    private fun bind(id: Int): AppWidgetProviderInfo {
        val info = AppWidgetProviderInfo().apply {
            provider = ComponentName(app, DailyTaskWidgetReceiver::class.java)
            initialLayout = R.layout.widget_loading
        }
        shadowOf(AppWidgetManager.getInstance(app)).addInstalledProvider(info)
        shadowOf(AppWidgetManager.getInstance(app)).addBoundWidget(id, info)
        return info
    }

    private suspend fun create(count: Int): List<String> = (1..count).map { i ->
        app.repository.create("桌面任务 $i", "", today, null)
    }

    private suspend fun frame(date: LocalDate = today): WidgetSnapshot =
        app.widgetStates.observeDate(date).first { !it.loading }

    private fun factory(id: Int) = Robolectric.buildService(WidgetTaskListService::class.java).create().get()
        .onGetViewFactory(WidgetTaskCollection.adapterIntent(app, id, true)).also { it.onCreate(); it.onDataSetChanged() }

    private fun measure(view: View, width: Int, height: Int) {
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, width, height)
    }

    private suspend fun render(state: WidgetSnapshot, id: Int, width: Int, height: Int, font: Float = 1f): ViewGroup {
        @Suppress("DEPRECATION")
        val metrics = android.util.DisplayMetrics().apply {
            setTo(app.resources.displayMetrics)
            scaledDensity = density * font
        }
        @Suppress("DEPRECATION")
        app.resources.updateConfiguration(Configuration(app.resources.configuration).apply { fontScale = font }, metrics)
        val host = AppWidgetHostView(app).apply { setAppWidget(id, bind(id)) }
        val glance = GlanceAppWidgetManager(app).getGlanceIdBy(id)
        val remotes = GlanceRemoteViews().compose(app, DpSize(width.dp, height.dp)) {
            CompositionLocalProvider(LocalGlanceId provides glance) { DailyWidgetContent(state, today) }
        }.remoteViews
        val result = remotes.apply(app, host) as ViewGroup
        measure(result, width, height)
        return result
    }

    private fun nodes(root: View): List<View> = listOf(root) + if (root is ViewGroup) {
        (0 until root.childCount).flatMap { nodes(root.getChildAt(it)) }
    } else emptyList()

    private fun template(id: Int): PendingIntent {
        WidgetTaskCollection.views(app, id, true)
        val mutable = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        return requireNotNull(PendingIntent.getBroadcast(app, 0, WidgetClickIntents.rowTemplate(app, id),
            PendingIntent.FLAG_NO_CREATE or mutable))
    }

    private fun send(id: Int, task: TaskOccurrence, templateId: Int = id) =
        template(templateId).send(app, 0, WidgetClickIntents.rowFillIn(app, id, task))

    private suspend fun awaitState(id: String, completed: Boolean) = withTimeout(8_000) {
        while ((app.database.taskDao().dayState(id, today)?.completed == true) != completed) {
            shadowOf(Looper.getMainLooper()).idle()
            delay(20)
        }
    }

    @Test fun factoryCountIncludesEmptyTwoFiveTenAndTwentyInRoomOrder() = runBlocking {
        val expected = create(20)
        bind(810)
        val list = factory(810)
        assertEquals(20, list.count)
        assertEquals(expected, frame().tasks.map { it.taskId })
        val expectedTitles = (1..20).map { "桌面任务 $it" }
        assertEquals(expectedTitles, (0 until list.count).map { position ->
            requireNotNull(list.getViewAt(position)).apply(app, null)
                .findViewById<TextView>(R.id.widget_task_title).text.toString()
        })
        assertEquals(20, (0 until list.count).map(list::getItemId).toSet().size)
        assertNull(list.getViewAt(20))
        assertTrue(list.hasStableIds())
        for (count in listOf(10, 5, 2, 0)) {
            // Use the same API that deletes tasks from the normal application list.
            frame().tasks.drop(count).forEach { app.repository.delete(it.taskId, today, EditScope.SINGLE) }
            list.onDataSetChanged()
            assertEquals(count, list.count)
        }
        val shell = render(frame(), 810, 240, 280)
        assertNull(shell.findViewById<ListView>(R.id.widget_task_list))
        assertTrue(nodes(shell).filterIsInstance<TextView>().any { it.text.contains("暂无任务") })
        list.onDestroy()
    }

    @Test fun nativeListScrollsToLastFactoryRowInCompactViewport() = runBlocking {
        val ids = create(20)
        ClockWorkFixture(app).use {
            val shell = render(frame(), 811, 180, 200)
            val list = requireNotNull(shell.findViewById<ListView>(R.id.widget_task_list))
            val factory = factory(811)
            assertTrue("viewport should hold a touch target", list.height >= 48)
            // Robolectric does not host a Launcher Binder connection. Feed the real row factory
            // to the actual ListView produced by Glance/RemoteViews, then exercise native scrolling.
            list.adapter = object : BaseAdapter() {
                override fun getCount() = factory.count
                override fun getItem(position: Int) = position
                override fun getItemId(position: Int) = factory.getItemId(position)
                override fun hasStableIds() = true
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val row = requireNotNull(factory.getViewAt(position))
                    // The framework factory Binder normally sets this flag on collection rows.
                    val remoteClass = RemoteViews::class.java
                    if (Build.VERSION.SDK_INT == 28) {
                        remoteClass.getDeclaredMethod("setIsWidgetCollectionChild", Boolean::class.javaPrimitiveType)
                            .apply { isAccessible = true }.invoke(row, true)
                    } else {
                        val flag = remoteClass.getDeclaredField("FLAG_WIDGET_IS_COLLECTION_CHILD").getInt(null)
                        remoteClass.getDeclaredMethod("addFlags", Int::class.javaPrimitiveType).invoke(row, flag)
                    }
                    return row.apply(app, parent)
                }
            }
            measure(shell, 180, 200)
            assertEquals(0, list.firstVisiblePosition)
            assertTrue(list.canScrollVertically(1))
            repeat(60) { list.scrollListBy(45) }
            assertEquals(19, list.lastVisiblePosition)
            assertTrue(list.firstVisiblePosition > 0)
            val last = list.getChildAt(list.childCount - 1)
            assertEquals("桌面任务 20", last.findViewById<TextView>(R.id.widget_task_title).text)
            val checkbox = last.findViewById<View>(R.id.widget_task_check)
            assertEquals("完成：桌面任务 20", checkbox.contentDescription)
            assertTrue(checkbox.performClick())
            awaitState(ids.last(), true)
            assertEquals(1, frame().completedCount)
            assertNull(shadowOf(app).nextStartedActivity)
            factory.onDestroy()
        }
    }

    @Test fun everyRowCanCompleteAndUndoThroughInstanceBoundAndroidBroadcast() = runBlocking {
        val ids = create(20)
        ClockWorkFixture(app).use {
            bind(812); bind(813)
            val list = factory(812)
            val initial = frame()
            val wrong = Intent(WidgetClickIntents.rowTemplate(app, 813)).putExtras(WidgetClickIntents.rowFillIn(app, 812, initial.tasks.last()))
            assertNull(WidgetClickIntents.decodeRow(app, wrong))
            send(812, initial.tasks.last(), templateId = 813)
            for ((index, id) in ids.withIndex()) {
                val task = frame().tasks.single { it.taskId == id }
                send(812, task)
                awaitState(id, true)
                if (index == 0) send(813, task) // Retain the old occurrence proof from a second widget.
            }
            assertEquals(20, frame().completedCount)
            list.onDataSetChanged()
            assertTrue(requireNotNull(list.getViewAt(19)).apply(app, null)
                .findViewById<View>(R.id.widget_task_check).contentDescription.startsWith("撤销完成"))
            for (id in ids.reversed()) {
                send(813, frame().tasks.single { it.taskId == id })
                awaitState(id, false)
            }
            assertEquals(0, frame().completedCount)
            assertEquals(20, list.count)
            list.onDestroy()
        }
    }

    @Test fun realResizeDimensionsRetainListAndLargeFontControls() = runBlocking {
        create(2)
        val widget = DailyTaskWidget()
        assertEquals(androidx.glance.appwidget.SizeMode.Exact, widget.sizeMode)
        val snapshot = frame()
        val widthHeightFont = listOf(Triple(180, 200, 1f), Triple(180, 200, 3f), Triple(362, 200, 2f),
            Triple(180, 477, 1f), Triple(271, 347, 1.5f), Triple(420, 520, 1f))
        for ((width, height, font) in widthHeightFont) {
            val root = render(snapshot, 814, width, height, font)
            val list = requireNotNull(root.findViewById<ListView>(R.id.widget_task_list))
            assertTrue("width $width × height $height, font $font, list height=${list.height}", list.height >= 48)
            val text = nodes(root).filterIsInstance<TextView>()
            assertTrue(text.any { it.text.toString().replace(" ", "").contains("0/2") })
            val labels = text.map { it.text.toString() }
            assertTrue("$width × $height at $font, labels=$labels",
                labels.any { it == today.toString() || it == "${today.monthValue}/${today.dayOfMonth}" })
        }
    }

    @Test fun longTaskTitleWrapsAndKeepsIndependentCheckHitTarget() = runBlocking {
        val long = "这是需要在桌面换行浏览的较长任务名称 · ".repeat(5).trim()
        app.repository.create(long, "", today, null)
        bind(815)
        val list = factory(815)
        val row = requireNotNull(list.getViewAt(0)).apply(app, null)
        row.measure(View.MeasureSpec.makeMeasureSpec(154, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
        row.layout(0, 0, 154, row.measuredHeight)
        val title = row.findViewById<TextView>(R.id.widget_task_title)
        val check = row.findViewById<View>(R.id.widget_task_check)
        assertEquals(long, title.text.toString())
        assertTrue(title.lineCount >= 2)
        assertTrue(check.width >= 48 && check.height >= 48)
        assertTrue(check.right <= (title.parent as View).left)
        list.onDestroy()
    }

    @Test fun sharedAppOrderUpdatesNativeFactoryWithoutApplyingAppFilters() = runBlocking {
        val ids = create(5)
        val draft = requireNotNull(app.repository.loadDraft(ids.last(), today, EditScope.SINGLE))
        app.repository.updateTask(ids.last(), today, draft.copy(priority = Priority.HIGH), EditScope.SINGLE)
        ClockWorkFixture(app).use {
            bind(816)
            val factory = factory(816)
            val model = DailyViewModel(app.repository, taskOrder = app.taskOrder)
            model.setSort(TaskSort.PRIORITY)
            model.setSearchQuery("桌面任务 1")
            val appState = model.state.first { !it.loading && it.options.sort == TaskSort.PRIORITY }
            val widget = frame()
            assertEquals(listOf(ids.first()), appState.visibleTasks.map { it.taskId })
            assertEquals(ids.last(), widget.tasks.first().taskId)
            assertEquals(5, widget.tasks.size)
            factory.onDataSetChanged()
            assertEquals("桌面任务 5", requireNotNull(factory.getViewAt(0)).apply(app, null)
                .findViewById<TextView>(R.id.widget_task_title).text)
            assertEquals(TaskSort.PRIORITY, com.dailyflow.app.data.TaskOrderPreference(app).sort.value)
            factory.onDestroy()
        }
    }

    @Test fun oldRowsCannotWriteAfterRemovalDateOrPersonalRuleChange() = runBlocking {
        val ordinary = create(2)
        val calendarId = app.repository.create("按个人工作日", "", today, RecurrenceRule(Frequency.WORKDAY))
        ClockWorkFixture(app).use {
            app.calendars.personal.setDay(today, PersonalDayMode.AS_WORKDAY)
            bind(817)
            val old = frame().tasks.associateBy { it.taskId }
            val original = requireNotNull(old[calendarId])
            app.calendars.personal.setDay(today, PersonalDayMode.AS_REST_DAY)
            app.repository.delete(ordinary.first(), today, EditScope.SINGLE)
            send(817, original)
            send(817, requireNotNull(old[ordinary.first()]))
            send(817, requireNotNull(old[ordinary.last()]).copy(date = today.minusDays(1)))
            val current = frame()
            assertEquals(listOf(ordinary.last()), current.tasks.map { it.taskId })
            val factory = factory(817)
            assertEquals(1, factory.count)
            assertEquals(0, app.database.taskDao().dayStateCount())
            factory.onDestroy()
        }
    }

    @Test fun remoteUpdatePayloadContainsOneAdapterForThousandsOfRows() = runBlocking {
        val display = List(4_000) { index -> TaskOccurrence("fixture-$index", today, "仅用于压力测试", "",
            false, false, false) }
        val payload = WidgetTaskCollection.views(app, 818, false)
        val parcel = Parcel.obtain()
        try {
            payload.writeToParcel(parcel, 0)
            assertTrue("adapter setup should stay small", parcel.dataSize() < 16_384)
            bind(818)
            val factory = WidgetTaskListFactory(app, 818, false) { WidgetSnapshot(today, display) }
            factory.onDataSetChanged()
            assertEquals(display.size, factory.count)
            assertNotNull(factory.getViewAt(display.lastIndex))
            factory.onDestroy()
        } finally { parcel.recycle() }
    }
}
