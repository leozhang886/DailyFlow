package com.dailyflow.app.ui

import android.os.Looper
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.dailyflow.app.DailyFlowApplication
import com.dailyflow.app.MainActivity
import com.dailyflow.app.domain.Frequency
import com.dailyflow.app.domain.RecurrenceRule
import com.dailyflow.app.domain.TaskDraft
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
class Independent2BProductionEntryTest {
    private val compose = createAndroidComposeRule<MainActivity>()
    private val cleanup = ActivityDatabaseCleanup()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(cleanup).around(compose)

    @Test fun realApplicationRepositoryAndScreenKeepTheGate() {
        cleanup.track(compose.activity)
        val app = compose.activity.application as DailyFlowApplication
        assertFalse(app.repository.calendarRuleEditingEnabled)
        val before = runBlocking { app.database.taskDao().taskCount() }
        compose.onNodeWithTag("newTask").performClick()
        compose.onNodeWithTag("taskTitle").performTextInput("独立审计旧规则")
        for (frequency in Frequency.entries.filter { it.usesCalendar }) {
            compose.onNodeWithTag("repeat_" + frequency.name).performScrollTo().assertIsNotEnabled()
            runBlocking {
                try {
                    app.repository.createTask(TaskDraft("拒绝落库", "", LocalDate.now(), rule = RecurrenceRule(frequency)))
                    fail("Application repository accepted gated recurrence")
                } catch (_: IllegalArgumentException) { }
            }
        }
        assertEquals(before, runBlocking { app.database.taskDao().taskCount() })
        compose.onNodeWithTag("repeat_DAILY").performScrollTo().assertIsEnabled().performClick()
        compose.onNodeWithTag("saveTask").assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        compose.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodesWithText("独立审计旧规则").fetchSemanticsNodes().isNotEmpty() &&
                compose.onAllNodesWithTag("taskTitle").fetchSemanticsNodes().isEmpty()
        }
        assertEquals(before + 1, runBlocking { app.database.taskDao().taskCount() })
        val series = runBlocking { app.database.taskDao().allSeries().single { it.title == "独立审计旧规则" } }
        val rule = runBlocking { app.database.taskDao().rule(series.id)!! }
        assertEquals(Frequency.DAILY, rule.frequency)
        assertNull(rule.calendarRegion)
    }
}
