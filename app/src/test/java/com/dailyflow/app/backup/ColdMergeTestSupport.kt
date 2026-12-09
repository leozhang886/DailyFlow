package com.dailyflow.app.backup

import android.content.Context
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.reminders.ReminderSyncOutcome
import java.time.Clock
import org.junit.Assert.*

/** Test driver only. Calls real production preparation, close, cold rescue and a second Room open. */
internal suspend fun completeMergedFixture(
    context:Context, old:DailyFlowDatabase, manager:BackupManager, result:ImportResult,
    clock:Clock, reopened:(DailyFlowDatabase)->Unit, finish:suspend()->ReminderSyncOutcome,
):ImportResult {
    assertTrue("preparation is not activation",result.activationPending)
    assertTrue(result.synchronizationPending)
    assertTrue(ActiveDatabase.rescuePending(context))
    val oldName=ActiveDatabase.selectedName(context)
    val paths=java.io.File("build/merge-context/${java.util.UUID.randomUUID()}.json");paths.parentFile!!.mkdirs()
    paths.writeText(org.json.JSONObject().put("sourcePathLength",context.getDatabasePath(oldName).path.length)
        .put("oldWorkingPathLength",context.getDatabasePath("dfbackup-source-check-${"0".repeat(32)}.db").path.length)
        .put("workingPathLength",context.getDatabasePath("dfcheck-${"0".repeat(32)}.db").path.length).toString())
    manager.discardPreview()
    old.close()
    val original=DatabaseFileLifecycle.group(context.getDatabasePath(oldName)).associate{it.name to BackupFormat.sha(it)}
    val receipt=DamageRescue.perform(context,true,freeBytes={Long.MAX_VALUE},clock=clock)
    assertNotEquals(oldName,receipt.activatedDatabase)
    assertEquals("cold activation must retain every original byte",original,DatabaseFileLifecycle.group(context.getDatabasePath(oldName)).associate{it.name to BackupFormat.sha(it)})
    val next=DailyFlowDatabase.open(context)
    BackupSchema.checkDatabase(next.openHelper.readableDatabase)
    reopened(next)
    val outcome=finish()
    return result.copy(activationPending=false,synchronizationPending=!outcome.completed,syncOutcome=outcome)
}

/** A real named database and pointer in its own app-private synthetic root. */
internal fun isolatedMergeContext(base:Context,id:String):Context {
    require(id.matches(Regex("[a-z0-9-]+")))
    val identity=BackupFormat.digest(base.filesDir.absolutePath.byteInputStream()).take(16)
    // Keep native SQLite companion paths below the Windows path ceiling; no OS setting changes.
    val root=java.io.File("build/mctx","$id-$identity").absoluteFile
    return object:android.content.ContextWrapper(base) {
        override fun getApplicationContext():Context=this
        override fun getFilesDir()=java.io.File(root,"files").apply{mkdirs()}
        override fun getCacheDir()=java.io.File(root,"cache").apply{mkdirs()}
        override fun getDatabasePath(name:String)=java.io.File(root,"databases/$name").also{it.parentFile!!.mkdirs()}
        override fun databaseList()=java.io.File(root,"databases").list()?:emptyArray()
    }
}

/** Fresh production Application handles over the same verified files, never a lazy-field reset. */
internal fun freshMergeApplication(base:Context):com.dailyflow.app.DailyFlowApplication {
    val application=com.dailyflow.app.DailyFlowApplication()
    val context=object:android.content.ContextWrapper(base) {
        override fun getApplicationContext():Context=application
    }
    val attach=android.content.ContextWrapper::class.java.getDeclaredMethod("attachBaseContext",Context::class.java)
    attach.isAccessible=true;attach.invoke(application,context);application.onCreate()
    return application
}

internal suspend fun restartMergedApplication(old:com.dailyflow.app.DailyFlowApplication,db:DailyFlowDatabase,manager:BackupManager,result:ImportResult):com.dailyflow.app.DailyFlowApplication {
    assertTrue(result.activationPending);assertTrue(ActiveDatabase.rescuePending(old))
    val name=ActiveDatabase.selectedName(old);manager.discardPreview();db.close()
    val raw=DatabaseFileLifecycle.group(old.getDatabasePath(name)).associate{it.name to BackupFormat.sha(it)}
    DamageRescue.perform(old,true,freeBytes={Long.MAX_VALUE})
    assertEquals(raw,DatabaseFileLifecycle.group(old.getDatabasePath(name)).associate{it.name to BackupFormat.sha(it)})
    assertTrue(ActiveDatabase.retired(old,name))
    val next=freshMergeApplication(old)
    assertFalse(next.databaseWasInitialized)
    assertTrue(next.backups.retrySynchronizationResult().completed)
    return next
}
