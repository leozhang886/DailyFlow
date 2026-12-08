package com.dailyflow.app.calendar

import android.app.Application
import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.backup.BackupSchema
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.data.RoomTaskRepository
import java.io.File
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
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
class IndependentCalendarSchemaAuditTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val day = LocalDate.of(2044,7,9)
    private val clock = Clock.fixed(Instant.parse("2044-07-09T08:00:00Z"),ZoneOffset.UTC)

    private fun export(version:Int):JSONObject {
        val path = "com.dailyflow.app.data.DailyFlowDatabase/$version.json"
        return javaClass.classLoader!!.getResourceAsStream(path)!!.bufferedReader().use {
            JSONObject(it.readText()).getJSONObject("database")
        }
    }

    private fun rows(db:SupportSQLiteDatabase, query:String):List<List<String?>> = db.query(query).use { cursor ->
        buildList { while(cursor.moveToNext()) add((0 until cursor.columnCount).map { cursor.getString(it) }) }
    }

    @Test fun populatedV5MigratesToV6WithExportedColumnsKeysAndIndexes() = runBlocking {
        val v5 = export(5)
        val name = "dailyflow.db"
        context.openOrCreateDatabase(name,Context.MODE_PRIVATE,null).use { old ->
            val tables = v5.getJSONArray("entities")
            for(i in 0 until tables.length()) {
                val table = tables.getJSONObject(i)
                val tableName = table.getString("tableName")
                old.execSQL(table.getString("createSql").replace("\${TABLE_NAME}",tableName))
                val indices = table.getJSONArray("indices")
                for(j in 0 until indices.length()) old.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}",tableName))
            }
            val setup = v5.getJSONArray("setupQueries")
            for(i in 0 until setup.length()) old.execSQL(setup.getString(i))
            old.execSQL("INSERT INTO categories VALUES('audit-category','synthetic category')")
            old.execSQL("INSERT INTO tasks(id,title,note,startDate,categoryId,sortOrder,createdAt,updatedAt,priority,stateRevision) VALUES('audit-legacy','synthetic title','synthetic note',?,'audit-category',2,3,4,1,50)",arrayOf(day.toEpochDay()))
            old.execSQL("INSERT INTO task_day_states VALUES('audit-legacy',?,1,1700000004444)",arrayOf(day.toEpochDay()))
            old.execSQL("INSERT INTO recurrence_versions VALUES('audit-legacy',?,'DAILY',2,0,NULL)",arrayOf(day.toEpochDay()))
            old.version = 5
        }
        val v7 = export(7)
        val tables = v7.getJSONArray("entities")
        val tableProof = JSONArray()
        repeat(2) {
            val migrated = DailyFlowDatabase.open(context,name)
            try {
                val sql = migrated.openHelper.readableDatabase
                assertEquals(7,sql.version)
                assertEquals(listOf(listOf(v7.getString("identityHash"))),rows(sql,"SELECT identity_hash FROM room_master_table WHERE id=42"))
                val expectedNames = (0 until tables.length()).map { tables.getJSONObject(it).getString("tableName") }.toSet()
                assertEquals(expectedNames,rows(sql,"SELECT name FROM sqlite_master WHERE type='table'").flatten()
                    .filterNot { it in setOf("room_master_table","sqlite_sequence","android_metadata","room_table_modification_log") }.toSet())
                for (i in 0 until tables.length()) {
                    val table = tables.getJSONObject(i)
                    val tableName = table.getString("tableName")
                    val fields = table.getJSONArray("fields")
                    val primary = table.getJSONObject("primaryKey").getJSONArray("columnNames")
                    val pk = (0 until primary.length()).map(primary::getString)
                    val columns = rows(sql,"PRAGMA table_info('$tableName')").associateBy { it[1] }
                    assertEquals(fields.length(),columns.size)
                    for (f in 0 until fields.length()) {
                        val field = fields.getJSONObject(f)
                        val columnName = field.getString("columnName")
                        val column = columns.getValue(columnName)
                        assertEquals("$tableName.$columnName affinity",field.getString("affinity"),column[2])
                        assertEquals("$tableName.$columnName nullability",if(field.getBoolean("notNull")) "1" else "0",column[3])
                        assertEquals("$tableName.$columnName primary key position",(pk.indexOf(columnName)+1).toString(),column[5])
                        if(field.has("defaultValue")) assertEquals(field.getString("defaultValue"),column[4])
                    }
                    val indices = table.getJSONArray("indices")
                    val diskIndices = rows(sql,"PRAGMA index_list('$tableName')").filter { it[3]=="c" }.associateBy { it[1] }
                    assertEquals(indices.length(),diskIndices.size)
                    for(j in 0 until indices.length()) {
                        val index = indices.getJSONObject(j)
                        val indexName = index.getString("name")
                        assertEquals(if(index.getBoolean("unique")) "1" else "0",diskIndices.getValue(indexName)[2])
                        val indexColumns = index.getJSONArray("columnNames")
                        assertEquals((0 until indexColumns.length()).map(indexColumns::getString),rows(sql,"PRAGMA index_info('$indexName')").map { it[2] })
                    }
                    val foreign = table.getJSONArray("foreignKeys")
                    val expectedForeign = (0 until foreign.length()).flatMap { j ->
                        val fk = foreign.getJSONObject(j)
                        val child = fk.getJSONArray("columns")
                        val parent = fk.getJSONArray("referencedColumns")
                        (0 until child.length()).map { k -> listOf(k.toString(),fk.getString("table"),child.getString(k),
                            parent.getString(k),fk.getString("onUpdate"),fk.getString("onDelete")) }
                    }.toSet()
                    assertEquals(expectedForeign,rows(sql,"PRAGMA foreign_key_list('$tableName')").map { it.subList(1,7) }.toSet())
                    tableProof.put(tableName)
                }
                assertEquals(listOf(listOf("ok")),rows(sql,"PRAGMA integrity_check"))
                assertTrue(rows(sql,"PRAGMA foreign_key_check").isEmpty())
                assertEquals("synthetic note",migrated.taskDao().task("audit-legacy")!!.note)
                assertEquals(1700000004444L,migrated.taskDao().dayState("audit-legacy",day)!!.updatedAt)
                assertEquals(CalendarDayType.UNKNOWN,CalendarRepository(migrated).classify(day).type)
            } finally { migrated.close() }
        }
        proof("v5-actual-v7",JSONObject().put("verifiedTablesAcrossTwoOpens",tableProof).put("identity",v7.getString("identityHash")))
    }

    @Test fun calendarAtomicUpdateRetainsHistoricalFieldsAndTrustedSource() = runBlocking {
        val db = DailyFlowDatabase.open(context)
        try {
            val tasks = RoomTaskRepository(db,clock)
            val id = tasks.create("synthetic completion title","synthetic completion note",day)
            tasks.setCompleted(id,day,true)
            val history = tasks.observeDay(day).first().single()
            fun input(version:String, weekendType:CalendarDayType):ByteArray {
                val start = day.withDayOfYear(1)
                val source = CalendarSource("synthetic annual schedule","synthetic issuer","TEST-ONLY",
                    "https://www.gov.cn/synthetic-audit","2043-12-01","1".repeat(64))
                val days = (0 until start.lengthOfYear()).map { index ->
                    val date = start.plusDays(index.toLong())
                    if(date==day && weekendType==CalendarDayType.MAKEUP_WORKDAY) CalendarFileDay(date,weekendType,"synthetic exception","0")
                    else CalendarFileDay(date,if(date.dayOfWeek.value<6) CalendarDayType.NORMAL_WORKDAY else CalendarDayType.NORMAL_REST_DAY,null,null)
                }
                return CalendarFormat.encode(AnnualCalendar(day.year,version,listOf(source),days,true))
            }
            var fail = false
            val repo = CalendarRepository(db,clock,allowSynthetic=true,fault={ if(fail && it=="calendar-before-commit") throw IOException("synthetic audit rollback") })
            val v1 = input("synthetic-v1",CalendarDayType.NORMAL_REST_DAY)
            val v2 = input("synthetic-v2",CalendarDayType.MAKEUP_WORKDAY)
            assertEquals(CalendarDayType.UNKNOWN,repo.classify(day).type)
            assertTrue(runCatching { CalendarRepository(db,clock).preview(v1.inputStream()) }.exceptionOrNull() is CalendarFailure)
            val first = repo.preview(v1.inputStream())
            assertTrue(repo.import(first.token,true).changed)
            assertFalse(repo.import(repo.preview(v1.inputStream()).token,true).changed)
            val installed = db.calendarDao().year(day.year)!!
            val classified = repo.classify(day)
            assertEquals(CalendarDayType.NORMAL_REST_DAY,classified.type)
            assertEquals(CalendarDayType.NORMAL_WORKDAY,repo.classify(day.minusDays(1)).type)
            assertTrue(runCatching { repo.preview(v2.copyOf(v2.size-2).inputStream()) }.exceptionOrNull() is CalendarFailure)
            val p2 = repo.preview(v2.inputStream())
            fail = true
            assertTrue(runCatching { repo.import(p2.token,true) }.exceptionOrNull() is IOException)
            assertEquals(installed,db.calendarDao().year(day.year))
            assertNull(db.calendarDao().dataset(p2.datasetId))
            fail = false
            assertTrue(repo.import(repo.preview(v2.inputStream()).token,true).changed)
            assertEquals(CalendarDayType.MAKEUP_WORKDAY,repo.classify(day).type)
            val dataset = db.calendarDao().dataset(p2.datasetId)!!
            assertEquals("synthetic-v2",dataset.dataVersion)
            assertTrue(dataset.sourceRefsJson.contains("TEST-ONLY"))
            assertEquals(clock.millis(),dataset.importedAt)
            assertEquals("SYNTHETIC",dataset.reviewStatus)
            assertEquals(CalendarDayType.UNKNOWN,CalendarRepository(db,clock).classify(day).type)
            assertEquals(CalendarDayType.UNKNOWN,repo.classify(day.plusYears(1)).type)
            val after = tasks.observeDay(day).first().single()
            assertEquals(history.title,after.title)
            assertEquals(history.note,after.note)
            assertEquals(history.completedAt,after.completedAt)
            assertTrue(after.completed)
            BackupSchema.checkDatabase(db.openHelper.readableDatabase)
            proof("calendar-atomic",JSONObject().put("before",classified.type.name).put("after",repo.classify(day).type.name)
                .put("rollbackVerified",true).put("unchangedCompletedAt",after.completedAt).put("syntheticOnly",true))
        } finally { db.close() }
    }

    private fun proof(name:String, value:JSONObject) {
        File("build/independent-calendar-audit","$name.json").apply {
            parentFile!!.mkdirs()
            writeText(value.toString(2),Charsets.UTF_8)
        }
    }
}
