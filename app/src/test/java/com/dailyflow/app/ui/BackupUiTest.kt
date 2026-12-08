package com.dailyflow.app.ui

import android.net.Uri
import androidx.activity.compose.setContent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.dailyflow.app.*
import com.dailyflow.app.backup.*
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28],qualifiers="w411dp-h891dp")
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class BackupUiTest {
    @get:Rule val compose=createAndroidComposeRule<MainActivity>()
    private val app get()=compose.activity.application as DailyFlowApplication
    private fun panel(state:BackupScreenState,dark:Boolean=false){val model=BackupViewModel(app.backups);compose.runOnUiThread{compose.activity.setContent{FlowTheme(dark){BackupPanel(state,model,{})}}}}
    private fun preview()=ImportPreview("test",BackupManifest("0.7.0-backup-restore",8,"2030-01-01T00:00:00Z",BackupSchema.tables.associate{it.name to if(it.name=="tasks")1L else 0L},"0".repeat(64)),1024,"1".repeat(64))
    @Test fun actualSettingsNavigationReachesBackupAndPrivacyNotice(){
        compose.onNodeWithTag("openDataSettings").performClick();compose.onNodeWithTag("openDataManagement").performClick();compose.onNodeWithTag("openBackupRestore").performClick()
        compose.onNodeWithTag("backupExport").assertIsDisplayed();compose.onNodeWithTag("backupPick").assertIsDisplayed();compose.onNodeWithText("备份文件包含任务、备注和历史，未加密。请选择可信的保存位置，不要随意分享；应用不会自动上传。").assertExists()
    }
    @Test fun previewIsRequiredBeforeEitherImportAction(){panel(BackupScreenState());compose.onNodeWithTag("backupMerge").assertDoesNotExist();compose.onNodeWithTag("backupRestore").assertDoesNotExist()}
    @Test fun fullRestoreHasTwoSeparateConfirmationsAndCancelDoesNotWrite(){
        panel(BackupScreenState(preview=preview(),currentCounts=mapOf("tasks" to 7L)))
        compose.onNodeWithTag("backupRestore").performScrollTo().performClick();compose.onNodeWithTag("backupRestoreNext").assertExists();compose.onNodeWithTag("backupRestoreConfirm").assertDoesNotExist()
        compose.onNodeWithTag("backupRestoreNext").performClick();compose.onNodeWithTag("backupRestoreConfirm").assertExists();compose.onNodeWithText("取消").performClick();compose.onNodeWithTag("backupRestoreConfirm").assertDoesNotExist()
        assertEquals(0,runBlocking{app.database.taskDao().taskCount()});assertTrue(app.backups.recentSnapshots().isEmpty())
    }
    @Test fun busyStateDisablesRepeatedClicksAndShowsActualStage(){
        panel(BackupScreenState(busy=true,phase="正在验证记录与关联",records=100,preview=preview(),cancellable=false))
        compose.onNodeWithTag("backupExport").assertIsNotEnabled();compose.onNodeWithTag("backupPick").assertIsNotEnabled();compose.onNodeWithTag("backupMerge").assertIsNotEnabled();compose.onNodeWithTag("backupRestore").assertIsNotEnabled();compose.onNodeWithTag("backupProgress").assertTextEquals("正在验证记录与关联");compose.onNodeWithText("取消操作").assertDoesNotExist()
    }
    @Test fun darkThemeShowsValidatedReceiptAndNoInventedSuccess(){
        panel(BackupScreenState(receipt=BackupReceipt(1234,"2030-01-01T00:00:00Z",23,"a".repeat(64))),true)
        compose.onNodeWithTag("backupReceipt").performScrollTo().assertTextContains("1234",substring=true).assertTextContains("23",substring=true)
        panel(BackupScreenState(error="文件校验失败"),true);compose.onNodeWithTag("backupReceipt").assertDoesNotExist();compose.onNodeWithText("文件校验失败").assertExists()
    }
    @Test fun unreadableDatabaseOnlyOffersSealedRescue(){
        panel(BackupScreenState(preview=preview(),unreadable=true))
        compose.onNodeWithTag("backupMerge").assertIsNotEnabled();compose.onNodeWithTag("backupRestore").performScrollTo().performClick();compose.onNodeWithTag("backupRestoreNext").performClick()
        compose.onNodeWithText("保存救援计划").assertExists();compose.onNodeWithText("确认完整恢复").assertDoesNotExist()
    }
}
