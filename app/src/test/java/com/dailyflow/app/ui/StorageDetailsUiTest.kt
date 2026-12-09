package com.dailyflow.app.ui

import android.os.Looper
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelStore
import com.dailyflow.app.DailyFlowApplication
import com.dailyflow.app.MainActivity
import com.dailyflow.app.backup.BackupManager
import java.io.File
import org.junit.After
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
class StorageDetailsUiTest {
    private val compose = createAndroidComposeRule<MainActivity>()
    private val cleanup = ActivityDatabaseCleanup()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(cleanup).around(compose)
    private val models = ViewModelStore()

    @After fun releaseModel() { models.clear() }

    @Test fun actualPanelShowsProtectedBytesAndLowSpaceFromProductionInventory() {
        val activity = compose.activity
        cleanup.track(activity)
        val app = activity.application as DailyFlowApplication
        val backup = File(app.filesDir, "data-backups/user.dfbackup").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(19)) }
        val unknown = File(app.filesDir, "data-rescue/legacy-unknown").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(23)) }
        val manager = BackupManager(app, { app.database }, { app.reminders.engine }, { app.reminders.restoreSync }, availableBytes = { 100 })
        val model = BackupViewModel(manager).also { models.put("storage", it) }
        compose.runOnUiThread {
            activity.setContent {
                val state by model.state.collectAsState()
                FlowTheme { BackupPanel(state, model, {}) }
            }
        }
        compose.onNodeWithTag("storageOpen").performScrollTo().performClick()
        compose.waitUntil(15000) {
            shadowOf(Looper.getMainLooper()).idle()
            !model.storage.value.loading && (model.storage.value.report != null || model.storage.value.message != null)
        }
        org.junit.Assert.assertNotNull(model.storage.value.message, model.storage.value.report)
        compose.onNodeWithTag("storage-PROTECTED").assertTextContains("1 组 · 19 字节", substring = true)
        compose.onNodeWithTag("storage-ISOLATED").assertTextContains("1 组 · 23 字节", substring = true)
        compose.onNodeWithTag("storageLowSpace").assertExists()
        compose.onNodeWithTag("storageLastCleanup").assertExists()
        compose.onNodeWithTag("storageDiagnostic").assertIsEnabled()
        org.junit.Assert.assertEquals(19L, backup.length())
        org.junit.Assert.assertEquals(23L, unknown.length())
    }
}
