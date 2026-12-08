package com.dailyflow.app.ui

import android.os.Looper
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.dailyflow.app.DailyFlowApplication
import com.dailyflow.app.MainActivity
import com.dailyflow.app.domain.*
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w411dp-h891dp")
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class Phase2DPublicEntryTest {
    private val compose = createAndroidComposeRule<MainActivity>()
    private val cleanup = ActivityDatabaseCleanup()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(cleanup).around(compose)

    @Test fun allThreeNormalEntriesWriteAndPersistUsingProductionApplication() {
        cleanup.track(compose.activity)
        val app = compose.activity.application as DailyFlowApplication
        val advanced = listOf(Frequency.WORKDAY, Frequency.REST_DAY, Frequency.HOLIDAY_PERIOD)
        assertTrue(app.repository.calendarRuleEditingEnabled)
        for ((index, frequency) in advanced.withIndex()) {
            compose.onNodeWithTag("newTask").performClick()
            compose.onNodeWithTag("taskTitle").performTextInput("合成 2D " + frequency.name)
            compose.onNodeWithTag("repeat_" + frequency.name).performScrollTo().assertIsEnabled().performClick()
            compose.onNodeWithTag("saveTask").assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
            compose.waitUntil(10_000) {
                shadowOf(Looper.getMainLooper()).idle()
                compose.onAllNodesWithTag("taskTitle").fetchSemanticsNodes().isEmpty() &&
                    runBlocking { app.database.taskDao().ruleCount() == index + 1 }
            }
        }
        runBlocking {
            val series = app.database.taskDao().allSeries()
            assertEquals(advanced.toSet(), series.map { entry ->
                val rule = requireNotNull(app.database.taskDao().rule(entry.id))
                assertEquals("CN-MAINLAND", rule.calendarRegion)
                rule.frequency
            }.toSet())
            val edit = series.first()
            val date = LocalDate.now()
            val next = advanced.first { it != app.database.taskDao().rule(edit.id)?.frequency }
            app.repository.changeRecurrence(edit.id, date.plusDays(1), RecurrenceRule(next), edit.stateRevision) { date }
            assertEquals(next, app.database.taskDao().version(edit.id, date.plusDays(1))?.frequency)
            app.repository.delete(edit.id, date, EditScope.SERIES)
            assertNotNull(app.database.taskDao().task(edit.id)?.stoppedFrom)
        }
    }


}
