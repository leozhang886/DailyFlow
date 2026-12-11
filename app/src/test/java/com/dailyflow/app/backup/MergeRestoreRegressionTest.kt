package com.dailyflow.app.backup

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.calendar.*
import com.dailyflow.app.data.*
import com.dailyflow.app.reminders.*
import java.io.File
import java.time.*
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

/** All records and annual dates are synthetic. No official holiday assertions. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28],application=Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class MergeRestoreRegressionTest {
    private val context get()=ApplicationProvider.getApplicationContext<Context>()
    private val day=LocalDate.of(2040,1,2)
    private val clock=Clock.fixed(day.atStartOfDay(ZoneOffset.UTC).toInstant(),ZoneOffset.UTC)
    private lateinit var db:DailyFlowDatabase
    private lateinit var manager:BackupManager
    @Before fun start(){
        db=DailyFlowDatabase.open(context)
        val scheduler=RecordingScheduler();val notifier=RecordingNotifier()
        val sync=RestoreSynchronizer(db,File(context.filesDir,"backup-sync"),scheduler,notifier,{},clock)
        val engine=ReminderEngine(db,scheduler,notifier,clock,{ZoneOffset.UTC},recoverRestore=sync::ready)
        manager=BackupManager(context,{db},{engine},{sync},clock=clock,availableBytes={Long.MAX_VALUE})
    }
    @After fun close(){runBlocking{manager.discardPreview()};db.close()}
    private suspend fun activate(result:ImportResult) {
        assertTrue(result.activationPending);assertTrue(result.synchronizationPending)
        assertTrue(ActiveDatabase.rescuePending(context))
        db.close()
        val receipt=DamageRescue.perform(context,true,freeBytes={Long.MAX_VALUE})
        assertNotEquals("dailyflow.db",receipt.activatedDatabase)
        assertFalse(ActiveDatabase.rescuePending(context))
        db=DailyFlowDatabase.open(context)
        BackupSchema.checkDatabase(db.openHelper.readableDatabase)
    }
    private val backup get()=Uri.fromFile(File(context.cacheDir,"SYNTHETIC-original.dfbackup"))
    @Test fun oldBackupMissingCompletedHistoryMustNotBlockSafePreservation()=runBlocking {
        manager.export(backup)
        val tasks=RoomTaskRepository(db,clock);val id=tasks.create("SYNTHETIC current","keep original note",day);tasks.setCompleted(id,day,true)
        val preview=manager.preview(backup);activate(manager.restore(preview.token,true))
        assertEquals("keep original note",db.taskDao().task(id)!!.note)
        assertEquals(clock.millis(),db.taskDao().dayState(id,day)!!.updatedAt)
    }
    @Test fun oldBackupWithoutCalendarMustKeepInstalledCurrentYear()=runBlocking {
        manager.export(backup)
        val first=LocalDate.of(2040,1,1)
        val annual=AnnualCalendar(2040,"SYNTHETIC-only",listOf(CalendarSource("SYNTHETIC","SYNTHETIC","TEST","https://www.gov.cn/synthetic-test","2039-01-01","0".repeat(64))),
            (0 until 366).map{n->val date=first.plusDays(n.toLong());CalendarFileDay(date,if(date.dayOfWeek.value>=6)CalendarDayType.NORMAL_REST_DAY else CalendarDayType.NORMAL_WORKDAY,null,null)},true)
        val repository=CalendarRepository(db,clock,allowSynthetic=true);val p=repository.preview(CalendarFormat.encode(annual).inputStream());repository.import(p.token,true)
        val before=db.calendarDao().year(2040)!!
        activate(manager.restore(manager.preview(backup).token,true))
        assertEquals(before.activeDatasetId,db.calendarDao().year(2040)!!.activeDatasetId)
        assertEquals(366,db.calendarDao().days(before.activeDatasetId).size)
    }
    @Test fun conflictingTaskContentMustNeverOverwriteCurrentOriginal()=runBlocking {
        val tasks=RoomTaskRepository(db,clock);val id=tasks.create("SYNTHETIC backup","backup original",day);manager.export(backup)
        tasks.updateContent(id,day,"SYNTHETIC current","current original",com.dailyflow.app.domain.EditScope.SINGLE)
        activate(manager.restore(manager.preview(backup).token,true))
        assertEquals("SYNTHETIC current",db.taskDao().task(id)!!.title)
        assertEquals("current original",db.taskDao().task(id)!!.note)
    }
}
