package com.dailyflow.app.ui

import android.content.Context
import android.os.Build
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.MainActivity
import com.dailyflow.app.data.WeekBrowsePreference
import java.io.File
import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadows.ShadowLooper

/** Three distinct host JVM runs exchange only the bytes committed by Android SharedPreferences. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35], qualifiers = "w391dp-h779dp")
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class WeekBrowseProcessFixTest {
    @get:Rule val compose = createEmptyComposeRule()

    private fun waitFor(condition: () -> Boolean) {
        compose.waitUntil(15_000) {
            ShadowLooper.idleMainLooper()
            condition()
        }
    }

    private fun getModel(scenario: ActivityScenario<MainActivity>): DailyViewModel {
        lateinit var model: DailyViewModel
        scenario.onActivity { model = ViewModelProvider(it)[DailyViewModel::class.java] }
        waitFor { !model.state.value.loading && !model.state.value.readFailed }
        return model
    }

    private fun assertWeek(model: DailyViewModel, monday: LocalDate) {
        waitFor { model.weekState.value.monday == monday && model.weekState.value.days.size == 7 }
        assertTrue(model.weekVisible.value)
        assertFalse(model.weekSaveFailed.value)
    }

    private fun openWeek() {
        compose.onNodeWithTag("dailyList").performScrollToKey("date")
        compose.onNodeWithTag("openWeek").performScrollTo().performClick()
        compose.onNodeWithTag("weekList").assertExists()
    }

    @Test fun durableWeekAcrossThreeSeparateJvmLaunches() {
        val phase = System.getenv("WEEK_FIX_PHASE")
        val storage = System.getenv("WEEK_FIX_FIXTURES")
        assumeNotNull(phase, storage)
        require(phase in listOf("seed", "restore", "verify-current"))
        val generation = File(storage!!, Build.VERSION.SDK_INT.toString())
        val evidence = File(generation, phase!!)
        assertTrue(evidence.mkdirs())
        val context = ApplicationProvider.getApplicationContext<Context>()
        val preferenceFile = File(context.applicationInfo.dataDir,
            "shared_prefs/" + WeekBrowsePreference.FILE_NAME + ".xml")
        val predecessor = when (phase) {
            "restore" -> File(generation, "seed")
            "verify-current" -> File(generation, "restore")
            else -> null
        }
        val processHandle = Class.forName("java.lang.ProcessHandle")
        val current = processHandle.getMethod("current").invoke(null)
        val worker = processHandle.getMethod("pid").invoke(current).toString()
        val saved = predecessor?.let {
            assertNotEquals("Host runtime must be a different process", File(it, "worker.txt").readText(), worker)
            assertFalse(preferenceFile.exists())
            File(it, "week.xml").copyTo(preferenceFile)
            LocalDate.parse(File(it, "anchor.txt").readText())
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val model = getModel(scenario)
            val current = mondayOf(LocalDate.now())
            if (phase == "seed") {
                scenario.onActivity { model.selectDate(current.minusWeeks(12)) }
                waitFor { model.state.value.date == current.minusWeeks(12) }
                openWeek()
                assertWeek(model, current)
                compose.onNodeWithTag("previousWeek").performClick()
                assertWeek(model, current.minusWeeks(1))
                assertEquals(current.minusWeeks(1), WeekBrowsePreference(context).read())
                compose.onNodeWithTag("nextWeek").performClick()
                assertWeek(model, current)
                compose.onNodeWithTag("nextWeek").performClick()
                assertWeek(model, current.plusWeeks(1))
                scenario.recreate()
                assertWeek(model, current.plusWeeks(1))
                compose.onNodeWithTag("closeWeek").performClick()
                waitFor { !model.weekVisible.value }
                openWeek()
                assertWeek(model, current.plusWeeks(1))
            } else {
                openWeek()
                assertWeek(model, requireNotNull(saved))
                if (phase == "restore") {
                    compose.onNodeWithTag("currentWeek").performClick()
                    assertWeek(model, current)
                } else assertWeek(model, current)
            }
            val anchor = requireNotNull(model.weekState.value.monday)
            assertEquals(anchor, WeekBrowsePreference(context).read())
            assertTrue("A committed preference file must exist", preferenceFile.isFile)
            preferenceFile.copyTo(File(evidence, "week.xml"))
            File(evidence, "anchor.txt").writeText(anchor.toString())
            File(evidence, "worker.txt").writeText(worker)
            println("WEEK_FIX_PROCESS sdk=" + Build.VERSION.SDK_INT + " phase=" + phase +
                " input=" + saved + " anchor=" + anchor + " worker=" + worker)
        }
    }
}
