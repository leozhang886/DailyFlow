package com.dailyflow.app.widget

import android.os.Looper
import androidx.work.WorkInfo
import com.dailyflow.app.calendar.*
import java.io.ByteArrayInputStream
import java.io.File
import java.time.*
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

/** Synthetic annual input; verifies the actual production WorkManager worker, not an enum stub. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28,35])
@LooperMode(LooperMode.Mode.PAUSED)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class CalendarWorkerTest:Round3PressureAudit() {
    @Test fun committedYearIsAcknowledgedOnlyAfterRealWorkerExecution()=runBlocking {
        ClockWorkFixture(app).use { fixture ->
            val first=LocalDate.of(2040,1,1)
            val source=CalendarSource("SYNTHETIC worker fixture","SYNTHETIC","TEST","https://www.gov.cn/synthetic-test","2039-01-01","0".repeat(64))
            val annual=AnnualCalendar(2040,"SYNTHETIC-worker",listOf(source),(0 until 366).map { offset ->
                val date=first.plusDays(offset.toLong());CalendarFileDay(date,if(date.dayOfWeek.value>=6)CalendarDayType.NORMAL_REST_DAY else CalendarDayType.NORMAL_WORKDAY,null,null)
            },true)
            val repository=CalendarRepository(app.database,Clock.systemUTC(),allowSynthetic=true)
            val preview=repository.preview(ByteArrayInputStream(CalendarFormat.encode(annual)));repository.import(preview.token,true)
            CalendarSync.request(app);fixture.awaitStartupQueued()
            val before=fixture.infos("dailyflow-calendar-sync")
            assertEquals(1,before.size);assertTrue(before.all{!it.state.isFinished})
            assertNotNull(app.database.calendarDao().year(2040)!!.pendingSyncRevision)
            fixture.releaseWorkers()
            val deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10)
            var after=before
            while(after.none{it.state.isFinished}) {
                check(System.nanoTime()<deadline){"Calendar worker did not reach a terminal state"}
                shadowOf(Looper.getMainLooper()).idle();after=fixture.infos("dailyflow-calendar-sync");Thread.yield()
            }
            assertTrue(after.all{it.state==WorkInfo.State.SUCCEEDED})
            assertNull(app.database.calendarDao().year(2040)!!.pendingSyncRevision)
            assertEquals(CalendarDayType.UNKNOWN,app.calendars.classify(first).type)
            val folder=File("build/phase3a1-calendar/${method.methodName}").apply{mkdirs()}
            File(folder,"worker.json").writeText(JSONObject().put("synthetic",true).put("before",before.single().state.name).put("after",after.single().state.name).put("pendingCleared",true).toString())
        }
    }
}
