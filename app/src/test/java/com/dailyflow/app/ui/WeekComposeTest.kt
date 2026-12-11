package com.dailyflow.app.ui

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import com.dailyflow.app.DailyFlowApplication
import com.dailyflow.app.MainActivity
import java.time.LocalDate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w360dp-h700dp")
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class WeekComposeTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private fun awaitUi(description: String, condition: () -> Boolean) {
        try {
            compose.waitUntil(15_000) {
                ShadowLooper.idleMainLooper()
                condition()
            }
        } catch (failure: ComposeTimeoutException) {
            throw AssertionError(description + "\n" + compose.onRoot().printToString(), failure)
        }
    }

    private fun openWeek(model: DailyViewModel) {
        awaitUi("Daily list after launch or return") {
            compose.onAllNodesWithTag("dailyList").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
        compose.onNodeWithTag("dailyList").performScrollToKey("date")
        compose.onNodeWithTag("openWeek").performScrollTo().assertHasClickAction().performClick()
        compose.onNodeWithTag("weekList").assertExists()
        try {
            awaitUi("Week data after opening") { model.weekState.value.days.size == 7 || model.weekState.value.readFailed }
        } catch (failure: AssertionError) {
            throw AssertionError("Visible=" + model.weekVisible.value + " state=" + model.weekState.value, failure)
        }
        assertFalse("Week read at " + model.weekState.value.monday + " failed", model.weekState.value.readFailed)
        assertEquals(7, model.weekState.value.days.size)
    }

    @Test fun lastDayOpensExistingDailyListAndWeekReturnsToSameRange() {
        val model = ViewModelProvider(compose.activity)[DailyViewModel::class.java]
        val app = compose.activity.application as DailyFlowApplication
        val monday = mondayOf(LocalDate.now())
        val sunday = monday.plusDays(6)
        runBlocking {
            app.repository.create("Week navigation target", "", sunday)
            val days = withTimeout(15_000) { app.repository.observeWeek(monday).first() }
            assertEquals(1, days.single { it.date == sunday }.total)
        }
        openWeek(model)
        compose.onNodeWithTag("weekRange").assertTextEquals(monday.toString() + " 至 " + sunday)
        compose.onNodeWithTag("weekList").performScrollToKey(sunday.toEpochDay())
        compose.onNodeWithTag("weekDay_" + sunday).assertIsDisplayed().performClick()
        awaitUi("Day switched to selected Sunday") { model.state.value.date == sunday && !model.state.value.loading }
        compose.onNodeWithTag("dailyList").assertIsDisplayed()
        compose.onNodeWithText("Week navigation target").assertExists()
        openWeek(model)
        assertEquals(monday, model.weekState.value.monday)
        assertEquals(sunday, model.weekState.value.selected)
        compose.activityRule.scenario.recreate()
        awaitUi("Week restored after Activity recreation") { model.weekState.value.days.size == 7 }
        compose.onNodeWithTag("weekRange").assertTextEquals(monday.toString() + " 至 " + sunday)
        compose.onNodeWithTag("closeWeek").performClick()
        assertFalse(model.weekVisible.value)
        assertEquals(sunday, model.state.value.date)
    }
    @Test @Config(qualifiers = "w320dp-h620dp-night")
    fun darkNarrowLayoutAtDoubleFontSizeKeepsNavigationAndLastDayReachable() {
        val initial = ViewModelProvider(compose.activity)[DailyViewModel::class.java]
        awaitUi("Test database finished first initialization before recreating for font scale") {
            !initial.state.value.loading && !initial.state.value.readFailed
        }
        RuntimeEnvironment.setFontScale(2f)
        try {
            compose.activityRule.scenario.recreate()
            assertEquals(2f, compose.activity.resources.configuration.fontScale, 0.01f)
            val model = ViewModelProvider(compose.activity)[DailyViewModel::class.java]
            openWeek(model)
            compose.onNodeWithTag("previousWeek").assertIsDisplayed().performClick()
            compose.onNodeWithTag("currentWeek").performClick()
            val sunday = mondayOf(LocalDate.now()).plusDays(6)
            awaitUi("Current week navigated") { model.weekState.value.days.lastOrNull()?.date == sunday }
            compose.onNodeWithTag("weekList").performScrollToKey(sunday.toEpochDay())
            compose.onNodeWithTag("weekDay_" + sunday).assertIsDisplayed().performClick()
            awaitUi("Large-font Sunday click opened day list") { model.state.value.date == sunday }
        } finally {
            RuntimeEnvironment.setFontScale(1f)
        }
    }
}
