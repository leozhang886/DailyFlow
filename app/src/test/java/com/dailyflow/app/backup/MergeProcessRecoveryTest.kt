package com.dailyflow.app.backup

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.data.*
import com.dailyflow.app.domain.EditScope
import com.dailyflow.app.reminders.*
import java.io.File
import java.time.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

/** Source-defined synthetic host directory. Select each method in separate JVM invocations. */
@RunWith(RobolectricTestRunner::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
@Config(sdk=[28],application=Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class MergeProcessRecoveryTest {
    private val root=File("build/merge-process").absoluteFile
    private val ctx get()=object:ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
        override fun getApplicationContext():Context=this
        override fun getFilesDir()=File(root,"f").apply{mkdirs()}
        override fun getCacheDir()=File(root,"c").apply{mkdirs()}
        override fun getDatabasePath(name:String)=File(root,"d/$name").also{it.parentFile!!.mkdirs()}
        override fun databaseList()=File(root,"d").list()?:emptyArray()
    }
    @Test fun aPrepareFrozenMergeAndExit()=runBlocking{
        val context=ctx;assertFalse(File(root,"pid.json").exists())
        val db=DailyFlowDatabase.open(context)
        val day=LocalDate.of(2040,1,2);val clock=Clock.fixed(day.atStartOfDay(ZoneOffset.UTC).toInstant(),ZoneOffset.UTC)
        val scheduler=RecordingScheduler();val notifier=RecordingNotifier();val sync=RestoreSynchronizer(db,File(context.filesDir,"backup-sync"),scheduler,notifier,{},clock)
        val engine=ReminderEngine(db,scheduler,notifier,clock,{ZoneOffset.UTC},recoverRestore=sync::ready)
        val manager=BackupManager(context,{db},{engine},{sync},clock=clock,availableBytes={Long.MAX_VALUE})
        val repo=RoomTaskRepository(db,clock);val id=repo.create("SYNTHETIC backup original","SYNTHETIC backup note",day)
        val archive=File(context.cacheDir,"SYNTHETIC-process.dfbackup");manager.export(Uri.fromFile(archive))
        repo.updateContent(id,day,"SYNTHETIC current original","SYNTHETIC current note",EditScope.SINGLE);repo.setCompleted(id,day,true)
        val result=manager.restore(manager.preview(Uri.fromFile(archive)).token,true);assertTrue(result.activationPending)
        File(root,"pid.json").writeText(JSONObject().put("pid",Round2AuditSupport.pid.substringBefore('@').toLong()).put("taskId",id).put("completedAt",clock.millis()).toString())
        assertTrue(ActiveDatabase.rescuePending(context))
        if(System.getenv("DAILYFLOW_MERGE_HALT")=="86")Runtime.getRuntime().halt(86)
        manager.discardPreview();db.close()
    }
    @Test fun bReopenInNewProcessAndReadBothOriginals()=runBlocking{
        val context=ctx;val metadata=JSONObject(File(root,"pid.json").readText())
        if(System.getenv("DAILYFLOW_MERGE_VERIFY")=="1")assertNotEquals(metadata.getLong("pid"),Round2AuditSupport.pid.substringBefore('@').toLong())
        val source=context.getDatabasePath("dailyflow.db")
        val before=DatabaseFileLifecycle.group(source).associate{it.name to BackupFormat.sha(it)}
        DamageRescue.perform(context,true,freeBytes={Long.MAX_VALUE})
        assertEquals(before,DatabaseFileLifecycle.group(source).associate{it.name to BackupFormat.sha(it)})
        val db=DailyFlowDatabase.open(context)
        try {
            val id=metadata.getString("taskId");assertEquals("SYNTHETIC current original",db.taskDao().task(id)!!.title);assertTrue(db.taskDao().dayState(id,LocalDate.of(2040,1,2))!!.completed)
            assertEquals(metadata.getLong("completedAt"),db.taskDao().dayState(id,LocalDate.of(2040,1,2))!!.updatedAt)
            val bundle=ConflictPreservation.active(context,db.openHelper.databaseName)!!;val records=ConflictPreservation.validate(bundle);assertEquals(1,records.length())
            java.util.zip.ZipFile(bundle).use{z->for((side,title,note) in listOf(Triple("current","SYNTHETIC current original","SYNTHETIC current note"),Triple("incoming","SYNTHETIC backup original","SYNTHETIC backup note"))){
                val text=z.getInputStream(z.getEntry(records.getJSONObject(0).getJSONObject(side).getString("data"))).bufferedReader(Charsets.UTF_8).use{it.readText()}
                val tables=JSONObject(text).getJSONArray("tables");val task=(0 until tables.length()).map{tables.getJSONObject(it)}.single{it.getString("name")=="tasks"}.getJSONArray("rows").getJSONArray(0)
                assertEquals(title,task.getString(1));assertEquals(note,task.getString(2))
            }}
            BackupSchema.checkDatabase(db.openHelper.readableDatabase)
            File(root,"reopened.json").writeText(JSONObject().put("pid",Round2AuditSupport.pid.substringBefore('@').toLong()).put("previousPid",metadata.getLong("pid")).put("originalBytesUnchanged",true).put("conflicts",records.length()).toString())
        } finally{db.close()}
    }
}
