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
class DamageRescueTest {
    private val ctx get()=ApplicationProvider.getApplicationContext<Context>()
    private lateinit var source:DailyFlowDatabase;private lateinit var archive:File;private lateinit var preview:ImportPreview
    private lateinit var original:File;private lateinit var wal:File;private lateinit var shm:File
    @Before fun start()=runBlocking {
        source=Room.inMemoryDatabaseBuilder(ctx,DailyFlowDatabase::class.java).build()
        source.taskDao().insertTask(TaskEntity("source","救援任务","可恢复的私人备注🙂",LocalDate.of(2030,1,1),sortOrder=-31,createdAt=1,updatedAt=2))
        source.reminderDao().saveRule(ReminderRuleEntity("source",true,600,0))
        val data=File(ctx.cacheDir,"rescue-data.json");val counts=BackupFormat.snapshot(source,data);archive=File(ctx.cacheDir,"incoming.dfbackup");val manifest=BackupFormat.pack(data,archive,counts)
        preview=ImportPreview("source",manifest,archive.length(),BackupFormat.sha(archive))
        original=ctx.getDatabasePath("dailyflow.db");original.parentFile!!.mkdirs();original.writeBytes("DAMAGED DATABASE PRESERVE ORIGINAL\n".repeat(8).toByteArray())
        wal=File(original.path+"-wal").apply{writeBytes("possible WAL evidence".toByteArray())};shm=File(original.path+"-shm").apply{writeBytes("possible SHM evidence".toByteArray())}
    }
    @After fun close(){source.close()}
    private fun hashes()=listOf(original,wal,shm).associate{it.name to BackupFormat.sha(it)}
    private fun pending()=JSONObject(File(ctx.filesDir,"data-rescue/request.json").readText(Charsets.UTF_8))
    private fun queue(){DamageRescue.queue(ctx,archive,preview)}
    private suspend fun rejected(block:suspend()->Unit){try{block();fail("must stop without replacing original")}catch(_:BackupFailure){}}
    @Test fun corruptedDbWalAndShmAreSealedWithoutChangingAnyOriginal()=runBlocking {
        val before=hashes();queue();val result=DamageRescue.perform(ctx,true,freeBytes={Long.MAX_VALUE})
        assertEquals(before,hashes());assertEquals(3,result.originalFilesPreserved);assertEquals(1L,result.tasksRestored);assertNotEquals("dailyflow.db",result.activatedDatabase)
        val sealed=File(ctx.filesDir,"data-rescue").listFiles()!!.single{it.name.startsWith("sealed-")}
        for((name,hash) in before)assertEquals(hash,BackupFormat.sha(File(sealed,name)))
        val db=DailyFlowDatabase.open(ctx);try{assertEquals("可恢复的私人备注🙂",db.taskDao().task("source")!!.note);assertEquals(-31L,db.taskDao().task("source")!!.sortOrder)}finally{db.close()}
    }
    @Test fun rescueRefusesWhileOldProcessStillHoldsDatabase()=runBlocking {
        val before=hashes();queue();rejected{DamageRescue.perform(ctx,false,freeBytes={Long.MAX_VALUE})}
        assertEquals(before,hashes());assertFalse(File(ctx.filesDir,"active-data.json").exists());assertTrue(ActiveDatabase.rescuePending(ctx))
    }
    @Test fun insufficientSpaceLeavesOriginalAndPendingPlanIntact()=runBlocking {
        val before=hashes();queue();rejected{DamageRescue.perform(ctx,true,freeBytes={0})}
        assertEquals(before,hashes());assertFalse(File(ctx.filesDir,"active-data.json").exists());assertTrue(ActiveDatabase.rescuePending(ctx))
    }
    @Test fun failedSealDoesNotCreateOrActivateBlankReplacement()=runBlocking {
        val before=hashes();queue();rejected{DamageRescue.perform(ctx,true,freeBytes={Long.MAX_VALUE}){if(it=="seal-copy")throw IOException("copy failure")}}
        assertEquals(before,hashes());assertFalse(File(ctx.filesDir,"active-data.json").exists());assertTrue(ActiveDatabase.rescuePending(ctx));assertTrue(ctx.databaseList().none{it.startsWith("dailyflow-restored-")})
    }
    @Test fun failedSealCanBeReplacedOnlyWithExplicitNewPlanAndOldEvidenceRemains()=runBlocking {
        queue();val oldId=pending().getString("id");rejected{DamageRescue.perform(ctx,true,freeBytes={Long.MAX_VALUE}){if(it=="seal-copy")throw IOException("copy failure")}}
        DamageRescue.queue(ctx,archive,preview,replaceFailed=true);assertNotEquals(oldId,pending().getString("id"));DamageRescue.perform(ctx,true,freeBytes={Long.MAX_VALUE})
        assertTrue(File(ctx.filesDir,"data-rescue/sealed-$oldId").isDirectory);assertTrue(File(ctx.filesDir,"data-rescue").listFiles()!!.any{it.name.startsWith("previous-request-")})
    }
    @Test fun insertionFailureNeverChangesActivityPointerOrOriginalFiles()=runBlocking {
        val before=hashes();queue();rejected{DamageRescue.perform(ctx,true,freeBytes={Long.MAX_VALUE}){if(it=="insert:tasks")throw IOException("insert failure")}}
        assertEquals(before,hashes());assertFalse(File(ctx.filesDir,"active-data.json").exists());assertTrue(ActiveDatabase.rescuePending(ctx))
        val result=DamageRescue.perform(ctx,true,freeBytes={Long.MAX_VALUE});assertEquals(1L,result.tasksRestored);assertEquals(before,hashes())
    }
    @Test fun crashBeforeActivationReusesVerifiedNewDatabaseOnRetry()=runBlocking {
        val before=hashes();queue();rejected{DamageRescue.perform(ctx,true,freeBytes={Long.MAX_VALUE}){if(it=="before-activation")throw IOException("interrupted")}}
        val name=pending().getString("activationName");assertFalse(File(ctx.filesDir,"active-data.json").exists())
        val result=DamageRescue.perform(ctx,true,freeBytes={Long.MAX_VALUE});assertEquals(name,result.activatedDatabase);assertEquals(before,hashes());assertFalse(ActiveDatabase.rescuePending(ctx))
    }
    @Test fun crashAfterActivationFinishesMarkerWithoutCreatingSecondActiveDatabase()=runBlocking {
        val before=hashes();queue();rejected{DamageRescue.perform(ctx,true,freeBytes={Long.MAX_VALUE}){if(it=="after-activation")throw IOException("interrupted")}}
        val name=pending().getString("activationName");assertEquals(name,ActiveDatabase.selectedName(ctx));assertTrue(ActiveDatabase.rescuePending(ctx))
        val result=DamageRescue.perform(ctx,true,freeBytes={Long.MAX_VALUE});assertEquals(name,result.activatedDatabase);assertEquals(before,hashes());assertEquals(1,ctx.databaseList().count{it.matches(Regex("dailyflow-restored-[0-9a-f]{32}\\.db"))})
    }
    @Test fun corruptQueuedBackupDoesNotTouchOriginalOrInitializeEmptyData()=runBlocking {
        val before=hashes();queue();val file=File(ctx.filesDir,"data-rescue/"+pending().getString("archive"));file.appendText("corruption")
        rejected{DamageRescue.perform(ctx,true,freeBytes={Long.MAX_VALUE})};assertEquals(before,hashes());assertFalse(File(ctx.filesDir,"active-data.json").exists());assertTrue(ActiveDatabase.rescuePending(ctx))
    }
    @Test fun emptyBackupIsNotUsedAsDamageWorkaround()=runBlocking {
        source.taskDao().deleteTask("source");val data=File(ctx.cacheDir,"empty.json");val counts=BackupFormat.snapshot(source,data);val empty=File(ctx.cacheDir,"empty.dfbackup");val m=BackupFormat.pack(data,empty,counts)
        val before=hashes();rejected{DamageRescue.queue(ctx,empty,ImportPreview("empty",m,empty.length(),BackupFormat.sha(empty)))};assertEquals(before,hashes());assertFalse(ActiveDatabase.rescuePending(ctx))
    }
    @Test fun malformedActivePointerIsNeverTreatedAsFreshEmptyInstall()=runBlocking {
        File(ctx.filesDir,"active-data.json").writeText("damaged pointer")
        val before=hashes();rejected{DailyFlowDatabase.open(ctx)};assertEquals(before,hashes())
        queue();val result=DamageRescue.perform(ctx,true,freeBytes={Long.MAX_VALUE});assertEquals(1L,result.tasksRestored);assertEquals(before,hashes())
    }
    @Test fun invalidHeaderIsRejectedBeforeDefaultDatabaseIsOpened()=runBlocking {
        val before=hashes();rejected{DailyFlowDatabase.open(ctx)};assertEquals(before,hashes())
    }
    @Test fun explicitCorruptOpenDoesNotUseAndroidFileDeletingRecovery()=runBlocking {
        val before=hashes();val db=DailyFlowDatabase.open(ctx,"dailyflow.db")
        try{db.openHelper.writableDatabase;fail("invalid database must not open")}catch(_:Exception){}finally{db.close()}
        assertEquals(before,hashes())
    }
    @Test fun validHeaderWithBrokenBtreeIsProbedOnCopyAndOriginalStaysUnchanged()=runBlocking {
        ctx.deleteDatabase("dailyflow.db")
        val healthy=DailyFlowDatabase.open(ctx,"dailyflow.db");healthy.taskDao().insertTask(TaskEntity("old","old","",LocalDate.of(2030,1,1),createdAt=1,updatedAt=1));healthy.close()
        java.io.RandomAccessFile(original,"rw").use{it.seek(100);it.writeByte(0)}
        val before=BackupFormat.sha(original);val db=DailyFlowDatabase.open(ctx,"dailyflow.db")
        try{rejected{db.openHelper.writableDatabase}}finally{db.close()}
        assertEquals(before,BackupFormat.sha(original))
        val seal=File(ctx.filesDir,"data-rescue").listFiles()!!.single{it.name.startsWith("preflight-")}
        assertEquals(before,BackupFormat.sha(File(seal,"dailyflow.db")))
    }
    @Test fun originalChangedImmediatelyBeforeActivationStopsPointerSwitch()=runBlocking {
        queue();rejected{DamageRescue.perform(ctx,true,freeBytes={Long.MAX_VALUE},fault={if(it=="before-activation")original.appendText("external writer")})}
        assertFalse(File(ctx.filesDir,"active-data.json").exists());assertTrue(ActiveDatabase.rescuePending(ctx))
    }
    @Test fun restoredDatabaseCarriesDurableSystemSyncMarkerUntilEngineRefresh()=runBlocking {
        queue();DamageRescue.perform(ctx,true,freeBytes={Long.MAX_VALUE});val db=DailyFlowDatabase.open(ctx)
        try{
            assertEquals("RESTORE_PENDING",db.reminderDao().alarm()!!.state)
            val scheduler=RecordingScheduler();val notifier=RecordingNotifier();var widgets=0
            val sync=RestoreSynchronizer(db,File(ctx.filesDir,"backup-sync"),scheduler,notifier,{widgets++})
            val clock=Clock.fixed(Instant.parse("2030-01-01T07:00:00Z"),ZoneOffset.UTC)
            val engine=ReminderEngine(db,scheduler,notifier,clock,{ZoneOffset.UTC},recoverRestore=sync::ready)
            repeat(2){engine.reconcile()};assertNotEquals("RESTORE_PENDING",db.reminderDao().alarm()!!.state);assertEquals("source",db.reminderDao().alarm()!!.taskId);assertTrue(widgets>0);assertEquals(1,scheduler.active.size)
        }finally{db.close()}
    }
}
