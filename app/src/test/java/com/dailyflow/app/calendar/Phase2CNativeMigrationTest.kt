package com.dailyflow.app.calendar

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteFullException
import androidx.room.Room
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.backup.BackupSchema
import com.dailyflow.app.data.*
import com.dailyflow.app.domain.Frequency
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class Phase2CNativeMigrationTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val day = LocalDate.ofEpochDay(20454)

    private fun fixture(version: Int, name: String) {
        val schema = javaClass.classLoader!!.getResourceAsStream("com.dailyflow.app.data.DailyFlowDatabase/$version.json")!!
            .bufferedReader().use { JSONObject(it.readText()).getJSONObject("database") }
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                val placeholder = "$" + "{TABLE_NAME}"
                val table = entity.getString("tableName")
                db.execSQL(entity.getString("createSql").replace(placeholder, table))
                val indexes = entity.getJSONArray("indices")
                for (j in 0 until indexes.length()) db.execSQL(indexes.getJSONObject(j).getString("createSql").replace(placeholder, table))
            }
            val setup = schema.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
            db.execSQL("INSERT INTO categories(id,name) VALUES('c','分类')")
            db.execSQL("INSERT INTO tasks(id,title,note,startDate,categoryId,sortOrder,createdAt,updatedAt,priority,stateRevision) VALUES('old','标题','旧备注',20454,'c',4,10,12,2,9)")
            db.execSQL("INSERT INTO recurrence_rules(taskId,frequency,interval,weekdayMask) VALUES('old','DAILY',1,0)")
            db.execSQL("INSERT INTO recurrence_versions(taskId,effectiveFrom,frequency,interval,weekdayMask) VALUES('old',20455,'WEEKLY',1,5)")
            db.execSQL("INSERT INTO task_day_states(taskId,date,completed,updatedAt) VALUES('old',20454,1,12345)")
            db.execSQL("INSERT INTO task_exceptions(taskId,date,deleted,titleOverride,updatedAt) VALUES('old',20455,0,'覆盖标题',23)")
            if (version == 6) {
                db.execSQL("INSERT INTO completed_occurrence_snapshots(taskId,date,title,note,priority,completedAt,capturedAt,origin) VALUES('old',20454,'原快照','原备注',2,12345,12346,'CAPTURED')")
            }
            db.version = version
        }
    }

    @Test fun bothPopulatedOldVersionsMigrateAndReopen() = runBlocking {
        for (version in listOf(5, 6)) {
            val name = "SYNTHETIC-2c-v$version-" + UUID.randomUUID() + ".db"
            try {
                fixture(version, name)
                repeat(2) {
                    val db = DailyFlowDatabase.open(context, name)
                    try {
                        val sql = db.openHelper.writableDatabase
                        assertEquals(7, sql.version)
                        BackupSchema.checkDatabase(sql)
                        sql.query("SELECT identity_hash FROM room_master_table WHERE id=42").use { c ->
                            assertTrue(c.moveToFirst())
                            assertEquals(SchemaContracts.identity(7), c.getString(0))
                        }
                        val task = requireNotNull(db.taskDao().task("old"))
                        assertEquals("旧备注", task.note)
                        assertEquals("c", task.categoryId)
                        assertEquals(9L, task.stateRevision)
                        assertEquals(Frequency.DAILY, db.taskDao().rule("old")?.frequency)
                        assertEquals(Frequency.WEEKLY, db.taskDao().version("old", day.plusDays(1))?.frequency)
                        assertEquals(12345L, db.taskDao().dayState("old", day)?.updatedAt)
                        val exception = requireNotNull(db.taskDao().exception("old", day.plusDays(1)))
                        assertNull(exception.occurrenceMode)
                        assertEquals("覆盖标题", exception.titleOverride)
                        assertNull(db.calendarUserDao().day(day))
                        assertTrue(db.calendarUserDao().events(day).isEmpty())
                        if (version == 6) assertEquals("原备注", db.calendarDao().completed("old", day)?.note)
                    } finally { db.close() }
                }
            } finally { context.deleteDatabase(name) }
        }
    }

    @Test fun eachDdlCheckpointRollsBackTheEntireNativeUpgrade() {
        for (fault in listOf("official-calendar", "overrides-and-history", "reminder-proof")) {
            val name = "SYNTHETIC-2c-rollback-" + UUID.randomUUID() + ".db"
            try {
                fixture(6, name)
                val migration = object : Migration(6, 7) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        migrateCalendarV7(db) { step -> if (step == fault) throw SQLiteFullException(fault) }
                    }
                }
                val broken = Room.databaseBuilder(context, DailyFlowDatabase::class.java, name).addMigrations(migration).build()
                try {
                    try { broken.openHelper.writableDatabase; fail("Injected migration did not fail") }
                    catch (error: SQLiteFullException) { assertEquals(fault, error.message) }
                } finally { broken.close() }
                context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { old ->
                    assertEquals(6, old.version)
                    old.rawQuery("SELECT note,stateRevision FROM tasks WHERE id='old'", null).use { c ->
                        assertTrue(c.moveToFirst())
                        assertEquals("旧备注", c.getString(0))
                        assertEquals(9L, c.getLong(1))
                    }
                    old.rawQuery("SELECT count(*) FROM sqlite_master WHERE name IN ('personal_day_overrides','history_adjustment_events')", null).use { c ->
                        assertTrue(c.moveToFirst()); assertEquals(0, c.getInt(0))
                    }
                    old.rawQuery("SELECT count(*) FROM pragma_table_info('calendar_datasets') WHERE name='formatVersion'", null).use { c ->
                        assertTrue(c.moveToFirst()); assertEquals(0, c.getInt(0))
                    }
                }
                val retry = DailyFlowDatabase.open(context, name)
                try { assertEquals(7, retry.openHelper.writableDatabase.version) } finally { retry.close() }
            } finally { context.deleteDatabase(name) }
        }
    }
}
