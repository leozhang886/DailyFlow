package com.dailyflow.app.widget

import android.content.Context
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import kotlin.math.ceil
import kotlin.math.roundToInt

internal data class WidgetMeasuredText(
    val text: String,
    val lines: Int,
    val heightPx: Int,
    val complete: Boolean,
    val textWidthPx: Int,
)

/** Use Android's sp conversion and line metrics, including fallback glyphs in task titles. */
internal class WidgetTextLayout(context: Context) {
    private val metrics = context.resources.displayMetrics

    fun px(dp: Float): Int = (dp * metrics.density).roundToInt()

    // Reserve a whole dp so the RemoteViews dimension cannot round below the measured text.
    fun heightDp(px: Int): Float = ceil(px / metrics.density)

    fun measure(text: String, sp: Float, widthPx: Int, lines: Int, bold: Boolean = false): WidgetMeasuredText {
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, metrics)
            typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
        val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, widthPx.coerceAtLeast(1))
            .setTextDirection(TextDirectionHeuristics.LOCALE)
            .setIncludePad(true)
            .setMaxLines(lines)
            .setEllipsize(TextUtils.TruncateAt.END)
            .apply {
                if (Build.VERSION.SDK_INT >= 28) setUseLineSpacingFromFallbacks(true)
            }
            .build()
        val complete = layout.getLineEnd(layout.lineCount - 1) == text.length &&
            (0 until layout.lineCount).all { layout.getEllipsisCount(it) == 0 && layout.getLineMax(it) <= widthPx }
        val textWidth = ceil((0 until layout.lineCount).maxOf { layout.getLineMax(it) }).toInt()
        return WidgetMeasuredText(text, layout.lineCount, layout.height, complete, textWidth)
    }
}
