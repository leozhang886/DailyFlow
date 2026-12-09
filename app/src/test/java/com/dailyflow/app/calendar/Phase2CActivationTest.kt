package com.dailyflow.app.calendar

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.backup.BackupSchema
import com.dailyflow.app.data.DailyFlowDatabase
import java.io.InputStream
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class Phase2CActivationTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private fun read(path: String): InputStream = app.assets.open(path)
    private fun opened() = Room.inMemoryDatabaseBuilder(app, DailyFlowDatabase::class.java).build()

    @Test fun auditedAssetsActivateOnceAndProvideThreeIndependentDimensions() = runBlocking {
        val db = opened()
        try {
            val repo = CalendarRepository(db)
            for (year in listOf(2026, 2027)) {
                val before = repo.previewBuiltIn(year, ::read)
                assertEquals(CalendarSourceConfirmation.BUILTIN_REVIEWED, before.verification.source)
                assertEquals(CalendarActivationStatus.INACTIVE, before.verification.activation)
                assertNull(db.calendarDao().year(year))
                assertFalse(repo.classify(LocalDate.of(year, 1, 1)).yearConfirmed)
                assertTrue(repo.import(before.token, false).changed)
                val selected = requireNotNull(db.calendarDao().year(year))
                assertEquals(before.datasetId, selected.activeDatasetId)
                assertEquals(365, db.calendarDao().days(before.datasetId).size)
                assertEquals(before.archiveSha256, db.calendarDao().dataset(before.datasetId)?.archiveSha256)
                val repeat = repo.previewBuiltIn(year, ::read)
                assertEquals(0, repeat.changedDays)
                assertFalse(repo.import(repeat.token, false).changed)
                assertEquals(selected, db.calendarDao().year(year))
            }
            val weekend = repo.classify(LocalDate.of(2026, 2, 21))
            assertEquals(CalendarActivationStatus.ACTIVE, weekend.verification.activation)
            assertTrue(weekend.yearConfirmed)
            assertEquals(CalendarWorkStatus.REST, weekend.workStatus)
            assertEquals(false, weekend.statutoryHoliday)
            assertEquals(true, weekend.inHolidayPeriod)
            assertEquals(CalendarWorkStatus.WORK, repo.classify(LocalDate.of(2026, 2, 14)).workStatus)
            BackupSchema.checkDatabase(db.openHelper.readableDatabase)
        } finally { db.close() }
    }

    @Test fun pendingManualAndInvalidDataDoNotMoveAnActivePointer() = runBlocking {
        val db = opened()
        try {
            val asset = "annual-calendars/cn-mainland-2026.dailyflow-calendar.json"
            val repo = CalendarRepository(db)
            val manual = repo.preview(read(asset))
            assertEquals(CalendarSourceConfirmation.PENDING, manual.verification.source)
            assertEquals(CalendarIntegrityStatus.VERIFIED, manual.verification.integrity)
            try { repo.import(manual.token, false); fail("Unconfirmed file activated") } catch (_: CalendarFailure) { }
            assertNull(db.calendarDao().year(2026))
            val verified = CalendarFormat.decode(read(asset))
            val previous = verified.value.copy(formatVersion = 1, periods = null, dataVersion = "synthetic-v1-contract",
                days = verified.value.days.map { it.copy(statutoryHoliday = null) })
            val legacy = repo.preview(CalendarFormat.encode(previous).inputStream())
            assertTrue(repo.import(legacy.token, true).changed)
            val initial = requireNotNull(db.calendarDao().year(2026))
            assertEquals(legacy.datasetId, initial.activeDatasetId)
            assertEquals(listOf(initial), db.calendarDao().pendingLegacyYears())
            repo.acknowledge(initial.year, initial.revision, initial.activeDatasetId)
            val acknowledged = initial.copy(pendingSyncRevision = null)
            assertEquals(acknowledged, db.calendarDao().year(2026))
            val invalid = read(asset).use { it.readBytes() }.apply { this[0] = 0 }
            try { repo.previewBuiltIn(2026) { invalid.inputStream() }; fail("Invalid archive accepted") } catch (_: CalendarFailure) { }
            val incomplete = verified.value.copy(days = verified.value.days.dropLast(1))
            try { repo.preview(CalendarFormat.encode(incomplete).inputStream()); fail("Incomplete year accepted") } catch (_: CalendarFailure) { }
            assertEquals(acknowledged, db.calendarDao().year(2026))
            val next = repo.previewBuiltIn(2026, ::read)
            val failure = CalendarRepository(db, fault = { if (it == "calendar-before-commit") error("synthetic rollback") })
            val doomed = failure.previewBuiltIn(2026, ::read)
            try { failure.import(doomed.token, false); fail("Injected failure did not abort") }
            catch (e: IllegalStateException) { assertEquals("synthetic rollback", e.message) }
            assertEquals(acknowledged, db.calendarDao().year(2026))
            assertNull(db.calendarDao().dataset(next.datasetId))
            assertTrue(repo.import(next.token, false).changed)
            assertNotNull(db.calendarDao().dataset(legacy.datasetId))
            val active = requireNotNull(db.calendarDao().year(2026))
            assertEquals(next.datasetId, active.activeDatasetId)
            assertTrue(db.calendarDao().pendingLegacyYears().isEmpty())
            repo.acknowledge(active.year, active.revision, active.activeDatasetId)
            assertEquals(active, db.calendarDao().year(2026))
            assertEquals(active.revision, active.pendingSyncRevision)
        } finally { db.close() }
    }

    @Test fun interruptionAfterCommitIsReadableWithItsPendingGenerationOnReopen() = runBlocking {
        val name = "SYNTHETIC-activation-" + UUID.randomUUID() + ".db"
        try {
            val first = DailyFlowDatabase.open(app, name)
            val id: String
            try {
                val repo = CalendarRepository(first, afterCommit = { throw CancellationException("synthetic post-commit exit") })
                val preview = repo.previewBuiltIn(2027, ::read)
                id = preview.datasetId
                try { repo.import(preview.token, false); fail("Interrupted operation returned completion") }
                catch (e: CancellationException) { assertEquals("synthetic post-commit exit", e.message) }
            } finally { first.close() }
            val reopened = DailyFlowDatabase.open(app, name)
            try {
                val state = requireNotNull(reopened.calendarDao().year(2027))
                assertEquals(id, state.activeDatasetId)
                assertEquals(state.revision, state.pendingSyncRevision)
                assertEquals(CalendarActivationStatus.ACTIVE,
                    CalendarRepository(reopened).classify(LocalDate.of(2027, 1, 1)).verification.activation)
                BackupSchema.checkDatabase(reopened.openHelper.readableDatabase)
            } finally { reopened.close() }
        } finally { app.deleteDatabase(name) }
    }
}
