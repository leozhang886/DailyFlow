package com.dailyflow.app.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ListView
import android.widget.RemoteViews
import android.widget.TextView
import com.dailyflow.app.MainActivity
import com.dailyflow.app.R
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.data.RoomTaskRepository
import com.dailyflow.app.data.TaskEntity
import com.dailyflow.app.domain.EditScope
import com.dailyflow.app.domain.Frequency
import com.dailyflow.app.domain.RecurrenceRule
import com.dailyflow.app.domain.Priority
import com.dailyflow.app.domain.TaskSort
import com.dailyflow.app.ui.DailyViewModel
import com.dailyflow.app.ui.TaskPage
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
class WidgetDetailEntryFixTest : Round3PressureAudit() {
    private val today get() = LocalDate.now()
    private val main get() = shadowOf(Looper.getMainLooper())

    private fun list(id: Int): ListView {
        val info = AppWidgetProviderInfo().apply {
            provider = ComponentName(app, DailyTaskWidgetReceiver::class.java)
            initialLayout = R.layout.widget_loading
        }
        val manager = shadowOf(AppWidgetManager.getInstance(app))
        manager.addInstalledProvider(info)
        manager.addBoundWidget(id, info)
        val host = AppWidgetHostView(app).apply { setAppWidget(id, info) }
        return WidgetTaskCollection.views(app, id, false).apply(app, host).findViewById(R.id.widget_task_list)
    }

    private fun factory(id: Int) = Robolectric.buildService(WidgetTaskListService::class.java).create().get()
        .onGetViewFactory(WidgetTaskCollection.adapterIntent(app, id, false)).also {
            it.onCreate()
            it.onDataSetChanged()
        }

    private fun measure(view: View) {
        view.measure(View.MeasureSpec.makeMeasureSpec(180, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(150, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 180, 150)
    }

    private fun applyRow(remote: RemoteViews, list: ListView): View {
        // RemoteViewsFactory's Binder normally marks row RemoteViews as collection children.
        val type = RemoteViews::class.java
        if (Build.VERSION.SDK_INT == 28) {
            type.getDeclaredMethod("setIsWidgetCollectionChild", Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(remote, true)
        } else {
            val flag = type.getDeclaredField("FLAG_WIDGET_IS_COLLECTION_CHILD").getInt(null)
            type.getDeclaredMethod("addFlags", Int::class.javaPrimitiveType).invoke(remote, flag)
        }
        return remote.apply(app, list)
    }

    private fun showRow(list: ListView, remote: RemoteViews): View {
        list.adapter = object : BaseAdapter() {
            override fun getCount() = 1
            override fun getItem(position: Int) = remote
            override fun getItemId(position: Int) = 0L
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View = applyRow(remote, list)
        }
        measure(list)
        return requireNotNull(list.getChildAt(0))
    }

    private fun title(row: View) = row.findViewById<TextView>(R.id.widget_task_title)

    private fun clickTitle(row: View, expectedId: String): Intent {
        assertTrue(title(row).performClick())
        main.idle()
        val intent = requireNotNull(shadowOf(app).nextStartedActivity)
        assertEquals(ComponentName(app, MainActivity::class.java), intent.component)
        assertEquals(expectedId to today, WidgetNavigation.destination(intent))
        assertNull(shadowOf(app).nextStartedActivity)
        return intent
    }

    @Test fun firstMiddleAndScrolledTwentiethOpenTheirOwnDetailsWhileCheckOnlyWrites() = runBlocking<Unit> {
        val ids = (1..20).map { app.repository.create("Widget task $it", "Note $it", today) }
        ClockWorkFixture(app).use {
            val list = list(4720)
            val factory = factory(4720)
            try {
                list.adapter = object : BaseAdapter() {
                    override fun getCount() = factory.count
                    override fun getItem(position: Int) = position
                    override fun hasStableIds() = factory.hasStableIds()
                    override fun getItemId(position: Int) = factory.getItemId(position)
                    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                        applyRow(requireNotNull(factory.getViewAt(position)), list)
                }
                measure(list)
                val first = clickTitle(list.getChildAt(0), ids.first())
                repeat(10) { list.scrollListBy(43) }
                val middle = list.getChildAt(9 - list.firstVisiblePosition)
                assertEquals("Widget task 10", title(middle).text.toString())
                val tenth = clickTitle(middle, ids[9])
                repeat(50) { list.scrollListBy(43) }
                assertEquals(19, list.lastVisiblePosition)
                val tail = list.getChildAt(19 - list.firstVisiblePosition)
                val twentieth = clickTitle(tail, ids.last())
                assertEquals(3, listOf(first.data, tenth.data, twentieth.data).toSet().size)
                assertEquals(0, app.database.taskDao().dayStateCount())
                assertTrue(tail.findViewById<View>(R.id.widget_task_check).performClick())
                withTimeout(8_000) {
                    while (app.database.taskDao().dayState(ids.last(), today)?.completed != true) {
                        main.idle()
                        delay(20)
                    }
                }
                assertNull(shadowOf(app).nextStartedActivity)
                assertEquals(1, app.database.taskDao().dayStateCount())
                assertEquals(listOf(ids.last()), app.repository.observeDay(today).first().filter { it.completed }.map { it.taskId })
            } finally {
                factory.onDestroy()
            }
        }
    }

    @Test fun cachedTitleKeepsExactIdentityAfterRefreshAndDeletionDoesNotOpenANeighbor() = runBlocking<Unit> {
        val first = app.repository.create("Initially first", "", today)
        val second = app.repository.create("Eventually first", "", today)
        val secondDraft = requireNotNull(app.repository.loadDraft(second, today, EditScope.SINGLE))
        app.repository.updateTask(second, today, secondDraft.copy(priority = Priority.HIGH), EditScope.SINGLE)
        ClockWorkFixture(app).use {
            val firstList = list(4721)
            val secondList = list(4722)
            val firstFactory = factory(4721)
            val secondFactory = factory(4722)
            try {
                val cached = showRow(firstList, requireNotNull(firstFactory.getViewAt(0)))
                app.taskOrder.set(TaskSort.PRIORITY)
                firstFactory.onDataSetChanged()
                secondFactory.onDataSetChanged()
                val fresh = showRow(secondList, requireNotNull(secondFactory.getViewAt(0)))
                clickTitle(fresh, second)
                clickTitle(cached, first)
                app.repository.delete(first, today, EditScope.SINGLE)
                val route = clickTitle(cached, first)
                val model = DailyViewModel(app.repository)
                val (id, day) = requireNotNull(WidgetNavigation.destination(route))
                model.openWidgetTask(id, day)
                val result = withTimeout(5_000) { model.interaction.first { it.message != null || it.detail != null } }
                assertEquals("该任务已删除或移动", result.message)
                assertNull(result.detail)
                assertNotEquals(TaskPage.DETAILS, result.page)
                assertEquals(listOf(second), app.repository.observeDay(today).first().map { it.taskId })
                assertEquals(0, app.database.taskDao().dayStateCount())

                // A row attached to a different instance may not use this instance's template.
                val wrongParent = showRow(firstList, requireNotNull(secondFactory.getViewAt(0)))
                assertTrue(title(wrongParent).performClick())
                main.idle()
                assertNull(shadowOf(app).nextStartedActivity)
            } finally {
                firstFactory.onDestroy()
                secondFactory.onDestroy()
            }
        }
    }

    @Test fun originalCollisionHasDistinctSnapshotRowsAndExactTitleDestinations() = runBlocking<Unit> {
        val ids = listOf("00000000-0000-4000-8000-000000000001", "00000000-0000-4001-8000-000000000000")
        ids.forEachIndexed { i, id ->
            app.database.taskDao().insertTask(TaskEntity(id, "Collision row $i", "", today,
                createdAt = i.toLong(), updatedAt = 1))
        }
        val list = list(4723)
        val factory = factory(4723)
        try {
            assertEquals(2, factory.count)
            assertFalse(factory.hasStableIds())
            assertNotEquals(factory.getItemId(0), factory.getItemId(1))
            ids.forEachIndexed { i, id ->
                val row = showRow(list, requireNotNull(factory.getViewAt(i)))
                assertEquals("Collision row $i", title(row).text.toString())
                clickTitle(row, id)
            }
            assertEquals(0, app.database.taskDao().dayStateCount())
        } finally {
            factory.onDestroy()
        }
    }

    @Test fun recurringRowsAndHistorySurviveRoomReopenAndStaleDateDoesNotLaunch() = runBlocking<Unit> {
        val yesterday = today.minusDays(1)
        val rule = RecurrenceRule(Frequency.DAILY)
        val name = "widget-reopen-fixture.db"
        val original = DailyFlowDatabase.open(app, name)
        val ids = try {
            val repository = RoomTaskRepository(original)
            val first = repository.create("Daily A", "Historical note A", yesterday, rule)
            val second = repository.create("Daily B", "Historical note B", yesterday, rule)
            repository.setCompleted(first, yesterday, true)
            listOf(first, second)
        } finally {
            original.close()
        }
        val reopened = DailyFlowDatabase.open(app, name)
        try {
            val repository = RoomTaskRepository(reopened)
            val histories = repository.observeHistory(yesterday, yesterday).first()
            assertEquals(ids.toSet(), histories.map { it.taskId }.toSet())
            assertEquals(listOf(ids.first()), histories.filter { it.completed }.map { it.taskId })
            val history = histories.single { it.taskId == ids.first() }
            assertEquals(ids.first(), history.taskId)
            assertEquals(yesterday, history.date)
            assertEquals("Daily A", history.title)
            assertEquals("Historical note A", history.note)
            assertNotNull(history.completedAt)
            val rows = repository.observeDecisionDay(today).first().tasks
            assertEquals(ids, rows.map { it.taskId })
            assertTrue(rows.all { it.date == today && it.recurring && !it.completed })
            val list = list(4724)
            val factory = WidgetTaskListFactory(app, 4724, false) { WidgetSnapshot(today, rows) }
            try {
                factory.onCreate()
                factory.onDataSetChanged()
                assertFalse(factory.hasStableIds())
                assertEquals(2, factory.count)
                rows.forEachIndexed { index, row ->
                    clickTitle(showRow(list, requireNotNull(factory.getViewAt(index))), row.taskId)
                }
                val mutable = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                val template = requireNotNull(PendingIntent.getBroadcast(app, 0, WidgetClickIntents.rowTemplate(app, 4724),
                    PendingIntent.FLAG_NO_CREATE or mutable))
                template.send(app, 0, WidgetClickIntents.detailFillIn(4724, history))
                main.idle()
                assertNull(shadowOf(app).nextStartedActivity)
                assertEquals(histories, repository.observeHistory(yesterday, yesterday).first())
                assertTrue(repository.observeDay(today).first().none { it.completed })
            } finally {
                factory.onDestroy()
            }
        } finally {
            reopened.close()
        }
    }
}
