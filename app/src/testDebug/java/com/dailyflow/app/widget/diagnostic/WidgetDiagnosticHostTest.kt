package com.dailyflow.app.widget.diagnostic

import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.os.Looper
import android.view.View
import android.widget.ListView
import android.widget.RemoteViews
import android.widget.TextView
import com.dailyflow.app.R
import com.dailyflow.app.data.RoomTaskRepository
import com.dailyflow.app.domain.EditScope
import com.dailyflow.app.widget.Round3PressureAudit
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.delay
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 31, 35], qualifiers = "w411dp-h891dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class WidgetDiagnosticHostTest : Round3PressureAudit() {
    private val today get() = LocalDate.now()
    private val journal get() = WidgetDiagnosticJournal.from(app)
    private val manager get() = AppWidgetManager.getInstance(app)
    private val rowText get() = R.id.diagnostic_row_title

    private fun host(id: Int): AppWidgetHostView {
        val info = AppWidgetProviderInfo().apply {
            provider = WidgetDiagnosticProvider.component(app)
            initialLayout = R.layout.widget_diagnostic_panel
        }
        shadowOf(manager).addInstalledProvider(info)
        shadowOf(manager).addBoundWidget(id, info)
        return AppWidgetHostView(app).apply { setAppWidget(id, info) }
    }

    private fun transport(views: RemoteViews, host: AppWidgetHostView): View {
        val parcel = Parcel.obtain()
        try {
            views.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            return RemoteViews.CREATOR.createFromParcel(parcel).apply(app, host)
        } finally {
            parcel.recycle()
        }
    }

    private class FactoryBinder(service: WidgetDiagnosticService, private val intent: Intent) {
        private val api = Class.forName("com.android.internal.widget.IRemoteViewsFactory")
        private val binder = api.declaredClasses.single { it.simpleName == "Stub" }
            .getMethod("asInterface", IBinder::class.java).invoke(null, service.onBind(intent))
        fun count() = api.getMethod("getCount").invoke(binder) as Int
        fun stable() = api.getMethod("hasStableIds").invoke(binder) as Boolean
        fun refresh() { api.getMethod("onDataSetChanged").invoke(binder) }
        fun row(index: Int) = api.getMethod("getViewAt", Int::class.javaPrimitiveType).invoke(binder, index) as RemoteViews?
        fun destroy() { api.getMethod("onDestroy", Intent::class.java).invoke(binder, intent) }
    }

    @Test fun staticControlSurvivesUnavailableSnapshotAndNoService() {
        val id = 8911
        val host = host(id)
        val sample = journal.begin(id, "host_test")
        val panel = diagnosticPanel(app, sample, null, today)
        assertEquals(DiagnosticTransport.NONE, panel.real)
        val root = transport(panel.views, host)
        val texts = (1..5).map { i ->
            val view = app.resources.getIdentifier("diagnostic_static_$i", "id", app.packageName)
            root.findViewById<TextView>(view).text.toString()
        }
        assertEquals((1..5).map { "STATIC TEST 0$it" }, texts)
        assertTrue(root.findViewById<TextView>(R.id.diagnostic_real_label).text.contains("读取超时"))
        assertTrue(journal.report(intArrayOf(id)).contains("Factory has not been invoked"))
    }

    @Test fun fixedCollectionUsesBinderAndRecordsEachStage() {
        val id = 8912
        host(id)
        val sample = journal.begin(id, "host_test")
        assertTrue(journal.report(intArrayOf(id)).contains("Factory has not been invoked"))
        val service = Robolectric.buildService(WidgetDiagnosticService::class.java).create().get()
        val factory = FactoryBinder(service, diagnosticServiceIntent(app, sample, DiagnosticProbe.FIXED))
        assertEquals(0, factory.count())
        factory.refresh()
        assertEquals(5, factory.count())
        assertFalse(factory.stable())
        (0..4).forEach { i ->
            val row = requireNotNull(factory.row(i)).apply(app, null) as TextView
            assertEquals("COLLECTION TEST 0${i + 1}", row.text.toString())
        }
        assertNull(factory.row(5))
        factory.destroy()
        assertEquals(0, factory.count())
        val report = journal.report(intArrayOf(id))
        listOf("SERVICE_CREATED", "FACTORY_REQUESTED", "FACTORY_CREATED", "FACTORY_REFRESHED",
            "GET_COUNT value=5", "ROW_REQUESTED value=4", "ROW_RETURNED value=4", "ROW_MISSING value=5",
            "FACTORY_DESTROYED", "Factory callback recorded").forEach { assertTrue("$it\n$report", report.contains(it)) }
        assertFalse(app.databaseWasInitialized)
    }

    @Test fun realRoomSnapshotRendersZeroOneFiveTwentyAndSixtyFour() = runBlocking<Unit> {
        val id = 8913
        val host = host(id)
        val sample = journal.begin(id, "host_test")
        val repo = RoomTaskRepository(app.database)
        val note = "SYNTHETIC PRIVATE NOTE"
        val title = "SYNTHETIC PRIVATE TASK"
        var made = 0
        for (count in listOf(0, 1, 5, 20, 64)) {
            for (n in made + 1..count) repo.create("$title $n", note, today)
            made = count
            val frame = requireNotNull(diagnosticSnapshot(app, today))
            assertEquals(count, frame.tasks.size)
            val panel = diagnosticPanel(app, sample, frame, today)
            val root = transport(panel.views, host)
            assertTrue(root.findViewById<TextView>(R.id.diagnostic_real_label).text.contains("$count 条"))
            if (count == 0) {
                assertEquals(DiagnosticTransport.NONE, panel.real)
            } else if (panel.real == DiagnosticTransport.INLINE) {
                assertTrue(Build.VERSION.SDK_INT >= 31)
                assertTrue(requireNotNull(panel.inlineParcelBytes) <= DIAGNOSTIC_INLINE_BYTE_BUDGET)
                val list = root.findViewById<ListView>(R.id.diagnostic_real)
                assertEquals(count, list.adapter.count)
                assertFalse(list.adapter.hasStableIds())
                val row = list.adapter.getView(count - 1, null, list).findViewById<TextView>(rowText)
                assertEquals("$title $count", row.text.toString())
                if (count == 64) {
                    root.measure(View.MeasureSpec.makeMeasureSpec(280, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(430, View.MeasureSpec.EXACTLY))
                    root.layout(0, 0, 280, 430)
                    repeat(130) { list.scrollListBy(40) }
                    assertEquals(63, list.lastVisiblePosition)
                }
            } else {
                assertEquals(DiagnosticTransport.SERVICE, panel.real)
                if (Build.VERSION.SDK_INT >= 31) {
                    val bytes = requireNotNull(panel.inlineParcelBytes)
                    assertTrue("Unexpected fallback for API ${Build.VERSION.SDK_INT}, $count rows, $bytes bytes",
                        count > 5 && bytes > DIAGNOSTIC_INLINE_BYTE_BUDGET)
                }
                val service = Robolectric.buildService(WidgetDiagnosticService::class.java).create().get()
                val factory = FactoryBinder(service, diagnosticServiceIntent(app, sample, DiagnosticProbe.REAL))
                try {
                    factory.refresh()
                    assertEquals(count, factory.count())
                    assertFalse(factory.stable())
                    assertEquals("$title $count",
                        (requireNotNull(factory.row(count - 1)).apply(app, null) as TextView).text.toString())
                } finally { factory.destroy() }
            }
        }
        val report = journal.report(intArrayOf(id))
        assertFalse(report.contains(title))
        assertFalse(report.contains(note))
        assertEquals(64, repo.observeDay(today).first().size)
    }

    @Test fun publishRefreshAndNewFactorySampleDoNotCrossWidgetInstances() = runBlocking<Unit> {
        val one = 8914
        val two = 8915
        host(one)
        host(two)
        val repo = RoomTaskRepository(app.database)
        val task = repo.create("Synthetic refresh task", "", today)
        publishDiagnostics(app, intArrayOf(one, two), "provider")
        fun sample(id: Int): DiagnosticSample {
            val state = journal.report(intArrayOf(id)).lineSequence().single { it.startsWith("Widget #$id /") }
            return DiagnosticSample(id, state.split(" / ")[1])
        }
        val initialOne = sample(one)
        val initialTwo = sample(two)
        assertNotEquals(initialOne.token, initialTwo.token)
        val service = Robolectric.buildService(WidgetDiagnosticService::class.java).create().get()
        val binder = FactoryBinder(service, diagnosticServiceIntent(app, initialOne, DiagnosticProbe.FIXED))
        binder.refresh()
        assertEquals(5, binder.count())
        val reportOne = journal.report(intArrayOf(one))
        assertTrue(reportOne, reportOne.contains("Factory callback recorded"))
        assertTrue(journal.report(intArrayOf(two)).contains("Factory has not been invoked"))
        repo.delete(task, today, EditScope.SINGLE)
        publishDiagnostics(app, intArrayOf(one), "resize")
        assertEquals(initialTwo, sample(two))
        assertNotEquals(initialOne, sample(one))
        assertTrue(journal.report(intArrayOf(one)).contains("Factory has not been invoked"))
        assertTrue(journal.report(intArrayOf(one)).lineSequence().any {
            it.contains(sample(one).token) && it.contains("REAL SNAPSHOT_READY value=0")
        })
        assertEquals(3, journal.report(intArrayOf(one, two)).lineSequence().count { "UPDATE_SUBMITTED" in it })
        val afterResize = sample(one)
        WidgetDiagnosticProvider.refresh(app)
        withTimeout(8_000) {
            while (journal.report(intArrayOf(one, two)).lineSequence().count { "UPDATE_SUBMITTED" in it } < 5) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(20)
            }
        }
        assertNotEquals(afterResize, sample(one))
        assertNotEquals(initialTwo, sample(two))
        assertTrue(journal.report(intArrayOf(one, two)).contains("PROVIDER_UPDATE manual"))
        binder.destroy()
    }
}
