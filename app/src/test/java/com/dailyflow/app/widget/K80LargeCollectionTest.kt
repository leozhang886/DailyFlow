package com.dailyflow.app.widget

import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.Parcel
import android.view.View
import android.widget.ListView
import android.widget.RemoteViews
import android.widget.TextView
import androidx.room.withTransaction
import com.dailyflow.app.R
import com.dailyflow.app.data.RoomTaskRepository
import com.dailyflow.app.data.TaskEntity
import com.dailyflow.app.domain.Priority
import com.dailyflow.app.domain.ReminderSetting
import com.dailyflow.app.domain.TaskOccurrence
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadows.ShadowBuild
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31, 35], qualifiers = "w411dp-h891dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class K80LargeCollectionTest : Round3PressureAudit() {
    private val day get() = LocalDate.now()
    private val widgetId = 7531
    private val options get() = Bundle().apply {
        putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 300)
        putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 440)
    }

    private fun host(id: Int = widgetId): AppWidgetHostView {
        val info = AppWidgetProviderInfo().apply {
            provider = ComponentName(app, DailyTaskWidgetReceiver::class.java)
            initialLayout = R.layout.widget_loading
        }
        shadowOf(AppWidgetManager.getInstance(app)).addBoundWidget(id, info)
        return AppWidgetHostView(app).apply { setAppWidget(id, info) }
    }

    private fun rows(count: Int, long: Boolean = false) = (1..count).map { i ->
        val prefix = "Widget sample %03d".format(java.util.Locale.ROOT, i)
        TaskOccurrence(UUID(0L, i.toLong()).toString(), day, if (long) prefix.padEnd(200, '任') else prefix,
            "Fixture note not transmitted", i % 2 == 0, false, false,
            priority = if (long) Priority.HIGH else Priority.NORMAL,
            reminder = if (long) ReminderSetting(true, 1439, -30) else null,
            decisionStamp = "a".repeat(64))
    }

    private fun unpack(views: RemoteViews, host: AppWidgetHostView): View {
        val parcel = Parcel.obtain()
        val transferred = try {
            views.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            RemoteViews.CREATOR.createFromParcel(parcel)
        } finally { parcel.recycle() }
        return transferred.apply(app, host).also { root ->
            root.measure(View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(440, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, 300, 440)
        }
    }

    private fun View.list(): ListView = findViewById(R.id.widget_task_list)
    private fun ListView.title(position: Int) =
        adapter.getView(position, null, this).findViewById<TextView>(R.id.widget_task_title).text.toString()

    @Test fun shortRowsFromZeroThrough500RemainFullyAccessibleWithoutAService() {
        val host = host()
        val counts = listOf(0, 1, 5, 64, 127, 128, 129, 150, 200, 256, 500)
        var sizeOne = 0
        for (count in counts) {
            val tasks = rows(count)
            val frame = WidgetSnapshot(day, tasks)
            var offset = 0
            var totalShown = 0
            var peakBytes = 0
            var pages = 0
            do {
                val result = K80NativeWidget.render(app, widgetId, frame, options, day, offset)
                assertFalse(result.refreshService)
                if (count <= 128 || Build.VERSION.SDK_INT == 35) assertNull(result.page)
                val bytes = K80LargeCollection.parcelBytes(result.views)
                if (count == 1) sizeOne = bytes
                peakBytes = maxOf(bytes, peakBytes)
                assertTrue(bytes <= K80LargeCollection.UPDATE_BUDGET)
                val root = unpack(result.views, host)
                val list = root.list()
                val page = result.page
                val end = page?.end ?: count
                if (count == 0) assertEquals(View.GONE, list.visibility) else {
                    assertEquals(offset, page?.start ?: 0)
                    assertEquals(end - offset, list.adapter.count)
                    assertEquals(tasks[offset].title, list.title(0))
                    assertEquals(tasks[end - 1].title, list.title(list.adapter.count - 1))
                    assertFalse(list.adapter.hasStableIds())
                    if (count == 500 && end == count) {
                        repeat(list.adapter.count + 24) { list.scrollListBy(48) }
                        assertEquals(list.adapter.count - 1, list.lastVisiblePosition)
                        assertEquals(tasks.last().title, list.getChildAt(list.childCount - 1)
                            .findViewById<TextView>(R.id.widget_task_title).text.toString())
                    }
                }
                totalShown += end - offset
                pages++
                offset = page?.next ?: count
            } while (offset < count)
            assertEquals(count, totalShown)
            println("ROUND3_SHORT sdk=${Build.VERSION.SDK_INT} count=$count peak_bytes=$peakBytes pages=$pages")
        }
        val oneLong = K80NativeWidget.render(app, widgetId, WidgetSnapshot(day, rows(1, true)), options, day)
        assertTrue(K80LargeCollection.parcelBytes(oneLong.views) > sizeOne)
        assertEquals(rows(1, true).single().title, unpack(oneLong.views, host).list().title(0))
        println("ROUND3_LONG_SINGLE sdk=${Build.VERSION.SDK_INT} count=1 parcel_bytes=${K80LargeCollection.parcelBytes(oneLong.views)}")
    }

    @Test fun k80BoundedTransportKeeps500RowsReachableWithTheCorrectTotal() {
        val host = host()
        val tasks = rows(500)
        val frame = WidgetSnapshot(day, tasks)
        val small = K80NativeWidget.render(app, widgetId, WidgetSnapshot(day, tasks.take(12)), options, day,
            constrainLargeUpdates = true)
        assertNull(small.page)
        assertEquals(12, unpack(small.views, host).list().adapter.count)

        var offset = 0
        var peak = 0
        val titles = mutableListOf<String>()
        do {
            val publication = K80NativeWidget.render(app, widgetId, frame, options, day, offset,
                resetScroll = offset != 0, constrainLargeUpdates = true)
            val page = requireNotNull(publication.page)
            assertFalse(publication.refreshService)
            assertEquals(500, page.total)
            assertEquals(offset, page.start)
            assertTrue(page.end - page.start in 1..128)
            val bytes = K80LargeCollection.parcelBytes(publication.views)
            assertTrue(bytes <= K80LargeCollection.K80_UPDATE_BUDGET)
            peak = maxOf(peak, bytes)
            val root = unpack(publication.views, host)
            assertTrue(root.findViewById<TextView>(R.id.widget_k80_summary).text.endsWith(" / 500"))
            assertEquals(View.VISIBLE, root.findViewById<View>(R.id.widget_k80_pager).visibility)
            val list = root.list()
            assertEquals(page.end - page.start, list.adapter.count)
            titles.addAll((0 until list.adapter.count).map { list.title(it) })
            if (page.next == null) {
                repeat(list.adapter.count + 24) { list.scrollListBy(48) }
                assertEquals(list.adapter.count - 1, list.lastVisiblePosition)
            }
            offset = page.end
        } while (offset < tasks.size)
        assertEquals(tasks.map { it.title }, titles)
        println("K80_DEVICE_BUDGET sdk=${Build.VERSION.SDK_INT} rows=${titles.size} peak_bytes=$peak")
    }

    @Test fun exactAndOneByteOverBudgetAndLongRowsKeepEveryTaskInOrder() {
        val host = host()
        val frame = WidgetSnapshot(day, rows(500, true))
        val base = RemoteViews(app.packageName, R.layout.widget_k80_native).apply {
            setViewVisibility(R.id.widget_task_list, View.VISIBLE)
            setViewVisibility(R.id.widget_k80_status, View.GONE)
        }
        val complete = K80LargeCollection.render(base, app, widgetId, true, frame, 0, false, Int.MAX_VALUE)
        val exact = K80LargeCollection.parcelBytes(complete.views)
        assertNull(K80LargeCollection.render(base, app, widgetId, true, frame, 0, false, exact).page)
        assertNotNull(K80LargeCollection.render(base, app, widgetId, true, frame, 0, false, exact - 1).page)
        val production = K80NativeWidget.render(app, widgetId, frame, options, day)
        assertFalse(production.refreshService)
        if (production.page == null) assertEquals(500, unpack(production.views, host).list().adapter.count)
        println("ROUND3_LONG_WHOLE sdk=${Build.VERSION.SDK_INT} count=500 parcel_bytes=$exact production_paged=${production.page != null}")
        val constrained = minOf(K80LargeCollection.UPDATE_BUDGET, exact - 1, 90 * 1024)
        val stable = K80LargeCollection.render(base, app, widgetId, true, frame, 0, false, constrained)
        val scrolled = K80LargeCollection.render(base, app, widgetId, true, frame, 0, true, constrained)
        assertEquals(requireNotNull(stable.page).end, requireNotNull(scrolled.page).end)
        var next: Int? = 0
        var previous: Int? = null
        var checked = 0
        while (next != null) {
            val result = K80LargeCollection.render(base, app, widgetId, true, frame, next, true, constrained)
            val page = requireNotNull(result.page)
            assertFalse(result.refreshService)
            assertEquals(previous, page.previous)
            assertEquals(checked, page.start)
            assertTrue(K80LargeCollection.parcelBytes(result.views) <= constrained)
            val list = unpack(result.views, host).list()
            assertEquals(page.end - page.start, list.adapter.count)
            assertEquals(frame.tasks.subList(page.start, page.end).map { it.title }, (0 until list.adapter.count).map { list.title(it) })
            println("ROUND3_PAGE sdk=${Build.VERSION.SDK_INT} start=${page.start} end=${page.end} bytes=${K80LargeCollection.parcelBytes(result.views)}")
            checked = page.end
            previous = checked - 1
            next = page.next
        }
        assertEquals(500, checked)
    }

    @Config(sdk = [35])
    @Test fun pageClicksUseFreshSnapshotsAndStayIsolatedDuringCompletionUndoAndRefresh() = runBlocking<Unit> {
        val repo = RoomTaskRepository(app.database)
        val tasks = rows(800, true)
        app.database.withTransaction {
            for ((i, t) in tasks.withIndex()) app.database.taskDao().insertTask(
                TaskEntity(t.taskId, t.title, "", day, sortOrder = i.toLong(), createdAt = 0, updatedAt = 0)
            )
        }
        val main = shadowOf(Looper.getMainLooper())
        val manager = shadowOf(AppWidgetManager.getInstance(app))
        val h1 = host()
        val otherWidget = widgetId + 1
        val h2 = host(otherWidget)
        fun laidOut(root: View): View = root.apply {
            measure(View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(440, View.MeasureSpec.EXACTLY))
            layout(0, 0, 300, 440)
        }
        fun navigation(root: View, target: Int): K80ListRequest {
            assertTrue(root.findViewById<View>(target).performClick())
            val action = shadowOf(app).broadcastIntents.last { it.action == K80ListRequest.ACTION }
            return requireNotNull(K80ListRequest.decode(app, action))
        }
        val selected = tasks[128].taskId
        val sdk = Build.VERSION.SDK_INT
        val model = Build.MODEL
        val manufacturer = Build.MANUFACTURER
        try {
            ShadowBuild.setManufacturer("Xiaomi")
            ShadowBuild.setModel("24122RKC7C")
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", 37)
            assertTrue(usesK80NativeWidget())
            ClockWorkFixture(app).use {
                K80NativeWidget.update(app, widgetId)
                K80NativeWidget.update(app, otherWidget)
                h1.addView(manager.getViewFor(widgetId))
                h2.addView(manager.getViewFor(otherWidget))
                val first = navigation(laidOut(manager.getViewFor(widgetId)), R.id.widget_k80_next)
                K80NativeWidget.update(app, widgetId, first)
                val current = laidOut(manager.getViewFor(widgetId))
                assertEquals(tasks[128].title, current.list().title(0))
                assertEquals(tasks.first().title, manager.getViewFor(otherWidget).list().title(0))
                val row = current.list().getChildAt(0)
                assertTrue(row.findViewById<View>(R.id.widget_task_title).performClick())
                main.idle()
                assertEquals(selected to day, WidgetNavigation.destination(requireNotNull(shadowOf(app).nextStartedActivity)))
                val check = row.findViewById<View>(R.id.widget_task_check)
                assertTrue(check.performClick())
                withTimeout(8_000) {
                    while (app.database.taskDao().dayState(selected, day)?.completed != true) {
                        main.idle()
                        delay(20)
                    }
                }
                val completeRequest = shadowOf(app).broadcastIntents.last {
                    WidgetClickIntents.decodeRow(app, it)?.second?.taskId == selected
                }
                val completedRevision = requireNotNull(app.database.taskDao().task(selected)).stateRevision
                K80NativeWidget.update(app, widgetId)
                app.sendBroadcast(completeRequest)
                withTimeout(8_000) {
                    while (!org.robolectric.shadows.ShadowToast.getTextOfLatestToast().orEmpty().contains("状态已更新")) {
                        main.idle()
                        delay(20)
                    }
                }
                assertEquals(completedRevision, app.database.taskDao().task(selected)?.stateRevision)
                val completed = laidOut(manager.getViewFor(widgetId)).list().getChildAt(0)
                val undo = completed.findViewById<View>(R.id.widget_task_check)
                assertTrue(undo.contentDescription.toString().startsWith("撤销完成"))
                assertTrue(undo.performClick())
                withTimeout(8_000) {
                    while (app.database.taskDao().dayState(selected, day) != null) {
                        main.idle()
                        delay(20)
                    }
                }
                assertEquals(completedRevision + 1, app.database.taskDao().task(selected)?.stateRevision)
                assertNull(app.database.taskDao().dayState(tasks[129].taskId, day))
                assertNull(shadowOf(app).nextStartedActivity)
                val before = navigation(laidOut(manager.getViewFor(widgetId)), R.id.widget_k80_next)
                repo.delete(tasks.first().taskId, day, com.dailyflow.app.domain.EditScope.SINGLE)
                K80NativeWidget.update(app, widgetId)
                assertEquals(tasks[129].title, manager.getViewFor(widgetId).list().title(0))
                K80NativeWidget.update(app, widgetId, before)
                assertEquals(tasks[129].title, manager.getViewFor(widgetId).list().title(0))
                val otherBefore = manager.getViewFor(otherWidget).list().title(0)
                K80NativeWidget.update(app, otherWidget, before)
                assertEquals(otherBefore, manager.getViewFor(otherWidget).list().title(0))
            }
        } finally {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", sdk)
            ShadowBuild.setManufacturer(manufacturer)
            ShadowBuild.setModel(model)
        }
    }
}
