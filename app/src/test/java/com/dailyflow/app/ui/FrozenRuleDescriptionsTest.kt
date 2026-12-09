package com.dailyflow.app.ui

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.dailyflow.app.DailyFlowApplication
import com.dailyflow.app.MainActivity
import com.dailyflow.app.domain.Frequency
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w411dp-h891dp")
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class FrozenRuleDescriptionsTest {
    private val compose = createAndroidComposeRule<MainActivity>()
    private val cleanup = ActivityDatabaseCleanup()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(cleanup).around(compose)

    @Test fun UI01_UI02_UI03_walkActualRuleEditorAndReadEveryDescription() {
        cleanup.track(compose.activity)
        val app = compose.activity.application as DailyFlowApplication
        compose.onNodeWithTag("newTask").performClick()
        for ((frequency,label) in listOf(
            Frequency.WORKDAY to "按年度日历执行，包含周末补班。",
            Frequency.REST_DAY to "双休日及官方安排的其他休息日执行。",
            Frequency.HOLIDAY_PERIOD to "按官方连续假期执行，包含区间内的双休日。",
        )) {
            compose.onNodeWithTag("repeat_" + frequency.name).performScrollTo().assertIsEnabled().performClick()
            compose.onNodeWithText(label).performScrollTo().assertIsDisplayed()
        }
        assertEquals(0,runBlocking { app.database.taskDao().ruleCount() })
    }
}

