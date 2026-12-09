package com.dailyflow.app.widget

import android.app.Activity
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class WidgetDateCompatibilityTest : Fix3DateAudit() {
    override val evidenceGroup = "fix4-date-compatibility"
    private val today = LocalDate.of(2026, 11, 8)

    private suspend fun withHost(block: suspend (Activity) -> Unit) {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try { block(controller.get()) }
        finally { controller.pause().stop().destroy() }
    }

    @Test fun requiredDatesRemainUniqueAtHighAndLowCounts() = runBlocking {
        val dates = linkedMapOf(
            "2026-11-07" to "11/7", "2026-12-07" to "12/7", "2026-01-07" to "1/7",
            "2026-02-07" to "2/7", "2026-11-08" to "11/8", "2026-12-31" to "12/31",
            "2027-01-01" to "2027-01-01", "2027-11-07" to "2027-11-07",
            "2027-12-31" to "2027-12-31", "2024-02-29" to "2024-02-29",
            "0001-01-01" to "0001-01-01", "9999-12-31" to "9999-12-31",
        )
        withHost { host ->
            for (dpi in listOf(160, 420)) for ((done, total) in listOf(0 to 7, 199999 to 200000)) {
                val visual = mutableSetOf<String>()
                for ((iso, expected) in dates) {
                    val date = LocalDate.parse(iso)
                    val state = fixture(date, done, total)
                    assertEquals(date, state.tasks.first().date)
                    val frame = renderDate(state, 180, 200, dpi, 3f, "$iso-$dpi-$total", host, today)
                    assertEquals(expected, frame.label)
                    assertEquals(iso, frame.description)
                    check(visual.add(frame.label)) { "Duplicate label ${frame.label} for $iso" }
                }
            }
        }
    }

    @Test fun bothWidgetSizesKeepTheFullYearWhenItDiffersFromTheDisplayYear() = runBlocking {
        val sameDayNextYear = LocalDate.of(2027, 11, 7)
        val sameDayThisYear = sameDayNextYear.minusYears(1)
        withHost { host ->
            for ((width, height) in listOf(180 to 200, 240 to 280)) for (dpi in listOf(160, 420)) {
                for (scale in listOf(1f, 1.5f, 1.8f, 2.25f, 2.49f, 3f)) {
                    val suffix = "$width-$dpi-$scale"
                    val first = renderDate(fixture(sameDayThisYear, 199999, 200000), width, height, dpi, scale,
                        "same-$suffix", host, today)
                    val other = renderDate(fixture(sameDayNextYear, 199999, 200000), width, height, dpi, scale,
                        "other-$suffix", host, today)
                    assertEquals(sameDayNextYear.toString(), other.label)
                    assertNotEquals(first.label, other.label)
                }
            }
        }
    }
}
