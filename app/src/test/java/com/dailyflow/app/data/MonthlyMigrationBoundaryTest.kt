package com.dailyflow.app.data

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteFullException
import androidx.room.Room
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.backup.BackupSchema
import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class MonthlyMigrationBoundaryTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private fun fixture(name: String, version: Int): File {
        val stream = requireNotNull(javaClass.classLoader?.getResourceAsStream(
            "com.dailyflow.app.data.DailyFlowDatabase/" + version + ".json"))
        val schema = stream.bufferedReader().use { JSONObject(it.readText()).getJSONObject("database") }
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
            val tables = schema.getJSONArray("entities")
            val placeholder = "$" + "{TABLE_NAME}"
            for (i in 0 until tables.length()) {
                val table = tables.getJSONObject(i)
                db.execSQL(table.getString("createSql").replace(placeholder, table.getString("tableName")))
                val indexes = table.getJSONArray("indices")
                for (j in 0 until indexes.length()) {
                    db.execSQL(indexes.getJSONObject(j).getString("createSql").replace(placeholder, table.getString("tableName")))
                }
            }
            val setup = schema.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
            db.execSQL("INSERT INTO categories(id,name) VALUES('synthetic-cat','Example category')")
            db.execSQL("INSERT INTO tasks(id,title,note,startDate,categoryId,sortOrder,createdAt,updatedAt) VALUES('synthetic','Example task','Example note',20454,'synthetic-cat',4,10,12)")
            db.execSQL("INSERT INTO recurrence_rules(taskId,frequency,interval,weekdayMask) VALUES('synthetic','DAILY',1,0)")
            db.execSQL("INSERT INTO task_day_states(taskId,date,completed,updatedAt) VALUES('synthetic',20454,1,12345)")
            db.execSQL("INSERT INTO task_exceptions(taskId,date,deleted,titleOverride,updatedAt) VALUES('synthetic',20455,0,'Override',23)")
            if (version >= 6) {
                db.execSQL("INSERT INTO recurrence_versions(taskId,effectiveFrom,frequency,interval,weekdayMask) VALUES('synthetic',20456,'WEEKLY',1,5)")
                db.execSQL("INSERT INTO completed_occurrence_snapshots(taskId,date,title,note,priority,completedAt,capturedAt,origin) VALUES('synthetic',20454,'Original','Snapshot',2,12345,12346,'CAPTURED')")
                db.execSQL("INSERT INTO reminder_rules(taskId,enabled,minute,offsetDays) VALUES('synthetic',1,480,-400)")
                db.execSQL("INSERT INTO reminder_deliveries(taskId,date,deliveredAt,status) VALUES('synthetic',20454,12345,'DELIVERED')")
                db.execSQL("INSERT INTO reminder_alarm(slot,taskId,date,dueAt,token,state,detail) VALUES(0,'synthetic',20456,23456,'synthetic-alarm','PLANNED','')")
            }
            db.version = version
        }
        return context.getDatabasePath(name)
    }

    private fun rows(db: SQLiteDatabase): Map<String, List<List<String?>>> =
        BackupSchema.tablesFor(7).associate { table ->
            table.name to db.rawQuery(table.selectSql, null).use { cursor ->
                buildList { while (cursor.moveToNext()) add((0 until cursor.columnCount).map(cursor::getString)) }
            }
        }

    @Test fun allSixteenTablesAndSchemaRemainIdenticalFromSevenToEight() {
        val name = "synthetic-monthly-v7.db"
        val file = fixture(name, 7)
        val before = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use(::rows)
        repeat(2) {
            DailyFlowDatabase.open(context, name).useTestDatabase { db ->
                assertEquals(8, db.openHelper.readableDatabase.version)
                BackupSchema.checkDatabase(db.openHelper.readableDatabase)
            }
        }
        assertEquals(16, before.size)
        assertEquals(before, SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use(::rows))
    }

    @Test fun historicalChainAndInjectedUpgradeFailureLeaveReadableData() {
        for (version in listOf(1, 6, 7)) {
            val name = "synthetic-monthly-chain-" + version + ".db"
            val file = fixture(name, version)
            if (version == 7) {
                val before = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use(::rows)
                val fail = object : Migration(7, 8) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        MIGRATION_7_8.migrate(db)
                        throw SQLiteFullException("synthetic v8 migration failure")
                    }
                }
                Room.databaseBuilder(context, DailyFlowDatabase::class.java, name).addMigrations(fail).build().useTestDatabase { db ->
                    val error = runCatching { db.openHelper.writableDatabase }.exceptionOrNull()
                    assertTrue(error is SQLiteFullException)
                }
                SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                    assertEquals(7, db.version)
                    db.rawQuery("SELECT title FROM tasks WHERE id='synthetic'", null).use {
                        assertTrue(it.moveToFirst())
                        assertEquals("Example task", it.getString(0))
                    }
                }
                assertEquals(before, SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use(::rows))
            }
            DailyFlowDatabase.open(context, name).useTestDatabase {
                assertEquals(8, it.openHelper.writableDatabase.version)
                BackupSchema.checkDatabase(it.openHelper.readableDatabase)
            }
        }
    }
}
