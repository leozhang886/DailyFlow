package com.dailyflow.app.backup

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.data.*
import com.dailyflow.app.domain.*
import com.dailyflow.app.reminders.*
import java.io.*
import java.time.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.*
import kotlinx.coroutines.*
import org.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import org.junit.rules.TestName
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.FUNCTION)
annotation class AuditCase(val purpose:String,val data:String,val expected:String)

@RunWith(RobolectricTestRunner::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
@Config(sdk=[28],application=Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class AuditBackupSafetyTest {
    @get:Rule val testName=TestName()
    private val ctx get()=ApplicationProvider.getApplicationContext<Context>()
    private val day=LocalDate.of(2030,1,1)
    private val clock=MutableReminderClock(Instant.parse("2030-01-01T07:00:00Z"))
    private lateinit var db:DailyFlowDatabase;private lateinit var manager:BackupManager;private lateinit var engine:ReminderEngine;private lateinit var sync:RestoreSynchronizer
    private val scheduler=RecordingScheduler();private val notifier=RecordingNotifier()
    private var failAt:String?=null;private var cancelAt:String?=null;private var failSchedule=false;private var failWidgets=false;private var widgets=0
    private val archive get()=File(ctx.cacheDir,"audit.dfbackup")
    private val uri get()=Uri.fromFile(archive)
    private val out get()=File(System.getProperty("user.dir"),"build/audit-evidence-confirmation/${testName.methodName}").apply{mkdirs()}
    @Before fun setup()=runBlocking {db=if(testName.methodName.startsWith("e")||testName.methodName.startsWith("z"))Room.inMemoryDatabaseBuilder(ctx,DailyFlowDatabase::class.java).build() else DailyFlowDatabase.open(ctx);wire();seed()}
    private fun wire(){
        val port=object:ReminderScheduler by scheduler {override fun schedule(alarm:ReminderAlarmEntity,atMillis:Long):String{if(failSchedule)throw IOException("audit scheduler unavailable");return scheduler.schedule(alarm,atMillis)}}
        sync=RestoreSynchronizer(db,File(ctx.filesDir,"backup-sync"),port,notifier,{if(failWidgets)throw IOException("audit widget unavailable");widgets++},clock)
        engine=ReminderEngine(db,port,notifier,clock,{ZoneOffset.UTC},recoverRestore=sync::ready)
        manager=BackupManager(ctx,{db},{engine},{sync},clock=clock,availableBytes={Long.MAX_VALUE},fault={if(it==failAt)throw IOException("audit write failure");if(it==cancelAt)throw CancellationException("audit interruption")})
    }
    private suspend fun seed(){
        db.withTransaction {
            val sql=db.openHelper.writableDatabase
            sql.execSQL("INSERT INTO categories VALUES('c','分类🙂')")
            db.taskDao().insertTask(TaskEntity("a","中文🙂 العربية","line1\n日本語\\\"",day,"c",-11,17,18))
            db.taskDao().insertRule(RecurrenceRuleEntity("a",Frequency.DAILY,1,0,null))
            db.taskDao().insertVersion(RecurrenceVersionEntity("a",day.plusDays(7),Frequency.DAILY,2,0,null))
            db.taskDao().saveDayState(TaskDayStateEntity("a",day,false,19))
            sql.execSQL("INSERT INTO task_exceptions(taskId,date,deleted,titleOverride,noteOverride,updatedAt,timeOverridden) VALUES('a',?,0,'例外','exception note',20,0)",arrayOf(day.plusDays(1).toEpochDay()))
            db.reminderDao().saveRule(ReminderRuleEntity("a",true,600,0))
            db.reminderDao().saveOverride(ReminderOverrideEntity("a",day.plusDays(1),true,610,0))
            db.reminderDao().saveDelivery(ReminderDeliveryEntity("deleted",day.minusDays(1),21,"CANCELED"))
        };engine.reconcile()
    }
    private fun dump()=BackupSchema.tables.associate{t->t.name to db.openHelper.readableDatabase.query(t.selectSql).use{c->buildList{while(c.moveToNext())add(t.columns.mapIndexed{i,col->if(c.isNull(i))null else if(col.integer)c.getLong(i) else c.getString(i)})}}}
    private fun userRows()=dump().filterKeys{it!="reminder_alarm"}.mapValues{(name,rows)->if(name=="tasks")rows.map{r->r.filterIndexed{i,_->BackupSchema.table("tasks").columns[i].name!="stateRevision"}}else rows}
    private suspend fun saved():ImportPreview{manager.export(uri);return manager.preview(uri)}
    private suspend fun emptyLive(){db.withTransaction{for(t in BackupSchema.tables.asReversed())db.openHelper.writableDatabase.execSQL("DELETE FROM `${t.name}`")}}
    private suspend fun reject(block:suspend()->Unit){try{block();fail("audit expected safe rejection")}catch(_:BackupFailure){}}
    private fun decoded(file:File=archive):Map<String,List<List<Any?>>> {val u=BackupFormat.unpack(file,File(ctx.cacheDir,"read-${java.util.UUID.randomUUID()}"));val rows=BackupSchema.tablesFor(u.manifest.databaseSchemaVersion).associate{it.name to mutableListOf<List<Any?>>()}.toMutableMap();BackupFormat.readRows(u.data,u.manifest){t,r->rows.getOrPut(t.name){mutableListOf()}.add(r)};return rows}
    private fun zip(entries:Map<String,ByteArray>):File=File(ctx.cacheDir,"forged-${java.util.UUID.randomUUID()}.dfbackup").also{f->ZipOutputStream(f.outputStream()).use{z->entries.forEach{(n,b)->z.putNextEntry(ZipEntry(n));z.write(b);z.closeEntry()}}}
    private fun entries():Map<String,ByteArray> = ZipFile(archive).use{z->z.entries().asSequence().associate{it.name to z.getInputStream(it).readBytes()}}
    // New restore contract: observe the activated file only after a real close and cold-start switch.
    private suspend fun complete(result:ImportResult)=completeMergedFixture(ctx,db,manager,result,clock,
        reopened={db=it;wire()},finish={if(cancelAt=="after-commit")throw CancellationException("SYNTHETIC stop after cold commit before synchronization") else engine.retrySynchronizationReport(sync::pendingState)})
    private suspend fun restore(token:String,confirmed:Boolean)=complete(manager.restore(token,confirmed))
    private suspend fun merge(token:String)=complete(manager.merge(token))
    @After fun evidence()=runBlocking {
        try{out.resolve("database-final.json").writeText(JSONObject(dump()).toString(),Charsets.UTF_8)}catch(_:Exception){}
        val method=this@AuditBackupSafetyTest.javaClass.getMethod(testName.methodName);val info=method.getAnnotation(AuditCase::class.java)
        out.resolve("case.json").writeText(JSONObject().put("name",testName.methodName).put("purpose",info.purpose).put("data",info.data).put("expected",info.expected).put("execution","Real BackupManager/Room native SQLite; JUnit determines PASS or FAIL").toString(),Charsets.UTF_8)
        try{manager.discardPreview()}finally{db.close()}
    }

    @Test @AuditCase("十表完整与特殊字符","十表各1行，Unicode、负排序和墓碑","十表10行逐值一致")
    fun a01_allTenTablesAndUnicodeRoundTrip()=runBlocking {val before=dump();val p=saved();assertEquals(10L,p.manifest.total);assertEquals(before,decoded())}

    @Test @AuditCase("并发完成不撕裂快照","导出tasks后暂停，另一事务完成任务","导出旧完成状态，写入等待并随后生效")
    fun a02_concurrentCompletionWaitsForSnapshot()=runBlocking {
        val gate=CountDownLatch(1);val release=CountDownLatch(1);val data=File(ctx.cacheDir,"snapshot.json")
        val backup=async(Dispatchers.IO){BackupFormat.snapshot(db,data,progress={t,_->if(t=="tasks"){gate.countDown();check(release.await(10,TimeUnit.SECONDS))}})}
        assertTrue(gate.await(10,TimeUnit.SECONDS));val writer=async(Dispatchers.IO){engine.mutate{RoomTaskRepository(db,clock).setCompleted("a",day,true)}}
        try{delay(100);assertFalse(writer.isCompleted)}finally{release.countDown()};val counts=backup.await();writer.await();BackupFormat.pack(data,archive,counts)
        assertEquals(0L,decoded().getValue("task_day_states").single()[2]);assertTrue(db.taskDao().dayState("a",day)!!.completed)
    }
    @Test @AuditCase("并发改规则和提醒的一致时点","tasks后暂停，原子更新interval和minute","备份全部旧值，当前库全部新值")
    fun a03_concurrentRuleAndReminderStayConsistent()=runBlocking {
        val gate=CountDownLatch(1);val release=CountDownLatch(1);val data=File(ctx.cacheDir,"snapshot.json")
        val backup=async(Dispatchers.IO){BackupFormat.snapshot(db,data,progress={t,_->if(t=="tasks"){gate.countDown();check(release.await(10,TimeUnit.SECONDS))}})}
        assertTrue(gate.await(10,TimeUnit.SECONDS));val writer=async(Dispatchers.IO){db.withTransaction{db.openHelper.writableDatabase.execSQL("UPDATE recurrence_rules SET interval=3");db.openHelper.writableDatabase.execSQL("UPDATE reminder_rules SET minute=800")}}
        try{delay(100);assertFalse(writer.isCompleted)}finally{release.countDown()};val counts=backup.await();writer.await();BackupFormat.pack(data,archive,counts)
        val snapshot=decoded();assertEquals(1L,snapshot.getValue("recurrence_rules").single()[2]);assertEquals(600L,snapshot.getValue("reminder_rules").single()[2]);assertEquals(800,db.reminderDao().rule("a")!!.minute)
    }
    @Test @AuditCase("同一管理器并发导出","两个不同文档URI","两个有效备份且不互删临时文件")
    fun a04_parallelExportsBothValidate()=runBlocking {val other=File(ctx.cacheDir,"second.dfbackup");val results=awaitAll(async(Dispatchers.Default){manager.export(uri)},async(Dispatchers.Default){manager.export(Uri.fromFile(other))});assertEquals(listOf(10L,10L),results.map{it.records});assertEquals(decoded(),decoded(other))}
    @Test @AuditCase("导出取消释放事务与互斥","快照阶段抛CancellationException再导出","当前库不变且下一次导出成功")
    fun a05_cancelledExportCanBeRetried()=runBlocking {val before=dump();try{manager.export(uri){if(it.records>0)throw CancellationException("audit cancel")};fail()}catch(_:CancellationException){};assertEquals(before,dump());assertEquals(10L,manager.export(uri).records)}

    @Test @AuditCase("三次连续合并","清空目标后同一预览合并三次","只新增9行，后两次无新增无冲突")
    fun b01_tripleImportIsIdempotent()=runBlocking {val p=saved();emptyLive();val first=merge(p.token);val rows=userRows();val second=merge(manager.preview(uri).token);val third=merge(manager.preview(uri).token);assertEquals(9L,first.added);assertEquals(0L,second.added+third.added+second.conflicts+third.conflicts);assertEquals(9L,third.existing);assertEquals(rows,userRows())}
    @Test @AuditCase("并发重复合并","空目标，两协程同token","新增合计9行，外键有效且无重复")
    fun b02_parallelImportHasOneLogicalInsert()=runBlocking {
        val p=saved();emptyLive()
        val attempts=supervisorScope{listOf(async(Dispatchers.Default){runCatching{manager.merge(p.token)}},async(Dispatchers.Default){runCatching{manager.merge(p.token)}}).awaitAll()}
        assertEquals(1,attempts.count{it.isSuccess});assertEquals(1,attempts.count{it.isFailure})
        val result=complete(attempts.single{it.isSuccess}.getOrThrow())
        assertEquals(9L,result.added);assertEquals(1,db.taskDao().taskCount());BackupSchema.checkDatabase(db.openHelper.readableDatabase)
    }

    @Test @AuditCase("不同日期重复任务关联","规则版本、明日例外和提醒","合并后日期及taskId关联保持")
    fun b03_recurrenceDatesRemainAssociated()=runBlocking {val p=saved();emptyLive();merge(p.token);assertEquals(day.plusDays(1),db.taskDao().exception("a",day.plusDays(1))!!.date);assertEquals(day.plusDays(7),db.taskDao().versions("a").single().effectiveFrom);assertEquals(day.plusDays(1),db.reminderDao().overrides().single().date)}
    @Test @AuditCase("分类ID冲突传播","同分类ID改名，其他传入图相同","分类及整个当前任务图不被覆盖")
    fun b04_categoryCollisionSkipsIncomingGraph()=runBlocking {val p=saved();db.openHelper.writableDatabase.execSQL("UPDATE categories SET name='current category'");val before=userRows();val result=merge(p.token);assertTrue(result.conflicts>=8);assertEquals(before,userRows());assertTrue(result.explanations.isNotEmpty())}
    @Test @AuditCase("规则关联冲突","同taskId的interval不同","保留当前规则与任务图")
    fun b05_ruleCollisionDoesNotOverwrite()=runBlocking {val p=saved();db.openHelper.writableDatabase.execSQL("UPDATE recurrence_rules SET interval=4");val before=userRows();assertTrue(merge(p.token).conflicts>0);assertEquals(before,userRows())}
    @Test @AuditCase("完成历史关联冲突","同taskId日期完成值不同","保留当前完成记录")
    fun b06_historyCollisionDoesNotOverwrite()=runBlocking {val p=saved();db.taskDao().saveDayState(TaskDayStateEntity("a",day,true,500));val before=userRows();assertTrue(merge(p.token).conflicts>0);assertEquals(before,userRows())}
    @Test @AuditCase("提醒关联冲突","同taskId分钟不同","不覆盖当前分钟或错误拼接")
    fun b07_reminderCollisionDoesNotOverwrite()=runBlocking {val p=saved();db.reminderDao().saveRule(ReminderRuleEntity("a",true,900,0));val before=userRows();assertTrue(merge(p.token).conflicts>0);assertEquals(before,userRows())}
    @Test @AuditCase("同标题同时间不同ID","第二个任务复制title和createdAt，ID为b","两个不同任务均保留")
    fun b08_sameTitleAndCreatedAtDoNotDeduplicateIds()=runBlocking {val p=saved();emptyLive();db.taskDao().insertTask(TaskEntity("b","中文🙂 العربية","different",day,createdAt=17,updatedAt=18));merge(p.token);assertEquals(setOf("a","b"),db.taskDao().tasksForOrdering().map{it.id}.toSet())}
    @Test @AuditCase("合并更新阶段失败回滚","新任务插入后更新revision抛IO错误","所有十表回到执行前")
    fun b09_revisionUpdateFailureRollsBackMerge()=runBlocking {val p=saved();emptyLive();val before=dump();failAt="update:tasks";reject{merge(p.token)};assertEquals(before,dump())}
    @Test @AuditCase("只缺子记录的合并","移除当前例外而保留任务，其余相同","补回1条并使旧操作版本失效，重复新增0")
    fun b10_newChildInvalidatesOldWidgetRevision()=runBlocking {
        val p=saved();db.taskDao().deleteException("a",day.plusDays(1));val old=db.taskDao().task("a")!!.stateRevision
        val result=merge(p.token);assertEquals(1L,result.added);assertEquals(0L,result.conflicts)
        assertNotNull(db.taskDao().exception("a",day.plusDays(1)));assertTrue(db.taskDao().task("a")!!.stateRevision>old)
        assertTrue(manager.preservedConflicts().isEmpty())
        assertEquals(0L,merge(manager.preview(uri).token).added)
    }

    @Test @AuditCase("空文件拒绝","0字节dfbackup","不改变当前十表")
    fun c01_emptyFileCannotTouchLiveDatabase()=runBlocking {val before=dump();archive.writeBytes(byteArrayOf());reject{manager.preview(uri)};assertEquals(before,dump())}
    @Test @AuditCase("截断ZIP拒绝","有效包截成一半","不形成可用预览或修改当前库")
    fun c02_truncatedZipCannotTouchLiveDatabase()=runBlocking {saved();val before=dump();archive.writeBytes(archive.readBytes().let{it.copyOf(it.size/2)});reject{manager.preview(uri)};assertEquals(before,dump())}
    @Test @AuditCase("异常文件名拒绝","加入反斜杠形式的越界文件名","拒绝该容器，不落盘路径穿越文件")
    fun c03_windowsTraversalEntryIsRejected()=runBlocking {saved();val e=entries().toMutableMap();e["..\\escape.txt"]="owned".toByteArray();val before=dump();reject{manager.preview(Uri.fromFile(zip(e)))};assertEquals(before,dump());assertFalse(File(ctx.cacheDir,"escape.txt").exists())}
    @Test @AuditCase("SHA不符拒绝","数据有效JSON改变而不重算manifest","校验失败，当前库完全不变")
    fun c04_semanticDataTamperFailsHash()=runBlocking {saved();val e=entries().toMutableMap();e["data.json"]=e.getValue("data.json").toString(Charsets.UTF_8).replace("exception note","changed note").toByteArray();val before=dump();reject{manager.preview(Uri.fromFile(zip(e)))};assertEquals(before,dump())}
    @Test @AuditCase("预览后源文档变化隔离","有效预览后外部URI文件改写","操作只使用已验证的私有副本")
    fun c05_externalDocumentChangeDoesNotAlterVerifiedPreview()=runBlocking {val p=saved();archive.writeText("replaced externally");emptyLive();merge(p.token);assertEquals("line1\n日本語\\\"",db.taskDao().task("a")!!.note)}
    @Test @AuditCase("目标返回另一个有效ZIP也不能报导出成功","写入正常，读回返回不同时间清单的有效备份","完整文件SHA拒绝，而非只看ZIP可读")
    fun c06_differentValidReadbackIsNotExportSuccess()=runBlocking {
        saved();val alternate=archive.readBytes();clock.now=clock.now.plusSeconds(5)
        val docs=object:BackupDocuments{override fun read(uri:Uri)=ByteArrayInputStream(alternate);override fun write(uri:Uri)=ByteArrayOutputStream()}
        val custom=BackupManager(ctx,{db},{engine},{sync},docs,clock,{Long.MAX_VALUE});val before=dump();reject{custom.export(Uri.parse("content://audit/document"))};assertEquals(before,dump())
    }

    @Test @AuditCase("自动前快照失败中止恢复","先建立3份快照，再在快照开始抛IO错误","旧3份哈希及当前数据全部不变")
    fun d01_preSnapshotFailurePreservesThreePriorSnapshots()=runBlocking {val p=saved();repeat(3){restore(manager.preview(uri).token,true)};val hashes=manager.recentSnapshots().associate{it.name to BackupFormat.sha(it)};db.openHelper.writableDatabase.execSQL("UPDATE tasks SET title='current'");val before=dump();val fresh=manager.preview(uri);failAt="snapshot-start";reject{restore(fresh.token,true)};assertEquals(before,dump());assertEquals(hashes,manager.recentSnapshots().associate{it.name to BackupFormat.sha(it)})}
    @Test @AuditCase("事务提交前取消回滚","before-commit抛协程取消","十表及原游标完全回滚")
    fun d02_cancelBeforeCommitRollsBackAllTables()=runBlocking {val p=saved();db.openHelper.writableDatabase.execSQL("UPDATE tasks SET title='current'");val before=dump();cancelAt="before-commit";try{restore(p.token,true);fail()}catch(_:CancellationException){};assertEquals(before,dump())}
    @Test @AuditCase("提交后中断重开","文件Room，after-commit取消，然后新对象重开","已提交数据完整且持久标记继续完成同步")
    fun d03_cancelAfterCommitResumesAfterFileReopen()=runBlocking {val p=saved();db.openHelper.writableDatabase.execSQL("UPDATE tasks SET title='current'");cancelAt="after-commit";try{restore(p.token,true);fail()}catch(_:CancellationException){};assertEquals("RESTORE_PENDING",db.reminderDao().alarm()!!.state);manager.discardPreview();db.close();db=DailyFlowDatabase.open(ctx);cancelAt=null;wire();engine.reconcile();assertEquals("current",db.taskDao().task("a")!!.title);assertTrue(manager.preservedConflicts().isNotEmpty());assertNotEquals("RESTORE_PENDING",db.reminderDao().alarm()!!.state)}
    @Test @AuditCase("小组件刷新失败保存同步标记","恢复时widget回调抛IO错误","数据已提交、同步pending；恢复回调后成功")
    fun d04_widgetFailureRetainsDurableRetry()=runBlocking {val p=saved();failWidgets=true;assertTrue(restore(p.token,true).synchronizationPending);assertEquals("RESTORE_PENDING",db.reminderDao().alarm()!!.state);failWidgets=false;assertTrue(manager.retrySynchronization());assertTrue(widgets>0)}
    @Test @AuditCase("同步日志丢失失败关闭","提交后取消，再删除指向的测试日志","保持pending与用户数据，不偷偷初始化")
    fun d05_missingJournalDoesNotReinitializeUserData()=runBlocking {val p=saved();cancelAt="after-commit";try{restore(p.token,true);fail()}catch(_:CancellationException){};val marker=db.reminderDao().alarm()!!;File(ctx.filesDir,"backup-sync/sync-${marker.token.substringBefore('.')}.json").delete();val before=dump();assertFalse(manager.retrySynchronization());assertEquals(before,dump())}
    @Test @AuditCase("CLAIMED去重在恢复后不能倒退","旧备份后当前账本CLAIMED，时间到期","不重发不降为FAILED")
    fun d06_claimedNotificationIsNotReplayedByRestore()=runBlocking {val p=saved();clock.now=Instant.parse("2030-01-01T10:05:00Z");db.reminderDao().saveDelivery(ReminderDeliveryEntity("a",day,clock.millis(),"CLAIMED"));restore(p.token,true);repeat(3){engine.reconcile()};assertTrue(notifier.posted.isEmpty());assertEquals("CLAIMED",db.reminderDao().deliveries().single{it.taskId=="a"}.status)}
    @Test @AuditCase("有效迟到恢复token失效保护","备份游标晚5分钟后恢复，投递旧token再新token","旧token无效，新token只投递一次")
    fun d07_lateRestoreDropsOldTokenButNotPendingDelivery()=runBlocking {val p=saved();val old=db.reminderDao().alarm()!!;clock.now=Instant.parse("2030-01-01T10:05:00Z");restore(p.token,true);val a=db.reminderDao().alarm()!!;assertNotEquals(old.token,a.token);engine.fire(old.taskId,old.date,old.token);assertTrue(notifier.posted.isEmpty());engine.fire(a.taskId,a.date,a.token);assertEquals(1,notifier.posted.size)}
    @Test @AuditCase("调度仍失败时不能报告同步成功","scheduler持续抛IO错误，恢复后点重试","retrySynchronization必须返回false且保留错误状态")
    fun d08_schedulerFailureMustNotReportRetrySuccess()=runBlocking {val p=saved();failSchedule=true;assertTrue(restore(p.token,true).synchronizationPending);assertEquals("ERROR",db.reminderDao().alarm()!!.state);val reported=manager.retrySynchronization();out.resolve("retry.json").writeText(JSONObject().put("reportedComplete",reported).put("actualAlarmState",db.reminderDao().alarm()!!.state).toString());assertFalse("Retry must not report success while system scheduling is still ERROR",reported)}

    private suspend fun rescuePlan():Pair<ImportPreview,File>{val p=saved();val original=ctx.getDatabasePath("dailyflow.db");original.parentFile!!.mkdirs();original.writeBytes("corrupted-original".repeat(20).toByteArray());File(original.path+"-wal").writeText("valuable WAL evidence");File(original.path+"-shm").writeText("SHM evidence");DamageRescue.queue(ctx,archive,p);return p to original}
    private fun rescueHashes(file:File)=listOf("","-wal","-shm").map{File(file.path+it)}.filter{it.isFile}.associate{it.name to BackupFormat.sha(it)}
    @Test @AuditCase("封存件篡改安全拒绝","封存后在激活前中断，再改封存主库字节","后续拒绝激活，原db/WAL/SHM哈希不变")
    fun e01_changedSealedCopyIsRejected()=runBlocking {val (_,original)=rescuePlan();val before=rescueHashes(original);reject{DamageRescue.perform(ctx,true,freeBytes={Long.MAX_VALUE},fault={if(it=="before-activation")throw IOException("audit")})};val dir=File(ctx.filesDir,"data-rescue").listFiles()!!.single{it.name.startsWith("sealed-")};File(dir,"dailyflow.db").appendText("tamper");reject{DamageRescue.perform(ctx,true,freeBytes={Long.MAX_VALUE})};assertEquals(before,rescueHashes(original));assertFalse(File(ctx.filesDir,"active-data.json").exists())}
    @Test @AuditCase("热进程救援拒绝","coldStart=false","不封存、不激活、不改原件")
    fun e02_hotRescueCannotTouchOriginal()=runBlocking {val (_,file)=rescuePlan();val before=rescueHashes(file);reject{DamageRescue.perform(ctx,false,freeBytes={Long.MAX_VALUE})};assertEquals(before,rescueHashes(file));assertFalse(File(ctx.filesDir,"active-data.json").exists())}
    @Test @AuditCase("截断原库保留","原库7字节，WAL/SHM存在，有有效备份","原件不变，恢复独立新库及关系")
    fun e03_truncatedOriginalRemainsByteIdentical()=runBlocking {val (_,file)=rescuePlan();file.writeBytes("SQLite ".toByteArray());val before=rescueHashes(file);reject{DamageRescue.perform(ctx,true,freeBytes={Long.MAX_VALUE})};assertEquals(before,rescueHashes(file));assertFalse(File(ctx.filesDir,"active-data.json").exists());assertTrue(ActiveDatabase.rescuePending(ctx))}
    @Test @AuditCase("封存中途失败","第二个seal-copy故障","原件不变、无激活、失败计划保留")
    fun e04_partialSealFailureDoesNotActivate()=runBlocking {val (_,file)=rescuePlan();val before=rescueHashes(file);var copies=0;reject{DamageRescue.perform(ctx,true,freeBytes={Long.MAX_VALUE},fault={if(it=="seal-copy"&&++copies==2)throw IOException("audit copy")})};assertEquals(before,rescueHashes(file));assertTrue(ActiveDatabase.rescuePending(ctx));assertFalse(File(ctx.filesDir,"active-data.json").exists())}
    @Test @AuditCase("只剩WAL时禁止空库初始化","生成救援计划后删除测试主库，旁文件保留","普通打开拒绝；WAL/SHM仍在且未创建主库")
    fun e05_missingMainWithWalDoesNotBecomeEmptyDatabase()=runBlocking {val (_,file)=rescuePlan();file.delete();val before=rescueHashes(file);reject{DailyFlowDatabase.open(ctx)};assertFalse(file.exists());assertEquals(before,rescueHashes(file))}
    @Test @AuditCase("有效头但损坏Btree拒绝原件打开","完整Room主库页1偏移100破坏","打开失败且损坏原件哈希不变并有封存")
    fun e06_badPageWithValidHeaderPreservesOriginal()=runBlocking {val file=ctx.getDatabasePath("dailyflow.db");val native=DailyFlowDatabase.open(ctx,"dailyflow.db");native.taskDao().insertTask(TaskEntity("original","fixture","",day,createdAt=1,updatedAt=1));native.close();RandomAccessFile(file,"rw").use{it.seek(100);it.writeByte(0)};val before=BackupFormat.sha(file);val reopened=DailyFlowDatabase.open(ctx,"dailyflow.db");try{reject{reopened.openHelper.writableDatabase}}finally{reopened.close()};assertEquals(before,BackupFormat.sha(file));assertTrue(File(ctx.filesDir,"data-rescue").listFiles()!!.any{it.name.startsWith("preflight-")})}

    @Test @AuditCase("不一致WAL不能被健康主库掩盖","主库1任务，第二个已提交任务只在WAL；破坏WAL校验头","正常打开必须拒绝且保留原件和原始封存，不能丢弃WAL后继续")
    fun z01_inconsistentWalMustNotBeDiscardedOrLoseItsSeal()=runBlocking {
        val source=ctx.getDatabasePath("wal-source.db");val initial=DailyFlowDatabase.open(ctx,"wal-source.db");initial.taskDao().insertTask(TaskEntity("base","base","",day,createdAt=1,updatedAt=1));initial.close()
        val writer=SQLiteDatabase.openDatabase(source.path,null,SQLiteDatabase.OPEN_READWRITE);writer.enableWriteAheadLogging();writer.rawQuery("PRAGMA wal_autocheckpoint=0",null).use{while(it.moveToNext()){}}
        writer.execSQL("INSERT INTO tasks(id,title,note,startDate,sortOrder,createdAt,updatedAt,priority,stateRevision) VALUES('only-wal','committed in WAL','important',?,0,1,1,0,0)",arrayOf(day.toEpochDay()))
        val original=ctx.getDatabasePath("dailyflow.db");original.parentFile!!.mkdirs()
        for(suffix in listOf("","-wal","-shm")){val f=File(source.path+suffix);if(f.isFile)f.copyTo(File(original.path+suffix))}
        writer.close();val wal=File(original.path+"-wal");assertTrue("Fixture needs committed WAL frames",wal.length()>32)
        val control=ctx.getDatabasePath("wal-control.db")
        for(suffix in listOf("","-wal","-shm")){val f=File(original.path+suffix);if(f.isFile)f.copyTo(File(control.path+suffix))}
        val verified=SQLiteDatabase.openDatabase(control.path,null,SQLiteDatabase.OPEN_READWRITE)
        verified.use{assertEquals(2L,it.rawQuery("SELECT count(*) FROM tasks",null).use{c->c.moveToFirst();c.getLong(0)})}
        RandomAccessFile(wal,"rw").use{it.seek(24);val b=it.readByte();it.seek(24);it.writeByte(b.toInt() xor 1)}
        val before=rescueHashes(original);val keep=out.resolve("before").apply{mkdirs()};for(suffix in listOf("","-wal","-shm")){val f=File(original.path+suffix);if(f.isFile)f.copyTo(File(keep,f.name))}
        var accepted=false;var tasks=-1;val opened=DailyFlowDatabase.open(ctx,"dailyflow.db")
        try{try{tasks=opened.taskDao().taskCount();accepted=true}catch(_:BackupFailure){}}finally{opened.close()}
        val after=rescueHashes(original);val seals=File(ctx.filesDir,"data-rescue").listFiles().orEmpty().filter{it.name.startsWith("preflight-")}
        out.resolve("wal-outcome.json").writeText(JSONObject().put("accepted",accepted).put("tasksVisible",tasks).put("before",JSONObject(before)).put("after",JSONObject(after)).put("remainingSeals",seals.size).put("controlTasksBeforeCorruption",2).toString(),Charsets.UTF_8)
        assertFalse("Damaged WAL must not be ignored while its only sealed raw copy is removed",accepted)
        assertEquals("Original db/WAL/SHM must remain byte-identical",before,after)
    }
}
