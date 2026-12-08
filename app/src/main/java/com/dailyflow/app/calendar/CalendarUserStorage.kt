package com.dailyflow.app.calendar

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import java.time.LocalDate
import kotlinx.coroutines.flow.Flow

const val MAINLAND_REGION = "CN-MAINLAND"

@Entity(tableName = "personal_day_overrides", primaryKeys = ["region", "date"],
    indices = [Index(value = ["pendingSyncRevision", "region", "date"])])
data class PersonalDayOverride(
    val region: String,
    val date: LocalDate,
    val mode: String,
    val source: String,
    val revision: Long,
    val pendingSyncRevision: Long?,
    val createdAt: Long,
    val updatedAt: Long,
)

@Entity(tableName = "history_adjustment_events",
    indices = [Index(value = ["taskId", "date", "recordedAt"]), Index(value = ["region", "date", "recordedAt"])])
data class HistoryAdjustmentEvent(
    @PrimaryKey val eventId: String,
    val region: String,
    val date: LocalDate,
    val taskId: String?,
    val targetKind: String,
    val action: String,
    val source: String,
    val beforeJson: String,
    val afterJson: String,
    val recordedAt: Long,
)

@Dao
interface CalendarUserDao {
    @Query("SELECT * FROM personal_day_overrides WHERE region=:region AND date=:date")
    suspend fun day(date: LocalDate, region: String = MAINLAND_REGION): PersonalDayOverride?

    @Query("SELECT * FROM personal_day_overrides WHERE region=:region AND date=:date")
    fun observeDay(date: LocalDate, region: String = MAINLAND_REGION): Flow<PersonalDayOverride?>

    @Query("SELECT * FROM personal_day_overrides WHERE region=:region AND date BETWEEN :first AND :last")
    suspend fun days(first: LocalDate, last: LocalDate, region: String = MAINLAND_REGION): List<PersonalDayOverride>

    @Query("SELECT * FROM personal_day_overrides WHERE pendingSyncRevision IS NOT NULL ORDER BY date")
    suspend fun pendingDays(): List<PersonalDayOverride>

    @Upsert suspend fun saveDay(value: PersonalDayOverride)

    @Insert suspend fun addEvent(value: HistoryAdjustmentEvent)

    @Query("SELECT * FROM history_adjustment_events WHERE region=:region AND date=:date ORDER BY recordedAt,eventId")
    suspend fun events(date: LocalDate, region: String = MAINLAND_REGION): List<HistoryAdjustmentEvent>
}
