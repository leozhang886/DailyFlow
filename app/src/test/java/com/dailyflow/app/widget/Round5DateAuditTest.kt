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
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@OptIn(ExperimentalGlanceRemoteViewsApi::class)
class Round5DateAuditTest : Round3PressureAudit() {
    private val failures = mutableListOf<String>()

    @After fun verifyMeasurements() = assertTrue(failures.joinToString("\n"), failures.isEmpty())

    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    private fun bounds(root: ViewGroup, view: View) = Rect(0, 0, view.width, view.height).also {
        root.offsetDescendantRectToMyCoords(view, it)
    }

    private suspend fun withHost(block: suspend (Activity) -> Unit) {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val accessibility = shadowOf(app.getSystemService(AccessibilityManager::class.java))
        accessibility.setEnabled(true)
        try { block(controller.get()) }
        finally { accessibility.setEnabled(false); controller.pause().stop().destroy() }
    }

    private suspend fun inspect(host: Activity, state: WidgetSnapshot, reference: LocalDate?, dpi: Int,
        scale: Float, expected: String, scenario: String) {
        RuntimeEnvironment.setQualifiers("w411dp-h891dp-${dpi}dpi")
        val config = Configuration(app.resources.configuration).apply { fontScale = scale }
        @Suppress("DEPRECATION") val metrics = DisplayMetrics().apply {
            setTo(app.resources.displayMetrics)
            scaledDensity = density * scale
        }
        @Suppress("DEPRECATION") app.resources.updateConfiguration(config, metrics)
        val widgetWidth = (180 * metrics.density).roundToInt()
        val widgetHeight = (200 * metrics.density).roundToInt()
        val remote = GlanceRemoteViews().compose(app, DpSize(180.dp, 200.dp)) {
            if (reference == null) DailyWidgetContent(state) else DailyWidgetContent(state, reference)
        }
        val root = remote.remoteViews.apply(app, null) as ViewGroup
        host.setContentView(root, ViewGroup.LayoutParams(widgetWidth, widgetHeight))
        root.measure(View.MeasureSpec.makeMeasureSpec(widgetWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(widgetHeight, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, widgetWidth, widgetHeight)
        val viewport = Rect(0, 0, widgetWidth, widgetHeight)
        val all = descendants(root).filter { it.isShown }
        val texts = all.filterIsInstance<TextView>().filter { it.text.isNotEmpty() }
        val notes = mutableListOf<String>()
        val iso = state.date.toString()
        val date = texts.singleOrNull { it.createAccessibilityNodeInfo().contentDescription?.toString() == iso }
        val dateNodes = all.mapNotNull { it.createAccessibilityNodeInfo().contentDescription?.toString() }
            .filter { Regex("\\d{4}-\\d{2}-\\d{2}").matches(it) }
        if (dateNodes != listOf(iso)) notes += "Wrong date node list $dateNodes"
        if (date?.text?.toString() != expected) notes += "Expected visual '$expected', got '${date?.text}'"
        val count = "${state.completedCount}/${state.tasks.size}"
        val ratio = Regex("[0-9]+\\s*/\\s*[0-9]+")
        val counter = texts.singleOrNull { ratio.find(it.text)?.value?.filterNot(Char::isWhitespace) == count }
        if (counter == null) notes += "Missing full ratio $count"
        val open = texts.singleOrNull { it.text.startsWith("打开") || it.text.startsWith("还有 ") }
        val target = open?.let { generateSequence(it as View) { view -> view.parent as? View }.firstOrNull { it.hasOnClickListeners() } }
        val hit = target?.let { bounds(root,it) }
        val targetNode = target?.createAccessibilityNodeInfo()
        val accessibleAction = targetNode?.contentDescription ?: targetNode?.text ?: open?.contentDescription ?: open?.text
        if (hit == null || hit.isEmpty || !viewport.contains(hit) || targetNode?.isClickable != true ||
            accessibleAction?.contains("打开") != true) notes += "Bad open target $hit $accessibleAction"
        val frames = JSONArray()
        for (view in listOfNotNull(date,counter,open)) {
            val box = bounds(root,view)
            val layout = view.layout
            val content = view.height - view.compoundPaddingTop - view.compoundPaddingBottom
            val needed = layout.getLineBottom(layout.lineCount - 1)
            val ellipsis = (0 until layout.lineCount).sumOf(layout::getEllipsisCount)
            if (box.isEmpty || !viewport.contains(box) || needed > content || ellipsis != 0) notes += "Clipped ${view.text} at $box ($needed/$content, ellipsis $ellipsis)"
            if (view !== open && hit != null && Rect.intersects(box, hit)) notes += "Open overlaps ${view.text}"
            frames.put(JSONObject().put("text",view.text.toString()).put("bounds",box.toShortString())
                .put("lines",layout.lineCount).put("textPx",view.textSize).put("neededPx",needed).put("contentPx",content).put("ellipsis",ellipsis))
        }
        if (date != null && counter != null && Rect.intersects(bounds(root,date),bounds(root,counter))) notes += "Date overlaps count"
        val shadow = shadowOf(app)
        while (shadow.nextStartedActivity != null) { /* Discard earlier click observations. */ }
        val clicked = target?.performClick() == true
        val intent = shadow.nextStartedActivity
        if (!clicked || intent?.dataString != "dailyflow://widget/today" || intent?.component?.className != "com.dailyflow.app.MainActivity") {
            notes += "Unexpected open destination $intent"
        }
        val directory = File(System.getProperty("user.dir"),
            "build/round5-independent/${android.os.Build.VERSION.SDK_INT}/${method.methodName}/$scenario").apply { mkdirs() }
        val evidence = JSONObject().put("date",iso).put("today",(reference ?: LocalDate.now()).toString())
            .put("usesProductionDefaultReference",reference == null).put("expected",expected)
            .put("visible",date?.text?.toString()).put("dateNodes",JSONArray(dateNodes)).put("count",count)
            .put("dpi",dpi).put("fontScale",scale).put("target",hit?.toShortString()).put("action",accessibleAction?.toString())
            .put("route",intent?.dataString).put("measurements",frames).put("problems",JSONArray(notes))
        File(directory,"measurement.json").writeText(evidence.toString(),Charsets.UTF_8)
        val bitmap = Bitmap.createBitmap(widgetWidth,widgetHeight,Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bitmap)); File(directory,"host.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) }; bitmap.recycle()
        if (notes.isNotEmpty()) failures += "$scenario $notes"
    }

    @Test fun tightDateAndFullCountDoNotIntersectAcrossAdditionalDensities() = runBlocking {
        val today = LocalDate.of(2026, 12, 31)
        val dates = linkedMapOf("2026-01-07" to "1/7", "2026-11-07" to "11/7", "2026-12-07" to "12/7",
            "2026-12-31" to "12/31", "2027-01-01" to "2027-01-01", "2027-11-07" to "2027-11-07", "2027-12-31" to "2027-12-31")
        withHost { host ->
            for (dpi in listOf(213,320,480,560)) for ((iso,label) in dates) {
                val day = LocalDate.parse(iso)
                inspect(host,fixture(day,0,7),today,dpi,3f,label,"$iso-$dpi-low")
                inspect(host,fixture(day,199999,200000),today,dpi,3f,label,"$iso-$dpi-high")
            }
            val localDay = LocalDate.now()
            val lastYear = localDay.minusYears(1)
            inspect(host,fixture(localDay,199999,200000),null,420,3f,
                "${localDay.monthValue}/${localDay.dayOfMonth}","production-default-today")
            inspect(host,fixture(lastYear,199999,200000),null,420,3f,lastYear.toString(),"production-default-last-year")
        }
    }

    @Test fun calendarBoundarySnapshotsReadRealRoomAndReplacePreviousDateNode() = runBlocking {
        val reference = LocalDate.of(2026,12,31)
        val dates = listOf("2026-11-30","2026-12-01","2026-12-31","2027-01-01").map(LocalDate::parse)
        val expected = listOf("11/30","12/1","12/31","2027-01-01")
        val ids = dates.mapIndexed { index, day ->
            val id = app.repository.create("独立换日样本 $index","",day)
            for (n in 0..index) app.repository.create("未完成 $index/$n","",day)
            if (index % 2 == 0) app.repository.setCompleted(id,day,true)
            id
        }
        withHost { host ->
            for ((index,day) in dates.withIndex()) {
                val state = withTimeout(10_000) { app.widgetStates.observeDate(day).first { !it.loading } }
                assertEquals(day,state.date)
                assertEquals(index + 2,state.tasks.size)
                assertEquals(if (index % 2 == 0) 1 else 0,state.completedCount)
                assertTrue(state.tasks.all { it.date == day })
                assertTrue(state.tasks.any { it.taskId == ids[index] })
                assertFalse(state.tasks.any { it.taskId in ids.filterIndexed { n,_ -> n != index } })
                inspect(host,state,reference,420,3f,expected[index],day.toString())
            }
        }
    }
}
