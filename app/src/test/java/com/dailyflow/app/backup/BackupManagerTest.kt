package com.dailyflow.app.backup

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.data.*
import com.dailyflow.app.domain.*
import com.dailyflow.app.reminders.*
import java.io.*
import java.time.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collect
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

private class FileDocuments(private val root:File):BackupDocuments {
    var truncate=false;var denyRead=false;var denyWrite=false
    fun file(uri:Uri)=File(root,uri.lastPathSegment!!)
    override fun read(uri:Uri):InputStream {if(denyRead)throw IOException("provider denied");return file(uri).inputStream()}
    override fun write(uri:Uri):OutputStream {if(denyWrite)throw IOException("provider denied");val actual=file(uri).outputStream();return if(!truncate)actual else object:FilterOutputStream(actual){var count=0;override fun write(b:ByteArray,off:Int,len:Int){val keep=(64-count).coerceIn(0,len);if(keep>0){out.write(b,off,keep);count+=keep}};override fun write(value:Int){if(count++<64)out.write(value)}}}
}
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28],application=Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class BackupManagerTest {
    private val ctx get()=ApplicationProvider.getApplicationContext<Context>()
    private val day=LocalDate.of(2026,11,3)
    private val clock=MutableReminderClock(Instant.parse("2026-11-03T07:00:00Z"))
    private val scheduler=RecordingScheduler();private val notifier=RecordingNotifier()
    private lateinit var db:DailyFlowDatabase;private lateinit var sync:RestoreSynchronizer;private lateinit var engine:ReminderEngine
    private lateinit var manager:BackupManager;private lateinit var docs:FileDocuments;private lateinit var repo:TaskRepository
    private var widgets=0;private var free=Long.MAX_VALUE;private var failAt:String?=null;private var failCancel=false;private var cancelAt:String?=null;private var foreignKeyFailure=false
    private val uri=Uri.parse("content://backup-tests/backup.dfbackup")
    @Before fun start(){db=Room.inMemoryDatabaseBuilder(ctx,DailyFlowDatabase::class.java).build();docs=FileDocuments(ctx.cacheDir);wire()}
    private fun wire(){val syncPort=object:ReminderNotifier by notifier{override fun cancel(key:ReminderKey){if(failCancel)throw IOException("synthetic cancel failure");notifier.cancel(key)}};sync=RestoreSynchronizer(db,File(ctx.filesDir,"sync"),scheduler,syncPort,{widgets++},clock);engine=ReminderEngine(db,scheduler,notifier,clock,{ZoneOffset.UTC},recoverRestore=sync::ready);repo=ReminderAwareRepository(RoomTaskRepository(db,clock),engine);manager=BackupManager(ctx,{db},{engine},{sync},docs,clock,{free}){if(it==failAt)throw IOException("synthetic failure");if(it==cancelAt)throw CancellationException("synthetic transaction interruption");if(it=="before-commit"&&foreignKeyFailure)db.openHelper.writableDatabase.execSQL("INSERT INTO task_day_states VALUES('missing-parent',0,1,1)")}}
    @After fun close(){runBlocking{manager.discardPreview()};db.close()}
    private suspend fun add(title:String="source",rule:RecurrenceRule?=null)=repo.createTask(TaskDraft(title,note="备注🙂",date=day,priority=Priority.HIGH,rule=rule,reminder=ReminderSetting(true,600)))
    private suspend fun preview()=manager.preview(uri)
    private fun dump():Map<String,List<List<Any?>>> = BackupSchema.tables.associate { t->t.name to db.openHelper.readableDatabase.query(t.selectSql).use{c->buildList{while(c.moveToNext())add(t.read(c))}} }
    private suspend fun fileRows(file:File,table:String):List<List<Any?>> {val dir=File(ctx.cacheDir,"decode-${java.util.UUID.randomUUID()}");val u=BackupFormat.unpack(file,dir);val rows=mutableListOf<List<Any?>>();BackupFormat.readRows(u.data,u.manifest){t,r->if(t.name==table)rows.add(r)};return rows}
    @Test fun exportReadsBackAndReportsActualSizeHashAndCounts()=runBlocking {
        add();val receipt=manager.export(uri);assertEquals(docs.file(uri).length(),receipt.bytes);assertEquals(BackupFormat.sha(docs.file(uri)),receipt.sha256);assertEquals(3L,receipt.records);assertEquals("source",fileRows(docs.file(uri),"tasks").single()[1])
    }
    @Test fun repeatedMergeIsIdempotentAndReportsExistingRecords()=runBlocking {
        val id=add();manager.export(uri);repo.delete(id,day,EditScope.SINGLE);val p=preview()
        val first=manager.merge(p.token);val again=manager.merge(p.token)
        assertEquals(1,db.taskDao().taskCount());assertTrue(first.added>=2);assertEquals(0L,again.added);assertTrue(again.existing>=2);assertEquals(0L,again.conflicts)
    }
    @Test fun conflictingTaskGraphDoesNotOverwriteCurrentTask()=runBlocking {
        val a=add("first");val b=add("second");manager.export(uri);repo.delete(b,day,EditScope.SINGLE);repo.updateContent(a,day,"current","new",EditScope.SINGLE)
        val result=manager.merge(preview().token)
        assertEquals("current",db.taskDao().task(a)!!.title);assertEquals("second",db.taskDao().task(b)!!.title);assertTrue(result.conflicts>0);assertTrue(result.explanations.isNotEmpty());assertEquals(2,db.taskDao().taskCount())
    }
    @Test fun sameTitleDifferentIdsAreBothImported()=runBlocking {
        val first=add("same");manager.export(uri);repo.delete(first,day,EditScope.SINGLE);val second=add("same");manager.merge(preview().token)
        assertNotEquals(first,second);assertEquals(2,db.taskDao().taskCount())
    }
    @Test fun completeRestoreReplacesDataAndCreatesVerifiedPreSnapshot()=runBlocking {
        val original=add();manager.export(uri);val p=preview();repo.delete(original,day,EditScope.SINGLE);val current=add("current")
        val result=manager.restore(p.token,true)
        assertNotNull(db.taskDao().task(original));assertNull(db.taskDao().task(current));assertFalse(result.synchronizationPending);assertTrue(widgets>0)
        val snapshots=manager.recentSnapshots();assertEquals(1,snapshots.size);assertEquals("current",fileRows(snapshots.single(),"tasks").single()[1]);assertEquals(original,db.reminderDao().alarm()!!.taskId)
    }
    @Test fun emptyBackupCanRestoreNonemptyDatabaseWithPreSnapshot()=runBlocking {
        manager.export(uri);val p=preview();add("must be saved");manager.restore(p.token,true)
        assertEquals(0,db.taskDao().taskCount());assertEquals("must be saved",fileRows(manager.recentSnapshots().single(),"tasks").single()[1])
    }
    @Test fun restoringIntoEmptyDatabaseRecreatesFutureAlarmAndWidgets()=runBlocking {
        val id=add();manager.export(uri);val p=preview();repo.delete(id,day,EditScope.SINGLE);manager.restore(p.token,true)
        assertEquals(1,db.taskDao().taskCount());assertEquals(id,db.reminderDao().alarm()!!.taskId);assertEquals(1,scheduler.active.size);assertTrue(widgets>0)
    }
    @Test fun fullRestoreRefusesWithoutDoubleConfirmation()=runBlocking {
        add();manager.export(uri);val before=dump();try{manager.restore(preview().token,false);fail("confirmation")}catch(_:BackupFailure){}
        assertEquals(before,dump());assertTrue(manager.recentSnapshots().isEmpty())
    }
    @Test fun insertFailureRollsBackEveryTableAndCursor()=runBlocking {
        val id=add();repo.setCompleted(id,day,true);manager.export(uri);val p=preview();repo.updateContent(id,day,"current","current note",EditScope.SINGLE);val before=dump();failAt="insert:task_day_states"
        try{manager.restore(p.token,true);fail("injected insert failure")}catch(_:BackupFailure){}
        assertEquals(before,dump());assertEquals("current",fileRows(manager.recentSnapshots().single(),"tasks").single()[1])
    }
    @Test fun deleteFailureRollsBackEveryTableAndCursor()=runBlocking {
        add();manager.export(uri);val p=preview();add("current");val before=dump();failAt="delete:tasks"
        try{manager.restore(p.token,true);fail("injected delete failure")}catch(_:BackupFailure){}
        assertEquals(before,dump())
    }
    @Test fun mergeFailureRollsBackAllAddedRows()=runBlocking {
        val id=add();manager.export(uri);repo.delete(id,day,EditScope.SINGLE);val p=preview();val before=dump();failAt="insert:reminder_rules"
        try{manager.merge(p.token);fail("merge failure")}catch(_:BackupFailure){};assertEquals(before,dump())
    }
    @Test fun diskFailureDoesNotDeletePriorSnapshotsOrCurrentData()=runBlocking {
        val id=add();manager.export(uri);val p=preview();manager.restore(p.token,true);val snapshots=manager.recentSnapshots().associate{it.name to BackupFormat.sha(it)}
        repo.updateContent(id,day,"current","",EditScope.SINGLE);val before=dump();free=0
        try{manager.restore(p.token,true);fail("space failure")}catch(_:BackupFailure){}
        assertEquals(before,dump());assertEquals(snapshots,manager.recentSnapshots().associate{it.name to BackupFormat.sha(it)})
    }
    @Test fun retentionKeepsLatestThreeEvenWhenClockDoesNotAdvance()=runBlocking {
        val id=add();manager.export(uri);val p=preview()
        for(i in 1..4){repo.updateContent(id,day,"current$i","",EditScope.SINGLE);manager.restore(p.token,true)}
        val snapshots=manager.recentSnapshots();assertEquals(3,snapshots.size)
        assertEquals(setOf("current2","current3","current4"),snapshots.map{fileRows(it,"tasks").single()[1]}.toSet())
    }
    @Test fun truncatedDocumentNeverReportsSuccess()=runBlocking {
        add();docs.truncate=true;try{manager.export(uri);fail("readback must fail")}catch(_:BackupFailure){};assertEquals(1,db.taskDao().taskCount())
    }
    @Test fun unreadableWrittenDocumentNeverReportsSuccess()=runBlocking {
        add();docs.denyRead=true;try{manager.export(uri);fail("cannot confirm readback")}catch(_:BackupFailure){};assertEquals(1,db.taskDao().taskCount())
    }
    @Test fun documentWriteFailurePreservesDatabase()=runBlocking {
        add();val before=dump();docs.denyWrite=true;try{manager.export(uri);fail("provider write denied")}catch(_:BackupFailure){};assertEquals(before,dump())
    }
    @Test fun restoreDoesNotReplayAlreadyAcceptedNotificationFromOlderBackup()=runBlocking {
        val id=add();manager.export(uri);val p=preview();clock.now=Instant.parse("2026-11-03T10:00:00Z");val a=db.reminderDao().alarm()!!;engine.fire(a.taskId,a.date,a.token)
        assertEquals(1,notifier.posted.size);val result=manager.restore(p.token,true)
        repeat(3){engine.reconcile();engine.fire(a.taskId,a.date,a.token)}
        assertEquals(1,notifier.posted.size);assertTrue(notifier.visible.isEmpty());assertTrue(result.safetyLedgerRetained>0);assertEquals("DELIVERED",db.reminderDao().deliveries().single().status)
    }
    @Test fun mergePreservesKnownOverdueCursorAndOriginalLateCallback()=runBlocking {
        val id=add();manager.export(uri);val p=preview();val a=db.reminderDao().alarm()!!;clock.now=Instant.parse("2026-11-03T10:10:00Z");manager.merge(p.token)
        assertEquals(a.token,db.reminderDao().alarm()!!.token);engine.fire(a.taskId,a.date,a.token);assertEquals(listOf(id),notifier.posted.map{it.key.taskId})
    }
    @Test fun acceptedCommitResumesSystemSynchronizationAfterActualDatabaseReopen()=runBlocking {
        manager.discardPreview();db.close();val name="backup-interrupt.db";db=DailyFlowDatabase.open(ctx,name);wire()
        val id=add();manager.export(uri);val p=preview();repo.updateContent(id,day,"current","",EditScope.SINGLE);failAt="after-commit"
        assertTrue(manager.restore(p.token,true).synchronizationPending)
        assertEquals("source",db.taskDao().task(id)!!.title);assertEquals("RESTORE_PENDING",db.reminderDao().alarm()!!.state)
        manager.discardPreview();db.close();db=DailyFlowDatabase.open(ctx,name);failAt=null;wire();repeat(2){engine.reconcile()}
        assertEquals(id,db.reminderDao().alarm()!!.taskId);assertTrue(widgets>0);assertNotEquals("RESTORE_PENDING",db.reminderDao().alarm()!!.state)
    }
    @Test fun failedSystemCancelKeepsDurableMarkerUntilRepairSucceeds()=runBlocking {
        val id=add();manager.export(uri);val p=preview();clock.now=Instant.parse("2026-11-03T10:00:00Z");val a=db.reminderDao().alarm()!!;engine.fire(a.taskId,a.date,a.token)
        failCancel=true;val result=manager.restore(p.token,true)
        assertTrue(result.synchronizationPending);assertEquals("RESTORE_PENDING",db.reminderDao().alarm()!!.state);assertEquals(1,notifier.visible.size)
        failCancel=false;assertTrue(manager.retrySynchronization());assertTrue(notifier.visible.isEmpty());assertNotEquals("RESTORE_PENDING",db.reminderDao().alarm()!!.state)
        assertEquals(1,notifier.posted.size);assertEquals("DELIVERED",db.reminderDao().deliveries().single{it.taskId==id}.status)
    }
    @Test fun oldWidgetCommandCannotChangeRestoredTaskAndRepeatedImportStaysIdempotent()=runBlocking {
        val id=add();val before=db.taskDao().task(id)!!;manager.export(uri);val p=preview();manager.restore(p.token,true)
        assertTrue(db.taskDao().task(id)!!.stateRevision>before.stateRevision)
        assertEquals(CompletionResult.STALE,repo.completeFromSnapshot(id,day,false,before.stateRevision,true){day})
        val current=db.taskDao().task(id)!!;val result=manager.merge(p.token)
        assertEquals(0L,result.added);assertEquals(0L,result.conflicts);assertEquals(current,db.taskDao().task(id))
    }
    @Test fun updateFailureRollsBackAndReservedVersionIsNeverReused()=runBlocking {
        val id=add();manager.export(uri);val p=preview();val before=dump();failAt="update:tasks"
        try{manager.restore(p.token,true);fail("update failure")}catch(_:BackupFailure){};assertEquals(before,dump())
        val first=org.json.JSONObject(File(ctx.filesDir,"backup-revision-sequence.json").readText()).getString("value").toLong()
        failAt=null;manager.restore(p.token,true);assertTrue(db.taskDao().task(id)!!.stateRevision>first)
    }
    @Test fun damagedRevisionCounterStopsBeforeReplacingCurrentData()=runBlocking {
        add();manager.export(uri);val p=preview();val before=dump();File(ctx.filesDir,"backup-revision-sequence.json").writeText("damaged")
        try{manager.restore(p.token,true);fail("must stop")}catch(_:BackupFailure){};assertEquals(before,dump())
    }
    @Test fun revisionOverflowStopsBeforeReplacingCurrentData()=runBlocking {
        val id=add();manager.export(uri);val p=preview();db.openHelper.writableDatabase.execSQL("UPDATE tasks SET stateRevision=? WHERE id=?",arrayOf(Long.MAX_VALUE,id));val before=dump()
        try{manager.restore(p.token,true);fail("overflow")}catch(_:BackupFailure){};assertEquals(before,dump())
    }
    @Test fun actualForeignKeyFailureRollsBackCompleteRestore()=runBlocking {
        val id=add();manager.export(uri);val p=preview();repo.updateContent(id,day,"current","",EditScope.SINGLE);val before=dump();foreignKeyFailure=true
        try{manager.restore(p.token,true);fail("foreign key failure")}catch(_:BackupFailure){};assertEquals(before,dump());assertEquals(1,manager.recentSnapshots().size)
    }
    @Test fun interruptionInsideRestoreTransactionRollsBackEveryTable()=runBlocking {
        val id=add();manager.export(uri);val p=preview();repo.updateContent(id,day,"current","",EditScope.SINGLE);val before=dump();cancelAt="insert:tasks"
        try{manager.restore(p.token,true);fail("interruption")}catch(_:CancellationException){};assertEquals(before,dump())
    }
    @Test fun fullRestoreRetainsValidatedLateReminderWithFreshCallbackToken()=runBlocking {
        val id=add();manager.export(uri);val p=preview();val old=db.reminderDao().alarm()!!
        clock.now=Instant.parse("2026-11-03T10:10:00Z");manager.restore(p.token,true)
        val current=db.reminderDao().alarm()!!;assertEquals(id,current.taskId);assertEquals(old.dueAt,current.dueAt);assertNotEquals(old.token,current.token)
        engine.fire(id,day,old.token);assertTrue(notifier.posted.isEmpty());engine.fire(id,day,current.token);assertEquals(1,notifier.posted.size)
    }
    @Test fun expiredBackupCursorDoesNotRestartAnExhaustedRetryWindow()=runBlocking {
        add();manager.export(uri);val p=preview();val old=db.reminderDao().alarm()!!
        clock.now=Instant.ofEpochMilli(old.dueAt+ReminderEngine.LATE_WINDOW+1);manager.restore(p.token,true)
        engine.fire(old.taskId,old.date,old.token);assertTrue(notifier.posted.isEmpty());assertNotEquals(old.token,db.reminderDao().alarm()!!.token)
    }
    @Test fun lateRestoreStillDoesNotReplayAlreadyAcceptedNotification()=runBlocking {
        val id=add();manager.export(uri);val p=preview();val old=db.reminderDao().alarm()!!
        clock.now=Instant.parse("2026-11-03T10:10:00Z");engine.fire(id,day,old.token);assertEquals(1,notifier.posted.size)
        manager.restore(p.token,true);repeat(3){engine.reconcile()};val current=db.reminderDao().alarm()!!;engine.fire(current.taskId,current.date,current.token)
        assertEquals(1,notifier.posted.size);assertTrue(notifier.visible.isEmpty())
    }
    @Test fun activeDayAndHistoryObserversRefreshAfterRawTransactionalRestore()=runBlocking {
        val id=add();val history=add("protected history");repo.setCompleted(history,day,true)
        val completedBefore=repo.observeDay(day).first().first{it.taskId==history}
        manager.export(uri);val p=preview();repo.updateContent(id,day,"current","",EditScope.SINGLE)
        val initial=CompletableDeferred<Unit>();val updated=CompletableDeferred<Unit>();val historyInitial=CompletableDeferred<Unit>();val historyUpdated=CompletableDeferred<Unit>()
        val dayObserver=launch(Dispatchers.Default){repo.observeDay(day).collect{rows->val target=rows.firstOrNull{it.taskId==id};if(target?.title=="current")initial.complete(Unit);if(initial.isCompleted&&target?.title=="source"&&!target.completed)updated.complete(Unit)}}
        val historyObserver=launch(Dispatchers.Default){repo.observeHistory(day,day).collect{rows->val target=rows.firstOrNull{it.taskId==id};if(target?.title=="current"&&rows.any{it.taskId==history&&it.completed})historyInitial.complete(Unit);if(historyInitial.isCompleted&&target?.title=="source"&&!target.completed)historyUpdated.complete(Unit)}}
        try{withTimeout(10000){initial.await();historyInitial.await()};manager.restore(p.token,true);withTimeout(10000){updated.await();historyUpdated.await()};val after=repo.observeDay(day).first().first{it.taskId==history};assertEquals(completedBefore.title,after.title);assertEquals(completedBefore.note,after.note);assertEquals(completedBefore.completedAt,after.completedAt);assertTrue(after.completed)}
        finally{dayObserver.cancelAndJoin();historyObserver.cancelAndJoin()}
    }
}
