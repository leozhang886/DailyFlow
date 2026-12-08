package com.dailyflow.app.widget

import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.glance.appwidget.ExperimentalGlanceRemoteViewsApi
import androidx.glance.appwidget.GlanceRemoteViews
import com.dailyflow.app.calendar.CalendarRepository
import com.dailyflow.app.calendar.PersonalDayMode
import com.dailyflow.app.data.RoomTaskRepository
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28,35],qualifiers="w411dp-h891dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(ExperimentalGlanceRemoteViewsApi::class)
class FrozenWidgetContextTest : Round3PressureAudit() {
    @Test fun WIDGET03_actualWidgetDistinguishesOfficialHolidayFromPersonalWork() = runBlocking<Unit> {
        val date = LocalDate.of(2026,10,1)
        val clock = Clock.fixed(Instant.parse("2026-10-01T09:00:00Z"),ZoneOffset.UTC)
        val calendars = CalendarRepository(app.database,clock)
        val preview = calendars.previewBuiltIn(2026) { app.assets.open(it) }
        assertTrue(calendars.import(preview.token,false).changed)
        assertTrue(calendars.personal.setDay(date,PersonalDayMode.AS_WORKDAY))
        val repo = RoomTaskRepository(app.database,clock,true)
        repo.create("Synthetic calendar context","",date)
        val snapshot = widgetSnapshot(date, repo.observeDecisionDay(date).first())
        assertEquals(true,snapshot.calendar?.statutoryHoliday)
        assertTrue(snapshot.calendar?.holidayName.orEmpty().isNotEmpty())
        val shell = GlanceRemoteViews().compose(app,DpSize(420.dp,520.dp)) {
            DailyWidgetContent(snapshot,date)
        }.remoteViews.apply(app,null)
        shell.measure(View.MeasureSpec.makeMeasureSpec(420,View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(520,View.MeasureSpec.EXACTLY))
        shell.layout(0,0,420,520)
        val expected = "法定节日 " + requireNotNull(snapshot.calendar?.holidayName) + " · 个人工作日"
        val views = nodes(shell)
        val context = views.filterIsInstance<TextView>().single { it.text.toString() == expected }
        assertEquals(0,context.layout.getEllipsisCount(0))
        assertTrue(views.any { it.contentDescription?.toString() == "$date · $expected" })
    }

    private fun nodes(root: View): List<View> = listOf(root) + if (root is ViewGroup)
        (0 until root.childCount).flatMap { nodes(root.getChildAt(it)) } else emptyList()
}

