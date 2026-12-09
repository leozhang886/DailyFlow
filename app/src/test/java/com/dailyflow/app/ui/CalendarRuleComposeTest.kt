package com.dailyflow.app.ui

import android.os.Looper
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.espresso.IdlingPolicies
import com.dailyflow.app.MainActivity
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.data.RoomTaskRepository
import com.dailyflow.app.domain.Frequency
import com.dailyflow.app.domain.RecurrenceRule
import com.dailyflow.app.domain.TaskDraft
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.junit.rules.RuleChain
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w411dp-h891dp")
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class CalendarRuleComposeTest {
    private val compose = createAndroidComposeRule<MainActivity>()
    private val cleanup = ActivityDatabaseCleanup()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(cleanup).around(compose)
    private lateinit var database: DailyFlowDatabase
    private lateinit var repository: RoomTaskRepository
    private lateinit var daily: DailyViewModel
    private lateinit var planning: PlanningViewModel
    private val date = LocalDate.of(2040, 2, 29)
    private val clock = Clock.fixed(date.atStartOfDay().toInstant(ZoneOffset.UTC), ZoneOffset.UTC)

    private fun openFixture(allowCalendarWrites: Boolean) {
        IdlingPolicies.setMasterPolicyTimeout(5, TimeUnit.SECONDS)
        IdlingPolicies.setIdlingResourceTimeout(5, TimeUnit.SECONDS)
        cleanup.track(compose.activity)
        database = Room.inMemoryDatabaseBuilder(compose.activity, DailyFlowDatabase::class.java).build()
        repository = if (allowCalendarWrites) RoomTaskRepository(database, clock, allowCalendarRuleWrites = true)
            else RoomTaskRepository(database, clock)
        compose.runOnUiThread {
            daily = DailyViewModel(repository, clock)
            planning = PlanningViewModel(repository, clock)
            compose.activity.setContent { MaterialTheme { DailyFlowContent(daily, planning) } }
        }
    }

    @After fun close() {
        if (::daily.isInitialized) daily.viewModelScope.cancel()
        if (::planning.isInitialized) planning.viewModelScope.cancel()
        if (::database.isInitialized) database.close()
    }

    @Test fun createCalendarRuleAndEditFutureRuleInIsolatedUi() {
        openFixture(true)
        compose.onNodeWithTag("newTask").performClick()
        compose.onNodeWithTag("taskTitle").performTextInput("日历规则夹具")
        compose.onNodeWithTag("repeat_WORKDAY").performScrollTo().assertIsEnabled().performClick()
        compose.onNodeWithText("按年度日历执行，包含周末补班。").assertExists()
        compose.onNodeWithTag("saveTask").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("calendarPendingHeader").fetchSemanticsNodes().isNotEmpty() }
        val id = runBlocking { repository.observeSeries().first().single().taskId }
        assertEquals(Frequency.WORKDAY, runBlocking { database.taskDao().rule(id)!!.frequency })
        compose.onNodeWithTag("openPlanning").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("rule_$id").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("rule_$id").performClick()
        compose.onNodeWithTag("repeat_HOLIDAY_PERIOD").performScrollTo().performClick()
        compose.onNodeWithText("按官方连续假期执行，包含区间内的双休日。").assertExists()
        compose.onNodeWithTag("previewRule").performClick()
        compose.runOnIdle { assertTrue(planning.state.value.confirmRule) }
        compose.onNodeWithTag("saveRule").assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick) {
            assertTrue(it())
        }
        try {
            compose.waitUntil(10_000) {
                shadowOf(Looper.getMainLooper()).idle()
                val state = planning.state.value
                !state.busy && (state.page == PlanningPage.MANAGE || state.error != null)
            }
        } catch (timeout: ComposeTimeoutException) {
            val state = planning.state.value
            for ((thread, trace) in Thread.getAllStackTraces()) {
                if (trace.any { it.className.startsWith("androidx.room") || it.className.startsWith("android.database.sqlite") }) {
                    System.err.println(thread.name + "\n" + trace.joinToString("\n"))
                }
            }
            throw AssertionError("page=" + state.page + ", busy=" + state.busy + ", confirmation=" + state.confirmRule, timeout)
        }
        assertEquals(planning.state.value.error, PlanningPage.MANAGE, planning.state.value.page)
        assertEquals(Frequency.HOLIDAY_PERIOD, runBlocking { database.taskDao().version(id, date)!!.frequency })
    }

    @Test fun ordinaryUiRetainsLegacyChoicesAndKeepsCalendarWriteGate() {
        openFixture(false)
        compose.onNodeWithTag("newTask").performClick()
        compose.onNodeWithTag("repeat_DAILY").performScrollTo().assertIsEnabled()
        compose.onNodeWithTag("repeat_WEEKLY").assertIsEnabled()
        for (frequency in Frequency.entries.filter { it.usesCalendar }) {
            compose.onNodeWithTag("repeat_${frequency.name}").performScrollTo().assertIsNotEnabled()
        }
    }

    @Test fun existingDraftCodecPreservesLegacyAndCalendarFormatsWithoutWriting() {
        for (frequency in listOf(Frequency.DAILY, Frequency.REST_DAY, Frequency.HOLIDAY_PERIOD)) {
            val draft = TaskDraft("草稿", date = date, rule = RecurrenceRule(frequency, untilDate = date.plusDays(1)))
            val editor = EditorState(draft)
            assertEquals(editor, DraftStateCodec.decodeEditor(DraftStateCodec.encodeEditor(editor)))
        }
    }
}
