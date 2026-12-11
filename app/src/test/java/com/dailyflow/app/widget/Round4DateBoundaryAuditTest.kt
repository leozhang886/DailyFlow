package com.dailyflow.app.widget

import android.app.Activity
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
import java.io.File
import java.time.LocalDate
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(ExperimentalGlanceRemoteViewsApi::class)
class Round4DateBoundaryAuditTest : Round3PressureAudit() {
    private val observations = mutableListOf<String>()
    private val rootPath get() = File(System.getProperty("user.dir"),
        "build/round4-independent/${android.os.Build.VERSION.SDK_INT}/${method.methodName}")

    @After fun checkMeasurements() = assertTrue(observations.joinToString("\n"), observations.isEmpty())

    private fun nodes(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { nodes(view.getChildAt(it)) } else emptyList()

    private fun bounds(root: ViewGroup, view: View) = Rect(0, 0, view.width, view.height).also {
        root.offsetDescendantRectToMyCoords(view, it)
    }

    private suspend fun usingHost(block: suspend (Activity) -> Unit) {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val accessibility = shadowOf(app.getSystemService(AccessibilityManager::class.java))
        accessibility.setEnabled(true)
        try { block(controller.get()) }
        finally { accessibility.setEnabled(false); controller.pause().stop().destroy() }
    }

    private suspend fun measure(host: Activity, state: WidgetSnapshot, name: String, dp: Pair<Int, Int>,
        dpi: Int, font: Float, count: String? = null, expectedDate: String? = null): String {
        RuntimeEnvironment.setQualifiers("w411dp-h891dp-${dpi}dpi")
        val cfg = Configuration(app.resources.configuration).apply { fontScale = font }
        @Suppress("DEPRECATION") val metrics = DisplayMetrics().apply {
            setTo(app.resources.displayMetrics); scaledDensity = density * font
        }
        @Suppress("DEPRECATION") app.resources.updateConfiguration(cfg, metrics)
        val width = (dp.first * metrics.density).roundToInt()
        val height = (dp.second * metrics.density).roundToInt()
        val remote = GlanceRemoteViews().compose(app, DpSize(dp.first.dp, dp.second.dp)) { DailyWidgetContent(state) }
        val root = remote.remoteViews.apply(app, null) as ViewGroup
        host.setContentView(root, ViewGroup.LayoutParams(width, height))
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, width, height)
        val viewport = Rect(0, 0, width, height)
        val text = nodes(root).filterIsInstance<TextView>().filter { it.isShown && it.text.isNotEmpty() }
        val failures = mutableListOf<String>()
        val iso = state.date.toString()
        val date = text.singleOrNull { it.contentDescription?.toString() == iso }
        val label = date?.text?.toString().orEmpty()
        val descriptions = nodes(root).filter { it.isShown }.mapNotNull { it.createAccessibilityNodeInfo().contentDescription?.toString() }
        val dateDescriptions = descriptions.filter { Regex("\\d{4}-\\d{2}-\\d{2}").matches(it) }
        if (dateDescriptions != listOf(iso)) failures.add("Expected one accessibility date $iso, found $dateDescriptions")
        val day = state.date.dayOfMonth
        val month = state.date.monthValue
        val permitted = setOf(iso, "$month/$day", "%02d/%02d".format(Locale.ROOT, month, day), "${day}日")
        if (label !in permitted || expectedDate != null && label != expectedDate) failures.add("Unexpected visible date '$label' for $iso, expected $expectedDate")
        val ratioPattern = Regex("[0-9]+\\s*/\\s*[0-9]+")
        val ratio = text.firstOrNull { count != null && ratioPattern.find(it.text)?.value?.filterNot(Char::isWhitespace) == count }
        if (count != null && ratio == null) failures.add("Missing full count $count")
        val footer = text.singleOrNull { it.text.startsWith("打开") || it.text.startsWith("还有 ") || it.text.contains("打开 App") && it.text.startsWith("今日任务已完成") }
        val target = footer?.let { generateSequence(it as View) { view -> view.parent as? View }.firstOrNull(View::hasOnClickListeners) }
        val targetNode = target?.createAccessibilityNodeInfo()
        val action = (targetNode?.contentDescription ?: targetNode?.text ?: footer?.contentDescription ?: footer?.text)?.toString()
        val hit = target?.let { bounds(root, it) }
        if (hit == null || hit.isEmpty || !viewport.contains(hit) || targetNode?.isClickable != true || action?.contains("打开") != true) {
            failures.add("Invalid accessible open action: $action at $hit")
        }
        val rows = JSONArray()
        for (view in listOfNotNull(date, ratio, footer).distinct()) {
            val rect = bounds(root, view)
            val layout = view.layout
            val lines = layout.lineCount
            val ink = layout.getLineBottom(lines - 1)
            val heightPx = view.height - view.compoundPaddingTop - view.compoundPaddingBottom
            val ellipsis = (0 until lines).sumOf(layout::getEllipsisCount)
            if (!viewport.contains(rect) || rect.isEmpty || ink > heightPx || ellipsis != 0) failures.add("Text clipped: ${view.text} at $rect, $ink/$heightPx, ellipsis=$ellipsis")
            if (view !== footer && hit != null && Rect.intersects(rect, hit)) failures.add("Overlaps open hit: ${view.text}")
            rows.put(JSONObject().put("text", view.text.toString()).put("bounds", rect.toShortString())
                .put("neededPx", ink).put("availablePx", heightPx).put("ellipsis", ellipsis))
        }
        if (date != null && ratio != null && Rect.intersects(bounds(root, date), bounds(root, ratio))) failures.add("Date and count overlap")
        val shadow = shadowOf(app)
        while (shadow.nextStartedActivity != null) { /* Drain prior clicks. */ }
        val clicked = target?.performClick() == true
        val intent = shadow.nextStartedActivity
        val route = intent?.dataString
        if (!clicked || route != "dailyflow://widget/today" || intent?.component?.className != "com.dailyflow.app.MainActivity") {
            failures.add("Wrong open destination: $intent")
        }
        val path = File(rootPath, name).apply { mkdirs() }
        File(path, "measurement.json").writeText(JSONObject().put("snapshotDate", iso).put("dateText", label)
            .put("dateNodes", JSONArray(dateDescriptions)).put("descriptions", JSONArray(descriptions))
            .put("dpi", dpi).put("fontScale", font).put("widthDp", dp.first).put("heightDp", dp.second)
            .put("count", count).put("action", action).put("target", hit?.toShortString()).put("route", route)
            .put("texts", rows).put("problems", JSONArray(failures)).toString(), Charsets.UTF_8)
        val png = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(png)); File(path, "host.png").outputStream().use { png.compress(Bitmap.CompressFormat.PNG, 100, it) }; png.recycle()
        if (failures.isNotEmpty()) observations.add("$name: $failures")
        return label
    }

    @Test fun adjacentCalendarBoundariesAndRelativeDatesStayIdentifiable() = runBlocking {
        usingHost { host ->
            val today = LocalDate.now()
            val dates = linkedMapOf("nov-07" to LocalDate.of(2026, 11, 7), "nov-08" to LocalDate.of(2026, 11, 8),
                "nov-30" to LocalDate.of(2026, 11, 30), "dec-01" to LocalDate.of(2026, 12, 1),
                "dec-31" to LocalDate.of(2026, 12, 31), "jan-01" to LocalDate.of(2027, 1, 1),
                "today" to today, "yesterday" to today.minusDays(1), "tomorrow" to today.plusDays(1),
                "leap-history" to LocalDate.of(2024, 2, 29), "future" to LocalDate.of(2031, 3, 4))
            for (dpi in listOf(160, 420)) for ((name, date) in dates) {
                measure(host, fixture(date, 199999, 200000), "$name-$dpi", 180 to 200, dpi, 3f,
                    "199999/200000", "${date.monthValue}/${date.dayOfMonth}")
            }
        }
    }

    @Test fun dateCountAndActionFitAtEachRequiredFontAndAcrossStates() = runBlocking {
        usingHost { host ->
            val date = LocalDate.of(2026, 12, 31)
            for (dp in listOf(180 to 200, 240 to 280)) for (dpi in listOf(160, 420))
                for (font in listOf(1f, 1.5f, 1.8f, 2.25f, 2.49f, 3f)) {
                    measure(host, fixture(date, 199999, 200000), "${dp.first}-$dpi-$font", dp, dpi, font, "199999/200000")
                }
            val states = linkedMapOf("loading" to WidgetSnapshot(date, loading = true), "empty" to WidgetSnapshot(date),
                "done" to fixture(date, 4, 4), "read-error" to WidgetSnapshot(date, error = true))
            for (attention in WidgetAttention.entries) states[attention.name] = WidgetSnapshot(date, attention = attention)
            for ((name, state) in states) measure(host, state, name, 180 to 200, 420, 3f)
        }
    }

    @Test fun compactLowCountDatesWithSameDayOfMonthRemainVisuallyDistinct() = runBlocking {
        usingHost { host ->
            val nov = LocalDate.of(2026, 11, 7)
            val dec = nov.plusMonths(1)
            val first = measure(host, fixture(nov, 0, 7), "nov", 180 to 200, 420, 3f, "0/7")
            val second = measure(host, fixture(dec, 0, 7), "dec", 180 to 200, 420, 3f, "0/7")
            assertNotEquals("Distinct months cannot have the same visible date for this snapshot layout", first, second)
        }
    }
}
