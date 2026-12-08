package com.dailyflow.app.backup

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.data.*
import com.dailyflow.app.reminders.*
import java.io.File
import java.io.IOException
import java.time.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28],application=Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class Round2BoundaryAuditTest {
    private val ctx get()=ApplicationProvider.getApplicationContext<Context>()
    @Test fun crossEndianWalIsCheckedAgainstNativeTwoTaskControl()=runBlocking {
        val id="P0-big-endian";val main=ctx.getDatabasePath("dailyflow.db");Round2AuditSupport.seedWal(ctx,main);File(main.path+"-shm").delete()
        Round2AuditSupport.rewriteBigEndianWal(File(main.path+"-wal"));val before=Round2AuditSupport.hashes(main);val control=Round2AuditSupport.controlCount(main,id)
        Round2AuditSupport.copyGroup(main,File(Round2AuditSupport.root(id),"raw-before"))
        val db=DailyFlowDatabase.open(ctx);val count=try{db.taskDao().taskCount()}finally{db.close()}
        val seal=File(ctx.filesDir,"data-rescue").listFiles()!!.single{it.name.startsWith("preflight-")};val preserved=before.all{(name,h)->File(seal,name).isFile&&BackupFormat.sha(File(seal,name))==h}
        Round2AuditSupport.record(id,"Exercise independently generated opposite-endian WAL through native SQLite and production open","Committed WAL, absent SHM, independently recomputed checksums","Native control and production both contain two tasks; raw seal stays exact",JSONObject().put("controlTasks",control).put("productionTasks",count).put("sealExact",preserved).put("before",JSONObject(before)))
        Round2AuditSupport.copyGroup(File(seal,main.name),File(Round2AuditSupport.root(id),"sealed"));assertEquals(2,control);assertEquals(2,count);assertTrue(preserved)
    }
    @Test fun evidenceDirectoryOccupiedByFileMustNotOpenOriginal()=runBlocking {
        val id="P0-directory-unwritable";val main=ctx.getDatabasePath("dailyflow.db");Round2AuditSupport.seedWal(ctx,main);val before=Round2AuditSupport.hashes(main);Round2AuditSupport.copyGroup(main,File(Round2AuditSupport.root(id),"raw-before"))
        File(ctx.filesDir,"data-rescue").writeText("synthetic non-directory obstruction");var rejected=false;var db:DailyFlowDatabase?=null
        try{db=DailyFlowDatabase.open(ctx);db.taskDao().taskCount()}catch(_:BackupFailure){rejected=true}finally{db?.close()}
        val after=Round2AuditSupport.hashes(main);Round2AuditSupport.record(id,"Real filesystem failure before sealing","data-rescue is a regular file; no fault mock","Open rejected and complete original group unchanged",JSONObject().put("rejected",rejected).put("before",JSONObject(before)).put("after",JSONObject(after)))
        assertTrue(rejected);assertEquals(before,after)
    }
    @Test fun occupiedBlockerPathCannotCauseFallbackToMainOnly()=runBlocking {
        val id="P0-marker-unwritable";val main=ctx.getDatabasePath("dailyflow.db");Round2AuditSupport.seedWal(ctx,main);val before=Round2AuditSupport.hashes(main);Round2AuditSupport.copyGroup(main,File(Round2AuditSupport.root(id),"raw-before"))
        val marker=File(ctx.filesDir,"database-safety/blocked-${DatabaseLease.key(ctx,"dailyflow.db")}.json")
        check(marker.mkdirs());File(marker,"obstruction.txt").writeText("synthetic nonempty directory prevents marker write; lock directory stays usable")
        var rejected=false;var db:DailyFlowDatabase?=null;try{db=DailyFlowDatabase.open(ctx);db.taskDao().taskCount()}catch(_:BackupFailure){rejected=true}finally{db?.close()}
        val after=Round2AuditSupport.hashes(main);Round2AuditSupport.record(id,"An unusable blocker path must fail closed","Expected blocker filename is occupied by a nonempty directory; lock directory stays usable","Open rejected; persistent path treated as blocked; original group unchanged",JSONObject().put("rejected",rejected).put("blocked",DatabaseOpenSafety.blocked(ctx,"dailyflow.db")).put("before",JSONObject(before)).put("after",JSONObject(after)))
        assertTrue(rejected);assertEquals(before,after);assertTrue(DatabaseOpenSafety.blocked(ctx,"dailyflow.db"))
    }
    @Test fun acceptedScheduleWithFailedRoomConfirmationMustNotComplete()=runBlocking {
        val id="P1-room-confirmation";val db=Room.inMemoryDatabaseBuilder(ctx,DailyFlowDatabase::class.java).build();val day=LocalDate.of(2030,1,1);val clock=Clock.fixed(Instant.parse("2030-01-01T07:00:00Z"),ZoneOffset.UTC);var calls=0
        db.taskDao().insertTask(TaskEntity("a","audit synthetic","",day,createdAt=1,updatedAt=1));db.reminderDao().saveRule(ReminderRuleEntity("a",true,600,0))
        val scheduler=object:ReminderScheduler{override fun cancel(alarm:ReminderAlarmEntity){};override fun schedule(alarm:ReminderAlarmEntity,atMillis:Long):String{calls++;return "EXACT"}}
        val notifier=RecordingNotifier();val sync=RestoreSynchronizer(db,File(ctx.filesDir,"r2-sync"),scheduler,notifier,{},clock);val engine=ReminderEngine(db,scheduler,notifier,clock,{ZoneOffset.UTC},recoverRestore=sync::ready);engine.reconcile();val initial=calls
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER r2_reject_exact BEFORE INSERT ON reminder_alarm WHEN NEW.state='EXACT' BEGIN SELECT RAISE(ABORT,'synthetic acknowledgement failure'); END")
        val manager=BackupManager(ctx,{db},{engine},{sync},clock=clock,availableBytes={Long.MAX_VALUE});val result=manager.retrySynchronizationResult();val state=db.reminderDao().alarm()!!.state
        Round2AuditSupport.record(id,"Scheduler acceptance cannot replace durable confirmation","Real SQLite trigger rejects EXACT insert after API accepted","Result failed/not completed and persisted ERROR",JSONObject().put("schedulerCalls",calls-initial).put("status",result.status.name).put("completed",result.completed).put("alarm",state))
        try{assertTrue(calls>initial);assertFalse(result.completed);assertEquals("ERROR",state);assertFalse(manager.retrySynchronization())}finally{db.close()}
    }
}
