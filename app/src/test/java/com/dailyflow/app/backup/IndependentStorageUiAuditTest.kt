package com.dailyflow.app.backup

import android.os.Looper
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelStore
import com.dailyflow.app.DailyFlowApplication
import com.dailyflow.app.MainActivity
import com.dailyflow.app.ui.ActivityDatabaseCleanup
import com.dailyflow.app.ui.BackupPanel
import com.dailyflow.app.ui.BackupViewModel
import com.dailyflow.app.ui.FlowTheme
import java.io.File
import org.json.JSONObject
import org.junit.After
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
class IndependentStorageUiAuditTest {
    private val compose = createAndroidComposeRule<MainActivity>()
    private val cleanup = ActivityDatabaseCleanup()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(cleanup).around(compose)
    private val models = ViewModelStore()
    @After fun clear() { models.clear() }

    private fun await(condition: () -> Boolean) {
        compose.waitUntil(15000) { shadowOf(Looper.getMainLooper()).idle(); condition() }
    }

    @Test fun actualDialogReflectsLockAndRefreshesRealBytesWithIncompleteScanWarning() {
        val activity = compose.activity
        cleanup.track(activity)
        val app = activity.application as DailyFlowApplication
        val unknown = File(app.filesDir, "data-rescue/audit-unknown").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(43)) }
        val manager = BackupManager(app, { app.database }, { app.reminders.engine }, { app.reminders.restoreSync },
            availableBytes = { 512 })
        val model = BackupViewModel(manager).also { models.put("independent", it) }
        compose.runOnUiThread {
            activity.setContent {
                val state by model.state.collectAsState()
                FlowTheme { BackupPanel(state, model, {}) }
            }
        }
        await { model.state.value.syncOutcome != null }
        DatabaseFileLifecycle.acquire(app).use {
            compose.onNodeWithTag("storageOpen").performScrollTo().performClick()
            await { model.storage.value.report?.operationLocked == true && !model.storage.value.loading }
            compose.onNodeWithTag("storageBusy").assertExists()
            compose.onNodeWithTag("storageDiagnostic").assertIsNotEnabled()
            compose.onNodeWithTag("storage-ISOLATED").assertDoesNotExist()
        }
        compose.onNodeWithTag("storageRefresh").performScrollTo().performClick()
        await { model.storage.value.report?.operationLocked == false && !model.storage.value.loading }
        compose.onNodeWithTag("storage-ISOLATED").assertTextContains("1 组 · 43 字节", substring = true)
        compose.onNodeWithTag("storageLowSpace").assertExists()
        unknown.appendBytes(ByteArray(32))
        File(app.cacheDir, "backup-work").writeText("audit obstruction")
        compose.onNodeWithTag("storageRefresh").performScrollTo().performClick()
        await { model.storage.value.report?.complete == false && !model.storage.value.loading }
        compose.onNodeWithText("部分路径无法核对", substring = true).assertExists()
        compose.onNodeWithTag("storage-ISOLATED").assertTextContains("1 组 · 75 字节", substring = true)
        compose.onNodeWithTag("storageDiagnostic").assertIsEnabled()
        compose.onAllNodesWithText("强制删除", substring = true).assertCountEquals(0)
        File("build/independent-fix2-audit/ui.json").apply {
            parentFile!!.mkdirs()
            writeText(JSONObject().put("operationLockedObserved", true).put("bytesInitially", 43)
                .put("bytesAfterRefresh", 75).put("incompleteLabel", true).put("lowSpaceLabel", true).toString())
        }
    }
}
