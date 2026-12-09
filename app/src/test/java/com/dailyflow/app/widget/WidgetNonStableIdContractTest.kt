package com.dailyflow.app.widget

import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.BaseAdapter
import android.widget.ListView
import android.widget.RemoteViews
import android.widget.TextView
import com.dailyflow.app.MainActivity
import com.dailyflow.app.R
import com.dailyflow.app.calendar.PersonalDayMode
import com.dailyflow.app.data.TaskEntity
import com.dailyflow.app.domain.EditScope
import com.dailyflow.app.domain.Frequency
import com.dailyflow.app.domain.Priority
import com.dailyflow.app.domain.RecurrenceRule
import com.dailyflow.app.domain.TaskSort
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
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35], qualifiers = "w411dp-h891dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class WidgetNonStableIdContractTest : Round3PressureAudit() {
    private val today get() = LocalDate.now()
    private val main get() = shadowOf(Looper.getMainLooper())
    private val dao get() = app.database.taskDao()
    private val daily = RecurrenceRule(Frequency.DAILY)

    /** Robolectric supplies the host, the service Binder supplies real collection child RemoteViews. */
    private inner class HostedRows(private val widgetId: Int, private val width: Int = 180, private val height: Int = 150) : AutoCloseable {
        val list: ListView
        private val request = WidgetTaskCollection.adapterIntent(app, widgetId, false)
        private val api = Class.forName("com.android.internal.widget.IRemoteViewsFactory")
        private val factory: Any

        init {
            val info = AppWidgetProviderInfo().apply {
                provider = ComponentName(app, DailyTaskWidgetReceiver::class.java)
                initialLayout = R.layout.widget_loading
            }
            val manager = shadowOf(AppWidgetManager.getInstance(app))
            manager.addInstalledProvider(info)
            manager.addBoundWidget(widgetId, info)
            val host = AppWidgetHostView(app).apply { setAppWidget(widgetId, info) }
            list = WidgetTaskCollection.views(app, widgetId, false)
                .apply(app, host).findViewById(R.id.widget_task_list)
            val service = Robolectric.buildService(WidgetTaskListService::class.java).create().get()
            val stub = api.declaredClasses.single { it.simpleName == "Stub" }
            factory = requireNotNull(stub.getMethod("asInterface", android.os.IBinder::class.java)
                .invoke(null, service.onBind(request)))
            refresh()
        }

        private val count get() = api.getMethod("getCount").invoke(factory) as Int
        private fun stable() = api.getMethod("hasStableIds").invoke(factory) as Boolean
        private fun itemId(pos: Int) = api.getMethod("getItemId", Int::class.javaPrimitiveType)
            .invoke(factory, pos) as Long
        private fun remote(pos: Int) = api.getMethod("getViewAt", Int::class.javaPrimitiveType)
            .invoke(factory, pos) as RemoteViews

        fun refresh() {
            api.getMethod("onDataSetChanged").invoke(factory)
        }

        fun attachCurrent(expectedCount: Int) {
            assertEquals(expectedCount, count)
            assertFalse(stable())
            assertEquals((0 until count).map(Int::toLong), (0 until count).map(::itemId))
            assertEquals(AdapterView.INVALID_ROW_ID, itemId(count))
            list.adapter = object : BaseAdapter() {
                override fun getCount() = this@HostedRows.count
                override fun getItem(position: Int) = remote(position)
                override fun hasStableIds() = stable()
                override fun getItemId(position: Int) = itemId(position)
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                    remote(position).apply(app, parent)
            }
            measure()
        }

        fun attachCached(row: RemoteViews): View {
            list.adapter = object : BaseAdapter() {
                override fun getCount() = 1
                override fun getItem(position: Int) = row
                override fun getItemId(position: Int) = 0L
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View = row.apply(app, parent)
            }
            measure()
            return requireNotNull(list.getChildAt(0))
        }

        private fun measure() {
            list.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            list.layout(0, 0, width, height)
        }

        override fun close() {
            api.getMethod("onDestroy", Intent::class.java).invoke(factory, request)
        }
    }

    private fun title(row: View) = row.findViewById<TextView>(R.id.widget_task_title)
    private fun check(row: View) = row.findViewById<View>(R.id.widget_task_check)

    private fun openTitle(row: View, id: String) {
        assertTrue(title(row).performClick())
        main.idle()
        val launch = requireNotNull(shadowOf(app).nextStartedActivity)
        assertEquals(ComponentName(app, MainActivity::class.java), launch.component)
        assertEquals(id to today, WidgetNavigation.destination(launch))
        assertNull(shadowOf(app).nextStartedActivity)
    }

    private suspend fun await(condition: suspend () -> Boolean) = withTimeout(8_000) {
        while (true) {
            main.idle()
            if (condition()) break
            delay(20)
        }
    }

    private fun toastHas(fragment: String) = ShadowToast.getTextOfLatestToast().orEmpty().contains(fragment)
    private suspend fun revision(id: String) = requireNotNull(dao.task(id)).stateRevision
    private suspend fun done(id: String) = dao.dayState(id, today)?.completed == true

    @Test fun all64RoomRowsAreBrowsableAndTitlesUseExactIdentityAcrossTheOriginalCollision() = runBlocking<Unit> {
        val ids = listOf("00000000-0000-4000-8000-000000000001", "00000000-0000-4001-8000-000000000000") +
            (3..64).map { "synthetic-row-$it" }
        ids.forEachIndexed { index, id ->
            dao.insertTask(TaskEntity(id, "Contract row ${index + 1}", "", today, sortOrder = index.toLong(),
                createdAt = index.toLong(), updatedAt = 1))
        }

        HostedRows(4820).use { host ->
            host.attachCurrent(64)
            val seen = linkedSetOf<Int>()
            val selected = setOf(0, 1, 9, 19, 63)
            val opened = linkedSetOf<Int>()
            var scrolls = 0
            assertTrue(host.list.canScrollVertically(1))
            while (true) {
                for (offset in 0 until host.list.childCount) {
                    val position = host.list.firstVisiblePosition + offset
                    val row = host.list.getChildAt(offset)
                    assertEquals("Contract row ${position + 1}", title(row).text.toString())
                    seen += position
                    if (position in selected && opened.add(position)) openTitle(row, ids[position])
                }
                if (!host.list.canScrollVertically(1)) break
                assertTrue("All rows must be reachable", ++scrolls <= 90)
                host.list.scrollListBy(60)
            }
            assertEquals((0 until 64).toSet(), seen)
            assertEquals(selected, opened)
            assertEquals(63, host.list.lastVisiblePosition)
            assertEquals(0, dao.dayStateCount())
            println("WIDGET_NONSTABLE sdk=${Build.VERSION.SDK_INT} nativeRows=${seen.size} clicked=${opened.map { it+1 }}")
        }
    }

    @Test fun cachedClicksAcrossTwoRefreshesNeverRetargetOrWriteMoreThanOneRevision() = runBlocking<Unit> {
        val yesterday = today.minusDays(1)
        val a = app.repository.create("Manual first", "Historical note", yesterday, daily)
        val b = app.repository.create("Priority first", "Neighbor note", today, daily)
        app.repository.setCompleted(a, yesterday, true)
        val prior = app.repository.observeHistory(yesterday, yesterday).first().single()
        val priorState = requireNotNull(dao.dayState(a, yesterday))
        val priorCompleted = requireNotNull(app.database.calendarDao().completed(a, yesterday))
        suspend fun assertPreviousDayRetained() {
            assertEquals(priorState, dao.dayState(a, yesterday))
            assertEquals(priorCompleted, app.database.calendarDao().completed(a, yesterday))
            val occurrence = app.repository.observeHistory(yesterday, yesterday).first().single()
            // These two view fields reflect the live series, including writes to today's occurrence.
            assertEquals(prior.copy(stateRevision = occurrence.stateRevision, decisionStamp = occurrence.decisionStamp), occurrence)
        }
        val draft = requireNotNull(app.repository.loadDraft(b, today, EditScope.SINGLE))
        app.repository.updateTask(b, today, draft.copy(priority = Priority.HIGH), EditScope.SINGLE)
        val firstRevision = revision(a)
        val otherRevision = revision(b)

        ClockWorkFixture(app).use {
            HostedRows(4821).use { first ->
                HostedRows(4822, width = 320, height = 300).use { second ->
                    first.attachCurrent(2)
                    val cached = first.list.getChildAt(0)
                    assertEquals("Manual first", title(cached).text.toString())
                    app.taskOrder.set(TaskSort.PRIORITY)
                    first.refresh()
                    second.refresh()
                    second.attachCurrent(2)
                    openTitle(cached, a)
                    openTitle(second.list.getChildAt(0), b)

                    ShadowToast.reset()
                    assertTrue(check(cached).performClick())
                    assertTrue(check(second.list.getChildAt(1)).performClick())
                    await { done(a) && toastHas("任务状态已更新") }
                    assertEquals(firstRevision + 1, revision(a))
                    assertEquals(otherRevision, revision(b))
                    assertFalse(done(b))

                    second.refresh()
                    second.attachCurrent(2)
                    val undo = check(second.list.getChildAt(1))
                    assertTrue(undo.contentDescription.startsWith("撤销完成"))
                    ShadowToast.reset()
                    assertTrue(check(cached).performClick())
                    assertTrue(undo.performClick())
                    first.refresh()
                    await { !done(a) && toastHas("任务状态已更新") }
                    assertEquals(firstRevision + 2, revision(a))
                    assertEquals(otherRevision, revision(b))
                    assertFalse(done(b))
                    assertPreviousDayRetained()

                    second.refresh()
                    second.attachCurrent(2)
                    for (position in 0..1) assertTrue(check(second.list.getChildAt(position)).performClick())
                    await { done(a) && done(b) }
                    assertEquals(firstRevision + 3, revision(a))
                    assertEquals(otherRevision + 1, revision(b))
                    assertEquals(setOf(a, b), app.repository.observeDay(today).first().filter { it.completed }.map { it.taskId }.toSet())
                    assertPreviousDayRetained()
                    assertNull(shadowOf(app).nextStartedActivity)
                }
            }
        }
    }

    @Test fun viewsWithOldPersonalRuleDeletedAndDateIdentitiesCannotWriteToday() = runBlocking<Unit> {
        ClockWorkFixture(app).use {
            app.calendars.personal.setDay(today, PersonalDayMode.AS_WORKDAY)
            val id = app.repository.create("Versioned", "", today, RecurrenceRule(Frequency.WORKDAY))
            val yesterday = today.minusDays(1)
            val historical = app.repository.create("Previous day", "History", yesterday, daily)
            app.repository.setCompleted(historical, yesterday, true)
            val prior = app.repository.observeHistory(yesterday, yesterday).first()
            val doomed = app.repository.create("Will be removed", "", today)

            HostedRows(4823).use { host ->
                host.attachCurrent(3)
                val versioned = host.list.getChildAt(0)
                assertEquals("Versioned", title(versioned).text.toString())
                app.calendars.personal.setDay(today, PersonalDayMode.AS_REST_DAY)
                ShadowToast.reset()
                assertTrue(check(versioned).performClick())
                await { toastHas("任务状态已更新") || toastHas("任务已删除或移动") }
                assertNull(dao.dayState(id, today))

                app.calendars.personal.setDay(today, PersonalDayMode.AS_WORKDAY)
                host.refresh()
                host.attachCurrent(3)
                val oldRule = host.list.getChildAt(0)
                val task = app.repository.observeDecisionDay(today).first().tasks.single { it.taskId == id }
                app.repository.changeRecurrence(id, today, daily, task.stateRevision) { today }
                val updated = app.repository.observeDecisionDay(today).first().tasks.single { it.taskId == id }
                assertNotEquals(task.decisionStamp, updated.decisionStamp)
                ShadowToast.reset()
                assertTrue(check(oldRule).performClick())
                await { toastHas("任务状态已更新") }
                assertNull(dao.dayState(id, today))

                host.refresh()
                host.attachCurrent(3)
                val oldRemoved = host.list.getChildAt(2)
                assertEquals("Will be removed", title(oldRemoved).text.toString())
                app.repository.delete(doomed, today, EditScope.SINGLE)
                ShadowToast.reset()
                assertTrue(check(oldRemoved).performClick())
                await { toastHas("任务已删除或移动") }
                assertNull(dao.dayState(doomed, today))
                assertFalse(done(id))
                assertFalse(done(historical))

                // Load the real earlier occurrence into the production row renderer to retain an old click.
                val occurrence = app.repository.observeDecisionDay(yesterday).first().tasks.single { it.taskId == historical }
                val dated = WidgetTaskListFactory(app, 4823, false) { WidgetSnapshot(yesterday, listOf(occurrence)) }
                try {
                    dated.onCreate()
                    dated.onDataSetChanged()
                    val remote = requireNotNull(dated.getViewAt(0))
                    val remoteType = RemoteViews::class.java
                    if (Build.VERSION.SDK_INT == 28) {
                        remoteType.getDeclaredMethod("setIsWidgetCollectionChild", Boolean::class.javaPrimitiveType)
                            .apply { isAccessible = true }.invoke(remote, true)
                    } else {
                        val flag = remoteType.getDeclaredField("FLAG_WIDGET_IS_COLLECTION_CHILD").getInt(null)
                        remoteType.getDeclaredMethod("addFlags", Int::class.javaPrimitiveType).invoke(remote, flag)
                    }
                    val oldDay = host.attachCached(remote)
                    assertTrue(title(oldDay).performClick())
                    main.idle()
                    assertNull(shadowOf(app).nextStartedActivity)
                    ShadowToast.reset()
                    assertTrue(check(oldDay).performClick())
                    await { toastHas("日期已变化") }
                } finally { dated.onDestroy() }

                assertEquals(prior, app.repository.observeHistory(yesterday, yesterday).first())
                assertNull(dao.dayState(historical, today))
                assertNull(dao.dayState(id, today))
                assertNull(shadowOf(app).nextStartedActivity)
            }
        }
    }

    @Suppress("DEPRECATION")
    @Test fun oldNativeRowsCannotLaunchOrWriteAfterWidgetProviderIsRebound() = runBlocking<Unit> {
        val id = app.repository.create("Provider-bound row", "", today)
        val initialRevision = revision(id)
        val widgetId = 4824
        ClockWorkFixture(app).use { work ->
            HostedRows(widgetId).use { host ->
                host.attachCurrent(1)
                val row = host.list.getChildAt(0)
                openTitle(row, id)
                val manager = shadowOf(AppWidgetManager.getInstance(app))
                val original = requireNotNull(AppWidgetManager.getInstance(app).getAppWidgetInfo(widgetId))
                val foreign = AppWidgetProviderInfo().apply {
                    provider = ComponentName(app, WidgetClockReceiver::class.java)
                }
                manager.putWidgetInfo(widgetId, foreign)
                assertFalse(WidgetClickIntents.belongsToProvider(app, widgetId))
                assertTrue(title(row).performClick())
                assertTrue(check(row).performClick())
                main.idle()
                assertNull(shadowOf(app).nextStartedActivity)
                assertEquals(initialRevision, revision(id))
                assertEquals(0, dao.dayStateCount())

                manager.putWidgetInfo(widgetId, original)
                assertTrue(WidgetClickIntents.belongsToProvider(app, widgetId))
                assertTrue(check(row).performClick())
                await { done(id) }
                assertEquals(initialRevision + 1, revision(id))
                work.releaseWorkers()
                work.awaitRefreshSuccess()
                assertNull(shadowOf(app).nextStartedActivity)
            }
        }
    }
}
