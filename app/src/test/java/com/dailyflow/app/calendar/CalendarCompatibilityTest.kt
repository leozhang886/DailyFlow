package com.dailyflow.app.calendar

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.backup.*
import com.dailyflow.app.data.*
import com.dailyflow.app.domain.*
import com.dailyflow.app.reminders.*
import com.dailyflow.app.ui.CalendarDataViewModel
import java.io.*
import java.time.*
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.util.zip.ZipFile
import android.util.JsonWriter
import org.json.JSONObject
import org.json.JSONArray
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28],application=Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class CalendarCompatibilityTest {
    private val ctx get()=isolatedMergeContext(ApplicationProvider.getApplicationContext<Context>(),"calendar-compat")
    private val day=LocalDate.of(2040,3,4)
    private val clock=Clock.fixed(day.atStartOfDay(ZoneOffset.UTC).toInstant(),ZoneOffset.UTC)
    private lateinit var db:DailyFlowDatabase
    private val store=androidx.lifecycle.ViewModelStore()
    private fun model(repository:CalendarRepository):CalendarDataViewModel=CalendarDataViewModel(repository,ctx.contentResolver).also{store.put(UUID.randomUUID().toString(),it)}
    @Before fun start(){db=DailyFlowDatabase.open(ctx);Dispatchers.setMain(UnconfinedTestDispatcher())}
    @After fun close(){store.clear();Dispatchers.resetMain();db.close()}
    private fun manager():BackupManager {
        val scheduler=RecordingScheduler();val notifier=RecordingNotifier()
        val sync=RestoreSynchronizer(db,File(ctx.filesDir,"backup-sync"),scheduler,notifier,{})
        val engine=ReminderEngine(db,scheduler,notifier,clock,{ZoneOffset.UTC},recoverRestore=sync::ready)
        return BackupManager(ctx,{db},{engine},{sync},clock=clock,availableBytes={Long.MAX_VALUE})
    }
    private suspend fun complete(m:BackupManager,result:ImportResult)=completeMergedFixture(ctx,db,m,result,clock,
        reopened={db=it},finish={manager().retrySynchronizationResult()})
    private suspend fun restore(m:BackupManager,token:String,confirmed:Boolean)=complete(m,m.restore(token,confirmed))
    private suspend fun merge(m:BackupManager,token:String)=complete(m,m.merge(token))
    /** Frozen V1/schema5 descriptor, synthetic task data, no V6 field masquerades as an old-format field. */
    private fun v5Archive():File {
        val tables=JSONArray();val counts=JSONObject()
        for(t in BackupSchema.v5Tables){
            val rows=JSONArray()
            when(t.name){
                "tasks"->rows.put(JSONArray(listOf("legacy","SYNTHETIC old title","SYNTHETIC old note",day.toEpochDay(),JSONObject.NULL,0L,1L,2L,JSONObject.NULL,0L,7L)))
                "recurrence_rules"->rows.put(JSONArray(listOf("legacy","DAILY",1L,0L,JSONObject.NULL)))
                "task_day_states"->rows.put(JSONArray(listOf("legacy",day.toEpochDay(),1L,12345L)))
            }
            counts.put(t.name,rows.length());tables.put(JSONObject().put("name",t.name).put("columns",JSONArray(t.columns.map{it.name})).put("rows",rows))
        }
        val data=JSONObject().put("tables",tables).toString().toByteArray(Charsets.UTF_8)
        val hash=BackupFormat.digest(ByteArrayInputStream(data))
        val manifest=JSONObject().put("backupFormatVersion",1).put("databaseSchemaVersion",5).put("appVersion","0.9.0-stability-polish").put("versionCode",10)
            .put("createdAt","2040-03-04T00:00:00Z").put("description","SYNTHETIC V1 compatibility fixture").put("recordCounts",counts).put("dataSha256",hash).toString().toByteArray(Charsets.UTF_8)
        val target=File(ctx.cacheDir,"SYNTHETIC-v5-${UUID.randomUUID()}.dfbackup")
        ZipOutputStream(target.outputStream()).use{z->for((n,b) in listOf("manifest.json" to manifest,"data.json" to data,"checksums.sha256" to "$hash  data.json\n${BackupFormat.digest(ByteArrayInputStream(manifest))}  manifest.json\n".toByteArray(Charsets.UTF_8))){z.putNextEntry(ZipEntry(n));z.write(b);z.closeEntry()}}
        return target
    }
    @Test fun legacyV1ManifestRemainsSchemaFiveAndTenTables() {
        val source=v5Archive();val unpack=BackupFormat.unpack(source,File(ctx.cacheDir,"v1-${UUID.randomUUID()}"))
        assertEquals(1,unpack.manifest.backupFormatVersion);assertEquals(5,unpack.manifest.databaseSchemaVersion);assertEquals(10,unpack.manifest.counts.size)
        val names=mutableSetOf<String>();BackupFormat.readRows(unpack.data,unpack.manifest){t,_->names+=t.name};assertEquals(setOf("tasks","recurrence_rules","task_day_states"),names)
    }
    @Test fun legacyPreviewAndMergeNormalizeWithoutChangingInputArchive()=runBlocking {
        val source=v5Archive();val hash=BackupFormat.sha(source);val m=manager()
        try{val p=m.preview(Uri.fromFile(source));assertEquals(5,p.manifest.databaseSchemaVersion);assertEquals(10,p.manifest.counts.size)
            merge(m,p.token);val row=RoomTaskRepository(db,clock).observeDay(day).first().single()
            assertEquals("SYNTHETIC old note",row.note);assertTrue(row.completed);assertEquals(12345L,row.completedAt);assertEquals("LEGACY_CURRENT",row.historyContentOrigin)
            assertEquals(hash,BackupFormat.sha(source));BackupSchema.checkDatabase(db.openHelper.readableDatabase)
        }finally{m.discardPreview()}
    }
    @Test fun legacyFullRestoreIntoEmptyDatabasePreservesCompletion()=runBlocking {
        val source=v5Archive();val m=manager()
        try {
            val preview = m.preview(Uri.fromFile(source))
            assertEquals(1, preview.manifest.backupFormatVersion)
            assertEquals(5, preview.manifest.databaseSchemaVersion)
            restore(m, preview.token, true)
            assertEquals(12345L, RoomTaskRepository(db,clock).observeDay(day).first().single().completedAt)
            assertEquals(1, db.taskDao().dayStateCount())
            assertEquals(7, db.openHelper.readableDatabase.version)
        } finally { m.discardPreview() }
    }
    private fun fixtureFile():File {
        val year=2040;val first=LocalDate.of(year,1,1)
        val value=AnnualCalendar(year,"SYNTHETIC VM",listOf(CalendarSource("SYNTHETIC VM","SYNTHETIC","SYNTHETIC","https://www.gov.cn/synthetic-vm-test","2039-01-01","0".repeat(64))),
            (0 until 366).map{i->val d=first.plusDays(i.toLong());CalendarFileDay(d,if(d.dayOfWeek.value<6)CalendarDayType.NORMAL_WORKDAY else CalendarDayType.NORMAL_REST_DAY,null,null)},true)
        return File(ctx.cacheDir,"SYNTHETIC-vm-${UUID.randomUUID()}.json").apply{writeBytes(CalendarFormat.encode(value))}
    }
    private suspend fun idle(model:CalendarDataViewModel){withTimeout(10000){model.state.filter{!it.busy}.first()}}
    @Test fun realViewModelReadsFilePreviewsAndCommitsOnlyAfterConfirmation()=runBlocking {
        val file=fixtureFile();val repository=CalendarRepository(db,clock,allowSynthetic=true);val model=model(repository)
        model.preview(Uri.fromFile(file));idle(model);assertNotNull(model.state.value.preview);assertNull(db.calendarDao().year(2040))
        model.confirm(false);idle(model);assertNotNull(model.state.value.error);assertNull(db.calendarDao().year(2040))
        model.confirm(true);idle(model);assertNull(model.state.value.error);assertNotNull(db.calendarDao().year(2040));assertNull(model.state.value.preview)
    }
    @Test fun productionViewModelRejectsSyntheticFileWithoutInstallingYear()=runBlocking {
        val model=model(CalendarRepository(db,clock));model.preview(Uri.fromFile(fixtureFile()));idle(model)
        assertNotNull(model.state.value.error);assertNull(model.state.value.preview);assertNull(db.calendarDao().year(2040))
    }
    @Test fun viewModelDoubleClickCommitsOnlyOneRevision()=runBlocking {
        val model=model(CalendarRepository(db,clock,allowSynthetic=true));model.preview(Uri.fromFile(fixtureFile()));idle(model)
        model.confirm(true);model.confirm(true);idle(model);assertEquals(1L,db.calendarDao().year(2040)!!.revision)
    }
    @Test fun rebuiltViewModelLoadsPersistedYearAndSource()=runBlocking {
        val repository=CalendarRepository(db,clock,allowSynthetic=true);val p=repository.preview(fixtureFile().inputStream());repository.import(p.token,true)
        val model=model(CalendarRepository(db,clock,allowSynthetic=true))
        val row=withTimeout(10000){model.installed.filter{!it.loading}.first()}.items.single()
        assertEquals(2040,row.year.year);assertTrue(row.dataset.sourceRefsJson.contains("SYNTHETIC VM"));assertEquals(clock.millis(),row.dataset.importedAt)
    }
    @Test fun originalV1ExpandedLimitIsStillStrictWithValidChecksums() {
        val source=v5Archive();val entries=ZipFile(source).use{z->z.entries().asSequence().associate{it.name to z.getInputStream(it).readBytes()}}
        val padded=ByteArray((BackupFormat.LEGACY_MAX_DATA+1).toInt()){32};entries.getValue("data.json").copyInto(padded)
        val manifest=JSONObject(String(entries.getValue("manifest.json"),Charsets.UTF_8)).put("dataSha256",BackupFormat.digest(ByteArrayInputStream(padded))).toString().toByteArray(Charsets.UTF_8)
        val target=File(ctx.cacheDir,"SYNTHETIC-old-oversize.dfbackup")
        ZipOutputStream(target.outputStream()).use{z->for((name,bytes) in listOf("manifest.json" to manifest,"data.json" to padded,"checksums.sha256" to "${BackupFormat.digest(ByteArrayInputStream(padded))}  data.json\n${BackupFormat.digest(ByteArrayInputStream(manifest))}  manifest.json\n".toByteArray(Charsets.UTF_8))){z.putNextEntry(ZipEntry(name));z.write(bytes);z.closeEntry()}}
        try{BackupFormat.unpack(target,File(ctx.cacheDir,"SYNTHETIC-old-oversize-read"));fail("old-format limit must not be relaxed")}catch(e:BackupFailure){assertTrue(e.explanation,e.explanation.contains("旧版备份内容超过安全上限"))}
    }
    @Test fun validNearly64MiBV1PayloadCanNormalizeAndExportAddedV6Columns()=runBlocking {
        // All values are explicitly synthetic. Fixed-width IDs make the size bound reproducible.
        val note="x".repeat(4000)
        val row=JSONArray(listOf("SYNTHETIC-size-00000","SYNTHETIC",note,day.toEpochDay(),JSONObject.NULL,0L,1L,1L,JSONObject.NULL,0L,0L)).toString()
        val count=((BackupFormat.LEGACY_MAX_DATA-24000)/(row.toByteArray(Charsets.UTF_8).size+1)).toInt()
        db.openHelper.writableDatabase.execSQL("WITH RECURSIVE n(x) AS (SELECT 0 UNION ALL SELECT x+1 FROM n WHERE x<?) INSERT INTO tasks(id,title,note,startDate,sortOrder,createdAt,updatedAt,priority,stateRevision) SELECT printf('SYNTHETIC-size-%05d',x),'SYNTHETIC',?,?,0,1,1,0,0 FROM n",arrayOf(count-1,note,day.toEpochDay()))
        val data=File(ctx.cacheDir,"SYNTHETIC-large-v1-data.json");val counts=linkedMapOf<String,Long>()
        JsonWriter(data.writer(Charsets.UTF_8)).use{w->w.beginObject().name("tables").beginArray()
            for(t in BackupSchema.v5Tables){w.beginObject().name("name").value(t.name).name("columns").beginArray();t.columns.forEach{w.value(it.name)};w.endArray().name("rows").beginArray();var n=0L
                db.openHelper.readableDatabase.query(t.selectSql).use{c->while(c.moveToNext()){w.beginArray();for(v in t.read(c))when(v){null->w.nullValue();is Long->w.value(v);is String->w.value(v);else->error("unexpected fixture value")};w.endArray();n++}}
                counts[t.name]=n;w.endArray().endObject()
            };w.endArray().endObject()
        }
        assertTrue(data.length()<=BackupFormat.LEGACY_MAX_DATA)
        val dataHash=BackupFormat.sha(data)
        val meta=JSONObject().put("backupFormatVersion",1).put("databaseSchemaVersion",5).put("appVersion","0.9.0-stability-polish").put("versionCode",10).put("createdAt","2040-03-04T00:00:00Z").put("description","SYNTHETIC maximal V1 column-expansion fixture").put("recordCounts",JSONObject(counts)).put("dataSha256",dataHash).toString().toByteArray(Charsets.UTF_8)
        val archive=File(ctx.cacheDir,"SYNTHETIC-large-v1.dfbackup")
        ZipOutputStream(archive.outputStream()).use{z->z.putNextEntry(ZipEntry("manifest.json"));z.write(meta);z.closeEntry();z.putNextEntry(ZipEntry("data.json"));data.inputStream().use{it.copyTo(z)};z.closeEntry();z.putNextEntry(ZipEntry("checksums.sha256"));z.write("$dataHash  data.json\n${BackupFormat.digest(ByteArrayInputStream(meta))}  manifest.json\n".toByteArray(Charsets.UTF_8));z.closeEntry()}
        assertTrue(archive.length()<=BackupFormat.LEGACY_MAX_ARCHIVE)
        val m=manager()
        try{
            val p=m.preview(Uri.fromFile(archive));assertEquals(count.toLong(),p.manifest.counts["tasks"])
            assertEquals(1,p.manifest.backupFormatVersion);assertEquals(5,p.manifest.databaseSchemaVersion)
            val current=File(ctx.cacheDir,"SYNTHETIC-large-v4.dfbackup");m.export(Uri.fromFile(current))
            val expanded=BackupFormat.unpack(current,File(ctx.cacheDir,"SYNTHETIC-large-v4-read"))
            assertEquals(4, expanded.manifest.backupFormatVersion)
            assertEquals(7, expanded.manifest.databaseSchemaVersion)
            assertEquals(count.toLong(), expanded.manifest.counts["tasks"])
            assertNull(expanded.conflicts)
            assertTrue(expanded.data.length()>BackupFormat.LEGACY_MAX_DATA)
            assertTrue(expanded.data.length()<=BackupFormat.MAX_DATA)
            val proof=File("build/phase3a1-calendar","v1-size-compatibility.json");proof.parentFile!!.mkdirs();proof.writeText(JSONObject().put("synthetic",true).put("rows",count).put("v1DataBytes",data.length()).put("v4DataBytes",expanded.data.length()).put("v1Sha256",BackupFormat.sha(archive)).put("v4Sha256",BackupFormat.sha(current)).toString())
        }finally{m.discardPreview()}
    }
    @Test fun unknownColumnCannotBeSilentlyOmittedFromBackup()=runBlocking {
        db.openHelper.writableDatabase.execSQL("ALTER TABLE tasks ADD COLUMN unknownHistoricalEvidence TEXT")
        try{BackupFormat.snapshot(db,File(ctx.cacheDir,"SYNTHETIC-unknown-column.json"));fail("unknown columns must remain protected")}catch(e:BackupFailure){assertTrue(e.explanation,e.explanation.contains("未知数据列"))}
    }
    @Test fun restoreMissingCurrentCompletedHistoryStopsWithoutReplacingDatabase()=runBlocking {
        val source=v5Archive();val tasks=RoomTaskRepository(db,clock);val id=tasks.create("SYNTHETIC additional","keep note",day);tasks.setCompleted(id,day,true)
        val before=tasks.observeDay(day).first().single();val m=manager()
        try {
            val p=m.preview(Uri.fromFile(source));restore(m,p.token,true)
            val retained=RoomTaskRepository(db,clock).observeDay(day).first().first{it.taskId==id}
            assertEquals(before.title,retained.title);assertEquals(before.note,retained.note);assertEquals(before.completedAt,retained.completedAt);assertTrue(retained.completed)
            assertNotNull(db.taskDao().task("legacy"));assertTrue(db.taskDao().dayState("legacy",day)!!.completed)
        } finally {m.discardPreview()}
    }

    @Test fun restoreSameHistoryPreservesLongUnicodeAndCompletionTimestamp()=runBlocking {
        val tasks=RoomTaskRepository(db,clock);val id=tasks.create("SYNTHETIC history","测".repeat(4000),day);tasks.setCompleted(id,day,true)
        val before=RoomTaskRepository(db,clock).observeDay(day).first().single();val file=File(ctx.cacheDir,"SYNTHETIC-same-history.dfbackup");val m=manager()
        try{m.export(Uri.fromFile(file));val p=m.preview(Uri.fromFile(file));restore(m,p.token,true);assertEquals(before.title,RoomTaskRepository(db,clock).observeDay(day).first().single().title);assertEquals(before.note,RoomTaskRepository(db,clock).observeDay(day).first().single().note);assertEquals(before.completedAt,RoomTaskRepository(db,clock).observeDay(day).first().single().completedAt)}finally{m.discardPreview()}
    }
    @Test fun fullRestoreReservesFreshCalendarGenerationAndRejectsAnOldAcknowledgement()=runBlocking {
        val repository=CalendarRepository(db,clock,allowSynthetic=true);val preview=repository.preview(fixtureFile().inputStream());repository.import(preview.token,true)
        val original=db.calendarDao().year(2040)!!;val file=File(ctx.cacheDir,"SYNTHETIC-generation.dfbackup");val m=manager()
        try{m.export(Uri.fromFile(file));val stale=original.copy(revision=101,pendingSyncRevision=101);db.calendarDao().saveYear(stale)
            val p=m.preview(Uri.fromFile(file));restore(m,p.token,true);val current=db.calendarDao().year(2040)!!
            assertTrue(current.revision>101);assertEquals(current.revision,current.pendingSyncRevision);CalendarRepository(db,clock,allowSynthetic=true).acknowledge(2040,stale.revision,stale.activeDatasetId)
            assertEquals(current,db.calendarDao().year(2040));CalendarRepository(db,clock,allowSynthetic=true).acknowledge(2040,current.revision,current.activeDatasetId);assertNull(db.calendarDao().year(2040)!!.pendingSyncRevision)
        }finally{m.discardPreview()}
    }
    @Test fun identicalCalendarMergeKeepsLocalImportMetadataAndPendingGeneration()=runBlocking {
        val repository=CalendarRepository(db,clock,allowSynthetic=true);val preview=repository.preview(fixtureFile().inputStream());repository.import(preview.token,true)
        val original=db.calendarDao().year(2040)!!;val data=db.calendarDao().dataset(original.activeDatasetId)!!;val file=File(ctx.cacheDir,"SYNTHETIC-identical-merge.dfbackup");val m=manager()
        try{m.export(Uri.fromFile(file));db.openHelper.writableDatabase.execSQL("UPDATE calendar_datasets SET importedAt=?,archiveSha256=?",arrayOf(data.importedAt+1,"1".repeat(64)))
            val local=original.copy(revision=2,pendingSyncRevision=2);db.calendarDao().saveYear(local)
            val p=m.preview(Uri.fromFile(file));val result=merge(m,p.token);assertEquals(0L,result.conflicts);val active=db.calendarDao().year(2040)!!;assertEquals(local.activeDatasetId,active.activeDatasetId);assertTrue(active.revision>local.revision);assertEquals(active.revision,active.pendingSyncRevision);assertEquals(data.importedAt+1,db.calendarDao().dataset(original.activeDatasetId)!!.importedAt)
        }finally{m.discardPreview()}
    }
    @Test fun newlyMergedYearNeverTrustsAnArchivedAlreadySyncedFlag()=runBlocking {
        val repository=CalendarRepository(db,clock,allowSynthetic=true);val p=repository.preview(fixtureFile().inputStream());repository.import(p.token,true)
        CalendarRepository(db,clock,allowSynthetic=true).acknowledge(2040,1);assertNull(db.calendarDao().year(2040)!!.pendingSyncRevision)
        val file=File(ctx.cacheDir,"SYNTHETIC-new-year-merge.dfbackup");val m=manager()
        try{m.export(Uri.fromFile(file));db.openHelper.writableDatabase.execSQL("DELETE FROM calendar_years");db.openHelper.writableDatabase.execSQL("DELETE FROM calendar_days");db.openHelper.writableDatabase.execSQL("DELETE FROM calendar_datasets")
            val incoming=m.preview(Uri.fromFile(file));merge(m,incoming.token);val current=db.calendarDao().year(2040)!!
            assertTrue(current.revision>1);assertEquals(current.revision,current.pendingSyncRevision);assertEquals(p.datasetId,current.activeDatasetId)
        }finally{m.discardPreview()}
    }
}
