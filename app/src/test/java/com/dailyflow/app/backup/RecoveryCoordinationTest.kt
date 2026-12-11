package com.dailyflow.app.backup

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.data.*
import java.io.File
import java.io.IOException
import java.time.LocalDate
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
class RecoveryCoordinationTest {
    private val ctx get()=isolatedMergeContext(ApplicationProvider.getApplicationContext<Context>(),"coordination")
    private lateinit var source:DailyFlowDatabase;private lateinit var file:File;private lateinit var archive:File;private lateinit var preview:ImportPreview
    @Before fun setup()=runBlocking {
        source=Room.inMemoryDatabaseBuilder(ctx,DailyFlowDatabase::class.java).build();source.taskDao().insertTask(TaskEntity("backup","backup","fixture",LocalDate.of(2030,1,1),createdAt=1,updatedAt=1))
        val data=File(ctx.cacheDir,"source.json");val counts=BackupFormat.snapshot(source,data);archive=File(ctx.cacheDir,"source.dfbackup");val manifest=BackupFormat.pack(data,archive,counts);preview=ImportPreview("test",manifest,archive.length(),BackupFormat.sha(archive))
        file=ctx.getDatabasePath("dailyflow.db");file.parentFile!!.mkdirs();Unit
    }
    @After fun close(){source.close()}
    private fun damaged(){file.writeText("damaged fixture database".repeat(10));File(file.path+"-wal").writeText("unrecovered WAL");File(file.path+"-shm").writeText("SHM evidence")}
    private fun hashes()=listOf("","-wal","-shm").map{File(file.path+it)}.filter{it.isFile}.associate{it.name to BackupFormat.sha(it)}
    private suspend fun reject(block:suspend()->Unit){try{block();fail("unsafe recovery must stop")}catch(_:BackupFailure){}}
    @Test fun coldFlagCannotBypassAnExistingManagedConnection()=runBlocking {
        val live=DailyFlowDatabase.open(ctx,"dailyflow.db")
        try{live.taskDao().insertTask(TaskEntity("live","live","fixture",LocalDate.of(2030,1,1),createdAt=1,updatedAt=1));DamageRescue.queue(ctx,archive,preview);val before=hashes();reject{DamageRescue.perform(ctx,true,freeBytes={Long.MAX_VALUE})};assertEquals(before,hashes());assertFalse(File(ctx.filesDir,"active-data.json").exists())}finally{live.close()}
    }
    @Test fun missingWalEntryInSealManifestCannotBeAccepted()=runBlocking {
        damaged();DamageRescue.queue(ctx,archive,preview);val before=hashes();reject{DamageRescue.perform(ctx,true,freeBytes={Long.MAX_VALUE},fault={if(it=="before-activation")throw IOException("synthetic")})}
        val seal=File(ctx.filesDir,"data-rescue").listFiles()!!.single{it.name.startsWith("sealed-")};val manifest=File(seal,"sealed-manifest.json");val json=JSONObject(manifest.readText());val entries=json.getJSONArray("files");for(i in entries.length()-1 downTo 0)if(entries.getJSONObject(i).getString("name").endsWith("-wal"))entries.remove(i);manifest.writeText(json.toString())
        reject{DamageRescue.perform(ctx,true,freeBytes={Long.MAX_VALUE})};assertEquals(before,hashes());assertTrue(File(seal,"dailyflow.db-wal").isFile);assertFalse(File(ctx.filesDir,"active-data.json").exists())
    }
    @Test fun newJournalAfterSealPreventsActivation()=runBlocking {
        val live=DailyFlowDatabase.open(ctx)
        val scheduler=com.dailyflow.app.reminders.RecordingScheduler();val notifier=com.dailyflow.app.reminders.RecordingNotifier()
        val sync=RestoreSynchronizer(live,File(ctx.filesDir,"backup-sync"),scheduler,notifier)
        val engine=com.dailyflow.app.reminders.ReminderEngine(live,scheduler,notifier,recoverRestore=sync::ready)
        val manager=BackupManager(ctx,{live},{engine},{sync},availableBytes={Long.MAX_VALUE})
        try {
            live.taskDao().insertTask(TaskEntity("current","SYNTHETIC current retained","fixture",LocalDate.of(2030,1,1),createdAt=1,updatedAt=1))
            val p=manager.preview(android.net.Uri.fromFile(archive));assertTrue(manager.restore(p.token,true).activationPending);manager.discardPreview()
        } finally{live.close()}
        val before=hashes()
        var reached=false
        reject{DamageRescue.perform(ctx,true,freeBytes={Long.MAX_VALUE},fault={if(it=="before-activation"){reached=true;File(file.path+"-journal").writeText("external writer appeared")}})}
        assertTrue("must reach the real activation boundary",reached)
        assertEquals(before,hashes());assertTrue(File(file.path+"-journal").isFile);assertFalse(File(ctx.filesDir,"active-data.json").exists())
    }
}
