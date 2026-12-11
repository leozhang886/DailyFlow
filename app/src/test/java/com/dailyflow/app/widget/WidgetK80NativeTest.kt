package com.dailyflow.app.widget

import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.os.Looper
import android.os.Parcel
import android.view.View
import android.view.ViewGroup
import android.widget.ListView
import android.widget.RemoteViews
import android.widget.TextView
import com.dailyflow.app.R
import com.dailyflow.app.data.RoomTaskRepository
import com.dailyflow.app.domain.EditScope
import java.lang.reflect.Proxy
import java.time.LocalDate
import java.util.concurrent.Executor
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class WidgetK80NativeTest : Round3PressureAudit() {
    private val id = 8301
    private val today get() = LocalDate.now()

    private fun host(id: Int = this.id): AppWidgetHostView {
        val info = AppWidgetProviderInfo().apply {
            provider = ComponentName(app, DailyTaskWidgetReceiver::class.java)
            initialLayout = R.layout.widget_loading
        }
        val manager = shadowOf(AppWidgetManager.getInstance(app))
        manager.addInstalledProvider(info)
        manager.addBoundWidget(id, info)
        return AppWidgetHostView(app).apply { setAppWidget(id, info) }
    }

    private fun copy(views: RemoteViews): RemoteViews {
        val parcel = Parcel.obtain()
        return try {
            views.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            RemoteViews.CREATOR.createFromParcel(parcel)
        } finally { parcel.recycle() }
    }

    private suspend fun async(views: RemoteViews, host: AppWidgetHostView): View {
        var result: Result<View>? = null
        // Exercise the platform's host path rather than Robolectric's synchronous host shadow.
        val type = Class.forName("android.widget.RemoteViews\$OnViewAppliedListener")
        val listener = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
            when (method.name) {
                "onViewApplied" -> result = Result.success(args[0] as View)
                "onError" -> result = Result.failure(args[0] as Exception)
            }
            null
        }
        val method = RemoteViews::class.java.getMethod("applyAsync", Context::class.java, ViewGroup::class.java, Executor::class.java, type)
        method.invoke(copy(views), app, host, Executor { it.run() }, listener)
        return withTimeout(5_000) {
            while (result == null) {
                shadowOf(Looper.getMainLooper()).idle()
                if (result == null) delay(10)
            }
            requireNotNull(result).getOrThrow()
        }
    }

    private fun View.list(): ListView = findViewById(R.id.widget_task_list)

    @Test fun topLevelWidgetAttachesDuringAsyncLoadingAndOriginalServiceReturnsAllRows() = runBlocking<Unit> {
        val host = host()
        val repo = RoomTaskRepository(app.database)
        val first = repo.create("Synthetic title one", "", today)
        val second = repo.create("Synthetic title two", "", today)
        val frame = app.widgetStates.observeDate(today).first { !it.loading }
        assertEquals(listOf(first, second), frame.tasks.map { it.taskId })
        // Inline items make the adapter count observable even without the Launcher service binder.
        val direct = WidgetTaskCollection.views(app, id, false, frame.tasks, rootLayout = R.layout.widget_k80_native)
        val visible = async(direct, host)
        assertEquals(2, visible.list().adapter.count)
        assertFalse(visible.list().adapter.hasStableIds())

        val priorLogs = ShadowLog.getLogsForTag("RemoteViews").size
        val publication = K80NativeWidget.render(app, id, frame, Bundle(), today)
        assertFalse(publication.refreshService)
        val rendered = async(publication.views, host)
        assertEquals(2, rendered.list().adapter.count)
        assertFalse(rendered.list().adapter.hasStableIds())
        assertEquals(View.VISIBLE, rendered.list().visibility)
        assertTrue(rendered.findViewById<TextView>(R.id.widget_k80_summary).text.contains("0 / 2"))
        rendered.measure(View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(440, View.MeasureSpec.EXACTLY))
        rendered.layout(0, 0, 300, 440)
        assertTrue(rendered.list().height >= 48)
        assertEquals(listOf("Synthetic title one", "Synthetic title two"), (0..1).map { index ->
            rendered.list().adapter.getView(index, null, rendered.list())
                .findViewById<TextView>(R.id.widget_task_title).text.toString()
        })
        assertFalse(ShadowLog.getLogsForTag("RemoteViews").drop(priorLogs)
            .any { it.msg.contains("setRemoteAdapter can only be used for AppWidgets") })

        val service = Robolectric.buildService(WidgetTaskListService::class.java).create().get()
        val factory = service.onGetViewFactory(WidgetTaskCollection.adapterIntent(app, id, false, k80Compatibility = true))
        try {
            factory.onCreate()
            factory.onDataSetChanged()
            assertEquals(2, factory.count)
            assertFalse(factory.hasStableIds())
            assertEquals(listOf("Synthetic title one", "Synthetic title two"), (0..1).map { index ->
                requireNotNull(factory.getViewAt(index)).apply(app, null)
                    .findViewById<TextView>(R.id.widget_task_title).text.toString()
            })
        } finally { factory.onDestroy() }

        val manager = shadowOf(AppWidgetManager.getInstance(app))
        K80NativeWidget.update(app, id)
        assertTrue(manager.getViewFor(id).findViewById<TextView>(R.id.widget_k80_summary).text.contains("0 / 2"))
        val published = manager.getViewFor(id)
        assertEquals(2, published.list().adapter.count)
        // The shadow applies into a host but leaves the returned root detached.
        // Attach it before reapply so Android sees the original AppWidgetHostView.
        host.addView(published)
        repo.delete(second, today, EditScope.SINGLE)
        K80NativeWidget.update(app, id)
        val refreshed = manager.getViewFor(id)
        assertSame(host, refreshed.parent)
        assertTrue(refreshed.findViewById<TextView>(R.id.widget_k80_summary).text.contains("0 / 1"))
        assertEquals(1, refreshed.list().adapter.count)
        assertEquals("Synthetic title one", refreshed.list().adapter.getView(0, null, refreshed.list())
            .findViewById<TextView>(R.id.widget_task_title).text.toString())
    }

    @Test fun compactCrossYearStillReservesListSpaceAndRefreshIsBoundToTheExistingWidget() {
        val host = host()
        val day = LocalDate.of(2028, 1, 2)
        val frame = fixture(day, 0, 2)
        org.robolectric.RuntimeEnvironment.setFontScale(3f)
        val options = Bundle().apply {
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 180)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 200)
        }
        val root = K80NativeWidget.render(app, id, frame, options, day.minusDays(3)).views.apply(app, host)
        root.measure(View.MeasureSpec.makeMeasureSpec(180, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, 180, 200)
        val date = root.findViewById<TextView>(R.id.widget_k80_date)
        assertEquals("2028\n1/2", date.text.toString())
        assertTrue(date.contentDescription.toString().startsWith("2028-01-02"))
        assertTrue("The compact layout must leave task rows space", root.list().height >= 40)
        assertTrue(date.performClick())
        assertEquals("dailyflow://widget/today", shadowOf(app).nextStartedActivity?.dataString)
        assertTrue(root.findViewById<View>(R.id.widget_k80_refresh).performClick())
        val action = shadowOf(app).broadcastIntents.last { it.action == K80NativeWidget.REFRESH }
        assertEquals(id, action.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, 0))
        assertEquals(DailyTaskWidgetReceiver::class.java.name, action.component?.className)
    }

    @Test fun aLargeCollectionUsesTheServiceAndRetainsEveryTask() = runBlocking<Unit> {
        val host = host()
        val frame = fixture(today, 0, 160)
        val publication = K80NativeWidget.render(app, id, frame, Bundle(), today)
        assertTrue(publication.refreshService)
        val rendered = async(publication.views, host)
        assertTrue(rendered.findViewById<TextView>(R.id.widget_k80_summary).text.contains("0 / 160"))
        val factory = WidgetTaskListFactory(app, id, false) { frame }
        try {
            factory.onCreate()
            factory.onDataSetChanged()
            assertEquals(160, factory.count)
            assertEquals(frame.tasks.last().title, requireNotNull(factory.getViewAt(159)).apply(app, null)
                .findViewById<TextView>(R.id.widget_task_title).text.toString())
        } finally { factory.onDestroy() }
    }

    @Config(sdk = [31, 35])
    @Test fun publishedRowsSurviveSizeChangesAndScrollToTheActualTail() = runBlocking<Unit> {
        val compactHost = host()
        val roomyId = id + 1
        val roomyHost = host(roomyId)
        val repo = RoomTaskRepository(app.database)
        val sizes = listOf(180 to 200, 300 to 440)
        var current = 0
        for (count in listOf(0, 1, 2, 5, 20, 64)) {
            ((current + 1)..count).forEach { index -> repo.create("Round3 synthetic row $index", "", today) }
            current = count
            val frame = app.widgetStates.observeDate(today).first { !it.loading }
            assertEquals(count, frame.tasks.size)
            for ((width, height) in sizes) {
                val host = if (width < 240) compactHost else roomyHost
                val widgetId = if (width < 240) id else roomyId
                val options = Bundle().apply {
                    putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, width)
                    putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, height)
                }
                val publication = K80NativeWidget.render(app, widgetId, frame, options, today)
                assertFalse(publication.refreshService)
                val rootView = async(publication.views, host)
                rootView.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                rootView.layout(0, 0, width, height)
                val list = rootView.list()
                if (count == 0) {
                    assertEquals(View.GONE, list.visibility)
                    assertEquals(View.VISIBLE, rootView.findViewById<View>(R.id.widget_k80_status).visibility)
                } else {
                    assertEquals(View.VISIBLE, list.visibility)
                    assertTrue(list.height >= 40)
                    assertEquals(count, list.adapter.count)
                    assertFalse(list.adapter.hasStableIds())
                    if (count >= 20) {
                        repeat(120) { list.scrollListBy(48) }
                        assertEquals(count - 1, list.lastVisiblePosition)
                        assertEquals("Round3 synthetic row $count", list.getChildAt(list.childCount - 1)
                            .findViewById<TextView>(R.id.widget_task_title).text.toString())
                    }
                }
            }
        }
    }

    @Config(sdk = [31, 35])
    @Test fun inlineNativeRowsOpenCompleteRejectStaleAndUndoThroughTheRealReceiver() = runBlocking<Unit> {
        val host = host()
        val repo = RoomTaskRepository(app.database)
        val first = repo.create("Clickable round3 task", "", today)
        val other = repo.create("Untouched round3 task", "", today)
        val main = shadowOf(Looper.getMainLooper())
        suspend fun row(): View {
            val frame = app.widgetStates.observeDate(today).first { !it.loading }
            val root = async(K80NativeWidget.render(app, id, frame, Bundle(), today).views, host)
            root.measure(View.MeasureSpec.makeMeasureSpec(240, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(280, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, 240, 280)
            return requireNotNull(root.list().getChildAt(0))
        }
        suspend fun awaitCompleted(expected: Boolean) = withTimeout(8_000) {
            while ((app.database.taskDao().dayState(first, today)?.completed == true) != expected) {
                main.idle()
                delay(20)
            }
        }
        ClockWorkFixture(app).use {
            val item = row()
            assertTrue(item.findViewById<View>(R.id.widget_task_title).performClick())
            main.idle()
            assertEquals(first to today, WidgetNavigation.destination(requireNotNull(shadowOf(app).nextStartedActivity)))
            val complete = item.findViewById<View>(R.id.widget_task_check)
            assertTrue(complete.performClick())
            awaitCompleted(true)
            assertNull(shadowOf(app).nextStartedActivity)
            assertTrue(complete.performClick())
            withTimeout(8_000) {
                while (!org.robolectric.shadows.ShadowToast.getTextOfLatestToast().orEmpty().contains("状态已更新")) {
                    main.idle()
                    delay(20)
                }
            }
            val undo = row().findViewById<View>(R.id.widget_task_check)
            assertTrue(undo.contentDescription.toString().startsWith("撤销完成"))
            assertTrue(undo.performClick())
            awaitCompleted(false)
            assertNull(app.database.taskDao().dayState(other, today))
            assertNull(shadowOf(app).nextStartedActivity)
        }
    }

    @Test fun emptyAndAttentionStatesHideTheListAndReportTheirStatus() = runBlocking<Unit> {
        val host = host()
        val empty = async(K80NativeWidget.render(app, id, WidgetSnapshot(today), Bundle(), today).views, host)
        assertEquals(View.GONE, empty.list().visibility)
        assertTrue(empty.findViewById<TextView>(R.id.widget_k80_status).text.contains("暂无任务"))
        val blocked = async(K80NativeWidget.render(app, id,
            WidgetSnapshot(today, attention = WidgetAttention.RECOVERY_REQUIRED), Bundle(), today).views, host)
        assertEquals(View.GONE, blocked.list().visibility)
        assertEquals(WidgetAttention.RECOVERY_REQUIRED.message,
            blocked.findViewById<TextView>(R.id.widget_k80_status).text.toString())
    }
}
