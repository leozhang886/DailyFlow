package com.dailyflow.app.calendar

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.data.*
import com.dailyflow.app.domain.*
import com.dailyflow.app.backup.*
import java.io.ByteArrayInputStream
import java.io.File
import java.time.*
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.json.JSONObject
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

/** Every annual date below is SYNTHETIC, never a claim about Chinese official arrangements. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28],application=Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class CalendarDataTest {
    private val ctx get()=ApplicationProvider.getApplicationContext<Context>()
    private val day=LocalDate.of(2040,1,2)
    private val clock=Clock.fixed(day.atStartOfDay(ZoneOffset.UTC).toInstant(),ZoneOffset.UTC)
    private lateinit var db:DailyFlowDatabase
    @Before fun start(){db=Room.inMemoryDatabaseBuilder(ctx,DailyFlowDatabase::class.java).build()}
    @After fun close(){db.close()}
    private fun fixture(year:Int=2040,version:String="SYNTHETIC-v1"):AnnualCalendar {
        val first=LocalDate.of(year,1,1)
        val source=CalendarSource("SYNTHETIC ONLY — not an official calendar","SYNTHETIC TEST","SYNTHETIC-001","https://www.gov.cn/synthetic-test-fixture","2039-01-01","0".repeat(64))
        return AnnualCalendar(year,version,listOf(source),(0 until first.lengthOfYear()).map {offset->
            val date=first.plusDays(offset.toLong());CalendarFileDay(date,if(date.dayOfWeek.value>=6)CalendarDayType.NORMAL_REST_DAY else CalendarDayType.NORMAL_WORKDAY,null,null)
        },true)
    }
    private fun repo(fault:(String)->Unit={}):CalendarRepository=CalendarRepository(db,clock,fault=fault,allowSynthetic=true)
    private fun input(value:AnnualCalendar)=ByteArrayInputStream(CalendarFormat.encode(value))
    private suspend fun install(r:CalendarRepository=repo(),value:AnnualCalendar=fixture()):CalendarImportResult {
        val p=r.preview(input(value));return r.import(p.token,true)
    }
    private fun rejected(block:()->Unit){try{block();fail("must reject")}catch(_:CalendarFailure){}}
    private suspend fun rejectImport(block:suspend()->Unit){try{block();fail("must reject")}catch(_:CalendarFailure){}}
    @Test fun missingYearHasNoWorkOrRestTruthValue()=runBlocking {val c=repo().classify(day);assertEquals(CalendarDayType.UNKNOWN,c.type);assertNull(c.isWorkday);assertNull(c.isRestDay)}
    @Test fun weekdayAndWeekendUseInstalledSyntheticYear()=runBlocking {val r=repo();install(r);for(d in fixture().days){val c=r.classify(d.date);assertEquals(d.date.dayOfWeek.value<6,c.isWorkday);assertEquals(d.date.dayOfWeek.value>=6,c.isRestDay)}}
    @Test fun allExceptionalTypesUseActualStoredDate()=runBlocking {
        val base=fixture();val weekdays=base.days.filter{it.type==CalendarDayType.NORMAL_WORKDAY};val weekend=base.days.first{it.type==CalendarDayType.NORMAL_REST_DAY}
        val changed=mapOf(weekdays[0].date to CalendarDayType.LEGAL_HOLIDAY,weekdays[1].date to CalendarDayType.ADJUSTED_REST_DAY,weekend.date to CalendarDayType.MAKEUP_WORKDAY)
        val value=base.copy(days=base.days.map{if(it.date in changed)it.copy(type=changed.getValue(it.date),holidayName="SYNTHETIC",evidenceRef="0") else it})
        val r=repo();install(r,value);for((date,type) in changed){val c=r.classify(date);assertEquals(type,c.type);assertEquals(type==CalendarDayType.MAKEUP_WORKDAY,c.isWorkday)}
    }
    @Test fun syntheticFilesAreRejectedByProductionParser(){rejected{CalendarFormat.decode(input(fixture()))}}
    @Test fun syntheticStoredYearIsUnknownToProductionClassifier()=runBlocking {install();assertEquals(CalendarDayType.UNKNOWN,CalendarRepository(db,clock).classify(day).type)}
    @Test fun sourceConfirmationRequired()=runBlocking {val r=repo();val p=r.preview(input(fixture()));rejectImport{r.import(p.token,false)};assertNull(db.calendarDao().year(2040))}
    @Test fun normalImportHasCompleteDatesAndProvenance()=runBlocking {val result=install();assertTrue(result.changed);assertEquals(366,db.calendarDao().days(db.calendarDao().year(2040)!!.activeDatasetId).size);assertEquals("SYNTHETIC",db.calendarDao().dataset(db.calendarDao().year(2040)!!.activeDatasetId)!!.reviewStatus)}
    @Test fun sameContentImportIsIdempotent()=runBlocking {val r=repo();install(r);val second=install(r);assertFalse(second.changed);assertEquals(1L,second.revision)}
    @Test fun sameYearVersionUpdatePreservesPreviousDataset()=runBlocking {val r=repo();install(r);val old=db.calendarDao().year(2040)!!;install(r,fixture(version="SYNTHETIC-v2"));assertEquals(2L,db.calendarDao().year(2040)!!.revision);assertNotNull(db.calendarDao().dataset(old.activeDatasetId))}
    @Test fun differentYearsCoexistAndCrossYearDoesNotGuess()=runBlocking {val r=repo();install(r);assertEquals(CalendarDayType.UNKNOWN,r.classify(LocalDate.of(2041,1,1)).type);install(r,fixture(2041));assertNotEquals(CalendarDayType.UNKNOWN,r.classify(LocalDate.of(2041,1,1)).type);assertEquals(365,db.calendarDao().days(db.calendarDao().year(2041)!!.activeDatasetId).size)}
    @Test fun leapDayAndMonthEndArePresent()=runBlocking {val r=repo();install(r);for(s in listOf("2040-02-29","2040-04-30","2040-12-31"))assertNotEquals(CalendarDayType.UNKNOWN,r.classify(LocalDate.parse(s)).type)}
    @Test fun invalidGregorianDateRejected(){val raw=String(CalendarFormat.encode(fixture()),Charsets.UTF_8).replace("2040-01-01","2040-02-30");rejected{CalendarFormat.decode(raw.byteInputStream(),true)}}
    @Test fun incompleteYearRejected(){rejected{CalendarFormat.decode(input(fixture().let{it.copy(days=it.days.dropLast(1))}),true)}}
    @Test fun duplicateDateRejected(){val v=fixture();rejected{CalendarFormat.decode(input(v.copy(days=v.days.dropLast(1)+v.days.first())),true)}}
    @Test fun wrongYearRejected(){rejected{CalendarFormat.decode(input(fixture().copy(year=2041)),true)}}
    @Test fun dayTypeWeekdayConflictRejected(){val v=fixture();val d=v.days.first{it.type==CalendarDayType.NORMAL_WORKDAY};rejected{CalendarFormat.decode(input(v.copy(days=v.days.map{if(it==d)it.copy(type=CalendarDayType.NORMAL_REST_DAY)else it})),true)}}
    @Test fun unknownInsideOfficialCoverageRejected(){val v=fixture();rejected{CalendarFormat.decode(input(v.copy(days=v.days.mapIndexed{i,d->if(i==0)d.copy(type=CalendarDayType.UNKNOWN)else d})),true)}}
    @Test fun missingSourceRejected(){rejected{CalendarFormat.decode(input(fixture().copy(sourceRefs=emptyList())),true)}}
    @Test fun misleadingGovernmentHostRejected(){val v=fixture();rejected{CalendarFormat.decode(input(v.copy(sourceRefs=v.sourceRefs.map{it.copy(url="https://www.gov.cn.evil.example/notice")})),true)}}
    @Test fun checksumMismatchRejected(){val raw=String(CalendarFormat.encode(fixture()),Charsets.UTF_8).replace("SYNTHETIC-v1","SYNTHETIC-v9");rejected{CalendarFormat.decode(raw.byteInputStream(),true)}}
    @Test fun sourceTamperingAlsoChangesChecksum(){val raw=String(CalendarFormat.encode(fixture()),Charsets.UTF_8).replace("SYNTHETIC-001","SYNTHETIC-002");rejected{CalendarFormat.decode(raw.byteInputStream(),true)}}
    @Test fun duplicateJsonKeyRejected(){val raw=String(CalendarFormat.encode(fixture()),Charsets.UTF_8).replaceFirst("\"year\":2040","\"year\":2040,\"year\":2040");rejected{CalendarFormat.decode(raw.byteInputStream(),true)}}
    @Test fun unknownJsonFieldRejected(){val raw=String(CalendarFormat.encode(fixture()),Charsets.UTF_8).replaceFirst("{","{\"unexpected\":true,");rejected{CalendarFormat.decode(raw.byteInputStream(),true)}}
    @Test fun malformedUtf8Rejected(){rejected{CalendarFormat.decode(ByteArrayInputStream(byteArrayOf(0xc3.toByte(),0x28)),true)}}
    @Test fun oversizedFileRejected(){rejected{CalendarFormat.decode(ByteArrayInputStream(ByteArray(CalendarFormat.MAX_BYTES+1)),true)}}
    @Test fun invalidFormatVersionRejected(){val raw=String(CalendarFormat.encode(fixture()),Charsets.UTF_8).replace("\"formatVersion\":1","\"formatVersion\":2");rejected{CalendarFormat.decode(raw.byteInputStream(),true)}}
    @Test fun partialWriteRollsBackToOldYear()=runBlocking {install();val old=db.calendarDao().year(2040);val r=repo{if(it=="calendar-days-written")throw java.io.IOException("SYNTHETIC interruption")};val p=r.preview(input(fixture(version="SYNTHETIC-v2")));try{r.import(p.token,true);fail()}catch(_:java.io.IOException){};assertEquals(old,db.calendarDao().year(2040));assertNull(db.calendarDao().dataset(p.datasetId))}
    @Test fun competingPreviewsCannotOverwriteNewerVersion()=runBlocking {val a=repo();val b=repo();val p=a.preview(input(fixture()));val q=b.preview(input(fixture(version="SYNTHETIC-v2")));a.import(p.token,true);rejectImport{b.import(q.token,true)};assertEquals(p.datasetId,db.calendarDao().year(2040)!!.activeDatasetId)}
    @Test fun sameVersionWithDifferentContentIsAnExplicitConflict()=runBlocking {
        val r=repo();val v=fixture();install(r,v)
        val changed=v.copy(days=v.days.mapIndexed{i,d->if(i==0)d.copy(holidayName="SYNTHETIC changed")else d})
        rejectImport{r.preview(input(changed))};assertEquals(CalendarFormat.contentHash(v),db.calendarDao().year(2040)!!.activeDatasetId)
    }
    @Test fun cancelledTransactionLeavesPreviousVersionUntouched()=runBlocking {
        install();val before=db.calendarDao().year(2040)
        val r=repo{if(it=="calendar-before-commit")throw kotlinx.coroutines.CancellationException("SYNTHETIC cancellation")}
        val p=r.preview(input(fixture(version="SYNTHETIC-v2")))
        try{r.import(p.token,true);fail()}catch(_:kotlinx.coroutines.CancellationException){}
        assertEquals(before,db.calendarDao().year(2040));assertNull(db.calendarDao().dataset(p.datasetId))
    }
    @Test fun inactiveVersionCannotBeReusedForDifferentContent()=runBlocking {
        val r=repo();val original=fixture();install(r,original);install(r,fixture(version="SYNTHETIC-v2"))
        val current=db.calendarDao().year(2040)
        val changed=original.copy(days=original.days.mapIndexed{i,d->if(i==0)d.copy(holidayName="SYNTHETIC changed")else d})
        rejectImport{r.preview(input(changed))};assertEquals(current,db.calendarDao().year(2040));assertNotNull(db.calendarDao().dataset(CalendarFormat.contentHash(original)))
    }
    @Test fun syncAcknowledgementDoesNotInvalidateAnOtherwiseCurrentPreview()=runBlocking {
        val r=repo();install(r);val p=r.preview(input(fixture(version="SYNTHETIC-v2")));r.acknowledge(2040,1)
        assertTrue(r.import(p.token,true).changed)
    }
    @Test fun consumedTokenCannotImportTwice()=runBlocking {val r=repo();val p=r.preview(input(fixture()));r.import(p.token,true);rejectImport{r.import(p.token,true)};assertEquals(1L,db.calendarDao().year(2040)!!.revision)}
    @Test fun staleSyncAcknowledgementDoesNotClearNewGeneration()=runBlocking {val r=repo();install(r);install(r,fixture(version="SYNTHETIC-v2"));r.acknowledge(2040,1);assertEquals(2L,db.calendarDao().year(2040)!!.pendingSyncRevision);r.acknowledge(2040,2);assertNull(db.calendarDao().year(2040)!!.pendingSyncRevision)}
    @Test fun callbackFailureKeepsCommittedDataPending()=runBlocking {val r=CalendarRepository(db,clock,afterCommit={throw java.io.IOException()},allowSynthetic=true);assertTrue(install(r).synchronizationPending);assertNotNull(db.calendarDao().year(2040))}
    @Test fun annualUpdateCannotChangeCompletedContentOrTime()=runBlocking {
        val tasks=RoomTaskRepository(db,clock);val id=tasks.create("original","original note",day,RecurrenceRule(Frequency.DAILY));tasks.setCompleted(id,day,true)
        val before=tasks.observeDay(day).first().single();install();install(value=fixture(version="SYNTHETIC-v2"));val after=tasks.observeDay(day).first().single()
        assertEquals(before,after);assertEquals(clock.millis(),after.completedAt)
    }
    @Test fun clearingLegacySingleDayOverridePreservesCompletedContent()=runBlocking {
        val tasks=RoomTaskRepository(db,clock);val id=tasks.create("SYNTHETIC base","base note",day,RecurrenceRule(Frequency.DAILY))
        db.taskDao().saveException(TaskExceptionEntity(id,day,titleOverride="SYNTHETIC legacy",noteOverride="old note",updatedAt=8L))
        db.taskDao().saveDayState(TaskDayStateEntity(id,day,true,12345L))
        tasks.recoverException(id,day,false)
        val item=tasks.observeDay(day).first().single()
        assertEquals("SYNTHETIC legacy",item.title);assertEquals("old note",item.note);assertEquals(12345L,item.completedAt)
        assertEquals("LEGACY_CURRENT",item.historyContentOrigin);assertNull(db.taskDao().exception(id,day))
    }
    @Test fun seriesAndSingleEditsDoNotOverwriteCompletionSnapshot()=runBlocking {
        val tasks=RoomTaskRepository(db,clock);val id=tasks.create("original","original note",day,RecurrenceRule(Frequency.DAILY));tasks.setCompleted(id,day,true)
        tasks.updateContent(id,day,"new series","new note",EditScope.SERIES);tasks.updateContent(id,day,"single edit","single note",EditScope.SINGLE)
        val row=tasks.observeDay(day).first().single();assertEquals("original",row.title);assertEquals("original note",row.note);assertEquals(clock.millis(),row.completedAt)
    }
    @Test fun stoppingSeriesRetainsHistoryAndCompletedFuture()=runBlocking {
        val tasks=RoomTaskRepository(db,clock);val id=tasks.create("series","note",day.minusDays(1),RecurrenceRule(Frequency.DAILY));tasks.setCompleted(id,day.minusDays(1),true);tasks.setCompleted(id,day.plusDays(2),true)
        tasks.delete(id,day,EditScope.SERIES)
        assertTrue(tasks.observeDay(day).first().isEmpty());assertEquals(1,tasks.observeDay(day.minusDays(1)).first().size);assertEquals(1,tasks.observeDay(day.plusDays(2)).first().size);assertNotNull(db.taskDao().task(id))
    }
    @Test fun completedOneTimeDateCannotBeMovedOrCompletionTimeRewritten()=runBlocking {
        val tasks=RoomTaskRepository(db,clock);val id=tasks.create("original","original note",day);tasks.setCompleted(id,day,true)
        val before=tasks.observeDay(day).first().single();val draft=tasks.loadDraft(id,day,EditScope.SERIES)!!
        try{tasks.updateTask(id,day,draft.copy(date=day.plusDays(1),title="moved"),EditScope.SERIES);fail("completed original date is immutable")}catch(_:IllegalArgumentException){}
        assertEquals(before,tasks.observeDay(day).first().single());assertTrue(tasks.observeDay(day.plusDays(1)).first().isEmpty())
    }
    @Test fun undoneHistorySnapshotIsNotAutomaticallyCascadedOnTaskDelete()=runBlocking {
        val tasks=RoomTaskRepository(db,clock);val id=tasks.create("original","note",day);tasks.setCompleted(id,day,true);tasks.setCompleted(id,day,false)
        val before=db.calendarDao().completed(id,day);tasks.delete(id,day,EditScope.SERIES)
        assertEquals(before,db.calendarDao().completed(id,day));assertNotNull(db.taskDao().task(id));assertEquals(0,db.taskDao().dayStateCount())
    }
    @Test fun calendarAndHistoryRoundTripAllFourteenTables()=runBlocking {
        install();val tasks=RoomTaskRepository(db,clock);val id=tasks.create("history","note",day);tasks.setCompleted(id,day,true)
        val historicalDate = day.minusDays(1)
        assertTrue(CalendarUserRepository(db, clock).setDay(historicalDate, PersonalDayMode.AS_REST_DAY, confirmPast = true))
        val savedOverride = requireNotNull(db.calendarUserDao().day(historicalDate))
        val savedEvent = db.calendarUserDao().events(historicalDate).single()
        val folder=File(ctx.cacheDir,"SYNTHETIC-roundtrip-"+UUID.randomUUID()).apply{mkdirs()};val data=File(folder,"data.json")
        val counts = BackupFormat.snapshot(db,data)
        assertEquals(16, counts.size)
        assertEquals(BackupSchema.v6Tables.map { it.name }.toSet() +
            setOf("personal_day_overrides", "history_adjustment_events"), counts.keys)
        assertEquals(1L, counts["personal_day_overrides"])
        assertEquals(1L, counts["history_adjustment_events"])
        val archive=File(folder,"backup.dfbackup")
        val manifest=BackupFormat.pack(data,archive,counts)
        assertEquals(4, manifest.backupFormatVersion)
        assertEquals(7, manifest.databaseSchemaVersion)
        assertNull(manifest.conflictBundleSha256)
        val unpacked=BackupFormat.unpack(archive,File(folder,"unpacked"));val other=Room.inMemoryDatabaseBuilder(ctx,DailyFlowDatabase::class.java).build()
        try{other.withTransactionForTest {BackupFormat.readRows(unpacked.data,unpacked.manifest){table,row->table.insert(other.openHelper.writableDatabase,row)}}
            BackupSchema.checkDatabase(other.openHelper.readableDatabase)
            assertEquals(db.calendarDao().completed(id,day),other.calendarDao().completed(id,day))
            assertEquals(db.calendarDao().year(2040),other.calendarDao().year(2040))
            assertEquals(savedOverride, other.calendarUserDao().day(historicalDate))
            assertEquals(savedEvent, other.calendarUserDao().events(historicalDate).single())
        }finally{other.close()}
    }
    @Test fun partialAnnualDatabaseIsNotExportedAsValid()=runBlocking {install();db.openHelper.writableDatabase.execSQL("DELETE FROM calendar_days WHERE date=?",arrayOf(LocalDate.of(2040,1,1).toEpochDay()));try{BackupFormat.snapshot(db,File(ctx.cacheDir,"bad-calendar.json"));fail()}catch(_:CalendarFailure){}}
    @Test @Config(sdk=[35]) fun fileReopenPreservesAnnualDataAndClassification()=runBlocking {
        val name="SYNTHETIC-calendar-"+UUID.randomUUID()+".db";db.close();db=DailyFlowDatabase.open(ctx,name);install();val id=db.calendarDao().year(2040)!!.activeDatasetId;db.close();db=DailyFlowDatabase.open(ctx,name)
        assertEquals(id,db.calendarDao().year(2040)!!.activeDatasetId);assertNotEquals(CalendarDayType.UNKNOWN,repo().classify(day).type)
    }
    @Test fun populatedV5MigrationKeepsAllOriginalColumnsAndCompletionTime()=runBlocking {
        val name="SYNTHETIC-v5-"+UUID.randomUUID()+".db";val schema=JSONObject(javaClass.classLoader!!.getResourceAsStream("com.dailyflow.app.data.DailyFlowDatabase/5.json")!!.bufferedReader().readText()).getJSONObject("database")
        val before=mutableMapOf<String,List<List<String?>>>()
        ctx.openOrCreateDatabase(name,Context.MODE_PRIVATE,null).use{old->
            val entities=schema.getJSONArray("entities");for(i in 0 until entities.length()){val e=entities.getJSONObject(i);val table=e.getString("tableName");old.execSQL(e.getString("createSql").replace("$"+"{TABLE_NAME}",table));val indices=e.getJSONArray("indices");for(j in 0 until indices.length())old.execSQL(indices.getJSONObject(j).getString("createSql").replace("$"+"{TABLE_NAME}",table))}
            val setup=schema.getJSONArray("setupQueries");for(i in 0 until setup.length())old.execSQL(setup.getString(i))
            old.execSQL("INSERT INTO tasks(id,title,note,startDate,sortOrder,createdAt,updatedAt,priority,stateRevision) VALUES('old','old title','old note',?,17,11,12,3,41)",arrayOf(day.toEpochDay()))
            old.execSQL("INSERT INTO recurrence_rules VALUES('old','DAILY',1,0,NULL)");old.execSQL("INSERT INTO task_day_states VALUES('old',?,1,12345)",arrayOf(day.toEpochDay()))
            for(table in BackupSchema.v5Tables)before[table.name]=old.rawQuery(table.selectSql,null).use{c->buildList{while(c.moveToNext())add((0 until c.columnCount).map{if(c.isNull(it))null else c.getString(it)})}}
            old.version=5
        }
        db.close();db=DailyFlowDatabase.open(ctx,name);assertEquals(7,db.openHelper.writableDatabase.version)
        for(table in BackupSchema.v5Tables)assertEquals(table.name,before[table.name],db.openHelper.readableDatabase.query(table.selectSql).use{c->buildList{while(c.moveToNext())add((0 until c.columnCount).map{if(c.isNull(it))null else c.getString(it)})}})
        assertNull(db.calendarDao().completed("old",day))
        val repository=RoomTaskRepository(db,clock);val legacy=repository.observeDay(day).first().single();assertEquals(12345L,legacy.completedAt);assertEquals("LEGACY_CURRENT",legacy.historyContentOrigin)
        repository.updateContent("old",day,"changed definition","changed note",EditScope.SERIES)
        val snap=db.calendarDao().completed("old",day)!!;assertEquals(12345L,snap.completedAt);assertEquals("LEGACY_CURRENT",snap.origin);assertEquals("old note",snap.note)
        assertEquals("old note",repository.observeDay(day).first().single().note)
        db.close();db=DailyFlowDatabase.open(ctx,name);assertEquals(snap,db.calendarDao().completed("old",day));assertNull(db.calendarDao().year(2040))
    }
    @Test fun maximumValidV5RowBudgetDoesNotInflateDuringMigrationOrExport()=runBlocking {
        val name="SYNTHETIC-v5-limit-"+UUID.randomUUID()+".db"
        val schema=JSONObject(javaClass.classLoader!!.getResourceAsStream("com.dailyflow.app.data.DailyFlowDatabase/5.json")!!.bufferedReader().readText()).getJSONObject("database")
        ctx.openOrCreateDatabase(name,Context.MODE_PRIVATE,null).use{old->
            val entities=schema.getJSONArray("entities");for(i in 0 until entities.length()){val e=entities.getJSONObject(i);val t=e.getString("tableName");old.execSQL(e.getString("createSql").replace("$"+"{TABLE_NAME}",t));val ix=e.getJSONArray("indices");for(j in 0 until ix.length())old.execSQL(ix.getJSONObject(j).getString("createSql").replace("$"+"{TABLE_NAME}",t))}
            val setup=schema.getJSONArray("setupQueries");for(i in 0 until setup.length())old.execSQL(setup.getString(i))
            old.execSQL("WITH RECURSIVE n(x) AS (SELECT 0 UNION ALL SELECT x+1 FROM n WHERE x<99999) INSERT INTO tasks(id,title,note,startDate,sortOrder,createdAt,updatedAt,priority,stateRevision) SELECT 'SYNTHETIC-limit-'||x,'SYNTHETIC title','SYNTHETIC note',?,x,1,1,0,0 FROM n",arrayOf(day.toEpochDay()))
            old.execSQL("INSERT INTO task_day_states SELECT id,startDate,1,12345 FROM tasks");old.version=5
        }
        db.close();db=DailyFlowDatabase.open(ctx,name)
        val data=File(ctx.cacheDir,"SYNTHETIC-limit-data.json");val counts=BackupFormat.snapshot(db,data)
        assertEquals(BackupFormat.MAX_ROWS,counts.values.sum());assertEquals(100000L,counts["tasks"]);assertEquals(100000L,counts["task_day_states"]);assertEquals(0L,counts["completed_occurrence_snapshots"])
        val proof=File("build/phase3a1-calendar","v5-row-budget.json");proof.parentFile!!.mkdirs();proof.writeText(JSONObject().put("synthetic",true).put("oldRows",200000).put("exportedRows",counts.values.sum()).put("snapshotRows",counts["completed_occurrence_snapshots"]).put("schema",db.openHelper.readableDatabase.version).toString())
    }
    @Test fun cancellationBeforeIoDispatchClosesOwnedInput()=runBlocking {
        var closed=false
        val input=object:ByteArrayInputStream(CalendarFormat.encode(fixture())){override fun close(){closed=true;super.close()}}
        val r=repo();val job=launch(start=kotlinx.coroutines.CoroutineStart.UNDISPATCHED){
            kotlinx.coroutines.currentCoroutineContext().let{it[kotlinx.coroutines.Job]!!.cancel()}
            try{r.preview(input)}catch(_:kotlinx.coroutines.CancellationException){}
        };job.join();assertTrue(closed);assertNull(db.calendarDao().year(2040))
    }
    private fun DailyFlowDatabase.withTransactionForTest(block:()->Unit){val sql=openHelper.writableDatabase;sql.beginTransaction();try{block();sql.setTransactionSuccessful()}finally{sql.endTransaction()}}
}
