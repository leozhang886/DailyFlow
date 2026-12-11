package com.dailyflow.app.widget

import android.content.res.Configuration
import android.app.Activity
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
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.DailyFlowApplication
import com.dailyflow.app.backup.BackupFormat
import com.dailyflow.app.domain.TaskOccurrence
import java.io.File
import java.time.LocalDate
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestName
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalGlanceRemoteViewsApi::class)
class WidgetFix2BoundaryTest {
    private val app get() = ApplicationProvider.getApplicationContext<DailyFlowApplication>()
    private val day = LocalDate.of(2026, 11, 7)
    @get:Rule val testName = TestName()

    @Before fun startMain() = Dispatchers.setMain(UnconfinedTestDispatcher())
    @After fun stopMain() = Dispatchers.resetMain()

    @Test fun titlesKeepCompleteLinesAndOpenTheUnabridgedTask() = runBlocking {
        val titles = listOf(
            "跨团队协作记录".repeat(15),
            "Schedule a detailed technical review with the platform team ".repeat(8),
            "第一行 Task 42 🙂\n第二行 English 中文 🚀\nThird line remains in the task details",
            "0123456789".repeat(25),
            "UnbrokenIdentifier".repeat(25),
        )
        for ((w, h, scale) in listOf(Triple(240, 280, 1f), Triple(240, 280, 1.5f),
            Triple(240, 280, 1.8f), Triple(240, 280, 2f), Triple(240, 200, 1f))) {
            for ((index, title) in titles.withIndex()) {
                val task = occurrence("title-$index", title)
                val rendered = render(w, h, scale, "title-$index", WidgetSnapshot(day, listOf(task)), setOf(title))
                val target = action(rendered.texts.single { it.text.toString() == title })
                val intent = click(target)
                assertEquals(task.taskId to day, WidgetNavigation.destination(intent))
            }
        }
    }

    @Test fun countsRemainExactFromEmptyToTheBackupRowLimit() = runBlocking {
        val largest = BackupFormat.MAX_ROWS.toInt()
        val cases = listOf(0 to 0, 0 to 1, 9 to 10, 99 to 100, 999 to 1000,
            4999 to 5000, 9999 to 10000, largest - 1 to largest)
        for ((done, total) in cases) {
            val finished = occurrence("done", "已核对任务", completed = true)
            val pending = occurrence("pending", "待核对任务")
            val tasks = object : AbstractList<TaskOccurrence>() {
                override val size = total
                override fun get(index: Int): TaskOccurrence {
                    require(index in indices)
                    return if (index < done) finished else pending
                }
            }
            val scales = when (total) {
                0 -> listOf(1f)
                largest -> listOf(1f, 1.5f, 1.8f, 2f, 3f)
                else -> listOf(1f, 1.5f, 1.8f, 2f)
            }
            for (scale in scales) {
                val rendered = render(180, 200, scale, "count-$done-$total", WidgetSnapshot(day, tasks))
                val expected = "$done/$total"
                assertTrue("Missing complete $expected at $scale", rendered.texts.any { view ->
                    Regex("[0-9]+\\s*/\\s*[0-9]+").find(view.text)?.value?.filterNot(Char::isWhitespace) == expected
                })
            }
        }
    }

    @Test fun safetyFootersExposeTheirActionAtNormalAndPressureScales() = runBlocking {
        val host = Robolectric.buildActivity(Activity::class.java).setup()
        val manager = app.getSystemService(AccessibilityManager::class.java)
        shadowOf(manager).setEnabled(true)
        try {
            for (scale in listOf(1.5f, 1.8f, 2f, 2.25f, 2.49f)) {
                for (attention in WidgetAttention.entries) {
                    val rendered = render(180, 200, scale, attention.name, WidgetSnapshot(day, attention = attention), host = host.get())
                    val target = action(rendered.footer)
                    val node = target.createAccessibilityNodeInfo()
                    target.onInitializeAccessibilityNodeInfo(node)
                    assertTrue("Accessibility target ${target.javaClass.name} is not clickable", node.isClickable)
                    // Glance may put the click on a wrapper around the accessible text view.
                    assertTrue(nodes(target).contains(rendered.footer))
                    val labelNode = rendered.footer.createAccessibilityNodeInfo()
                    rendered.footer.onInitializeAccessibilityNodeInfo(labelNode)
                    val name = (node.contentDescription ?: node.text ?: labelNode.contentDescription ?: labelNode.text)?.toString()
                    assertTrue("Missing open action in clickable accessibility node: $name (${target.javaClass.name})",
                        name == "打开 App 处理" || name == "打开 App" || name == "打开全部")
                    assertEquals("dailyflow://widget/today", click(target).dataString)
                }
            }
        } finally {
            shadowOf(manager).setEnabled(false)
            host.pause().stop().destroy()
        }
    }

    @Test fun pressureStatesRetainLoadingEmptyAndCompletionLabels() = runBlocking {
        val cases = listOf(
            Triple("loading", WidgetSnapshot(day, loading = true), "加载"),
            Triple("empty", WidgetSnapshot(day), "暂无任务"),
            Triple("complete", WidgetSnapshot(day, listOf(occurrence("done", "全部已核对", true))), "全部完成"),
        )
        for ((w, h) in listOf(180 to 200, 240 to 280, 320 to 380)) {
            for (scale in listOf(2.25f, 2.49f)) for ((name, state, label) in cases) {
                val rendered = render(w, h, scale, name, state, setOf("已完成 · 全部已核对"))
                assertTrue(rendered.texts.any { it.text.contains(label) })
            }
        }
    }

    private fun occurrence(id: String, title: String, completed: Boolean = false) =
        TaskOccurrence(id, day, title, "", completed, false, false)

    private data class Rendered(val texts: List<TextView>, val footer: TextView)

    private suspend fun render(w: Int, h: Int, scale: Float, label: String, state: WidgetSnapshot,
        allowedTitleEllipses: Set<String> = emptySet(), host: Activity? = null): Rendered {
        RuntimeEnvironment.setQualifiers("w411dp-h891dp-420dpi")
        val cfg = Configuration(app.resources.configuration).apply { fontScale = scale }
        @Suppress("DEPRECATION") val metrics = DisplayMetrics().apply {
            setTo(app.resources.displayMetrics)
            scaledDensity = density * scale
        }
        @Suppress("DEPRECATION") app.resources.updateConfiguration(cfg, metrics)
        val width = (w * metrics.density).roundToInt()
        val height = (h * metrics.density).roundToInt()
        val remote = GlanceRemoteViews().compose(app, DpSize(w.dp, h.dp)) { DailyWidgetContent(state) }
        val root = remote.remoteViews.apply(app, null) as ViewGroup
        host?.setContentView(root, ViewGroup.LayoutParams(width, height))
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, width, height)
        val texts = nodes(root).filterIsInstance<TextView>().filter { it.visibility == View.VISIBLE && it.text.isNotEmpty() }
        val footer = texts.single { it.text.startsWith("打开") || it.text.startsWith("还有 ") }
        val target = action(footer)
        val footerBounds = bounds(root, target)
        val widgetBounds = Rect(0, 0, width, height)
        val issues = mutableListOf<String>()
        if (!widgetBounds.contains(footerBounds) || footerBounds.isEmpty) issues.add("Footer outside widget: $footerBounds")
        val textData = JSONArray()
        for (view in texts) {
            val value = view.text.toString()
            val rect = bounds(root, view)
            val layout = requireNotNull(view.layout)
            val bottom = layout.getLineBottom(layout.lineCount - 1)
            val room = view.height - view.compoundPaddingTop - view.compoundPaddingBottom
            val ellipses = (0 until layout.lineCount).sumOf { layout.getEllipsisCount(it) }
            if (!widgetBounds.contains(rect) || rect.isEmpty || bottom > room + 1) issues.add("Clipped $value: $bottom/$room at $rect")
            if (ellipses > 0 && value !in allowedTitleEllipses) issues.add("Unexpected ellipsis in $value")
            if (view !== footer && Rect.intersects(rect, footerBounds)) issues.add("Text overlaps footer: $value")
            textData.put(JSONObject().put("text", value).put("rect", rect.toShortString())
                .put("lineBottom", bottom).put("contentHeight", room).put("ellipsisCount", ellipses))
        }
        val out = File(System.getProperty("user.dir"), "build/fix2-boundary-layout/${testName.methodName}/$w-$h-$scale-$label").apply { mkdirs() }
        val node = target.createAccessibilityNodeInfo()
        if (host != null) target.onInitializeAccessibilityNodeInfo(node)
        val labelNode = footer.createAccessibilityNodeInfo()
        if (host != null) footer.onInitializeAccessibilityNodeInfo(labelNode)
        val row = JSONObject().put("widthDp", w).put("heightDp", h).put("fontScale", scale)
            .put("densityDpi", metrics.densityDpi).put("tasks", state.tasks.size).put("completed", state.completedCount)
            .put("footer", footer.text.toString()).put("footerTarget", footerBounds.toShortString())
            .put("footerDescription", node.contentDescription ?: labelNode.contentDescription)
            .put("footerAccessibleText", node.text ?: labelNode.text)
            .put("footerActionClass", target.javaClass.name)
            .put("footerAccessibleClickable", node.isClickable).put("texts", textData).put("issues", JSONArray(issues))
        File(out, "measurement.json").writeText(row.toString(), Charsets.UTF_8)
        if (issues.isNotEmpty() || scale >= 2.25f) {
            val image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            root.draw(Canvas(image))
            File(out, "host-remoteviews.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
            image.recycle()
        }
        assertTrue(issues.joinToString("\n"), issues.isEmpty())
        return Rendered(texts, footer)
    }

    private fun click(target: View): android.content.Intent {
        val shadow = shadowOf(app)
        while (shadow.nextStartedActivity != null) { /* Clear prior observations. */ }
        assertTrue(target.performClick())
        return requireNotNull(shadow.nextStartedActivity)
    }

    private fun action(view: View) = generateSequence(view) { it.parent as? View }.first { it.hasOnClickListeners() }
    private fun bounds(root: ViewGroup, child: View) = Rect(0, 0, child.width, child.height).also { root.offsetDescendantRectToMyCoords(child, it) }
    private fun nodes(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { nodes(view.getChildAt(it)) } else emptyList()
}
