package com.dailyflow.app.calendar

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteFullException
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.backup.*
import com.dailyflow.app.data.*
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28],application=Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class CalendarMigrationSafetyTest {
    @Test fun nativeMigrationFullRollsBackOldRowsAndCanLaterUpgrade()=runBlocking {
        val context=ApplicationProvider.getApplicationContext<Context>();val name="SYNTHETIC-migration-full-${UUID.randomUUID()}.db"
        val schema=JSONObject(javaClass.classLoader!!.getResourceAsStream("com.dailyflow.app.data.DailyFlowDatabase/5.json")!!.bufferedReader().readText()).getJSONObject("database")
        context.openOrCreateDatabase(name,Context.MODE_PRIVATE,null).use{old->
            val tables=schema.getJSONArray("entities")
            for(i in 0 until tables.length()){val t=tables.getJSONObject(i);val table=t.getString("tableName");old.execSQL(t.getString("createSql").replace("$"+"{TABLE_NAME}",table));val indices=t.getJSONArray("indices");for(j in 0 until indices.length())old.execSQL(indices.getJSONObject(j).getString("createSql").replace("$"+"{TABLE_NAME}",table))}
            val setup=schema.getJSONArray("setupQueries");for(i in 0 until setup.length())old.execSQL(setup.getString(i))
            old.execSQL("INSERT INTO tasks(id,title,note,startDate,sortOrder,createdAt,updatedAt,priority,stateRevision) VALUES('SYNTHETIC-old','SYNTHETIC title','keep note',0,0,1,2,0,7)")
            old.execSQL("INSERT INTO task_day_states VALUES('SYNTHETIC-old',0,1,12345)");old.version=5
        }
        val callback=object:SupportSQLiteOpenHelper.Callback(6) {
            override fun onCreate(db:SupportSQLiteDatabase){error("Existing V5 must never be recreated")}
            override fun onUpgrade(db:SupportSQLiteDatabase,oldVersion:Int,newVersion:Int){
                assertEquals(5,oldVersion);assertEquals(6,newVersion)
                val injected=object:SupportSQLiteDatabase by db {
                    override fun execSQL(sql:String){if(sql.startsWith("CREATE TABLE calendar_years"))throw SQLiteFullException("SYNTHETIC migration page budget");db.execSQL(sql)}
                }
                MIGRATION_5_6.migrate(injected)
            }
        }
        val helper=PreservingOpenHelper().create(SupportSQLiteOpenHelper.Configuration.builder(context).name(name).callback(callback).allowDataLossOnRecovery(false).build())
        try{try{helper.writableDatabase;fail("Injected native migration full must fail")}catch(e:Exception){assertTrue(BackupDiskSpace.isFull(e))}}finally{helper.close()}
        assertTrue(context.getDatabasePath(name).exists())
        context.openOrCreateDatabase(name,Context.MODE_PRIVATE,null).use{old->
            assertEquals(5,old.version)
            old.rawQuery("SELECT title,note,stateRevision FROM tasks WHERE id='SYNTHETIC-old'",null).use{assertTrue(it.moveToFirst());assertEquals("SYNTHETIC title",it.getString(0));assertEquals("keep note",it.getString(1));assertEquals(7,it.getInt(2))}
            old.rawQuery("SELECT completed,updatedAt FROM task_day_states",null).use{assertTrue(it.moveToFirst());assertEquals(1,it.getInt(0));assertEquals(12345,it.getInt(1))}
            old.rawQuery("SELECT COUNT(*) FROM sqlite_master WHERE name='calendar_datasets'",null).use{assertTrue(it.moveToFirst());assertEquals(0,it.getInt(0))}
            old.rawQuery("PRAGMA integrity_check",null).use{assertTrue(it.moveToFirst());assertEquals("ok",it.getString(0))}
        }
        val upgraded=DailyFlowDatabase.open(context,name)
        try{assertEquals(7,upgraded.openHelper.writableDatabase.version);assertEquals("keep note",upgraded.taskDao().task("SYNTHETIC-old")!!.note);assertEquals(12345L,upgraded.taskDao().dayState("SYNTHETIC-old",LocalDate.ofEpochDay(0))!!.updatedAt);BackupSchema.checkDatabase(upgraded.openHelper.readableDatabase)}finally{upgraded.close()}
    }
}
