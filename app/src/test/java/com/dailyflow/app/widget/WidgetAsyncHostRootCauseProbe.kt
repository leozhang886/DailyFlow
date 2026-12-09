package com.dailyflow.app.widget

import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Context
import android.os.Looper
import android.os.Parcel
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
import com.dailyflow.app.domain.TaskOccurrence
import java.lang.reflect.Proxy
import java.time.LocalDate
import java.util.concurrent.Executor
import kotlinx.coroutines.delay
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
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(ExperimentalGlanceRemoteViewsApi::class)
class WidgetAsyncHostRootCauseProbe : Round3PressureAudit() {
    private fun copy(views: RemoteViews): RemoteViews {
        val parcel = Parcel.obtain()
        return try {
            views.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            RemoteViews.CREATOR.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }
    }

    private fun texts(view: View): List<String> = when (view) {
        is TextView -> listOf(view.text.toString())
        is ViewGroup -> (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        else -> emptyList()
    }

    private suspend fun async(views: RemoteViews, host: AppWidgetHostView): View {
        var result: Result<View>? = null
        // Runtime API used by the platform host, deliberately not part of the app SDK stubs.
        val listenerType = Class.forName("android.widget.RemoteViews\$OnViewAppliedListener")
        val listener = Proxy.newProxyInstance(listenerType.classLoader, arrayOf(listenerType)) { _, method, arguments ->
            when (method.name) {
                "onViewApplied" -> result = Result.success(arguments[0] as View)
                "onError" -> result = Result.failure(arguments[0] as Exception)
            }
            null
        }
        val apply = RemoteViews::class.java.getMethod("applyAsync", Context::class.java,
            ViewGroup::class.java, Executor::class.java, listenerType)
        apply.invoke(copy(views), app, host, Executor { it.run() }, listener)
        return withTimeout(5_000) {
            while (result == null) {
                shadowOf(Looper.getMainLooper()).idle()
                if (result == null) delay(10)
            }
            requireNotNull(result).getOrThrow()
        }
    }

    @Test fun productionListBindsSynchronouslyButDisappearsWhenNestedAndAppliedAsynchronously() = runBlocking<Unit> {
        val id = 8888
        val info = AppWidgetProviderInfo().apply {
            provider = ComponentName(app, DailyTaskWidgetReceiver::class.java)
            initialLayout = R.layout.widget_loading
        }
        val manager = shadowOf(AppWidgetManager.getInstance(app))
        manager.addInstalledProvider(info)
        manager.addBoundWidget(id, info)
        fun host() = AppWidgetHostView(app).apply { setAppWidget(id, info) }
        val glance = GlanceAppWidgetManager(app).getGlanceIdBy(id)
        val day = LocalDate.now()
        val tasks = (1..2).map { TaskOccurrence("probe-$it", day, "Synthetic probe $it", "", false, false, false) }
        val source = WidgetTaskCollection.views(app, id, true, tasks)
        val frame = WidgetSnapshot(day, tasks)
        val nested = GlanceRemoteViews().compose(app, DpSize(300.dp, 440.dp)) {
            CompositionLocalProvider(LocalGlanceId provides glance) { DailyWidgetContent(frame, day) }
        }.remoteViews
        val syncNested = copy(nested).apply(app, host())
        val asyncFlat = async(source, host())
        val failureLogBefore = ShadowLog.getLogsForTag("RemoteViews").size
        val asyncNested = async(nested, host())
        val rejected = ShadowLog.getLogsForTag("RemoteViews").drop(failureLogBefore)
            .filter { it.msg.contains("setRemoteAdapter can only be used for AppWidgets") }

        fun rows(view: View) = view.findViewById<ListView>(R.id.widget_task_list).adapter?.count ?: 0
        val view = asyncNested.findViewById<ListView>(R.id.widget_task_list)
        asyncNested.measure(View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(440, View.MeasureSpec.EXACTLY))
        asyncNested.layout(0, 0, 300, 440)
        println("nested-sync=${rows(syncNested)}, flat-async=${rows(asyncFlat)}, nested-async=${rows(asyncNested)}, measured-list-height=${view.height}, texts=${texts(asyncNested)}")
        rejected.forEach { println(it.msg) }
        assertEquals(2, rows(syncNested))
        assertEquals(2, rows(asyncFlat))
        assertTrue(texts(asyncNested).any { it.contains("0 / 2") || it.contains("0/2") })
        assertTrue("The ListView is present and has a nonzero measured height", view.height > 0)
        assertEquals(0, rows(asyncNested))
        assertTrue("Android explicitly rejected the nested collection action", rejected.isNotEmpty())
    }
}
