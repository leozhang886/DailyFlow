package com.dailyflow.app.widget

import android.app.PendingIntent
import android.appwidget.*
import android.content.*
import android.view.*
import androidx.compose.ui.unit.*
import androidx.glance.GlanceId
import androidx.glance.action.actionParametersOf
import androidx.glance.appwidget.*
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.DailyFlowApplication
import com.dailyflow.app.backup.SyncProgress
import com.dailyflow.app.domain.*
import com.dailyflow.app.reminders.ReminderAlarmEntity
import java.io.File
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(ExperimentalCoroutinesApi::class,ExperimentalGlanceRemoteViewsApi::class)
class WidgetEnhancementInteractionTest {
    private val app get()=ApplicationProvider.getApplicationContext<DailyFlowApplication>()
    private val day get()=LocalDate.now()
    private val fakeId=object:GlanceId{}
    @Before fun main(){Dispatchers.setMain(UnconfinedTestDispatcher())}
    @After fun cleanup(){if(app.databaseWasInitialized)runCatching{app.database.close()};Dispatchers.resetMain()}
    private suspend fun create(title:String="Widget task",recurring:Boolean=false):TaskOccurrence{
        val id=app.repository.create(title,"",day,if(recurring)RecurrenceRule(Frequency.DAILY) else null)
        return app.repository.observeDay(day).first().first{it.taskId==id}
    }
    private suspend fun row(id:String)=app.repository.observeDay(day).first().first{it.taskId==id}
    private fun command(t:TaskOccurrence)=requireNotNull(WidgetActions.command(WidgetActions.parameters(t)))
    private fun nodes(v:View):List<View> = listOf(v)+if(v is ViewGroup)(0 until v.childCount).flatMap{nodes(v.getChildAt(it))}else emptyList()
    private suspend fun button(t:TaskOccurrence):View{
        val rv=GlanceRemoteViews().compose(app,DpSize(240.dp,280.dp)){DailyWidgetContent(WidgetSnapshot(day,listOf(t)))}.remoteViews
        val root=rv.apply(app,null);var v:View=nodes(root).first{it.contentDescription==(if(t.completed)"撤销完成：" else "完成：")+t.title}
        while(!v.hasOnClickListeners()&&v.parent is View)v=v.parent as View
        assertTrue(v.hasOnClickListeners());return v
    }
    private suspend fun waitFor(test:suspend()->Boolean)=withContext(Dispatchers.Default){withTimeout(8000){while(!test())delay(20)}}
    private fun bind(id:Int){val info=AppWidgetProviderInfo().apply{provider=ComponentName(app,DailyTaskWidgetReceiver::class.java);initialLayout=com.dailyflow.app.R.layout.widget_loading};shadowOf(AppWidgetManager.getInstance(app)).addInstalledProvider(info);shadowOf(AppWidgetManager.getInstance(app)).addBoundWidget(id,info)}
    @Test fun oldRenderedRowCannotBeRetargetedWhenAnotherTaskTakesItsPosition()=runTest{
        val a=create("A task");val b=create("B task");val old=button(a);button(b)
        assertTrue(old.performClick());shadowOf(android.os.Looper.getMainLooper()).idle();waitFor{row(a.taskId).completed}
        assertFalse(row(b.taskId).completed);assertEquals(1,app.database.taskDao().dayStateCount())
    }
    @Test fun directCallbackDoubleClickDoesNotUndoCompletion()=runTest{val t=create();repeat(2){CompleteWidgetAction().onAction(app,fakeId,WidgetActions.parameters(t))};assertTrue(row(t.taskId).completed);assertEquals(1,app.database.taskDao().dayStateCount())}
    @Test fun twentyConcurrentSnapshotsProduceOneWrite()=runTest{val t=create();val c=WidgetController(app.repository);val outcomes=withContext(Dispatchers.Default){(1..20).map{async{c.execute(command(t))}}.awaitAll()};assertEquals(1,outcomes.count{it==WidgetActionResult.APPLIED});assertEquals(19,outcomes.count{it==WidgetActionResult.STALE});assertEquals(1,app.database.taskDao().dayStateCount())}
    @Test fun completedSnapshotCanUndoOnceWithoutChangingOtherDay()=runTest{val t=create(recurring=true);performWidgetCommand(app,command(t));val done=row(t.taskId);repeat(2){performWidgetCommand(app,command(done))};assertFalse(row(t.taskId).completed);assertFalse(app.repository.observeDay(day.plusDays(1)).first().single().completed);assertEquals(0,app.database.taskDao().dayStateCount())}
    @Test fun deletingTaskMakesRetainedIntentHarmless()=runTest{val t=create();val old=button(t);app.repository.delete(t.taskId,day,EditScope.SERIES);assertTrue(old.performClick());shadowOf(android.os.Looper.getMainLooper()).idle();delay(200);assertEquals(0,app.database.taskDao().dayStateCount());assertEquals(0,app.database.taskDao().taskCount())}
    @Test fun staleDateIsRejectedWithoutChangingAnyOccurrence()=runTest{val t=create(recurring=true);assertEquals(WidgetActionResult.EXPIRED,WidgetController(app.repository).execute(command(t).copy(date=day.minusDays(1))));assertEquals(0,app.database.taskDao().dayStateCount())}
    @Test fun changedSeriesRevisionRejectsOldSnapshot()=runTest{val t=create(recurring=true);app.repository.setCompleted(t.taskId,day.plusDays(1),true);assertEquals(WidgetActionResult.STALE,WidgetController(app.repository).execute(command(t)));assertFalse(row(t.taskId).completed);assertTrue(app.repository.observeDay(day.plusDays(1)).first().single().completed)}
    @Test fun malformedParametersNeverReachWrite()=runTest{create();for(id in listOf("","x".repeat(101),"bad\n")){assertNull(WidgetActions.command(actionParametersOf(WidgetActions.format to 2,WidgetActions.taskId to id,WidgetActions.date to day.toString(),WidgetActions.expected to false,WidgetActions.target to true,WidgetActions.revision to 0L)))};assertEquals(0,app.database.taskDao().dayStateCount())}
    @Test fun uriIdentitySeparatesTaskDateRevisionTargetAndWidget()=runTest{val t=create(recurring=true);val c=command(t);val intents=listOf(WidgetClickIntents.intent(app,501,c),WidgetClickIntents.intent(app,502,c),WidgetClickIntents.intent(app,501,c.copy(taskId="other")),WidgetClickIntents.intent(app,501,c.copy(date=day.plusDays(1))),WidgetClickIntents.intent(app,501,c.copy(revision=1)),WidgetClickIntents.intent(app,501,c.copy(expected=true,target=false)));assertEquals(6,intents.map{it.data}.toSet().size);intents.forEach{assertNotNull(WidgetClickIntents.decode(app,it))}}
    @Test fun actualPendingIntentsAreImmutableAndDoNotShareExtrasIdentity()=runTest{val t=create();val a=WidgetClickIntents.intent(app,501,t);val b=WidgetClickIntents.intent(app,502,t);val pa=PendingIntent.getBroadcast(app,0,a,PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE);val pb=PendingIntent.getBroadcast(app,0,b,PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE);assertNotEquals(pa,pb);assertTrue(shadowOf(pa).isImmutable);assertEquals(a.data,shadowOf(pa).savedIntent.data)}
    @Test fun malformedReceiverUriActionAndComponentAreRejected()=runTest{val t=create();val valid=WidgetClickIntents.intent(app,501,t);for(bad in listOf(Intent(valid).setAction("external"),Intent(valid).setComponent(null),Intent(valid).setData(android.net.Uri.parse("dailyflow://widget-completion/501/x/no-date/0/0/1")),Intent(valid).setData(valid.data!!.buildUpon().appendQueryParameter("target","other").build()))){assertNull(WidgetClickIntents.decode(app,bad))}}
    @Test fun extrasCannotRetargetValidatedUri()=runTest{val t=create();val intent=WidgetClickIntents.intent(app,0,t).putExtra("taskId","other").putExtra("target",false);assertEquals(t.taskId,WidgetClickIntents.decode(app,intent)!!.second.taskId);assertTrue(WidgetClickIntents.decode(app,intent)!!.second.target)}
    @Test fun unboundOrForeignWidgetCannotUseCompletionReceiver()=runTest{val t=create();assertFalse(WidgetClickIntents.belongsToProvider(app,999));app.sendBroadcast(WidgetClickIntents.intent(app,999,t));shadowOf(android.os.Looper.getMainLooper()).idle();delay(100);assertEquals(0,app.database.taskDao().dayStateCount())}
    @Test fun twoWidgetsSharingSnapshotStillCompleteExactlyOnce()=runTest{val t=create();bind(501);bind(502);assertTrue(WidgetClickIntents.belongsToProvider(app,501));val one=WidgetClickIntents.decode(app,WidgetClickIntents.intent(app,501,t))!!.second;val two=WidgetClickIntents.decode(app,WidgetClickIntents.intent(app,502,t))!!.second;performWidgetCommand(app,one);performWidgetCommand(app,two);assertEquals(1,app.database.taskDao().dayStateCount());assertTrue(row(t.taskId).completed)}
    @Test fun errorMarkerCannotBeClearedByWidgetCompletion()=runTest{val t=create();val marker=ReminderAlarmEntity(taskId=t.taskId,date=day,dueAt=System.currentTimeMillis()+60000,token="test-error",state="ERROR",detail="safe test error");app.database.reminderDao().saveAlarm(marker);performWidgetCommand(app,command(t));assertEquals(marker,app.database.reminderDao().alarm());assertFalse(row(t.taskId).completed)}
    @Test fun restorePendingCannotBeClearedOrReplacedByWidget()=runTest{val t=create();val marker=app.reminders.restoreSync.create(true);app.database.reminderDao().saveAlarm(marker);SyncProgress.write(File(app.filesDir,"backup-sync"),marker.token,"QUEUED");val before=File(app.filesDir,"backup-sync").walkTopDown().filter{it.isFile}.associate{it.name to it.readBytes().toList()};performWidgetCommand(app,command(t));assertEquals(marker,app.database.reminderDao().alarm());assertFalse(row(t.taskId).completed);assertEquals(before,File(app.filesDir,"backup-sync").walkTopDown().filter{it.isFile}.associate{it.name to it.readBytes().toList()})}
    @Test fun databaseWriteFailureDoesNotProduceOptimisticSuccess()=runTest{val t=create();app.database.openHelper.writableDatabase.execSQL("CREATE TRIGGER widget_test_write_failure BEFORE INSERT ON task_day_states BEGIN SELECT RAISE(ABORT, 'synthetic host write failure'); END");performWidgetCommand(app,command(t));shadowOf(android.os.Looper.getMainLooper()).idle();assertEquals(0,app.database.taskDao().dayStateCount());assertFalse(row(t.taskId).completed);assertTrue(org.robolectric.shadows.ShadowToast.getTextOfLatestToast().toString().contains("未能确认保存"))}
    @Test fun titleDataAndExtrasMustAgreeAndNeverWriteCompletion()=runTest{val t=create();val good=WidgetNavigation.detailIntent(app,t.taskId,day);assertEquals(t.taskId to day,WidgetNavigation.destination(good));assertNull(WidgetNavigation.destination(Intent(good).putExtra(WidgetNavigation.TASK_ID,"other")));assertNull(WidgetNavigation.destination(Intent(good).putExtra(WidgetNavigation.DATE,"bad")));assertEquals(0,app.database.taskDao().dayStateCount())}
    @Test fun productionReceiversAreNotExportedAndNoInternetPermission(){val pm=app.packageManager;for(c in listOf(WidgetClickReceiver::class.java,DailyTaskWidgetReceiver::class.java,WidgetClockReceiver::class.java)){assertFalse(pm.getReceiverInfo(ComponentName(app,c),0).exported)};val permissions=pm.getPackageInfo(app.packageName,android.content.pm.PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty();assertFalse(permissions.contains("android.permission.INTERNET"))}
    @Test fun twoRealWidgetIdsAndDifferentRenderedSizesConvergeOnOneCompletion()=runTest{val t=create();bind(501);bind(502);val gm=GlanceAppWidgetManager(app);val views=listOf(501 to DpSize(180.dp,200.dp),502 to DpSize(320.dp,380.dp)).map{(id,size)->val rv=GlanceRemoteViews().compose(app,size){androidx.compose.runtime.CompositionLocalProvider(androidx.glance.LocalGlanceId provides gm.getGlanceIdBy(id)){DailyWidgetContent(WidgetSnapshot(day,listOf(t)))}}.remoteViews;val root=rv.apply(app,null);var v=nodes(root).first{it.contentDescription=="完成："+t.title};while(!v.hasOnClickListeners()&&v.parent is View)v=v.parent as View;v};views.forEach{assertTrue(it.performClick())};shadowOf(android.os.Looper.getMainLooper()).idle();waitFor{row(t.taskId).completed};assertEquals(1,app.database.taskDao().dayStateCount());val outputs=mutableListOf<WidgetSnapshot>();WidgetUpdates.refreshAll(app){outputs+=WidgetController(app.repository).snapshot()};assertEquals(2,outputs.size);assertTrue(outputs.all{it.tasks.single().completed})}
    @Test fun legacyUnversionedCallbackCannotChangeAnyTaskAfterUpgrade()=runTest{val a=create("previously displayed task");val b=create("task now occupying old row");val legacy=actionParametersOf(WidgetActions.taskId to b.taskId,WidgetActions.date to b.date.toString(),WidgetActions.expected to false,WidgetActions.revision to b.stateRevision,WidgetActions.target to true);CompleteWidgetAction().onAction(app,fakeId,legacy);assertFalse("upgrade-era legacy callbacks must only refresh",row(b.taskId).completed);assertFalse(row(a.taskId).completed);assertEquals(0,app.database.taskDao().dayStateCount())}
}
