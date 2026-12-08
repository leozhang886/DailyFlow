package com.dailyflow.app.widget

import android.app.PendingIntent
import android.appwidget.*
import android.content.*
import android.view.*
import android.widget.TextView
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.unit.*
import androidx.glance.LocalGlanceId
import androidx.glance.appwidget.*
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.DailyFlowApplication
import com.dailyflow.app.domain.*
import java.time.LocalDate
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

/** Clicks the actual production RemoteViews controls through its private receiver, not a fake enum. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(ExperimentalGlanceRemoteViewsApi::class,ExperimentalCoroutinesApi::class)
class IndependentRenderedWidgetAuditTest {
    private val app get()=ApplicationProvider.getApplicationContext<DailyFlowApplication>()
    private val day get()=LocalDate.now()
    @Before fun main(){Dispatchers.setMain(UnconfinedTestDispatcher());if(runCatching{androidx.work.WorkManager.getInstance(app)}.isFailure)androidx.work.WorkManager.initialize(app,androidx.work.Configuration.Builder().build())}
    @After fun close(){if(app.databaseWasInitialized)app.database.close();Dispatchers.resetMain()}
    private suspend fun add(title:String,recurring:Boolean=false):TaskOccurrence{val id=app.repository.create(title,"synthetic UI audit",day,if(recurring)RecurrenceRule(Frequency.DAILY) else null);return app.repository.observeDay(day).first().first{it.taskId==id}}
    private suspend fun row(id:String,date:LocalDate=day)=app.repository.observeDay(date).first().first{it.taskId==id}
    private fun bind(id:Int){val info=AppWidgetProviderInfo().apply{provider=ComponentName(app,DailyTaskWidgetReceiver::class.java);initialLayout=com.dailyflow.app.R.layout.widget_loading};shadowOf(AppWidgetManager.getInstance(app)).addInstalledProvider(info);shadowOf(AppWidgetManager.getInstance(app)).addBoundWidget(id,info)}
    private fun nodes(v:View):List<View> = listOf(v)+if(v is ViewGroup)(0 until v.childCount).flatMap{nodes(v.getChildAt(it))}else emptyList()
    private fun clickable(v:View):View{var target=v;while(!target.hasOnClickListeners()&&target.parent is View)target=target.parent as View;assertTrue(target.hasOnClickListeners());return target}
    private suspend fun render(t:TaskOccurrence,id:Int,w:Int=240,h:Int=280):View{val gm=GlanceAppWidgetManager(app);return GlanceRemoteViews().compose(app,DpSize(w.dp,h.dp)){CompositionLocalProvider(LocalGlanceId provides gm.getGlanceIdBy(id)){DailyWidgetContent(WidgetSnapshot(day,listOf(t)))}}.remoteViews.apply(app,null)}
    private fun complete(root:View,title:String)=clickable(nodes(root).first{it.contentDescription=="完成："+title})
    private suspend fun await(test:suspend()->Boolean)=withContext(Dispatchers.Default){withTimeout(8000){while(!test())delay(20)}}
    private fun existingPi(t:TaskOccurrence,id:Int):PendingIntent{val pi=PendingIntent.getBroadcast(app,0,WidgetClickIntents.intent(app,id,t),PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE);assertNotNull("Production Glance composition must create this PendingIntent",pi);return pi}
    @Test fun nativeTitleAndCompletionClicksRemainSeparateAndReachCorrectRoomRow()=runTest{val a=add("独立界面A");val b=add("独立界面B");bind(701);val root=render(a,701);val title=nodes(root).filterIsInstance<TextView>().first{it.text.toString()==a.title};assertTrue(clickable(title).performClick());val intent=requireNotNull(shadowOf(app).nextStartedActivity);assertEquals(a.taskId to day,WidgetNavigation.destination(intent));assertEquals(0,app.database.taskDao().dayStateCount());assertTrue(complete(root,a.title).performClick());shadowOf(android.os.Looper.getMainLooper()).idle();await{row(a.taskId).completed};assertFalse(row(b.taskId).completed);assertEquals(1,app.database.taskDao().dayStateCount());assertNull(shadowOf(app).nextStartedActivity)}
    @Test fun actualDifferentSizeWidgetPendingIntentsAreImmutableAndConcurrentClicksAreIdempotent()=runTest{val t=add("独立多尺寸",true);bind(701);bind(702);val small=render(t,701,180,200);val large=render(t,702,320,380);val a=existingPi(t,701);val b=existingPi(t,702);assertNotEquals(a,b);assertTrue(shadowOf(a).isImmutable);assertTrue(shadowOf(b).isImmutable);assertNotEquals(shadowOf(a).savedIntent.data,shadowOf(b).savedIntent.data);assertTrue(complete(small,t.title).performClick());assertTrue(complete(large,t.title).performClick());shadowOf(android.os.Looper.getMainLooper()).idle();await{row(t.taskId).completed};assertEquals(1,app.database.taskDao().dayStateCount());assertEquals(t.stateRevision+1,row(t.taskId).stateRevision);assertFalse(row(t.taskId,day.plusDays(1)).completed)}
    @Test fun replacingRenderedRowCannotRetargetPreviouslyIssuedButton()=runTest{val a=add("旧行A");val b=add("新行B");bind(701);val old=render(a,701);val oldPi=existingPi(a,701);render(b,701);val newPi=existingPi(b,701);assertNotEquals(oldPi,newPi);assertEquals(a.taskId,WidgetClickIntents.decode(app,shadowOf(oldPi).savedIntent)!!.second.taskId);assertTrue(complete(old,a.title).performClick());shadowOf(android.os.Looper.getMainLooper()).idle();await{row(a.taskId).completed};assertFalse(row(b.taskId).completed);assertEquals(1,app.database.taskDao().dayStateCount())}
    @Test fun issuedCapabilityWithChangedProviderIsRejectedBeforeRoomWrite()=runTest{val t=add("失效组件");bind(799);val root=render(t,799);val foreign=AppWidgetProviderInfo().apply{provider=ComponentName(app,WidgetClockReceiver::class.java)};shadowOf(AppWidgetManager.getInstance(app)).putWidgetInfo(799,foreign);assertFalse(WidgetClickIntents.belongsToProvider(app,799));assertTrue(complete(root,t.title).performClick());shadowOf(android.os.Looper.getMainLooper()).idle();assertEquals(0,app.database.taskDao().dayStateCount());assertFalse(row(t.taskId).completed)}
}
