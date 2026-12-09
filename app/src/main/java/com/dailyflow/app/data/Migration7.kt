package com.dailyflow.app.data

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

val MIGRATION_6_7 = object : Migration(6, 7) {
    override fun migrate(db: SupportSQLiteDatabase) = migrateCalendarV7(db)
}

/** Room applies the entire step inside its schema upgrade transaction. */
internal fun migrateCalendarV7(db: SupportSQLiteDatabase, checkpoint: (String) -> Unit = {}) {
    db.execSQL("ALTER TABLE calendar_datasets ADD COLUMN formatVersion INTEGER NOT NULL DEFAULT 1")
    db.execSQL("ALTER TABLE calendar_datasets ADD COLUMN holidayPeriodsJson TEXT")
    db.execSQL("ALTER TABLE calendar_days ADD COLUMN statutoryHoliday INTEGER")
    checkpoint("official-calendar")

    db.execSQL("ALTER TABLE task_exceptions ADD COLUMN occurrenceMode TEXT")
    db.execSQL("""
        CREATE TABLE personal_day_overrides (
          region TEXT NOT NULL, date INTEGER NOT NULL, mode TEXT NOT NULL, source TEXT NOT NULL,
          revision INTEGER NOT NULL, pendingSyncRevision INTEGER, createdAt INTEGER NOT NULL,
          updatedAt INTEGER NOT NULL, PRIMARY KEY(region,date)
        )
    """.trimIndent())
    db.execSQL("CREATE INDEX index_personal_day_overrides_pendingSyncRevision_region_date ON personal_day_overrides(pendingSyncRevision,region,date)")
    db.execSQL("""
        CREATE TABLE history_adjustment_events (
          eventId TEXT NOT NULL PRIMARY KEY, region TEXT NOT NULL, date INTEGER NOT NULL,
          taskId TEXT, targetKind TEXT NOT NULL, action TEXT NOT NULL, source TEXT NOT NULL,
          beforeJson TEXT NOT NULL, afterJson TEXT NOT NULL, recordedAt INTEGER NOT NULL
        )
    """.trimIndent())
    db.execSQL("CREATE INDEX index_history_adjustment_events_taskId_date_recordedAt ON history_adjustment_events(taskId,date,recordedAt)")
    db.execSQL("CREATE INDEX index_history_adjustment_events_region_date_recordedAt ON history_adjustment_events(region,date,recordedAt)")
    checkpoint("overrides-and-history")

    db.execSQL("ALTER TABLE reminder_alarm ADD COLUMN decisionStamp TEXT")
    checkpoint("reminder-proof")
}
