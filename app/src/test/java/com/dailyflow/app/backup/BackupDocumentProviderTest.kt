package com.dailyflow.app.backup

import android.app.Application
import android.content.*
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.data.*
import com.dailyflow.app.reminders.*
import java.io.File
import java.io.FileNotFoundException
import java.time.*
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowContentResolver

class BackupTestProvider:ContentProvider() {
    lateinit var file:File;var denyRead=false;var denyWrite=false
    override fun onCreate()=true
    override fun openFile(uri:Uri,mode:String):ParcelFileDescriptor {
        if((mode=="r"&&denyRead)||(mode!="r"&&denyWrite))throw FileNotFoundException("synthetic permission failure")
        return ParcelFileDescriptor.open(file,ParcelFileDescriptor.parseMode(mode))
    }
    override fun getType(uri:Uri)="application/octet-stream"
    override fun query(uri:Uri,projection:Array<out String>?,selection:String?,selectionArgs:Array<out String>?,sortOrder:String?):Cursor?=null
    override fun insert(uri:Uri,values:ContentValues?):Uri?=null
    override fun delete(uri:Uri,selection:String?,selectionArgs:Array<out String>?)=0
    override fun update(uri:Uri,values:ContentValues?,selection:String?,selectionArgs:Array<out String>?)=0
}
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28],application=Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class BackupDocumentProviderTest {
    private val ctx get()=ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db:DailyFlowDatabase;private lateinit var provider:BackupTestProvider;private lateinit var manager:BackupManager
    private val uri=Uri.parse("content://df-backup-document/document/backup.dfbackup")
    @Before fun setup()=runBlocking {
        db=Room.inMemoryDatabaseBuilder(ctx,DailyFlowDatabase::class.java).build()
        db.taskDao().insertTask(TaskEntity("task","content URI","私人备注",LocalDate.of(2030,1,1),createdAt=1,updatedAt=1))
        provider=BackupTestProvider().apply{file=File(ctx.cacheDir,"provider.dfbackup");attachInfo(ctx,ProviderInfo().apply{authority="df-backup-document"})}
        ShadowContentResolver.registerProviderInternal("df-backup-document",provider)
        val scheduler=RecordingScheduler();val notifier=RecordingNotifier();val sync=RestoreSynchronizer(db,File(ctx.filesDir,"sync"),scheduler,notifier,{})
        val engine=ReminderEngine(db,scheduler,notifier,recoverRestore=sync::ready)
        manager=BackupManager(ctx,{db},{engine},{sync},availableBytes={Long.MAX_VALUE})
    }
    @After fun close(){runBlocking{manager.discardPreview()};db.close()}
    @Test fun contentResolverWritesReadsBackAndPreviewsRealContentUri()=runBlocking {
        val receipt=manager.export(uri);assertEquals(provider.file.length(),receipt.bytes);assertEquals(BackupFormat.sha(provider.file),receipt.sha256)
        val p=manager.preview(uri);assertEquals(1L,p.manifest.counts["tasks"])
    }
    @Test fun revokedReadPermissionCannotProduceSuccessfulReceipt()=runBlocking {
        provider.denyRead=true;try{manager.export(uri);fail("read denied")}catch(_:BackupFailure){}
        assertTrue(provider.file.isFile);assertEquals(1,db.taskDao().taskCount())
    }
    @Test fun revokedWritePermissionPreservesDatabaseAndExistingDocument()=runBlocking {
        provider.file.writeText("existing bytes");val before=BackupFormat.sha(provider.file);provider.denyWrite=true
        try{manager.export(uri);fail("write denied")}catch(_:BackupFailure){};assertEquals(before,BackupFormat.sha(provider.file));assertEquals(1,db.taskDao().taskCount())
    }
    @Test fun platformSpaceQueryFallsBackToImmediateFreeBlocksWhenQuotaServiceIsUnavailable() {
        org.robolectric.shadows.ShadowStatFs.registerStats(ctx.filesDir,1024,512,256)
        assertEquals(android.os.StatFs(ctx.filesDir.absolutePath).availableBytes,BackupDiskSpace.available(ctx))
        assertTrue(BackupDiskSpace.available(ctx)>0)
    }
    @Test fun zeroPlatformSpacePreventsWritingAnyDocument()=runBlocking {
        org.robolectric.shadows.ShadowStatFs.registerStats(ctx.filesDir,1024,0,0)
        assertEquals(0L,BackupDiskSpace.available(ctx))
        val scheduler=RecordingScheduler();val notifier=RecordingNotifier();val sync=RestoreSynchronizer(db,File(ctx.filesDir,"zero-space-sync"),scheduler,notifier,{})
        val engine=ReminderEngine(db,scheduler,notifier,recoverRestore=sync::ready)
        val actual=BackupManager(ctx,{db},{engine},{sync})
        try{actual.export(uri);fail("zero space")}catch(_:BackupFailure){}
        assertFalse(provider.file.exists());assertEquals(1,db.taskDao().taskCount())
    }
}
