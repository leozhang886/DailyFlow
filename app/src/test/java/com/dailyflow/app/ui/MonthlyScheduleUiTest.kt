package com.dailyflow.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.activity.compose.setContent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import com.dailyflow.app.MainActivity
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.data.RoomTaskRepository
import com.dailyflow.app.domain.*
import java.time.Clock
import java.time.ZoneOffset
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.rules.RuleChain
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.SQLiteMode
import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w411dp-h891dp")
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class MonthlyScheduleUiTest {
    private val compose = createAndroidComposeRule<MainActivity>()
    private val cleanup = ActivityDatabaseCleanup()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(cleanup).around(compose)
    private lateinit var db: DailyFlowDatabase
    private lateinit var daily: DailyViewModel
    private lateinit var planning: PlanningViewModel

    @After fun close() {
        if (::daily.isInitialized) daily.viewModelScope.cancel()
        if (::planning.isInitialized) planning.viewModelScope.cancel()
        if (::db.isInitialized) db.close()
    }

    @Test fun dropdownShowsSkipPolicyAndCanSelectTheLastDay() {
        cleanup.track(compose.activity)
        db = Room.inMemoryDatabaseBuilder(compose.activity, DailyFlowDatabase::class.java).build()
        val date = LocalDate.of(2027, 2, 10)
        val clock = Clock.fixed(date.atStartOfDay().toInstant(ZoneOffset.UTC), ZoneOffset.UTC)
        val repository = RoomTaskRepository(db, clock)
        compose.runOnUiThread {
            daily = DailyViewModel(repository, clock)
            planning = PlanningViewModel(repository, clock)
            compose.activity.setContent { MaterialTheme { DailyFlowContent(daily, planning) } }
        }
        compose.onNodeWithTag("newTask").performClick()
        compose.onNodeWithTag("taskTitle").performTextInput("Synthetic monthly UI")
        compose.onNodeWithTag("repeat_MONTHLY").performScrollTo().performClick()
        compose.onNodeWithTag("monthlyDay").performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithTag("monthlyDay_31").performScrollTo().performClick()
        compose.onNodeWithText("每月 31 日").assertIsDisplayed()
        compose.onNodeWithText("当月没有指定日期时，跳过该月。").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("saveTask").assertIsDisplayed().performClick()
        compose.waitUntil(15000) { compose.onAllNodesWithTag("newTask").fetchSemanticsNodes().isNotEmpty() }
        val stored = runBlocking { repository.observeSeries().first().single() }
        assertEquals(31, stored.rule.monthDay)
        assertTrue(runBlocking { repository.observeDay(LocalDate.of(2027, 2, 28)).first().isEmpty() })
        assertEquals(stored.taskId, runBlocking { repository.observeDay(LocalDate.of(2027, 3, 31)).first().single().taskId })

    }

    @Test fun editorAndAppointmentDraftRoundTripsRetainTheMonthlyDay() {
        val date = LocalDate.of(2027, 3, 15)
        val monthly = RecurrenceRule(Frequency.MONTHLY, monthDay = 31)
        val editor = EditorState(TaskDraft("Synthetic", date = date, rule = monthly,
            reminder = ReminderSetting(true, 480, -2)))
        assertEquals(editor, DraftStateCodec.decodeEditor(DraftStateCodec.encodeEditor(editor)))
        val change = RuleChange(date, monthly)
        val series = SeriesSummary("id", "Synthetic", date.minusMonths(1), monthly, 7, listOf(change))
        val settings = RuleSettings(date.plusDays(2), Frequency.MONTHLY, "1", emptySet(), null, 30)
        val form = RuleForm(series, settings, appointment = change)
        assertEquals(form, DraftStateCodec.decodeRule(DraftStateCodec.encodeRule(form)))
    }
}
