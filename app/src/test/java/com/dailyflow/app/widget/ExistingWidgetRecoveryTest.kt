package com.dailyflow.app.widget

import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.ListView
import android.widget.TextView
import androidx.work.WorkInfo
import com.dailyflow.app.R
import com.dailyflow.app.widget.diagnostic.WidgetLargeListFixture
import java.time.LocalDate
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers.ClassParameter
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadows.ShadowBuild
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-mdpi")
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class ExistingWidgetRecoveryTest : Round3PressureAudit() {
    private val day get() = LocalDate.now()
    private val manager get() = AppWidgetManager.getInstance(app)
    private val provider get() = ComponentName(app, DailyTaskWidgetReceiver::class.java)
    private val firstId = 7621
    private val secondId = 7622

    private fun bind(id: Int): AppWidgetProviderInfo = AppWidgetProviderInfo().apply {
        provider = this@ExistingWidgetRecoveryTest.provider
        initialLayout = R.layout.widget_loading
        shadowOf(manager).addInstalledProvider(this)
        shadowOf(manager).addBoundWidget(id, this)
    }

    private suspend fun withK80(block: suspend () -> Unit) {
        val sdk = Build.VERSION.SDK_INT
        val model = Build.MODEL
        val manufacturer = Build.MANUFACTURER
        try {
            ShadowBuild.setManufacturer("Xiaomi")
            ShadowBuild.setModel("24122RKC7C")
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", 37)
            assertTrue(usesK80NativeWidget())
            block()
        } finally {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", sdk)
            ShadowBuild.setManufacturer(manufacturer)
            ShadowBuild.setModel(model)
        }
    }

    @Test fun replacementBroadcastAndCommitSupersedeUnfinishedRefreshForExistingIds() = runBlocking<Unit> {
        withK80 {
            bind(firstId)
            bind(secondId)
            ClockWorkFixture(app).use { work ->
                K80NativeWidget.update(app, firstId)
                assertTrue(shadowOf(manager).getViewFor(firstId)
                    .findViewById<TextView>(R.id.widget_k80_summary).text.endsWith(" / 0"))
                WidgetUpdates.request(app)
                work.awaitStartupQueued()
                WidgetClockReceiver().onReceive(app, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
                assertEquals(500, WidgetLargeListFixture(app).seed(day))
                val active = work.infos(WidgetUpdates.REFRESH_WORK).filterNot { it.state.isFinished }
                assertEquals("Latest refresh runs without the old queue as a prerequisite: " +
                    active.map { it.state }, 1, active.size)
                assertNotEquals(WorkInfo.State.BLOCKED, active.single().state)
                work.releaseWorkers()
                work.awaitRefreshSuccess()
                assertArrayEquals(intArrayOf(firstId, secondId), manager.getAppWidgetIds(provider).sortedArray())
                for (id in listOf(firstId, secondId)) {
                    val view = shadowOf(manager).getViewFor(id)
                    assertTrue(view.findViewById<TextView>(R.id.widget_k80_summary).text.endsWith(" / 500"))
                    assertTrue(view.findViewById<ListView>(R.id.widget_task_list).adapter.count in 1..128)
                    assertFalse(view.findViewById<ListView>(R.id.widget_task_list).adapter.hasStableIds())
                }
            }
        }
    }

    @Test fun onlyPackageReplacementReusesTheBoundIdAndLatestTasks() = runBlocking<Unit> {
        withK80 {
            bind(firstId)
            K80NativeWidget.update(app, firstId)
            app.database.taskDao().insertTask(com.dailyflow.app.data.TaskEntity(
                "only-apk", "Existing stored task", "", day, sortOrder = 0, createdAt = 0, updatedAt = 0,
            ))
            ClockWorkFixture(app).use { work ->
                WidgetClockReceiver().onReceive(app, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
                work.awaitStartupQueued()
                work.releaseWorkers()
                work.awaitRefreshSuccess()
                assertArrayEquals(intArrayOf(firstId), manager.getAppWidgetIds(provider))
                assertCount(firstId, 1)
                assertTrue(K80RefreshTrace.report(app).contains("APK 更新"))
            }
        }
    }

    @Test fun onlyImportRefreshesExistingInstanceAndNewInstanceInSameProvider() = runBlocking<Unit> {
        withK80 {
            bind(firstId)
            K80NativeWidget.update(app, firstId)
            assertCount(firstId, 0)
            ClockWorkFixture(app).use { work ->
                assertEquals(500, WidgetLargeListFixture(app).seed(day))
                work.awaitStartupQueued()
                work.releaseWorkers()
                work.awaitRefreshSuccess()
                assertCount(firstId, 500)
                bind(secondId)
                DailyTaskWidgetReceiver().onUpdate(app, manager, intArrayOf(secondId))
                withTimeout(10_000) {
                    while (work.infos(WidgetUpdates.REFRESH_WORK).all { it.state.isFinished } &&
                        shadowOf(manager).getViewFor(secondId) == null) {
                        shadowOf(android.os.Looper.getMainLooper()).idle()
                        delay(20)
                    }
                }
                work.awaitRefreshSuccess()
                assertCount(firstId, 500)
                assertCount(secondId, 500)
            }
        }
    }

    @Test fun manualRefreshPublishesFreshRowsWithoutRecreatingTheInstance() = runBlocking<Unit> {
        withK80 {
            bind(firstId)
            K80NativeWidget.update(app, firstId)
            assertCount(firstId, 0)
            app.database.taskDao().insertTask(com.dailyflow.app.data.TaskEntity(
                "manual", "Manual refresh sample", "", day, sortOrder = 0, createdAt = 0, updatedAt = 0,
            ))
            val receiver = DailyTaskWidgetReceiver()
            receiver.onReceive(app, Intent(app, DailyTaskWidgetReceiver::class.java).setAction(K80NativeWidget.REFRESH)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, secondId))
            assertCount(firstId, 0)
            assertTrue(K80RefreshTrace.report(app).contains("桌面刷新已拒绝"))
            receiver.onReceive(app, Intent(app, DailyTaskWidgetReceiver::class.java).setAction(K80NativeWidget.REFRESH)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, firstId))
            withTimeout(10_000) {
                while (!summary(firstId).endsWith(" / 1")) {
                    shadowOf(android.os.Looper.getMainLooper()).idle()
                    delay(20)
                }
            }
            assertArrayEquals(intArrayOf(firstId), manager.getAppWidgetIds(provider))
            assertTrue(K80RefreshTrace.report(app).contains("桌面刷新已接收"))
        }
    }

    private fun summary(id: Int) = shadowOf(manager).getViewFor(id)
        .findViewById<TextView>(R.id.widget_k80_summary).text.toString()

    private fun assertCount(id: Int, count: Int) {
        assertTrue("Widget $id: ${summary(id)}", summary(id).endsWith(" / $count"))
    }

    @Test fun existingHostReinflatesWhenEmptyWidgetReceivesItsFirstTasks() = runBlocking<Unit> {
        withK80 {
            val info = bind(firstId)
            ReflectionHelpers.setField(info, "providerInfo", app.packageManager.getReceiverInfo(provider, 0))
            val host = AppWidgetHostView(app)
            // The default Robolectric host shadow reapplies to an unattached view,
            // so the Android collection action rejects its null parent.
            Shadow.directlyOn<Unit, AppWidgetHostView>(host, AppWidgetHostView::class.java,
                "setAppWidget", ClassParameter.from(Int::class.javaPrimitiveType, firstId),
                ClassParameter.from(AppWidgetProviderInfo::class.java, info))
            fun androidUpdate(views: android.widget.RemoteViews) {
                Shadow.directlyOn<Unit, AppWidgetHostView>(host, AppWidgetHostView::class.java,
                    "updateAppWidget", ClassParameter.from(android.widget.RemoteViews::class.java, views))
            }
            val oldLayout = K80NativeWidget.render(app, firstId, WidgetSnapshot(day), Bundle(), day).views
            val rows = listOf(com.dailyflow.app.domain.TaskOccurrence(
                "fixture", day, "one committed row", "", false, false, false,
            ))
            val newLayout = K80NativeWidget.render(app, firstId, WidgetSnapshot(day, rows), Bundle(), day).views
            androidUpdate(oldLayout)
            val emptyRoot = host.getChildAt(0)
            assertNotEquals("Task and empty roots must have different resource identities",
                oldLayout.layoutId, newLayout.layoutId)
            androidUpdate(newLayout)
            assertNotSame(emptyRoot, host.getChildAt(0))
            assertTrue(host.findViewById<TextView>(R.id.widget_k80_summary).text.endsWith(" / 1"))
            assertEquals(1, host.findViewById<ListView>(R.id.widget_task_list).adapter.count)
            val rebound = host.getChildAt(0)
            androidUpdate(newLayout)
            assertSame("Steady-state follow-up must reuse the existing layout", rebound, host.getChildAt(0))
        }
    }
}
