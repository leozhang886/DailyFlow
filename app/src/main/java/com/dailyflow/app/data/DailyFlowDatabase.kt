package com.dailyflow.app.data

import android.content.Context
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(entities = [TaskEntity::class, RecurrenceRuleEntity::class, TaskDayStateEntity::class,
    TaskExceptionEntity::class, CategoryEntity::class], version = 3, exportSchema = true)
@TypeConverters(RoomConverters::class)
abstract class DailyFlowDatabase : RoomDatabase() {
    abstract fun taskDao(): TaskDao
    companion object {
        fun open(context: Context, name: String = "dailyflow.db"): DailyFlowDatabase =
            Room.databaseBuilder(context.applicationContext, DailyFlowDatabase::class.java, name).addMigrations(MIGRATION_1_2, MIGRATION_2_3).build()
    }
}

val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE tasks ADD COLUMN scheduledMinute INTEGER")
        db.execSQL("ALTER TABLE tasks ADD COLUMN priority INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE task_exceptions ADD COLUMN scheduledMinuteOverride INTEGER")
        db.execSQL("ALTER TABLE task_exceptions ADD COLUMN timeOverridden INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE task_exceptions ADD COLUMN priorityOverride INTEGER")
    }
}

val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE tasks ADD COLUMN stateRevision INTEGER NOT NULL DEFAULT 0")
    }
}
