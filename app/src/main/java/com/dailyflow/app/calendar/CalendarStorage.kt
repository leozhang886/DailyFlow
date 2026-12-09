package com.dailyflow.app.calendar

import androidx.room.*
import com.dailyflow.app.data.TaskEntity
import java.time.LocalDate
import kotlinx.coroutines.flow.Flow

enum class CalendarDayType { NORMAL_WORKDAY, NORMAL_REST_DAY, LEGAL_HOLIDAY, ADJUSTED_REST_DAY, MAKEUP_WORKDAY, UNKNOWN }

enum class CalendarWorkStatus { WORK, REST, UNKNOWN }

enum class CalendarSourceConfirmation { PENDING, BUILTIN_REVIEWED, USER_CONFIRMED, SYNTHETIC_TEST }

enum class CalendarIntegrityStatus { NOT_CHECKED, VERIFIED, FAILED }

enum class CalendarActivationStatus { INACTIVE, ACTIVE }

data class CalendarVerification(
    val source: CalendarSourceConfirmation = CalendarSourceConfirmation.PENDING,
    val integrity: CalendarIntegrityStatus = CalendarIntegrityStatus.NOT_CHECKED,
    val activation: CalendarActivationStatus = CalendarActivationStatus.INACTIVE,
) {
    // Built-in review authorizes offline classification independently of its database activation.
    internal val canClassify: Boolean
        get() = integrity == CalendarIntegrityStatus.VERIFIED && when (source) {
            CalendarSourceConfirmation.PENDING -> false
            CalendarSourceConfirmation.USER_CONFIRMED -> activation == CalendarActivationStatus.ACTIVE
            CalendarSourceConfirmation.BUILTIN_REVIEWED, CalendarSourceConfirmation.SYNTHETIC_TEST -> true
        }
}

internal val CalendarDayType.workStatus: CalendarWorkStatus get() = when (this) {
    CalendarDayType.NORMAL_WORKDAY, CalendarDayType.MAKEUP_WORKDAY -> CalendarWorkStatus.WORK
    CalendarDayType.NORMAL_REST_DAY, CalendarDayType.ADJUSTED_REST_DAY, CalendarDayType.LEGAL_HOLIDAY -> CalendarWorkStatus.REST
    CalendarDayType.UNKNOWN -> CalendarWorkStatus.UNKNOWN
}

data class CalendarClassification(
    val date: LocalDate,
    val type: CalendarDayType,
    val holidayName: String? = null,
    val datasetId: String? = null,
    val statutoryHoliday: Boolean? = null,
    val inHolidayPeriod: Boolean? = null,
    val holidayPeriod: CalendarHolidayPeriod? = null,
    val dataVersion: String? = null,
    val sources: List<CalendarSource> = emptyList(),
    val verification: CalendarVerification = CalendarVerification(),
    val personalWorkStatus: CalendarWorkStatus? = null,
) {
    val yearConfirmed get() = type != CalendarDayType.UNKNOWN && verification.canClassify
    val workStatus get() = type.workStatus
    val effectiveWorkStatus get() = personalWorkStatus ?: workStatus
    val isWorkday: Boolean? get() = when (workStatus) {
        CalendarWorkStatus.WORK -> true
        CalendarWorkStatus.REST -> false
        CalendarWorkStatus.UNKNOWN -> null
    }
    val isRestDay: Boolean? get() = isWorkday?.not()
    val isMakeupWorkday get() = type == CalendarDayType.MAKEUP_WORKDAY
    val isAdjustedRestDay get() = type == CalendarDayType.ADJUSTED_REST_DAY
}

@Entity(tableName="calendar_datasets", indices=[Index(value=["region","year","datasetId"],unique=true)])
data class CalendarDatasetEntity(@PrimaryKey val datasetId:String, val region:String, val year:Int,
    val dataVersion:String, val sourceRefsJson:String, val archiveSha256:String, val reviewStatus:String, val importedAt:Long,
    @ColumnInfo(defaultValue = "1") val formatVersion: Int = 1,
    val holidayPeriodsJson: String? = null)

@Entity(tableName="calendar_days",primaryKeys=["datasetId","date"],foreignKeys=[ForeignKey(
    entity=CalendarDatasetEntity::class,parentColumns=["datasetId"],childColumns=["datasetId"],onDelete=ForeignKey.CASCADE)],
    indices=[Index(value=["date","datasetId"])])
data class CalendarDayEntity(val datasetId:String,val date:LocalDate,val dayType:String,val holidayName:String?,val evidenceRef:String?,
    val statutoryHoliday: Boolean? = null)

@Entity(tableName="calendar_years",primaryKeys=["region","year"],foreignKeys=[ForeignKey(
    entity=CalendarDatasetEntity::class,parentColumns=["region","year","datasetId"],
    childColumns=["region","year","activeDatasetId"],onDelete=ForeignKey.NO_ACTION)],
    indices=[Index(value=["region","year","activeDatasetId"])])
data class CalendarYearEntity(val region:String,val year:Int,val activeDatasetId:String,val revision:Long,val pendingSyncRevision:Long?)

@Entity(tableName="completed_occurrence_snapshots",primaryKeys=["taskId","date"],foreignKeys=[
    ForeignKey(entity=TaskEntity::class,parentColumns=["id"],childColumns=["taskId"],onDelete=ForeignKey.CASCADE),
    ForeignKey(entity=CalendarDatasetEntity::class,parentColumns=["datasetId"],childColumns=["calendarDatasetId"],onDelete=ForeignKey.NO_ACTION)],
    indices=[Index("calendarDatasetId")])
data class CompletedOccurrenceSnapshot(@androidx.room.ColumnInfo val taskId:String,val date:LocalDate,val title:String,val note:String,
    val scheduledMinute:Int?,val priority:Int,val completedAt:Long,val capturedAt:Long,val origin:String,val calendarDatasetId:String?)

@Dao
interface CalendarDao {
    @Query("SELECT * FROM calendar_years WHERE pendingSyncRevision IS NOT NULL ORDER BY year") suspend fun pendingYears():List<CalendarYearEntity>
    @Query("""
        SELECT y.* FROM calendar_years y JOIN calendar_datasets d ON y.activeDatasetId = d.datasetId
        WHERE y.pendingSyncRevision IS NOT NULL AND d.formatVersion = 1 ORDER BY y.year
    """
    )
    suspend fun pendingLegacyYears(): List<CalendarYearEntity>
    @Query("SELECT * FROM calendar_years ORDER BY year DESC") fun observeYears():Flow<List<CalendarYearEntity>>
    @Query("SELECT * FROM calendar_years WHERE region=:region AND year=:year") suspend fun year(year:Int,region:String="CN-MAINLAND"):CalendarYearEntity?
    @Query("SELECT * FROM calendar_datasets WHERE datasetId=:id") suspend fun dataset(id:String):CalendarDatasetEntity?
    @Query("SELECT * FROM calendar_datasets WHERE region='CN-MAINLAND' AND year=:year AND dataVersion=:version") suspend fun datasetsForVersion(year:Int,version:String):List<CalendarDatasetEntity>
    @Query("SELECT d.* FROM calendar_days d INNER JOIN calendar_years y ON y.activeDatasetId=d.datasetId WHERE y.region=:region AND d.date=:date") suspend fun day(date:LocalDate,region:String="CN-MAINLAND"):CalendarDayEntity?
    @Query("SELECT * FROM calendar_days WHERE datasetId=:id ORDER BY date") suspend fun days(id:String):List<CalendarDayEntity>
    @Insert suspend fun insertDataset(value:CalendarDatasetEntity)
    @Insert suspend fun insertDays(values:List<CalendarDayEntity>)
    @Upsert suspend fun saveYear(value:CalendarYearEntity)
    @Query("SELECT * FROM completed_occurrence_snapshots WHERE taskId=:id AND date=:date") suspend fun completed(id:String,date:LocalDate):CompletedOccurrenceSnapshot?
    @Insert(onConflict=OnConflictStrategy.IGNORE) suspend fun insertCompleted(value:CompletedOccurrenceSnapshot)
    @Upsert suspend fun saveCompleted(value:CompletedOccurrenceSnapshot)
}
