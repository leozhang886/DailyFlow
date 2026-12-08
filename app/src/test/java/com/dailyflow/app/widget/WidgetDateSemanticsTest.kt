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
import android.widget.TextView
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.glance.appwidget.ExperimentalGlanceRemoteViewsApi
import androidx.glance.appwidget.GlanceRemoteViews
import androidx.room.withTransaction
import com.dailyflow.app.data.TaskDayStateEntity
import com.dailyflow.app.data.TaskEntity
import java.io.File
import java.time.LocalDate
import java.util.TimeZone
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@OptIn(ExperimentalGlanceRemoteViewsApi::class)
abstract class Fix3DateAudit : Round3PressureAudit() {
    protected open val evidenceGroup = "fix3-date-semantics"
    protected data class DateFrame(val label: String, val description: String)

    protected suspend fun renderDate(
        state: WidgetSnapshot,
        widthDp: Int,
        heightDp: Int,
        densityDpi: Int,
        fontScale: Float,
        sample: String,
        host: Activity? = null,
        today: LocalDate = LocalDate.now(),
    ): DateFrame {
        RuntimeEnvironment.setQualifiers("w411dp-h891dp-${densityDpi}dpi")
        val configuration = Configuration(app.resources.configuration).apply { this.fontScale = fontScale }
        @Suppress("DEPRECATION") val metrics = DisplayMetrics().apply {
            setTo(app.resources.displayMetrics)
            scaledDensity = density * fontScale
        }
        @Suppress("DEPRECATION") app.resources.updateConfiguration(configuration, metrics)
        val width = (widthDp * metrics.density).roundToInt()
        val height = (heightDp * metrics.density).roundToInt()
        val remote = GlanceRemoteViews().compose(app, DpSize(widthDp.dp, heightDp.dp)) { DailyWidgetContent(state, today) }
        val root = remote.remoteViews.apply(app, null) as ViewGroup
        host?.setContentView(root, ViewGroup.LayoutParams(width, height))
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, width, height)

        val texts = nodes(root).filterIsInstance<TextView>().filter { it.visibility == View.VISIBLE && it.text.isNotEmpty() }
        val date = texts.singleOrNull { it.contentDescription?.toString() == state.date.toString() }
        val footer = texts.singleOrNull { it.text.startsWith("打开") || it.text.startsWith("还有 ") }
        val target = footer?.let { label -> generateSequence(label as View) { it.parent as? View }.firstOrNull { it.hasOnClickListeners() } }
        val targetBounds = target?.let { bounds(root, it) }
        val widgetBounds = Rect(0, 0, width, height)
        val issues = mutableListOf<String>()
        if (targetBounds == null || targetBounds.isEmpty || !widgetBounds.contains(targetBounds)) {
            issues.add("No visible open target in $widgetBounds")
        }
        if (date == null) issues.add("No accessible date node for ${state.date}")
        val dateText = date?.text?.toString()
        val allowed = if (state.date.year == today.year) {
            setOf(state.date.toString(), "${state.date.monthValue}/${state.date.dayOfMonth}")
        } else setOf(state.date.toString())
        if (dateText !in allowed) issues.add("Wrong visible date: $dateText for ${state.date}")
        val expectedRatio = "${state.completedCount}/${state.tasks.size}"
        val ratio = Regex("[0-9]+\\s*/\\s*[0-9]+")
        val count = texts.firstOrNull { ratio.find(it.text)?.value?.filterNot(Char::isWhitespace) == expectedRatio }
        if (count == null) issues.add("Missing full count $expectedRatio")

        val textRows = JSONArray()
        for (view in texts) {
            val rect = bounds(root, view)
            val layout = requireNotNull(view.layout)
            val needed = layout.getLineBottom(layout.lineCount - 1)
            val available = view.height - view.compoundPaddingTop - view.compoundPaddingBottom
            val omitted = (0 until layout.lineCount).sumOf(layout::getEllipsisCount)
            if (!widgetBounds.contains(rect) || rect.isEmpty || needed > available + 1) {
                issues.add("Clipped ${view.text}: $needed/$available at $rect")
            }
            if (omitted > 0 && !view.text.contains("样本")) issues.add("Unexpected ellipsis: ${view.text}")
            if (view !== footer && targetBounds != null && Rect.intersects(rect, targetBounds)) {
                issues.add("Text overlaps the open target: ${view.text}")
            }
            textRows.put(JSONObject().put("text", view.text.toString()).put("rect", rect.toShortString())
                .put("lineBottom", needed).put("contentHeight", available).put("ellipsisCount", omitted))
        }
        var route: String? = null
        if (host != null && target != null) {
            val shadow = shadowOf(app)
            while (shadow.nextStartedActivity != null) { /* Clear earlier observations. */ }
            if (!target.performClick()) issues.add("The open target ignored its click")
            route = shadow.nextStartedActivity?.dataString
            if (route != "dailyflow://widget/today") issues.add("Wrong open route: $route")
        }
        val path = File(System.getProperty("user.dir"), "build/$evidenceGroup/${method.methodName}/$sample").apply { mkdirs() }
        val measurement = JSONObject().put("sdk", android.os.Build.VERSION.SDK_INT)
            .put("widthDp", widthDp).put("heightDp", heightDp).put("densityDpi", densityDpi).put("fontScale", fontScale)
            .put("snapshotDate", state.date.toString()).put("dateText", dateText)
            .put("dateDescription", date?.contentDescription?.toString()).put("dateSizePx", date?.textSize)
            .put("countText", count?.text?.toString()).put("expectedRatio", expectedRatio)
            .put("footer", footer?.text?.toString()).put("footerTarget", targetBounds?.toShortString()).put("route", route)
            .put("texts", textRows).put("issues", JSONArray(issues))
        File(path, "measurement.json").writeText(measurement.toString(), Charsets.UTF_8)
        val image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(image))
        File(path, "host-remoteviews.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        image.recycle()
        assertTrue(issues.joinToString("\n"), issues.isEmpty())
        return DateFrame(requireNotNull(dateText), requireNotNull(date?.contentDescription?.toString()))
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
class WidgetDateSemanticsTest : Fix3DateAudit() {
    @Test fun todayRetainsDateAndFullCountAcrossRequiredSizesAndScales() = runBlocking {
        val date = LocalDate.now()
        val state = fixture(date, 199999, 200000)
        val host = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            for (dpi in listOf(160, 420)) {
                for (scale in listOf(1f, 1.5f, 1.8f, 2f, 2.25f, 2.49f, 3f)) {
                    renderDate(state, 180, 200, dpi, scale, "today-180-$dpi-$scale", host.get())
                }
                renderDate(state, 240, 280, dpi, 3f, "today-240-$dpi-3", host.get())
            }
        } finally {
            host.pause().stop().destroy()
        }
    }

    @Test fun nonTodayAndAdjacentDatesStayDistinctWithShortAndFullDateLabels() = runBlocking {
        val yesterday = LocalDate.now().minusDays(1)
        val host = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            for (dpi in listOf(160, 420)) {
                for ((width, height) in listOf(180 to 200, 240 to 280)) {
                    val state = fixture(yesterday, 199999, 200000)
                    val frame = renderDate(state, width, height, dpi, 3f, "non-today-$width-$dpi", host.get())
                    assertEquals(yesterday.toString(), frame.description)
                }
                val december = LocalDate.of(2026, 12, 31)
                val january = december.plusDays(1)
                val before = renderDate(fixture(december, 199999, 200000), 180, 200, dpi, 3f, "year-end-$dpi", host.get(), december)
                val after = renderDate(fixture(january, 199999, 200000), 180, 200, dpi, 3f, "new-year-$dpi", host.get(), december)
                assertEquals("12/31", before.label)
                assertEquals("2027-01-01", after.label)
                assertNotEquals(before.description, after.description)
            }
            val full = renderDate(fixture(yesterday, 199999, 200000), 320, 380, 420, 1f, "full-date", host.get())
            assertEquals(yesterday.toString(), full.label)
        } finally {
            host.pause().stop().destroy()
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class WidgetDateLiveSemanticsTest : Fix3DateAudit() {
    @Test fun midnightEventAndRoomMutationRenderTheNewDateAndMatchingCount() = runBlocking {
        val originalZone = TimeZone.getDefault()
        val frames = Channel<WidgetSnapshot>(Channel.UNLIMITED)
        suspend fun ready(date: LocalDate, completed: Int, total: Int): WidgetSnapshot = withTimeout(20000) {
            var frame: WidgetSnapshot
            do { frame = frames.receive() } while (frame.loading || frame.date != date ||
                frame.completedCount != completed || frame.tasks.size != total)
            frame
        }
        try {
            val nextZone = TimeZone.getTimeZone("GMT+14:00")
            TimeZone.setDefault(nextZone)
            val next = LocalDate.now()
            TimeZone.setDefault(TimeZone.getTimeZone("GMT-12:00"))
            val before = LocalDate.now()
            assertTrue(next.isAfter(before))
            val dao = app.database.taskDao()
            app.database.withTransaction {
                for ((date, prefix, counts) in listOf(Triple(before, "before", 1196 to 1200), Triple(next, "after", 1297 to 1300))) {
                    for (i in 0 until counts.second) {
                        val id = "$prefix-$i"
                        dao.insertTask(TaskEntity(id, "日期样本 $i", "", date, sortOrder = i.toLong(), createdAt = 1, updatedAt = 1))
                        if (i < counts.first) dao.saveDayState(TaskDayStateEntity(id, date, true, 1))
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
            manager.addBoundWidget(602, info)
            val job = launch(Dispatchers.Default) { app.widgetStates.states.collect { frames.send(it) } }
            try {
                val initial = renderDate(ready(before, 1196, 1200), 180, 200, 160, 3f, "before-midnight")
                TimeZone.setDefault(nextZone)
                WidgetClockReceiver().onReceive(app, Intent(WidgetUpdates.MIDNIGHT))
                val newSnapshot = ready(next, 1297, 1300)
                assertTrue(newSnapshot.tasks.all { it.date == next && it.taskId.startsWith("after-") })
                val advanced = renderDate(newSnapshot, 180, 200, 160, 3f, "after-midnight-event")
                assertNotEquals(initial.label, advanced.label)
                app.repository.setCompleted("after-1297", next, true)
                val updated = renderDate(ready(next, 1298, 1300), 180, 200, 160, 3f, "after-room-update")
                assertEquals(advanced, updated)
            } finally {
                job.cancelAndJoin()
            }
        } finally {
            TimeZone.setDefault(originalZone)
            frames.close()
        }
    }
}
