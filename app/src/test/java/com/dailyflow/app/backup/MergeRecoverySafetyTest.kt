package com.dailyflow.app.backup

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.calendar.*
import com.dailyflow.app.data.*
import com.dailyflow.app.domain.*
import com.dailyflow.app.reminders.*
import java.io.File
import java.time.*
import java.util.UUID
import java.util.zip.*
import kotlinx.coroutines.*
import org.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

/** Entirely synthetic records and calendars. Production backup/merge/cold-start paths. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28],application=Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class MergeRecoverySafetyTest {
    private val ctx get()=ApplicationProvider.getApplicationContext<Context>()
    private val day=LocalDate.of(2040,1,2)
    private val clock=Clock.fixed(day.atStartOfDay(ZoneOffset.UTC).toInstant(),ZoneOffset.UTC)
    private lateinit var db:DailyFlowDatabase
    private lateinit var manager:BackupManager
    private lateinit var repo:RoomTaskRepository
    private var failAt:String?=null
    private var free=Long.MAX_VALUE
    private val file get()=File(ctx.cacheDir,"SYNTHETIC-safety.dfbackup")
    private val uri get()=Uri.fromFile(file)
    @Before fun start(){db=DailyFlowDatabase.open(ctx);wire()}
    private fun wire(){
        repo=RoomTaskRepository(db,clock)
        val scheduler=RecordingScheduler();val notifier=RecordingNotifier()
        val sync=RestoreSynchronizer(db,File(ctx.filesDir,"backup-sync"),scheduler,notifier,{},clock)
        val engine=ReminderEngine(db,scheduler,notifier,clock,{ZoneOffset.UTC},recoverRestore=sync::ready)
        manager=BackupManager(ctx,{db},{engine},{sync},clock=clock,availableBytes={free},fault={if(it==failAt)throw java.io.IOException("SYNTHETIC failure at $it")})
    }
    @After fun close(){try{runBlocking{manager.discardPreview()}}finally{db.close()}}
    private suspend fun add(title:String="SYNTHETIC same")=repo.create(title,"SYNTHETIC note",day)
    private suspend fun save(){manager.export(uri)}
    private suspend fun prepare():ImportResult=manager.restore(manager.preview(uri).token,true).also{assertTrue(it.activationPending);assertTrue(it.synchronizationPending)}
    private fun hashes(name:String)=DatabaseFileLifecycle.group(ctx.getDatabasePath(name)).associate{it.name to BackupFormat.sha(it)}
    private suspend fun activate(){
        val old=ActiveDatabase.selectedName(ctx);manager.discardPreview();db.close();val before=hashes(old)
        val result=DamageRescue.perform(ctx,true,freeBytes={free})
        assertEquals(before,hashes(old));assertNotEquals(old,result.activatedDatabase)
        db=DailyFlowDatabase.open(ctx);BackupSchema.checkDatabase(db.openHelper.readableDatabase);wire()
    }
    private fun bundle()=requireNotNull(ConflictPreservation.active(ctx,db.openHelper.databaseName))
    private fun records()=ConflictPreservation.validate(bundle())
    private fun side(table:String,which:String,scope:String?=null):List<List<Any?>> {
        val list=records();val r=(0 until list.length()).map{list.getJSONObject(it)}.first{scope==null || it.getString("scope")==scope}
        val source=r.getJSONObject(which);val folder=File(ctx.cacheDir,"proof-${UUID.randomUUID()}").apply{mkdirs()}
        ZipFile(bundle()).use{z->for(k in listOf("data","manifest")){z.getInputStream(z.getEntry(source.getString(k))).use{input->File(folder,"$k.json").outputStream().use{input.copyTo(it)}}}}
        val result=mutableListOf<List<Any?>>()
        BackupFormat.readRows(File(folder,"data.json"),BackupFormat.readManifest(File(folder,"manifest.json"))){t,row->if(t.name==table)result.add(row)}
        return result
    }
    private suspend fun annual(version:String){
        val start=LocalDate.of(2040,1,1)
        val calendar=AnnualCalendar(2040,version,listOf(CalendarSource("SYNTHETIC","SYNTHETIC","TEST","https://www.gov.cn/synthetic-safety","2039-01-01","0".repeat(64))),
            (0 until 366).map{n->val d=start.plusDays(n.toLong());CalendarFileDay(d,if(d.dayOfWeek.value>=6)CalendarDayType.NORMAL_REST_DAY else CalendarDayType.NORMAL_WORKDAY,null,null)},true)
        val r=CalendarRepository(db,clock,allowSynthetic=true);r.import(r.preview(CalendarFormat.encode(calendar).inputStream()).token,true)
    }
    private fun convertSavedToV1(){
        val decoded=BackupFormat.unpack(file,File(ctx.cacheDir,"v1-source"))
        val all=linkedMapOf<String,List<List<Any?>>>()
        BackupFormat.readRows(decoded.data,decoded.manifest){t,row->all[t.name]=all[t.name].orEmpty()+listOf(row)}
        val tables=JSONArray();val counts=JSONObject()
        for(t in BackupSchema.v5Tables){
            val full=BackupSchema.table(t.name);val rows=JSONArray()
            all[t.name].orEmpty().forEach{row->rows.put(JSONArray(t.columns.map{c->row[full.columns.indexOfFirst{it.name==c.name}]?:JSONObject.NULL}))}
            counts.put(t.name,rows.length());tables.put(JSONObject().put("name",t.name).put("columns",JSONArray(t.columns.map{it.name})).put("rows",rows))
        }
        val data=JSONObject().put("tables",tables).toString().toByteArray(Charsets.UTF_8);val hash=data.inputStream().use(BackupFormat::digest)
        val manifest=JSONObject().put("backupFormatVersion",1).put("databaseSchemaVersion",5).put("appVersion","0.9.0-stability-polish").put("versionCode",10)
            .put("createdAt",clock.instant().toString()).put("description","SYNTHETIC frozen V1").put("recordCounts",counts).put("dataSha256",hash).toString().toByteArray(Charsets.UTF_8)
        ZipOutputStream(file.outputStream()).use{z->for((name,bytes) in listOf("manifest.json" to manifest,"data.json" to data,"checksums.sha256" to "$hash  data.json\n${manifest.inputStream().use(BackupFormat::digest)}  manifest.json\n".toByteArray(Charsets.UTF_8))){z.putNextEntry(ZipEntry(name));z.write(bytes);z.closeEntry()}}
    }
    @Test fun realV1MissingCalendarRetainsCurrentYearAndExtraHistory()=runBlocking{
        val legacy=add("SYNTHETIC legacy");save();convertSavedToV1();val originalHash=BackupFormat.sha(file)
        val current=add("SYNTHETIC extra completed");repo.setCompleted(current,day,true);annual("SYNTHETIC current year")
        val dataset=db.calendarDao().year(2040)!!.activeDatasetId
        val preview=manager.preview(uri);assertEquals(1,preview.manifest.backupFormatVersion);assertEquals(5,preview.manifest.databaseSchemaVersion)
        assertTrue(manager.restore(preview.token,true).activationPending);activate()
        assertNotNull(db.taskDao().task(legacy));assertTrue(db.taskDao().dayState(current,day)!!.completed);assertEquals(clock.millis(),db.taskDao().dayState(current,day)!!.updatedAt)
        assertEquals(dataset,db.calendarDao().year(2040)!!.activeDatasetId);assertEquals(originalHash,BackupFormat.sha(file))
        assertEquals(CalendarDayType.UNKNOWN,CalendarRepository(db).classify(day.plusYears(1)).type)
    }
    @Test fun realV1CompletionAndCurrentExtraCompletionBothSurvive()=runBlocking{
        val legacy=add("SYNTHETIC legacy completed");repo.setCompleted(legacy,day,true);save();convertSavedToV1()
        val extra=add("SYNTHETIC additional history");repo.setCompleted(extra,day,true);prepare();activate()
        assertTrue(db.taskDao().dayState(legacy,day)!!.completed);assertTrue(db.taskDao().dayState(extra,day)!!.completed)
        assertEquals(clock.millis(),db.taskDao().dayState(legacy,day)!!.updatedAt);assertEquals(clock.millis(),db.taskDao().dayState(extra,day)!!.updatedAt)
        assertEquals("SYNTHETIC legacy completed",db.taskDao().task(legacy)!!.title);assertEquals("SYNTHETIC additional history",db.taskDao().task(extra)!!.title)
    }
    @Test fun currentOnlyTaskIsRetained()=runBlocking{save();val id=add();prepare();activate();assertNotNull(db.taskDao().task(id));assertEquals(1,db.taskDao().taskCount())}
    @Test fun backupOnlyTaskIsImported()=runBlocking{val id=add();save();repo.delete(id,day,EditScope.SINGLE);prepare();activate();assertEquals("SYNTHETIC note",db.taskDao().task(id)!!.note)}
    @Test fun identicalStableRecordIsDeduplicated()=runBlocking{val id=add();save();val result=prepare();assertEquals(0L,result.conflicts);activate();assertNotNull(db.taskDao().task(id));assertEquals(1,db.taskDao().taskCount());assertNull(ConflictPreservation.active(ctx,db.openHelper.databaseName))}
    @Test fun sameTitleDifferentIdentityIsNotDeduplicated()=runBlocking{val a=add();save();repo.delete(a,day,EditScope.SINGLE);val b=add();prepare();activate();assertNotEquals(a,b);assertNotNull(db.taskDao().task(a));assertNotNull(db.taskDao().task(b));assertEquals(2,db.taskDao().taskCount())}
    @Test fun completionConflictKeepsBothRawStates()=runBlocking{
        val id=add();db.taskDao().saveDayState(TaskDayStateEntity(id,day,false,10));save();repo.setCompleted(id,day,true);prepare();activate()
        assertTrue(db.taskDao().dayState(id,day)!!.completed)
        assertEquals(1L,side("task_day_states","current").single()[2]);assertEquals(0L,side("task_day_states","incoming").single()[2])
    }
    @Test fun completionTimeConflictKeepsBothTimes()=runBlocking{
        val id=add();repo.setCompleted(id,day,true);save();db.taskDao().saveDayState(TaskDayStateEntity(id,day,true,123456));prepare();activate()
        assertEquals(123456L,db.taskDao().dayState(id,day)!!.updatedAt)
        assertEquals(123456L,side("task_day_states","current").single()[3]);assertEquals(clock.millis(),side("task_day_states","incoming").single()[3])
    }
    @Test fun completedNoteConflictKeepsBothOriginalNotes()=runBlocking{
        val id=add();repo.setCompleted(id,day,true);save();db.openHelper.writableDatabase.execSQL("UPDATE completed_occurrence_snapshots SET note='SYNTHETIC current history'")
        prepare();activate();assertEquals("SYNTHETIC current history",side("completed_occurrence_snapshots","current").single()[3]);assertEquals("SYNTHETIC note",side("completed_occurrence_snapshots","incoming").single()[3])
        db.openHelper.readableDatabase.query("SELECT note FROM completed_occurrence_snapshots").use{assertTrue(it.moveToFirst());assertEquals("SYNTHETIC current history",it.getString(0))}
    }
    @Test fun recurrenceConflictDoesNotCreateSecondActiveSeries()=runBlocking{
        val id=add();db.taskDao().insertRule(RecurrenceRuleEntity(id,Frequency.DAILY,1,0,null));save();db.openHelper.writableDatabase.execSQL("UPDATE recurrence_rules SET interval=2")
        prepare();activate();assertEquals(2L,side("recurrence_rules","current").single()[2]);assertEquals(1L,side("recurrence_rules","incoming").single()[2]);assertEquals(1,db.taskDao().taskCount())
    }
    @Test fun exceptionConflictPreservesBothGraphs()=runBlocking{
        val id=add();db.openHelper.writableDatabase.execSQL("INSERT INTO task_exceptions(taskId,date,deleted,noteOverride,updatedAt,timeOverridden) VALUES(?,?,0,?,10,0)",arrayOf(id,day.toEpochDay(),"SYNTHETIC incoming exception"));save()
        db.openHelper.writableDatabase.execSQL("UPDATE task_exceptions SET noteOverride='SYNTHETIC current exception'");prepare();activate()
        assertEquals("SYNTHETIC current exception",side("task_exceptions","current").single()[4]);assertEquals("SYNTHETIC incoming exception",side("task_exceptions","incoming").single()[4])
    }
    @Test fun annualActivePointerConflictRetainsCurrentAndIncomingProof()=runBlocking{
        annual("SYNTHETIC-v1");save();annual("SYNTHETIC-v2");val current=db.calendarDao().year(2040)!!.activeDatasetId;prepare();activate()
        assertEquals(current,db.calendarDao().year(2040)!!.activeDatasetId);assertNotEquals(side("calendar_years","current").single()[2],side("calendar_years","incoming").single()[2]);assertEquals(366,db.calendarDao().days(current).size)
    }
    @Test fun conflictingRecordsAreIncludedInNextBackup()=runBlocking{
        val id=add("SYNTHETIC backup");save();repo.updateContent(id,day,"SYNTHETIC current","SYNTHETIC current note",EditScope.SINGLE);prepare();activate();val count=records().length();save()
        val decoded=BackupFormat.unpack(file,File(ctx.cacheDir,"export-conflicts"))
        assertEquals(5, decoded.manifest.backupFormatVersion)
        assertEquals(7, decoded.manifest.databaseSchemaVersion)
        val attachment = requireNotNull(decoded.conflicts)
        assertEquals(BackupFormat.sha(attachment), decoded.manifest.conflictBundleSha256)
        assertEquals(count,ConflictPreservation.validate(attachment).length());assertEquals("SYNTHETIC current",side("tasks","current").single()[1]);assertEquals("SYNTHETIC backup",side("tasks","incoming").single()[1])
    }
    @Test fun conflictsSurviveAnotherRestoreAndReopen()=runBlocking{
        val id=add("SYNTHETIC backup");save();repo.updateContent(id,day,"SYNTHETIC current","SYNTHETIC current note",EditScope.SINGLE);prepare();activate();val before=records().toString();save();prepare();activate()
        assertEquals(before,records().toString());assertEquals("SYNTHETIC current",db.taskDao().task(id)!!.title);assertEquals(1,db.taskDao().taskCount())
    }
    @Test fun preparationInterruptionLeavesOriginalReadableAndInputUnchanged()=runBlocking{
        val id=add();save();val inputHash=BackupFormat.sha(file);val token=manager.preview(uri).token;failAt="before-commit"
        try{manager.restore(token,true);fail("must stop")}catch(_:BackupFailure){}
        assertFalse(ActiveDatabase.rescuePending(ctx));assertEquals("SYNTHETIC note",db.taskDao().task(id)!!.note);assertEquals(inputHash,BackupFormat.sha(file));BackupSchema.checkDatabase(db.openHelper.readableDatabase)
    }
    @Test fun lowSpaceStopsBeforeOriginalMutation()=runBlocking{
        val id=add();save();val token=manager.preview(uri).token;free=0
        try{manager.restore(token,true);fail("space")}catch(_:BackupFailure){}
        assertFalse(ActiveDatabase.rescuePending(ctx));assertNotNull(db.taskDao().task(id));BackupSchema.checkDatabase(db.openHelper.readableDatabase)
    }
    @Test fun uncertainWalIsPreservedAndCannotActivate()=runBlocking{
        add();save();prepare();manager.discardPreview();db.close();val old=ctx.getDatabasePath("dailyflow.db");val wal=File(old.path+"-wal").apply{writeText("SYNTHETIC unverified WAL")};val before=hashes("dailyflow.db")
        try{DamageRescue.perform(ctx,true,freeBytes={Long.MAX_VALUE});fail("unverified WAL")}catch(_:BackupFailure){}
        assertEquals(before,hashes("dailyflow.db"));assertTrue(wal.exists());assertTrue(ActiveDatabase.rescuePending(ctx));assertFalse(File(ctx.filesDir,"active-data.json").exists())
    }
    @Test fun sourceChangedAfterPreparationIsNeverSilentlyDropped()=runBlocking{
        add();save();prepare();manager.discardPreview();db.close()
        val original=ctx.getDatabasePath("dailyflow.db")
        android.database.sqlite.SQLiteDatabase.openDatabase(original.path,null,android.database.sqlite.SQLiteDatabase.OPEN_READWRITE).use{it.execSQL("UPDATE tasks SET note='SYNTHETIC external later write'")}
        val before=hashes("dailyflow.db")
        try{DamageRescue.perform(ctx,true,freeBytes={Long.MAX_VALUE});fail("source changed")}catch(_:BackupFailure){}
        assertEquals(before,hashes("dailyflow.db"));assertTrue(ActiveDatabase.rescuePending(ctx));assertFalse(File(ctx.filesDir,"active-data.json").exists())
    }
    @Test fun activationFailureLeavesAllOriginalBytesAndCanRetry()=runBlocking{
        val id=add();save();prepare();manager.discardPreview();db.close();val before=hashes("dailyflow.db")
        try{DamageRescue.perform(ctx,true,freeBytes={Long.MAX_VALUE},fault={if(it=="before-activation")throw java.io.IOException("SYNTHETIC interrupted switch")});fail("injection")}catch(_:BackupFailure){}
        assertEquals(before,hashes("dailyflow.db"));assertTrue(ActiveDatabase.rescuePending(ctx));assertFalse(File(ctx.filesDir,"active-data.json").exists())
        DamageRescue.perform(ctx,true,freeBytes={Long.MAX_VALUE});assertEquals(before,hashes("dailyflow.db"));db=DailyFlowDatabase.open(ctx);wire();assertNotNull(db.taskDao().task(id))
    }
    @Test fun corruptBackupDoesNotReplaceCurrentData()=runBlocking{
        val id=add();save();file.appendBytes(byteArrayOf(1,2,3));java.io.RandomAccessFile(file,"rw").use{it.seek(30);it.write(byteArrayOf(0,0,0,0))}
        try{manager.preview(uri);fail("corrupt backup")}catch(_:BackupFailure){}
        assertFalse(ActiveDatabase.rescuePending(ctx));assertNotNull(db.taskDao().task(id));BackupSchema.checkDatabase(db.openHelper.readableDatabase)
    }
    @Test fun missingBoundConflictStoreBlocksReopenAndExport()=runBlocking{
        val id=add("SYNTHETIC incoming");save();repo.updateContent(id,day,"SYNTHETIC current","current",EditScope.SINGLE);prepare();activate();val store=bundle();assertTrue(store.renameTo(File(store.parentFile,store.name+".SYNTHETIC-quarantine")))
        try{manager.export(Uri.fromFile(File(ctx.cacheDir,"must-not-omit.dfbackup")));fail("missing conflict store")}catch(_:BackupFailure){}
        try{ActiveDatabase.selectedName(ctx);fail("pointer binding")}catch(_:BackupFailure){}
    }
    @Test fun repeatedButtonsCannotQueueConcurrentRecovery()=runBlocking{
        val id=add();save();val token=manager.preview(uri).token
        val results=supervisorScope{listOf(async{runCatching{manager.restore(token,true)}},async{runCatching{manager.restore(token,true)}}).awaitAll()}
        assertEquals(1,results.count{it.isSuccess});assertEquals(1,results.count{it.isFailure});activate();assertNotNull(db.taskDao().task(id));assertEquals(1,db.taskDao().taskCount())
    }
    @Test fun preparedWorkIsNotReportedAsCompletedAndLiveWritesAreBlocked()=runBlocking{
        add();save();val result=prepare();assertTrue(result.activationPending);assertNull(result.syncOutcome)
        try{repo.create("SYNTHETIC too late","",day);fail("pending source must freeze")}catch(_:BackupFailure){}
        activate();assertEquals(1,db.taskDao().taskCount())
    }
    @Test fun isolatedIncomingDeliveryStillPreventsNotificationReplay()=runBlocking{
        val id=add("SYNTHETIC backup delivered")
        db.reminderDao().saveRule(ReminderRuleEntity(id,true,600,0))
        db.reminderDao().saveDelivery(ReminderDeliveryEntity(id,day,1234,"DELIVERED"));save()
        db.openHelper.writableDatabase.execSQL("DELETE FROM reminder_deliveries")
        repo.updateContent(id,day,"SYNTHETIC current active","SYNTHETIC current note",EditScope.SINGLE)
        prepare();activate()
        assertEquals("SYNTHETIC current active",db.taskDao().task(id)!!.title)
        assertEquals("DELIVERED",side("reminder_deliveries","incoming").single()[3])
        assertTrue(side("reminder_deliveries","current").isEmpty())
        assertNotNull("isolated accepted notification must leave a monotonic delivery guard",db.reminderDao().deliveries().singleOrNull{it.taskId==id && it.date==day})
        assertNull(db.reminderDao().snapshot().plan(ReminderKey(id,day),ZoneOffset.UTC))
    }
    @Test fun backupMustNotRecompleteAnOccurrenceExplicitlyUndoneInCurrentData()=runBlocking{
        val id=add();repo.setCompleted(id,day,true);save();repo.setCompleted(id,day,false)
        assertNull(db.taskDao().dayState(id,day))
        prepare();activate()
        assertNull("current undo must remain active; backup completion must be isolated",db.taskDao().dayState(id,day))
        assertTrue(manager.preservedConflicts().any{it.scope=="tasks:$id"})
        assertTrue(side("task_day_states","current").isEmpty())
        assertEquals(1L,side("task_day_states","incoming").single()[2])
    }
    @Test fun legacyPendingPlanWithoutMergeProofCannotEraseCurrentHistory()=runBlocking{
        val backedUp=add("SYNTHETIC old backup");save();repo.delete(backedUp,day,EditScope.SINGLE)
        val current=add("SYNTHETIC current completed history");repo.setCompleted(current,day,true)
        val preview=manager.preview(uri);manager.discardPreview();db.close()
        val before=hashes("dailyflow.db")
        DamageRescue.queue(ctx,file,preview)
        try {DamageRescue.perform(ctx,true,freeBytes={Long.MAX_VALUE});fail("unmerged legacy replacement must not bypass history-first policy")}
        catch(_:BackupFailure){}
        assertEquals(before,hashes("dailyflow.db"));assertTrue(ActiveDatabase.rescuePending(ctx))
        assertFalse(File(ctx.filesDir,"active-data.json").exists())
    }
    @Test fun legacyCompletionCannotOverrideCurrentImplicitIncompleteOccurrence()=runBlocking{
        val id=add("SYNTHETIC current incomplete")
        val source=DailyFlowDatabase.open(ctx,"SYNTHETIC-legacy-state.db")
        try {
            source.taskDao().insertTask(db.taskDao().task(id)!!)
            source.taskDao().saveDayState(TaskDayStateEntity(id,day,true,1234))
            val data=File(ctx.cacheDir,"SYNTHETIC-legacy-state.json")
            val counts=BackupFormat.snapshot(source,data);BackupFormat.pack(data,file,counts,clock.instant())
        } finally{source.close()}
        convertSavedToV1();assertNull(db.taskDao().dayState(id,day))
        prepare();activate()
        assertNull("same task/date is incomplete in current data, even without a stored day-state",db.taskDao().dayState(id,day))
        assertTrue(manager.preservedConflicts().any{it.scope=="tasks:$id"})
        assertEquals(1L,side("task_day_states","incoming").single()[2]);assertTrue(side("task_day_states","current").isEmpty())
    }
}
