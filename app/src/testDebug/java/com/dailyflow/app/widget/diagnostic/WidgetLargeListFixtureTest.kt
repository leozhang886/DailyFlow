package com.dailyflow.app.widget.diagnostic

import com.dailyflow.app.data.RoomTaskRepository
import com.dailyflow.app.widget.Round3PressureAudit
import java.time.LocalDate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class WidgetLargeListFixtureTest : Round3PressureAudit() {
    @Test fun exactOwnershipAndDurableReceiptPreserveOtherTasksAndEditedFixtureRows() = runBlocking<Unit> {
        val today = LocalDate.now()
        val repo = RoomTaskRepository(app.database)
        val personal = repo.create("Widget 测试样式的原任务", "保留完成历史", today)
        repo.setCompleted(personal, today, true)
        val original = requireNotNull(app.database.taskDao().task(personal))
        val originalState = requireNotNull(app.database.taskDao().dayState(personal, today))
        assertEquals(500, WidgetLargeListFixture(app).seed(today))
        val tasks = repo.observeDay(today).first().filter { it.taskId != personal }
        assertEquals(500, tasks.size)
        assertTrue(tasks.last().title.endsWith("500"))
        assertFails { WidgetLargeListFixture(app).seed(today) }

        val edited = requireNotNull(app.database.taskDao().task(tasks.first().taskId))
        app.database.taskDao().updateTask(edited.copy(note = "用户编辑过，保留"))
        val sameTitle = repo.create(tasks.last().title, "相同标题但不是合成批次成员", today)
        assertEquals(WidgetLargeListFixture.Cleanup(499, 1), WidgetLargeListFixture(app).clear())
        assertEquals(original, app.database.taskDao().task(personal))
        assertEquals(originalState, app.database.taskDao().dayState(personal, today))
        assertEquals("用户编辑过，保留", app.database.taskDao().task(edited.id)?.note)
        assertNotNull(app.database.taskDao().task(sameTitle))
        assertEquals(setOf(personal, edited.id, sameTitle), repo.observeDay(today).first().map { it.taskId }.toSet())
    }

    private suspend fun assertFails(block: suspend () -> Unit) {
        try {
            block()
            fail("Expected existing batch to prevent a second seed")
        } catch (_: IllegalStateException) { }
    }
}
