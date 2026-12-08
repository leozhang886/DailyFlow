package com.dailyflow.app.ui

import android.app.Application
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.data.RoomTaskRepository
import com.dailyflow.app.domain.Frequency
import com.dailyflow.app.domain.RecurrenceRule
import com.dailyflow.app.domain.TaskDraft
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.time.Clock
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class FrozenDraftRestoreTest {
    private val day = LocalDate.of(2026, 3, 7)
    private val clock = Clock.fixed(Instant.parse("2026-03-07T09:00:00Z"), ZoneOffset.UTC)
    private lateinit var db: DailyFlowDatabase
    private lateinit var repo: RoomTaskRepository

    @Before fun setup() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Application>(), DailyFlowDatabase::class.java).build()
        repo = RoomTaskRepository(db,clock,true)
    }

    @After fun teardown() {
        db.close()
        Dispatchers.resetMain()
    }

    @Test fun UI04_legacyDailyAndWeeklyDraftRetainEveryEnteredField() = runBlocking<Unit> {
        for (frequency in listOf(Frequency.DAILY,Frequency.WEEKLY)) {
            val weekdays = if (frequency == Frequency.WEEKLY) setOf(DayOfWeek.MONDAY,DayOfWeek.FRIDAY) else emptySet()
            val rule = RecurrenceRule(frequency,2,weekdays,day.plusDays(10))
            val raw = ByteArrayOutputStream()
            DataOutputStream(raw).use { out ->
                out.writeInt(1)
                repeat(2) {
                    out.writeUTF("synthetic legacy title")
                    out.writeUTF("synthetic legacy note")
                    out.writeUTF(day.toString())
                    out.writeInt(610)
                    out.writeUTF("NORMAL")
                    out.writeBoolean(true)
                    out.writeUTF(frequency.name)
                    out.writeInt(2)
                    out.writeInt(if (weekdays.isEmpty()) 0 else 17)
                    out.writeBoolean(true)
                    out.writeUTF(day.plusDays(10).toString())
                }
                out.writeBoolean(false)
                out.writeBoolean(false)
                out.writeUTF("SINGLE")
            }
            val vm = restore(Base64.getEncoder().encodeToString(raw.toByteArray()))
            try {
                assertEquals(TaskPage.EDITOR,vm.interaction.value.page)
                assertEquals(TaskDraft("synthetic legacy title","synthetic legacy note",day,610,rule=rule),
                    vm.interaction.value.editor?.draft)
                assertEquals(0,db.taskDao().taskCount())
            } finally { vm.viewModelScope.cancel() }
        }
    }

    @Test fun UI05_allNewRuleDraftsRestoreAcrossViewModelRecreationWithoutImplicitWrites() = runBlocking<Unit> {
        for (frequency in listOf(Frequency.WORKDAY,Frequency.REST_DAY,Frequency.HOLIDAY_PERIOD)) {
            val state = SavedStateHandle(mapOf("selectedDate" to day.toString()))
            val first = DailyViewModel(repo,clock,state)
            val expected: TaskDraft
            try {
                first.newTask()
                first.setTitle("synthetic staged editor")
                first.setNote("unsaved note")
                first.setNewRepeat(frequency)
                expected = requireNotNull(first.interaction.value.editor).draft
                assertEquals(frequency,expected.rule?.frequency)
                assertEquals(0,db.taskDao().taskCount())
            } finally { first.viewModelScope.cancel() }
            val resumed = DailyViewModel(repo,clock,state)
            try {
                assertEquals(TaskPage.EDITOR,resumed.interaction.value.page)
                assertEquals(expected,resumed.interaction.value.editor?.draft)
                assertEquals(0,db.taskDao().taskCount())
                assertEquals(0,db.taskDao().ruleCount())
            } finally { resumed.viewModelScope.cancel() }
        }
    }

    @Test fun UI06_corruptAndUnsupportedDraftFallbackDoesNotAlterExistingTask() = runBlocking<Unit> {
        val id = repo.create("existing synthetic task","protected note",day)
        val before = requireNotNull(db.taskDao().task(id))
        for (invalid in listOf("!!!",Base64.getEncoder().encodeToString(byteArrayOf(0,0,0,99)))) {
            val vm = restore(invalid)
            try {
                assertNull(vm.interaction.value.editor)
                assertEquals(1,db.taskDao().taskCount())
                assertEquals(before,db.taskDao().task(id))
            } finally { vm.viewModelScope.cancel() }
        }
    }

    private fun restore(encoded: String) = DailyViewModel(repo,clock,SavedStateHandle(mapOf("editorDraft" to encoded)))
}

