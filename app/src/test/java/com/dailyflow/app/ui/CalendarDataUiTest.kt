package com.dailyflow.app.ui

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.dailyflow.app.DailyFlowApplication
import com.dailyflow.app.MainActivity
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*
import kotlinx.coroutines.runBlocking

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28],qualifiers="w411dp-h891dp")
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class CalendarDataUiTest {
    @get:Rule val compose=createAndroidComposeRule<MainActivity>()
    @After fun close(){val app=compose.activity.application as DailyFlowApplication;compose.activityRule.scenario.close();if(app.databaseWasInitialized)app.database.close()}
    private fun open(){compose.onNodeWithTag("openDataSettings").performClick();compose.onNodeWithTag("openDataManagement").performClick();compose.onNodeWithTag("openCalendarData").performClick()}
    @Test fun actualDataManagementOpensCalendarFileEntryWithoutWritingData(){
        open();compose.onNodeWithTag("calendarPick").assertIsDisplayed();compose.onNodeWithText("年度日历数据").assertExists()
        compose.waitUntil(timeoutMillis=5000){compose.onAllNodesWithText("尚未安装年度数据，日期类型为未知。").fetchSemanticsNodes().isNotEmpty()}
        compose.onNodeWithText("尚未安装年度数据，日期类型为未知。").performScrollTo().assertExists()
        val app=compose.activity.application as DailyFlowApplication
        assertEquals(0,runBlocking{app.database.taskDao().taskCount()});assertNull(runBlocking{app.database.calendarDao().year(2040)})
        compose.onNodeWithTag("calendarImport").assertDoesNotExist()
    }
    @Test fun returnFromCalendarGoesToSameDataManagementPage(){
        open();compose.onNodeWithText("返回数据管理").performClick();compose.onNodeWithTag("openCalendarData").assertIsDisplayed();compose.onNodeWithTag("openBackupRestore").assertIsDisplayed()
    }
    @Test fun realTaskDetailsIdentifyLegacyStateTimeWithoutInventingAnOriginalCompletion(){
        val app=compose.activity.application as DailyFlowApplication
        val day=java.time.LocalDate.now();val title="SYNTHETIC legacy time"
        val id=runBlocking{val value=app.repository.create(title,"SYNTHETIC note",day);app.database.taskDao().saveDayState(com.dailyflow.app.data.TaskDayStateEntity(value,day,true,12345));value}
        compose.waitUntil(5000){compose.onAllNodesWithTag("task_"+id).fetchSemanticsNodes().isNotEmpty()}
        compose.onNodeWithTag("dailyList").performScrollToNode(hasTestTag("task_"+id));compose.onNodeWithText(title).performClick()
        val expected=java.time.Instant.ofEpochMilli(12345).atZone(java.time.ZoneId.systemDefault()).toLocalDateTime().toString()
        compose.onNodeWithText("旧版状态记录时间："+expected).assertIsDisplayed()
        compose.onNodeWithText("旧记录：完成时的原始内容无法还原，当前显示已保留的可读内容。时间来自旧状态记录，无法确认是否为最初完成时刻。").assertIsDisplayed()
        assertEquals(12345L,runBlocking{app.database.taskDao().dayState(id,day)!!.updatedAt});assertNull(runBlocking{app.database.calendarDao().completed(id,day)})
    }
}
