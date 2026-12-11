package com.dailyflow.app.data

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

val MIGRATION_5_6 = object:Migration(5,6) {
    override fun migrate(db:SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE tasks ADD COLUMN stoppedFrom INTEGER")
        for (table in listOf("recurrence_rules","recurrence_versions")) {
            db.execSQL("ALTER TABLE $table ADD COLUMN monthDay INTEGER")
            db.execSQL("ALTER TABLE $table ADD COLUMN monthOfYear INTEGER")
            db.execSQL("ALTER TABLE $table ADD COLUMN missingDayPolicy TEXT NOT NULL DEFAULT 'SKIP'")
            db.execSQL("ALTER TABLE $table ADD COLUMN calendarRegion TEXT")
        }
        db.execSQL("CREATE TABLE calendar_datasets (datasetId TEXT NOT NULL, region TEXT NOT NULL, year INTEGER NOT NULL, dataVersion TEXT NOT NULL, sourceRefsJson TEXT NOT NULL, archiveSha256 TEXT NOT NULL, reviewStatus TEXT NOT NULL, importedAt INTEGER NOT NULL, PRIMARY KEY(datasetId))")
        db.execSQL("CREATE UNIQUE INDEX index_calendar_datasets_region_year_datasetId ON calendar_datasets(region,year,datasetId)")
        db.execSQL("CREATE TABLE calendar_days (datasetId TEXT NOT NULL,date INTEGER NOT NULL,dayType TEXT NOT NULL,holidayName TEXT,evidenceRef TEXT,PRIMARY KEY(datasetId,date),FOREIGN KEY(datasetId) REFERENCES calendar_datasets(datasetId) ON UPDATE NO ACTION ON DELETE CASCADE)")
        db.execSQL("CREATE INDEX index_calendar_days_date_datasetId ON calendar_days(date,datasetId)")
        db.execSQL("CREATE TABLE calendar_years (region TEXT NOT NULL,year INTEGER NOT NULL,activeDatasetId TEXT NOT NULL,revision INTEGER NOT NULL,pendingSyncRevision INTEGER,PRIMARY KEY(region,year),FOREIGN KEY(region,year,activeDatasetId) REFERENCES calendar_datasets(region,year,datasetId) ON UPDATE NO ACTION ON DELETE NO ACTION)")
        db.execSQL("CREATE INDEX index_calendar_years_region_year_activeDatasetId ON calendar_years(region,year,activeDatasetId)")
        db.execSQL("CREATE TABLE completed_occurrence_snapshots (taskId TEXT NOT NULL,date INTEGER NOT NULL,title TEXT NOT NULL,note TEXT NOT NULL,scheduledMinute INTEGER,priority INTEGER NOT NULL,completedAt INTEGER NOT NULL,capturedAt INTEGER NOT NULL,origin TEXT NOT NULL,calendarDatasetId TEXT,PRIMARY KEY(taskId,date),FOREIGN KEY(taskId) REFERENCES tasks(id) ON UPDATE NO ACTION ON DELETE CASCADE,FOREIGN KEY(calendarDatasetId) REFERENCES calendar_datasets(datasetId) ON UPDATE NO ACTION ON DELETE NO ACTION)")
        db.execSQL("CREATE INDEX index_completed_occurrence_snapshots_calendarDatasetId ON completed_occurrence_snapshots(calendarDatasetId)")
        // Do not inflate a valid old 200,000-row backup during migration.
        // Old content is labelled LEGACY_CURRENT and captured per task before its first mutation.

    }
}
