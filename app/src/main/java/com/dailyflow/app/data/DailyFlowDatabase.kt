package com.dailyflow.app.data

import android.content.Context
import androidx.room.*

@Database(entities = [TaskEntity::class, RecurrenceRuleEntity::class, TaskDayStateEntity::class,
    TaskExceptionEntity::class, CategoryEntity::class], version = 1, exportSchema = true)
@TypeConverters(RoomConverters::class)
abstract class DailyFlowDatabase : RoomDatabase() {
    abstract fun taskDao(): TaskDao
    companion object {
        fun open(context: Context, name: String = "dailyflow.db"): DailyFlowDatabase =
            Room.databaseBuilder(context.applicationContext, DailyFlowDatabase::class.java, name).build()
    }
}
