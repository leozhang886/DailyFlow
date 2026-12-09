package com.dailyflow.app.backup

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.data.*
import com.dailyflow.app.domain.*
import com.dailyflow.app.reminders.*
import java.io.File
import java.time.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28],application=Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class BackupEndToEndTest {
    private val ctx get()=ApplicationProvider.getApplicationContext<Context>()
    private val day=LocalDate.of(2030,1,1)
    private val clock=Clock.fixed(Instant.parse("2030-01-01T07:00:00Z"),ZoneOffset.UTC)
    private fun manager(db:DailyFlowDatabase):BackupManager {
        val scheduler=RecordingScheduler();val notifier=RecordingNotifier()
        val sync=RestoreSynchronizer(db,File(ctx.filesDir,"backup-sync"),scheduler,notifier,{})
        val engine=ReminderEngine(db,scheduler,notifier,clock,{ZoneOffset.UTC},recoverRestore=sync::ready)
        return BackupManager(ctx,{db},{engine},{sync},clock=clock,availableBytes={Long.MAX_VALUE})
    }
    private fun stored(db:DailyFlowDatabase)=BackupSchema.tables.associate { t -> t.name to db.openHelper.readableDatabase.query(t.selectSql).use { c -> buildList { while(c.moveToNext())add(t.read(c)) } } }
    private suspend fun historical(version:Int) {
        val name="dailyflow.db"
        val schema=JSONObject(javaClass.classLoader!!.getResourceAsStream("com.dailyflow.app.data.DailyFlowDatabase/$version.json")!!.bufferedReader().use{it.readText()}).getJSONObject("database")
        ctx.openOrCreateDatabase(name,Context.MODE_PRIVATE,null).use{old->
            val entities=schema.getJSONArray("entities")
            for(i in 0 until entities.length()) {val e=entities.getJSONObject(i);val table=e.getString("tableName");old.execSQL(e.getString("createSql").replace("$"+"{TABLE_NAME}",table));val indices=e.getJSONArray("indices");for(j in 0 until indices.length())old.execSQL(indices.getJSONObject(j).getString("createSql").replace("$"+"{TABLE_NAME}",table))}
            val setup=schema.getJSONArray("setupQueries");for(i in 0 until setup.length())old.execSQL(setup.getString(i))
            old.execSQL("INSERT INTO categories VALUES('category','旧分类')")
            old.execSQL("INSERT INTO tasks(id,title,note,startDate,categoryId,sortOrder,createdAt,updatedAt) VALUES('old','历史任务','备注🙂',?,'category',-17,11,12)",arrayOf(day.toEpochDay()))
            old.execSQL("INSERT INTO recurrence_rules VALUES('old','DAILY',2,0,NULL)")
            old.execSQL("INSERT INTO task_day_states VALUES('old',?,1,13)",arrayOf(day.toEpochDay()))
            old.execSQL("INSERT INTO task_exceptions(taskId,date,deleted,titleOverride,noteOverride,updatedAt) VALUES('old',?,0,'单日例外','历史备注',14)",arrayOf(day.plusDays(1).toEpochDay()))
            if(version>=2)old.execSQL("UPDATE tasks SET priority=2,scheduledMinute=601")
            if(version>=3)old.execSQL("UPDATE tasks SET stateRevision=41")
            if(version>=4)old.execSQL("INSERT INTO recurrence_versions VALUES('old',?,'DAILY',2,0,NULL)",arrayOf(day.toEpochDay()))
            if(version>=5){old.execSQL("INSERT INTO reminder_rules VALUES('old',1,600,0)");old.execSQL("INSERT INTO reminder_overrides VALUES('old',?,1,601,0)",arrayOf(day.plusDays(1).toEpochDay()));old.execSQL("INSERT INTO reminder_deliveries VALUES('old',?,15,'DELIVERED')",arrayOf(day.minusDays(1).toEpochDay()))}
            old.version=version
        }
        var db=DailyFlowDatabase.open(ctx,name);val m=manager(db)
        try {
            val before=stored(db);assertEquals(7,db.openHelper.readableDatabase.version)
            val file=File(ctx.cacheDir,"legacy-$version.dfbackup");val uri=Uri.fromFile(file)
            val receipt=m.export(uri);assertEquals(BackupFormat.sha(file),receipt.sha256)
            val p=m.preview(uri)
            assertEquals(1L,p.manifest.counts["tasks"])
            assertEquals(4,p.manifest.backupFormatVersion)
            assertEquals(7,p.manifest.databaseSchemaVersion)
            assertNull(p.manifest.conflictBundleSha256)
            completeMergedFixture(ctx,db,m,m.restore(p.token,true),clock,reopened={db=it},finish={manager(db).retrySynchronizationResult()})
            val after=stored(db)
            for(t in BackupSchema.tables.filter{it.name !in setOf("tasks","reminder_alarm","reminder_deliveries")})assertEquals(t.name,before[t.name],after[t.name])
            if(version>=5)assertEquals(listOf("old",day.minusDays(1).toEpochDay(),15L,"CANCELED"),after.getValue("reminder_deliveries").single())
            val a=before.getValue("tasks").single();val b=after.getValue("tasks").single()
            val revisionIndex=BackupSchema.table("tasks").columns.indexOfFirst{it.name=="stateRevision"}
            assertEquals(a.filterIndexed{i,_->i!=revisionIndex},b.filterIndexed{i,_->i!=revisionIndex});assertTrue((b[revisionIndex] as Long)>(a[revisionIndex] as Long))
            assertEquals(1,m.recentSnapshots().size);BackupSchema.checkDatabase(db.openHelper.readableDatabase)
        }finally{m.discardPreview();db.close()}
    }
    @Test fun populatedRoomV1MigratesExportsAndFullyRestores()=runBlocking{historical(1)}
    @Test fun populatedRoomV2MigratesExportsAndFullyRestores()=runBlocking{historical(2)}
    @Test fun populatedRoomV3MigratesExportsAndFullyRestores()=runBlocking{historical(3)}
    @Test fun populatedRoomV4MigratesExportsAndFullyRestores()=runBlocking{historical(4)}
    @Test fun populatedRoomV5ExportsAndFullyRestores()=runBlocking{historical(5)}
    @Test fun fiveThousandTasksStreamThroughActualDocumentPortAndRestoreExactly()=runBlocking {
        var db=DailyFlowDatabase.open(ctx);val m=manager(db)
        try {
            db.withTransaction {repeat(5000){i->db.taskDao().insertTask(TaskEntity("task-$i","任务$i","多语言🙂 日本語 العربية\n".repeat(8),day,sortOrder=i.toLong(),createdAt=i.toLong(),updatedAt=i.toLong()))}}
            val file=File(ctx.cacheDir,"large.dfbackup");val uri=Uri.fromFile(file);val start=System.nanoTime();var progress=0L
            val receipt=m.export(uri){progress=maxOf(progress,it.records)};assertEquals(5000L,receipt.records);assertTrue(progress>=5000)
            val before=stored(db).getValue("tasks");val p=m.preview(uri);completeMergedFixture(ctx,db,m,m.restore(p.token,true),clock,reopened={db=it},finish={manager(db).retrySynchronizationResult()})
            val after=stored(db).getValue("tasks");val revisionIndex=BackupSchema.table("tasks").columns.indexOfFirst{it.name=="stateRevision"};assertEquals(before.map{r->r.filterIndexed{i,_->i!=revisionIndex}},after.map{r->r.filterIndexed{i,_->i!=revisionIndex}})
            File(ctx.cacheDir,"bulk-metrics.json").writeText(JSONObject().put("tasks",5000).put("compressedBytes",file.length()).put("elapsedMillis",(System.nanoTime()-start)/1_000_000).toString())
        }finally{m.discardPreview();db.close()}
    }
    @Test fun concurrentEditCannotSplitTheSnapshotAcrossTables()=runBlocking {
        val db=Room.inMemoryDatabaseBuilder(ctx,DailyFlowDatabase::class.java).build()
        try {
            db.taskDao().insertTask(TaskEntity("a","before","",day,createdAt=1,updatedAt=1))
            val captured=CountDownLatch(1);val release=CountDownLatch(1);val data=File(ctx.cacheDir,"concurrent.json")
            val snapshot=async(Dispatchers.IO){BackupFormat.snapshot(db,data,progress={table,_->if(table=="tasks"){captured.countDown();assertTrue(release.await(10,TimeUnit.SECONDS))}})}
            assertTrue(captured.await(10,TimeUnit.SECONDS))
            val writer=async(Dispatchers.IO){db.withTransaction{db.openHelper.writableDatabase.execSQL("UPDATE tasks SET title='after' WHERE id='a'");db.taskDao().saveDayState(TaskDayStateEntity("a",day,true,2))}}
            delay(100);assertFalse(writer.isCompleted);release.countDown();val counts=snapshot.await();writer.await()
            val archive=File(ctx.cacheDir,"concurrent.dfbackup");BackupFormat.pack(data,archive,counts);val u=BackupFormat.unpack(archive,File(ctx.cacheDir,"concurrent-unpack"));var title="";var history=0
            BackupFormat.readRows(u.data,u.manifest){t,r->if(t.name=="tasks")title=r[1] as String;if(t.name=="task_day_states")history++}
            assertEquals("before",title);assertEquals(0,history);assertEquals("after",db.taskDao().task("a")!!.title);assertEquals(1,db.taskDao().dayStateCount())
        }finally{db.close()}
    }
    @Test fun cancelledExportDoesNotWriteDocumentOrChangeDatabase()=runBlocking {
        var db=DailyFlowDatabase.open(ctx);val m=manager(db)
        try{db.taskDao().insertTask(TaskEntity("a","original","",day,createdAt=1,updatedAt=1));val before=stored(db);val file=File(ctx.cacheDir,"cancel.dfbackup")
            try{m.export(Uri.fromFile(file)){if(it.stage=="正在生成一致数据快照")throw CancellationException("synthetic cancellation")};fail("cancel")}catch(_:CancellationException){}
            assertFalse(file.exists());assertEquals(before,stored(db));assertTrue(File(ctx.cacheDir,"backup-work").listFiles().orEmpty().isEmpty())
        }finally{m.discardPreview();db.close()}
    }
    @Test fun streamingPlannerMatchesSortedReferenceForManyRecurringTasks() {
        val tasks=(0 until 1000).map{TaskEntity("$it","task","",day,createdAt=1,updatedAt=1)}
        val rules=tasks.map{RecurrenceRuleEntity(it.id,Frequency.DAILY,1,0,null)};val configs=tasks.map{ReminderRuleEntity(it.id,true,600,0)}
        val s=ReminderSnapshot(tasks,rules,emptyList(),emptyList(),emptyList(),configs,emptyList(),emptyList())
        val now=clock.instant();val next=s.next(now,ZoneOffset.UTC)!!;assertEquals("0",next.key.taskId);assertEquals(day,next.key.date)
        val late=now.plusSeconds(4*3600);val due=s.due(late,ZoneOffset.UTC,day,0);assertEquals(1000,due.size);assertEquals(due.first(),next)
    }
}
