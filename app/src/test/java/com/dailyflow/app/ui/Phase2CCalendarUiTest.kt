package com.dailyflow.app.ui

import android.os.Looper
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.dailyflow.app.DailyFlowApplication
import com.dailyflow.app.MainActivity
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
import org.robolectric.shadows.ShadowStatFs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w411dp-h891dp")
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class Phase2CCalendarUiTest {
    private val compose = createAndroidComposeRule<MainActivity>()
    private val cleanup = ActivityDatabaseCleanup()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(cleanup).around(compose)

    private fun click(tag: String) {
        compose.onNodeWithTag(tag).performScrollTo().assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun awaitText(text: String, substring: Boolean = false) {
        compose.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test fun calendarScreenSeparatesPreviewFromActivationAndWritesPersonalClear() {
        cleanup.track(compose.activity)
        val app = compose.activity.application as DailyFlowApplication
        // Robolectric does not report available space unless the test supplies storage statistics.
        ShadowStatFs.registerStats(app.filesDir, 65_536, 49_152, 32_768)
        assertTrue(com.dailyflow.app.backup.BackupDiskSpace.available(app) >=
            com.dailyflow.app.backup.BackupDiskSpace.RESERVE)
        val date = LocalDate.now()
        compose.onNodeWithTag("openDataSettings").performClick()
        compose.onNodeWithTag("openDataManagement").performClick()
        compose.onNodeWithTag("openCalendarData").performClick()
        click("personalCalendarAS_WORKDAY")
        awaitText("个人日期安排已保存。")
        assertEquals("AS_WORKDAY", runBlocking { app.database.calendarUserDao().day(date)?.mode })
        awaitText(date.toString() + " · 个人工作日")
        click("personalCalendarCLEAR")
        awaitText(date.toString() + " · 遵循官方分类")
        assertEquals("CLEAR", runBlocking { app.database.calendarUserDao().day(date)?.mode })
        click("builtInCalendar2026")
        awaitText("内置来源与文件已通过校验，当前为预览。")
        assertNull(runBlocking { app.database.calendarDao().year(2026) })
        click("calendarImport")
        awaitText("年度数据已提交，提醒与桌面同步待系统处理。")
        awaitText("2026年 · 2026-guoban-2025-7-r1")
        assertNotNull(runBlocking { app.database.calendarDao().year(2026) })
        assertFalse(app.repository.calendarRuleEditingEnabled)
    }
}
