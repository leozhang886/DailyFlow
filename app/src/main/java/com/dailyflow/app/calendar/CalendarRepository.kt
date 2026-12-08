package com.dailyflow.app.calendar

import androidx.room.withTransaction
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.backup.*
import java.io.InputStream
import java.io.IOException
import java.time.Clock
import java.time.LocalDate
import java.time.DateTimeException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext

data class CalendarPreview(val token:String,val calendar:AnnualCalendar,val datasetId:String,val archiveSha256:String,
    val previous:CalendarYearEntity?,val changedDays:Int)
data class CalendarImportResult(val changed:Boolean,val year:Int,val revision:Long,val synchronizationPending:Boolean)

class CalendarRepository(private val database:DailyFlowDatabase, private val clock:Clock=Clock.systemDefaultZone(),
    private val context:android.content.Context?=null, private val afterCommit:suspend()->Unit={},
    private val fault:(String)->Unit={}, private val allowSynthetic:Boolean=false) {
    private val mutex=Mutex();private var prepared:CalendarPreview?=null
    val years get()=database.calendarDao().observeYears()
    suspend fun classify(date:LocalDate):CalendarClassification=withContext(Dispatchers.IO) {
        database.withTransaction { classifyLegacyYear(date) }
    }

    private suspend fun classifyLegacyYear(date: LocalDate): CalendarClassification {
        val dao = database.calendarDao()
        val active = dao.year(date.year) ?: return CalendarDateClassifier.unknown(date)
        val activeSelection = CalendarVerification(activation = CalendarActivationStatus.ACTIVE)
        val dataset = dao.dataset(active.activeDatasetId)
        if (dataset == null || dataset.year != date.year || dataset.region != active.region) {
            return CalendarDateClassifier.unknown(date, activeSelection.copy(integrity = CalendarIntegrityStatus.FAILED))
        }
        val synthetic = dataset.reviewStatus == "SYNTHETIC"
        val source = when (dataset.reviewStatus) {
            "USER_CONFIRMED" -> CalendarSourceConfirmation.USER_CONFIRMED
            "BUILTIN_REVIEWED" -> CalendarSourceConfirmation.BUILTIN_REVIEWED
            "SYNTHETIC" -> if (allowSynthetic) CalendarSourceConfirmation.SYNTHETIC_TEST else CalendarSourceConfirmation.PENDING
            else -> CalendarSourceConfirmation.PENDING
        }
        val verification = activeSelection.copy(source = source)
        if (source == CalendarSourceConfirmation.PENDING) return CalendarDateClassifier.unknown(date, verification)

        val rows = dao.days(dataset.datasetId)
        val pack = try {
            val value = AnnualCalendar(date.year, dataset.dataVersion, CalendarFormat.decodeSources(dataset.sourceRefsJson),
                rows.map { CalendarFileDay(it.date, CalendarDayType.valueOf(it.dayType), it.holidayName, it.evidenceRef) }, synthetic)
            CalendarFormat.verify(value, allowSynthetic)
            if (CalendarFormat.contentHash(value) == dataset.datasetId) {
                VerifiedCalendar(value, dataset.datasetId, dataset.archiveSha256,
                    verification.copy(integrity = CalendarIntegrityStatus.VERIFIED))
            } else null
        } catch (_: CalendarFailure) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: IllegalStateException) {
            null
        } catch (_: DateTimeException) {
            null
        } catch (_: IOException) {
            null
        }
        return if (pack == null) {
            CalendarDateClassifier.unknown(date, verification.copy(integrity = CalendarIntegrityStatus.FAILED))
        } else {
            CalendarDateClassifier(listOf(pack)).classify(date)
        }
    }
    suspend fun dataset(id:String)=withContext(Dispatchers.IO){database.calendarDao().dataset(id)}
    suspend fun preview(input:InputStream):CalendarPreview=input.use { source -> withContext(Dispatchers.IO){mutex.withLock{
        prepared=null
        val checked=CalendarFormat.decode(source,allowSynthetic);coroutineContext.ensureActive()
        calendarRequire(checked.value.formatVersion == 1, "新版年度日历可离线校验，需支持新版存储后才能激活")
        calendarRequire(database.calendarDao().datasetsForVersion(checked.value.year,checked.value.dataVersion).all{it.datasetId==checked.datasetId},"已归档的同年度版本对应不同内容，请使用明确的新版本")
        val old=database.calendarDao().year(checked.value.year)
        old?.let { previous ->
            val dataset=database.calendarDao().dataset(previous.activeDatasetId)
            calendarRequire(dataset?.dataVersion!=checked.value.dataVersion || previous.activeDatasetId==checked.datasetId,"同一年度版本对应不同内容，请核对来源并使用明确的新版本")
        }
        val before=old?.let{database.calendarDao().days(it.activeDatasetId)}?.associateBy{it.date}.orEmpty()
        CalendarPreview(UUID.randomUUID().toString(),checked.value,checked.datasetId,checked.archiveSha256,old,
            checked.value.days.count{day->before[day.date]?.let{it.dayType!=day.type.name || it.holidayName!=day.holidayName || it.evidenceRef!=day.evidenceRef}?:true}).also{prepared=it}
    }}}
    suspend fun import(token:String,sourceConfirmed:Boolean):CalendarImportResult=withContext(Dispatchers.IO){mutex.withLock{
        calendarRequire(sourceConfirmed,"请先人工核对并确认官方来源")
        val p=prepared;calendarRequire(p!=null && p.token==token,"预览已失效，请重新选择文件")
        val value=checkNotNull(p);CalendarFormat.verify(value.calendar,allowSynthetic)
        calendarRequire(CalendarFormat.contentHash(value.calendar)==value.datasetId)
        val lease=context?.let{DatabaseFileLifecycle.acquire(it)}
        val result=try { database.withTransaction {
            coroutineContext.ensureActive()
            context?.let {
                calendarRequire(!ActiveDatabase.rescuePending(it) && !DatabaseOpenSafety.currentBlocked(it),"数据库安全状态未确认，年度导入已停止")
                calendarRequire(database.reminderDao().alarm()?.state !in DatabaseFileLifecycle.unsafeAlarmStates,"请先完成数据管理中的恢复或系统同步")
                calendarRequire(BackupDiskSpace.available(it)>=BackupDiskSpace.RESERVE,"存储空间不足，原年度数据保留")
            }
            BackupSchema.checkDatabase(database.openHelper.writableDatabase)
            fault("before-calendar-write")
            val dao=database.calendarDao();val old=dao.year(value.calendar.year)
            calendarRequire(dao.datasetsForVersion(value.calendar.year,value.calendar.dataVersion).all{it.datasetId==value.datasetId},"年度版本标识存在冲突，原数据保留")
            calendarRequire(old?.revision==value.previous?.revision && old?.activeDatasetId==value.previous?.activeDatasetId,"年度数据已变化，请重新预览")
            if(old?.activeDatasetId==value.datasetId)return@withTransaction CalendarImportResult(false,old.year,old.revision,old.pendingSyncRevision!=null)
            val existing=dao.dataset(value.datasetId)
            if(existing==null){
                dao.insertDataset(CalendarDatasetEntity(value.datasetId,"CN-MAINLAND",value.calendar.year,value.calendar.dataVersion,
                    CalendarFormat.sourcesJson(value.calendar.sourceRefs),value.archiveSha256,if(value.calendar.synthetic)"SYNTHETIC" else "USER_CONFIRMED",clock.millis()))
                dao.insertDays(value.calendar.days.map{CalendarDayEntity(value.datasetId,it.date,it.type.name,it.holidayName,it.evidenceRef)})
            } else calendarRequire(existing.year==value.calendar.year && existing.sourceRefsJson==CalendarFormat.sourcesJson(value.calendar.sourceRefs))
            fault("calendar-days-written");coroutineContext.ensureActive()
            val revision=Math.addExact(old?.revision?:0L,1)
            dao.saveYear(CalendarYearEntity("CN-MAINLAND",value.calendar.year,value.datasetId,revision,revision))
            fault("calendar-before-commit")
            CalendarImportResult(true,value.calendar.year,revision,true)
        }} finally{lease?.close()}
        prepared=null
        try{afterCommit()}catch(e:kotlinx.coroutines.CancellationException){throw e}catch(_:Exception){/* Persisted generation remains pending. */}
        result
    }}
    suspend fun acknowledge(year:Int,revision:Long,expectedDatasetId:String?=null)=withContext(Dispatchers.IO){database.withTransaction{
        val dao=database.calendarDao();val current=dao.year(year)
        if(current?.pendingSyncRevision==revision && current.revision==revision && (expectedDatasetId==null || current.activeDatasetId==expectedDatasetId))dao.saveYear(current.copy(pendingSyncRevision=null))
    }}
}
