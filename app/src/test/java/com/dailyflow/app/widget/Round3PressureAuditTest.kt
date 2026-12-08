package com.dailyflow.app.widget

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.util.DisplayMetrics
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.widget.TextView
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.glance.appwidget.ExperimentalGlanceRemoteViewsApi
import androidx.glance.appwidget.GlanceRemoteViews
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.DailyFlowApplication
import com.dailyflow.app.data.TaskDayStateEntity
import com.dailyflow.app.data.TaskEntity
import com.dailyflow.app.domain.TaskOccurrence
import java.io.File
import java.time.LocalDate
import java.util.TimeZone
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestName
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@OptIn(ExperimentalGlanceRemoteViewsApi::class, ExperimentalCoroutinesApi::class)
abstract class Round3PressureAudit {
    protected val app get() = ApplicationProvider.getApplicationContext<DailyFlowApplication>()
    @get:Rule val method = TestName()
    @Before fun mainDispatcher() { Dispatchers.setMain(UnconfinedTestDispatcher()) }
    @After fun finish() {
        if (app.databaseWasInitialized) app.database.close()
        Dispatchers.resetMain()
    }

    protected fun out(name: String) = File(System.getProperty("user.dir"), "build/round3-pressure/${method.methodName}/$name")
        .apply { mkdirs() }

    protected data class Frame(val text: List<String>, val descriptions: List<String>, val refresh: Boolean)

    protected fun fixture(day: LocalDate, done: Int, total: Int): WidgetSnapshot {
        val complete = TaskOccurrence("done", day, "已完成样本", "", true, false, false)
        val remaining = TaskOccurrence("pending", day, "待完成样本", "", false, false, false)
        return WidgetSnapshot(day, object : AbstractList<TaskOccurrence>() {
            override val size = total
            override fun get(index: Int): TaskOccurrence {
                require(index in indices)
                return if (index < done) complete else remaining
            }
        })
    }

    protected suspend fun render(state: WidgetSnapshot, label: String, dpi: Int, scale: Float, host: Activity? = null): Frame {
        RuntimeEnvironment.setQualifiers("w411dp-h891dp-${dpi}dpi")
        val configuration = Configuration(app.resources.configuration).apply { fontScale = scale }
        @Suppress("DEPRECATION") val metrics = DisplayMetrics().apply {
            setTo(app.resources.displayMetrics)
            scaledDensity = density * scale
        }
        @Suppress("DEPRECATION") app.resources.updateConfiguration(configuration, metrics)
        val width = (180 * metrics.density).roundToInt()
        val height = (200 * metrics.density).roundToInt()
        val result = GlanceRemoteViews().compose(app, DpSize(180.dp, 200.dp)) { DailyWidgetContent(state) }
        val root = result.remoteViews.apply(app, null) as ViewGroup
        host?.setContentView(root, ViewGroup.LayoutParams(width, height))
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, width, height)
        val views = nodes(root)
        val texts = views.filterIsInstance<TextView>().filter { it.visibility == View.VISIBLE && it.text.isNotEmpty() }
        val footer = texts.single { it.text.startsWith("打开") || it.text.startsWith("还有 ") }
        val target = generateSequence(footer as View) { it.parent as? View }.first { it.hasOnClickListeners() }
        val footerBounds = bounds(root, target)
        val widget = Rect(0, 0, width, height)
        val problems = mutableListOf<String>()
        if (!widget.contains(footerBounds) || footerBounds.isEmpty) problems.add("Open target outside widget $footerBounds")
        val measured = JSONArray()
        for (view in texts) {
            val rect = bounds(root, view)
            val text = view.text.toString()
            val layout = requireNotNull(view.layout)
            val room = view.height - view.compoundPaddingTop - view.compoundPaddingBottom
            val needed = layout.getLineBottom(layout.lineCount - 1)
            val ellipsis = (0 until layout.lineCount).sumOf(layout::getEllipsisCount)
            if (!widget.contains(rect) || rect.isEmpty || needed > room + 1) problems.add("Clipped $text needs $needed, has $room")
            if (ellipsis > 0 && !text.contains("样本")) problems.add("Ellipsis in status or action $text")
            if (view !== footer && Rect.intersects(rect, footerBounds)) problems.add("Covered by open target $text")
            measured.put(JSONObject().put("text", text).put("rect", rect.toShortString()).put("requiredPx", needed)
                .put("heightPx", room).put("ellipsis", ellipsis))
        }
        val visible = texts.map { it.text.toString() }
        val descriptions = views.filter { it.visibility == View.VISIBLE }.mapNotNull { it.contentDescription?.toString() }
        val refresh = descriptions.contains("刷新今日任务")
        var route: String? = null
        var accessibleName: String? = null
        if (host != null) {
            val targetNode = target.createAccessibilityNodeInfo()
            target.onInitializeAccessibilityNodeInfo(targetNode)
            val labelNode = footer.createAccessibilityNodeInfo()
            footer.onInitializeAccessibilityNodeInfo(labelNode)
            accessibleName = (targetNode.contentDescription ?: targetNode.text ?: labelNode.contentDescription ?: labelNode.text)?.toString()
            if (!targetNode.isClickable || accessibleName?.startsWith("打开") != true || footer !in nodes(target)) {
                problems.add("Unlabelled accessibility action $accessibleName")
            }
            val shadow = shadowOf(app)
            while (shadow.nextStartedActivity != null) { /* Clear prior observations. */ }
            if (!target.performClick()) problems.add("Open target ignored click")
            route = shadow.nextStartedActivity?.dataString
            if (route != "dailyflow://widget/today") problems.add("Unexpected open route $route")
        }
        val path = out(label)
        val record = JSONObject().put("sdk", android.os.Build.VERSION.SDK_INT).put("dpi", dpi).put("fontScale", scale)
            .put("widthDp", 180).put("heightDp", 200).put("date", state.date.toString())
            .put("completed", state.completedCount).put("total", state.tasks.size).put("refresh", refresh)
            .put("texts", measured).put("contentDescriptions", JSONArray(descriptions)).put("actionName", accessibleName)
            .put("openTarget", footerBounds.toShortString()).put("route", route).put("problems", JSONArray(problems))
        File(path, "measurement.json").writeText(record.toString(), Charsets.UTF_8)
        val image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(image))
        File(path, "host-remoteviews.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        image.recycle()
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
        return Frame(visible, descriptions, refresh)
    }

    protected fun ratio(frame: Frame, done: Int, total: Int): Boolean = frame.text.any {
        Regex("[0-9]+\\s*/\\s*[0-9]+").find(it)?.value?.filterNot(Char::isWhitespace) == "$done/$total"
    }

    private fun nodes(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { nodes(view.getChildAt(it)) } else emptyList()

    private fun bounds(root: ViewGroup, child: View) = Rect(0, 0, child.width, child.height).also {
        root.offsetDescendantRectToMyCoords(child, it)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class Round3PressureLayoutAuditTest : Round3PressureAudit() {
    @Test fun pressureEntryRemainsVisibleLabelledAndClickable() = runBlocking {
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        val accessibility = shadowOf(app.getSystemService(AccessibilityManager::class.java))
        accessibility.setEnabled(true)
        try {
            val date = LocalDate.of(2026, 11, 7)
            for (dpi in listOf(160, 420)) for (scale in listOf(2.25f, 2.49f, 3f)) {
                val count = render(fixture(date, 199999, 200000), "$dpi-$scale-count", dpi, scale, activity.get())
                assertTrue(ratio(count, 199999, 200000))
                for (attention in WidgetAttention.entries) {
                    val frame = render(WidgetSnapshot(date, attention = attention), "$dpi-$scale-${attention.name}", dpi, scale, activity.get())
                    assertTrue(frame.text.any { it.contains("待同步") || it.contains("需处理") || it.contains("计数暂不可用") })
                }
            }
        } finally {
            accessibility.setEnabled(false)
            activity.pause().stop().destroy()
        }
    }

    @Test fun headerlessCountsExposeTheirCurrentDayScope() = runBlocking {
        val first = LocalDate.of(2026, 11, 7)
        val second = first.plusDays(1)
        val before = render(fixture(first, 199999, 200000), "first-date", 420, 3f)
        val after = render(fixture(second, 199999, 200000), "second-date", 420, 3f)
        assertTrue(ratio(before, 199999, 200000) && ratio(after, 199999, 200000))
        val beforeLabels = before.text + before.descriptions
        val afterLabels = after.text + after.descriptions
        fun hasDay(labels: List<String>, day: LocalDate) = labels.any {
            it.contains("今日") || it.contains("今天") || it.contains(day.toString()) || it.contains("${day.dayOfMonth}日")
        }
        val observation = JSONObject().put("firstDate", first.toString()).put("secondDate", second.toString())
            .put("firstLabels", JSONArray(beforeLabels)).put("secondLabels", JSONArray(afterLabels))
            .put("sameLabels", beforeLabels == afterLabels).put("firstRefresh", before.refresh).put("secondRefresh", after.refresh)
        File(out("comparison"), "date-scope.json").writeText(observation.toString(), Charsets.UTF_8)
        assertTrue("The visible and accessible labels do not identify the daily data scope: $beforeLabels / $afterLabels",
            hasDay(beforeLabels, first) && hasDay(afterLabels, second))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class Round3PressureFreshnessAuditTest : Round3PressureAudit() {
    @Test fun databaseChangeAndDateBroadcastRenderFreshPressureCounts() = runBlocking {
        val originalZone = TimeZone.getDefault()
        val oldZone = TimeZone.getTimeZone("GMT-12:00")
        val newZone = TimeZone.getTimeZone("GMT+14:00")
        val frames = Channel<WidgetSnapshot>(Channel.UNLIMITED)
        suspend fun frame(day: LocalDate, complete: Int, total: Int): WidgetSnapshot = withTimeout(20000) {
            var state: WidgetSnapshot
            do { state = frames.receive() } while (state.loading || state.date != day ||
                state.tasks.size != total || state.completedCount != complete)
            state
        }
        try {
            TimeZone.setDefault(newZone)
            val next = LocalDate.now()
            TimeZone.setDefault(oldZone)
            val first = LocalDate.now()
            assertTrue(next.isAfter(first))
            val dao = app.database.taskDao()
            app.database.withTransaction {
                for ((date, prefix, counts) in listOf(Triple(first, "old", 1997 to 2000), Triple(next, "new", 2995 to 3000))) {
                    for (i in 0 until counts.second) {
                        val id = "$prefix-$i"
                        dao.insertTask(TaskEntity(id,"压力样本 $i","",date,sortOrder=i.toLong(),createdAt=1,updatedAt=1))
                        if (i < counts.first) dao.saveDayState(TaskDayStateEntity(id,date,true,1))
                    }
                }
            }
            if (runCatching { androidx.work.WorkManager.getInstance(app) }.isFailure) {
                androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
            }
            val info = AppWidgetProviderInfo().apply {
                provider = ComponentName(app, DailyTaskWidgetReceiver::class.java)
                initialLayout = com.dailyflow.app.R.layout.widget_loading
            }
            val manager = shadowOf(AppWidgetManager.getInstance(app))
            manager.addInstalledProvider(info)
            manager.addBoundWidget(601, info)
            val collect = launch(Dispatchers.Default) { app.widgetStates.states.collect { frames.send(it) } }
            try {
                val initial = frame(first,1997,2000)
                assertTrue(ratio(render(initial,"initial-room",160,3f),1997,2000))
                app.repository.setCompleted("old-1997",first,true)
                val changed = frame(first,1998,2000)
                assertTrue(ratio(render(changed,"after-room-update",160,3f),1998,2000))
                TimeZone.setDefault(newZone)
                WidgetClockReceiver().onReceive(app, Intent(Intent.ACTION_TIMEZONE_CHANGED))
                val tomorrow = frame(next,2995,3000)
                assertTrue(tomorrow.tasks.all { it.taskId.startsWith("new-") && it.date == next })
                assertTrue(ratio(render(tomorrow,"after-date-event",160,3f),2995,3000))
            } finally {
                collect.cancelAndJoin()
            }
        } finally {
            TimeZone.setDefault(originalZone)
            frames.close()
        }
    }
}
