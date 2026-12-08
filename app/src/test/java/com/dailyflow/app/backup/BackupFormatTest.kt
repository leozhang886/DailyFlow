package com.dailyflow.app.backup

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.data.*
import java.io.File
import java.time.LocalDate
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28],application=Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class BackupFormatTest {
    private val context get()=ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db:DailyFlowDatabase
    private lateinit var folder:File
    @Before fun start(){db=Room.inMemoryDatabaseBuilder(context,DailyFlowDatabase::class.java).build();folder=File(context.cacheDir,"format-${java.util.UUID.randomUUID()}").apply{mkdirs()}}
    @After fun close(){db.close()}
    private suspend fun archive():File {
        val data=File(folder,"data-${java.util.UUID.randomUUID()}.json");val counts=BackupFormat.snapshot(db,data)
        return File(folder,"test-${java.util.UUID.randomUUID()}.dfbackup").also{BackupFormat.pack(data,it,counts,Instant.parse("2026-11-03T08:00:00Z"))}
    }
    @Test fun emptyDatabaseRoundTripsAllTenTables()=runBlocking {
        val zip=archive();val read=BackupFormat.unpack(zip,File(folder,"unpacked"));var rows=0
        val counts=BackupFormat.readRows(read.data,read.manifest){_,_->rows++}
        val expected = BackupSchema.v6Tables.map { it.name }.toSet() +
            setOf("personal_day_overrides", "history_adjustment_events")
        assertEquals(16, counts.size)
        assertEquals(expected.associateWith { 0L }, counts)
        assertEquals(0, rows)
        assertEquals(0L, read.manifest.total)
        assertEquals(4, read.manifest.backupFormatVersion)
        assertEquals(7, read.manifest.databaseSchemaVersion)
        assertNull(read.manifest.conflictBundleSha256)
        assertNull(read.conflicts)
    }
    @Test fun unicodeNotesAndLargeSortValuesRemainExact()=runBlocking {
        db.taskDao().insertTask(TaskEntity("unicode","你好🙂","中文\n日本語\tالعربية\\\"",LocalDate.of(2026,11,3),sortOrder=Long.MIN_VALUE,createdAt=1,updatedAt=2))
        val zip=archive();val read=BackupFormat.unpack(zip,File(folder,"unpacked"));var task:List<Any?>?=null
        BackupFormat.readRows(read.data,read.manifest){t,r->if(t.name=="tasks")task=r}
        assertEquals("你好🙂",task!![1]);assertEquals("中文\n日本語\tالعربية\\\"",task!![2]);assertEquals(Long.MIN_VALUE,task!![5]);assertEquals(1L,read.manifest.counts["tasks"])
    }
    @Test fun schemaColumnDefinitionsMatchActualDatabase()=runBlocking {
        val sql=db.openHelper.writableDatabase
        for(t in BackupSchema.tables){val names=mutableSetOf<String>();sql.query("PRAGMA table_info(`${t.name}`)").use{c->while(c.moveToNext())names.add(c.getString(1))};assertEquals(t.columns.map{it.name}.toSet(),names)}
    }
    @Test fun unknownUserTablePreventsSilentPartialBackup()=runBlocking {
        db.openHelper.writableDatabase.execSQL("CREATE TABLE unknown_user_data (id INTEGER)")
        try{archive();fail("must not omit unknown user tables")}catch(_:BackupFailure){}
    }
    @Test fun modifiedDataFailsShaBeforeAnyRowsAreAccepted()=runBlocking {
        val zip=archive();val bytes=zip.readBytes();bytes[bytes.size/2]=(bytes[bytes.size/2].toInt() xor 64).toByte();zip.writeBytes(bytes)
        try{BackupFormat.unpack(zip,File(folder,"unpacked"));fail("corruption")}catch(_:BackupFailure){}
    }
}
