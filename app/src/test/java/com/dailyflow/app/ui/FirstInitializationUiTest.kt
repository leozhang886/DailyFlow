package com.dailyflow.app.ui

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.DailyFlowApplication
import com.dailyflow.app.MainActivity
import com.dailyflow.app.backup.BackupFormat
import com.dailyflow.app.backup.DatabaseFileLifecycle
import com.dailyflow.app.backup.FirstDatabaseInitialization
import com.dailyflow.app.backup.PreservingOpenHelper
import com.dailyflow.app.backup.StorageSpaceFailure
import com.dailyflow.app.data.DailyFlowDatabase
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w411dp-h891dp")
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class FirstInitializationUiTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun laterPreservesReceiptAndActualRetryAllowsCreatingTheFirstTask() {
        val app = ApplicationProvider.getApplicationContext<DailyFlowApplication>()
        val main = app.getDatabasePath("dailyflow.db")
        val receipt = File(app.filesDir, "database-safety/first-initialization.json")
        assertTrue(DatabaseFileLifecycle.groupAbsent(main))
        val low = Room.databaseBuilder(app, DailyFlowDatabase::class.java, "dailyflow.db")
            .openHelperFactory(PreservingOpenHelper(availableBytes = { 0L })).build()
        try {
            val error = runCatching { runBlocking { low.taskDao().taskCount() } }.exceptionOrNull()
            assertTrue(error is StorageSpaceFailure)
        } finally { low.close() }

        val before = BackupFormat.sha(receipt)
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.onNodeWithText(FirstDatabaseInitialization.TITLE).assertIsDisplayed()
            compose.onNodeWithText("稍后处理").performClick()
        }
        assertTrue(DatabaseFileLifecycle.groupAbsent(main))
        assertEquals(before, BackupFormat.sha(receipt))
        assertTrue(FirstDatabaseInitialization.retryPending(app))

        ActivityScenario.launch(MainActivity::class.java).use {
            compose.onNodeWithText("重新尝试").assertIsDisplayed().performClick()
            compose.waitUntil(15000) { compose.onAllNodesWithTag("emptyCreate").fetchSemanticsNodes().isNotEmpty() }
            assertEquals("COMPLETE", DatabaseFileLifecycle.read(receipt).getString("state"))
            compose.onNodeWithTag("emptyCreate").performClick()
            val title = "初始化重试后的首项任务"
            compose.onNodeWithTag("taskTitle").performTextInput(title)
            compose.onNodeWithTag("saveTask").performClick()
            compose.waitUntil(15000) { compose.onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(title).assertIsDisplayed()
            assertEquals(1, runBlocking { app.database.taskDao().taskCount() })
        }
        assertFalse(FirstDatabaseInitialization.retryPending(app))
    }
}