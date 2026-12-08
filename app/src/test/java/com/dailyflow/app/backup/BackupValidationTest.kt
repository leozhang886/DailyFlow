package com.dailyflow.app.backup

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.data.*
import java.io.*
import java.security.MessageDigest
import java.time.*
import java.util.UUID
import java.util.zip.*
import kotlinx.coroutines.runBlocking
import org.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28],application=Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class BackupValidationTest {
    private val ctx get()=ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db:DailyFlowDatabase;private lateinit var directory:File;private lateinit var manager:BackupManager
    private lateinit var manifest:JSONObject;private lateinit var data:JSONObject;private var liveReads=0
    @Before fun start()=runBlocking {
        db=Room.inMemoryDatabaseBuilder(ctx,DailyFlowDatabase::class.java).build();directory=File(ctx.cacheDir,"validation-${UUID.randomUUID()}").apply{mkdirs()}
        db.taskDao().insertTask(TaskEntity("a","original","private note",LocalDate.of(2026,11,3),createdAt=1,updatedAt=2))
        val raw=File(directory,"source.json");val counts=BackupFormat.snapshot(db,raw);val base=File(directory,"source.dfbackup");BackupFormat.pack(raw,base,counts,Instant.parse("2026-11-03T00:00:00Z"))
        ZipFile(base).use{zip->manifest=JSONObject(zip.getInputStream(zip.getEntry("manifest.json")).bufferedReader().use{it.readText()});data=JSONObject(raw.readText(Charsets.UTF_8))}
        manager=BackupManager(ctx,{liveReads++;db},{throw AssertionError("preview must not need engine")},{throw AssertionError("preview must not synchronize system")},availableBytes={Long.MAX_VALUE})
    }
    @After fun close(){runBlocking{manager.discardPreview()};db.close()}
    private fun hash(bytes:ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it)}
    private fun zip(entries:List<Pair<String,ByteArray>>):File=File(directory,"${UUID.randomUUID()}.dfbackup").also{file->ZipOutputStream(file.outputStream()).use{z->entries.forEach{(name,body)->z.putNextEntry(ZipEntry(name));z.write(body);z.closeEntry()}}}
    private fun forged(dataBytes:ByteArray=data.toString().toByteArray(Charsets.UTF_8),manifestBytes:ByteArray?=null):File {
        manifest.put("dataSha256",hash(dataBytes));val meta=manifestBytes?:manifest.toString().toByteArray(Charsets.UTF_8)
        val sums="${hash(dataBytes)}  data.json\n${hash(meta)}  manifest.json\n".toByteArray(Charsets.UTF_8)
        return zip(listOf("manifest.json" to meta,"data.json" to dataBytes,"checksums.sha256" to sums))
    }
    private fun taskTable():JSONObject {val tables=data.getJSONArray("tables");return (0 until tables.length()).map{tables.getJSONObject(it)}.single{it.getString("name")=="tasks"}}
    private suspend fun rejected(file:File,word:String?=null){
        try{manager.preview(Uri.fromFile(file));fail("invalid file must not be accepted")}catch(e:BackupFailure){if(word!=null)assertTrue(e.explanation,e.explanation.contains(word))}
        assertEquals(0,liveReads);assertEquals(1,db.taskDao().taskCount());assertEquals("private note",db.taskDao().task("a")!!.note)
    }
    @Test fun validFilePreviewDoesNotTouchCurrentDatabase()=runBlocking {val p=manager.preview(Uri.fromFile(forged()));assertEquals(1L,p.manifest.counts["tasks"]);assertEquals(0,liveReads)}
    @Test fun missingManifestIsRejected()=runBlocking {rejected(zip(listOf("data.json" to data.toString().toByteArray())))}
    @Test fun missingDataIsRejected()=runBlocking {rejected(zip(listOf("manifest.json" to manifest.toString().toByteArray())))}
    @Test fun missingChecksumsIsRejected()=runBlocking {rejected(zip(listOf("manifest.json" to manifest.toString().toByteArray(),"data.json" to data.toString().toByteArray())))}
    @Test fun futureBackupVersionIsRejected() = runBlocking {
        manifest.put("backupFormatVersion", 6)
        rejected(forged(), "格式版本")
        manifest.put("backupFormatVersion", 2)
        rejected(forged(), "数据库备份版本")
    }
    @Test fun unsupportedDatabaseVersionIsRejected() = runBlocking {
        for (schema in listOf(8, 6)) {
            manifest.put("databaseSchemaVersion", schema)
            rejected(forged(), "数据库备份版本")
        }
    }
    @Test fun versionMustBeJsonIntegerNotString()=runBlocking {manifest.put("backupFormatVersion","1");rejected(forged())}
    @Test fun unknownManifestFieldIsNotIgnored()=runBlocking {manifest.put("unknownCriticalSetting",true);rejected(forged(),"未知关键")}
    @Test fun unknownDataFieldIsNotIgnored()=runBlocking {data.put("unknownSettings",JSONObject().put("important",true));rejected(forged())}
    @Test fun unknownColumnIsNotIgnored()=runBlocking {taskTable().getJSONArray("columns").put("unknownColumn");rejected(forged())}
    @Test fun missingColumnIsRejected()=runBlocking {taskTable().getJSONArray("columns").remove(0);rejected(forged())}
    @Test fun duplicatePrimaryKeyIsRejected()=runBlocking {val rows=taskTable().getJSONArray("rows");rows.put(JSONArray(rows.getJSONArray(0).toString()));manifest.getJSONObject("recordCounts").put("tasks",2);rejected(forged())}
    @Test fun danglingForeignKeyIsRejectedBeforePreviewSuccess()=runBlocking {taskTable().getJSONArray("rows").getJSONArray(0).put(4,"missing-category");rejected(forged())}
    @Test fun invalidJsonIsRejectedWithRecomputedChecksums()=runBlocking {rejected(forged("{bad-json".toByteArray()))}
    @Test fun malformedUtf8IsRejectedWithRecomputedChecksums()=runBlocking {rejected(forged(byteArrayOf(0x7b,0x22,0xff.toByte(),0x22,0x7d)))}
    @Test fun recordCountMismatchIsRejected()=runBlocking {manifest.getJSONObject("recordCounts").put("tasks",2);rejected(forged(),"数量")}
    @Test fun declaredRowsBeyondLimitAreRejected()=runBlocking {manifest.getJSONObject("recordCounts").put("tasks",BackupFormat.MAX_ROWS+1);rejected(forged())}
    @Test fun invalidPriorityAndFractionalIntegerAreRejected()=runBlocking {taskTable().getJSONArray("rows").getJSONArray(0).put(9,1.5);rejected(forged())}
    @Test fun nullInRequiredTitleIsRejected()=runBlocking {taskTable().getJSONArray("rows").getJSONArray(0).put(1,JSONObject.NULL);rejected(forged())}
    @Test fun oversizedIndividualStringStopsBoundedReader()=runBlocking {taskTable().getJSONArray("rows").getJSONArray(0).put(2,"x".repeat(BackupFormat.MAX_STRING+100));rejected(forged(),"文本过长")}
    @Test fun duplicateManifestKeysAreRejected()=runBlocking {
        val bytes=data.toString().toByteArray();manifest.put("dataSha256",hash(bytes));val duplicate=manifest.toString().replaceFirst("{","{\"backupFormatVersion\":1,")
        rejected(forged(bytes,duplicate.toByteArray()),"字段重复")
    }
    @Test fun zipTraversalAndAbsoluteEntriesAreRejected()=runBlocking {
        for(name in listOf("../data.json","/data.json","C:/data.json","data.json/"))rejected(zip(listOf(name to byteArrayOf(1))))
        assertFalse(File(directory.parentFile,"data.json").exists())
    }
    @Test fun duplicateZipEntriesAreRejected()=runBlocking {
        val original=zip(listOf("manifest.json" to byteArrayOf(1),"manifest.jsox" to byteArrayOf(1),"data.json" to byteArrayOf(1),"checksums.sha256" to byteArrayOf(1)))
        val old="manifest.jsox".toByteArray();val replacement="manifest.json".toByteArray();val bytes=original.readBytes()
        for(i in 0..bytes.size-old.size)if(old.indices.all{bytes[i+it]==old[it]})replacement.copyInto(bytes,i)
        original.writeBytes(bytes);rejected(original)
    }
    @Test fun centralDirectoryCrcDisagreementIsRejected()=runBlocking {
        val file=forged();val bytes=file.readBytes();var changed=false
        for(i in 0 until bytes.size-24)if(bytes[i]==0x50.toByte()&&bytes[i+1]==0x4b.toByte()&&bytes[i+2]==1.toByte()&&bytes[i+3]==2.toByte()){bytes[i+16]=(bytes[i+16].toInt() xor 1).toByte();changed=true;break}
        assertTrue(changed);file.writeBytes(bytes);rejected(file,"CRC")
    }
    @Test fun oversizedArchiveIsRejectedBeforeParsing()=runBlocking {val file=File(directory,"oversized.dfbackup");RandomAccessFile(file,"rw").use{it.setLength(BackupFormat.MAX_EXTENDED_ARCHIVE+1)};rejected(file,"上限")}
    @Test fun expandedZipLimitIsEnforcedEvenWithFalseCentralSize()=runBlocking {
        val file=File(directory,"bomb.dfbackup")
        ZipOutputStream(file.outputStream()).use{z->
            z.putNextEntry(ZipEntry("data.json"));val block=ByteArray(65536){32};repeat((BackupFormat.MAX_DATA/block.size).toInt()){z.write(block)};z.write(32);z.closeEntry()
            for(name in listOf("manifest.json","checksums.sha256")){z.putNextEntry(ZipEntry(name));z.write(1);z.closeEntry()}
        }
        val bytes=file.readBytes();for(i in 0 until bytes.size-28)if(bytes[i]==0x50.toByte()&&bytes[i+1]==0x4b.toByte()&&bytes[i+2]==1.toByte()&&bytes[i+3]==2.toByte()){for(j in 24..27)bytes[i+j]=0;break};file.writeBytes(bytes)
        rejected(file,"上限")
    }
}
