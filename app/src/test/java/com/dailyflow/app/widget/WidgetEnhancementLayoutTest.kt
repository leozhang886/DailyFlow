package com.dailyflow.app.widget

import android.content.res.Configuration
import android.graphics.*
import android.util.DisplayMetrics
import android.view.*
import android.widget.TextView
import androidx.compose.ui.unit.*
import androidx.glance.appwidget.*
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.DailyFlowApplication
import com.dailyflow.app.domain.*
import java.io.File
import java.time.LocalDate
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.*

/** Actual production Glance -> RemoteViews -> Android views under the host framework. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28],qualifiers="w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(ExperimentalGlanceRemoteViewsApi::class, ExperimentalCoroutinesApi::class)
class WidgetEnhancementLayoutTest {
    private val app get()=ApplicationProvider.getApplicationContext<DailyFlowApplication>()
    private val day=LocalDate.of(2026,11,6)
    @Before fun main(){Dispatchers.setMain(UnconfinedTestDispatcher())}
    @After fun reset(){Dispatchers.resetMain()}
    private fun nodes(v:View):List<View> = listOf(v)+if(v is ViewGroup)(0 until v.childCount).flatMap{nodes(v.getChildAt(it))}else emptyList()
    private fun texts(v:View)=nodes(v).filterIsInstance<TextView>().map{it.text.toString()}
    private fun state(n:Int,done:Boolean=false)=WidgetSnapshot(day,(1..n).map{TaskOccurrence("test-$it",day,"行-$it","",done,false,false)})
    private suspend fun render(s:WidgetSnapshot,w:Int=240,h:Int=280,scale:Float=1f,save:String?=null):ViewGroup {
        val cfg=Configuration(app.resources.configuration).apply{fontScale=scale}
        @Suppress("DEPRECATION") val metrics=DisplayMetrics().apply{setTo(app.resources.displayMetrics);scaledDensity=density*scale}
        @Suppress("DEPRECATION") app.resources.updateConfiguration(cfg,metrics)
        val rv=GlanceRemoteViews().compose(app,DpSize(w.dp,h.dp)){DailyWidgetContent(s, today=day)}.remoteViews
        val root=rv.apply(app,null) as ViewGroup;val width=(w*metrics.density).toInt();val height=(h*metrics.density).toInt()
        root.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(height,View.MeasureSpec.EXACTLY));root.layout(0,0,width,height)
        if(save!=null){val bitmap=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888);root.draw(Canvas(bitmap));val file=File(System.getProperty("user.dir"),"build/phase2i-widget-evidence/$save.png");file.parentFile!!.mkdirs();file.outputStream().use{bitmap.compress(Bitmap.CompressFormat.PNG,100,it)}}
        return root
    }
    private fun inside(root:ViewGroup,view:View){val r=Rect(0,0,view.width,view.height);root.offsetDescendantRectToMyCoords(view,r);assertTrue("vertical: $r",r.top>=0&&r.bottom<=root.height);assertTrue("horizontal: $r",r.left>=0&&r.right<=root.width)}
    @Test fun smallSizeShowsOneActionableTaskAndActualTotals()=runTest{val root=render(state(8),180,200,save="small-host");assertEquals(1,texts(root).count{it.startsWith("行-")});assertTrue(texts(root).contains("完成 0 / 8"));inside(root,nodes(root).first{it.contentDescription=="完成：行-1"})}
    @Test fun mediumKeepsThreeRowsAndLargeKeepsFive()=runTest{assertEquals(3,texts(render(state(9))).count{it.startsWith("行-")});assertEquals(5,texts(render(state(9),320,380,save="large-host")).count{it.startsWith("行-")})}
    @Test fun extraLargeCanShowEightWithoutOverflow()=runTest{val root=render(state(20),420,520);val rows=nodes(root).filterIsInstance<TextView>().filter{it.text.startsWith("行-")};assertEquals(8,rows.size);rows.forEach{inside(root,it)}}
    @Test fun zeroTasksIsEmptyNotAllCompleted()=runTest{val s=state(0);assertFalse(s.allCompleted);assertEquals(0f,s.progress);assertTrue(texts(render(s)).contains("今天暂无任务，点此打开 App 添加"))}
    @Test fun singleTaskShowsFullCountAndOpenEntry()=runTest{val t=texts(render(state(1)));assertTrue(t.contains("已完成 0 / 1"));assertTrue(t.contains("打开 App"))}
    @Test fun allCompletedHasRealProgressAndUndoControl()=runTest{val s=state(2,true);assertEquals(1f,s.progress);val root=render(s);assertTrue(texts(root).contains("今日任务已完成 · 打开 App"));assertNotNull(nodes(root).firstOrNull{it.contentDescription=="撤销完成：行-1"})}
    @Test fun longChineseSpecialTitleIsPreservedButMeasuredWithinRow()=runTest{val title="中文 <>& \"特殊字符🙂 "+"长标题".repeat(45);val root=render(WidgetSnapshot(day,listOf(state(1).tasks.single().copy(title=title))),180,200);val t=nodes(root).filterIsInstance<TextView>().first{it.text.toString()==title};assertEquals(2,t.maxLines);inside(root,t)}
    @Test fun doubleFontReducesRowsKeepsTargetsAndTotal()=runTest{val root=render(state(12),240,280,2f,save="font2-host");assertTrue(texts(root).count{it.startsWith("行-")} in 1..2);nodes(root).filter{it.contentDescription?.startsWith("完成：")==true}.forEach{inside(root,it);assertTrue(it.width>=48&&it.height>=48)}}
    @Test fun extremeCompactFontFallsBackToCountAndOpenWithoutFakeEmpty()=runTest{val root=render(state(7),180,200,3f,save="small-font3-host");assertFalse(texts(root).any{it.startsWith("行-")||it.contains("暂无任务")});assertTrue(texts(root).contains("0 / 7"));val footer=nodes(root).filterIsInstance<TextView>().first{it.text.toString()=="打开全部"};inside(root,footer);val date=nodes(root).filterIsInstance<TextView>().first{it.text.toString()=="11/6"};assertEquals(day.toString(),date.contentDescription.toString());assertEquals(0,date.layout.getEllipsisCount(0));inside(root,date)}
    @Test fun darkModeResolvesAccessibleForeground()=runTest{RuntimeEnvironment.setQualifiers("w411dp-h891dp-night");val root=render(state(1),320,380,save="night-host");assertEquals(0xFFF1F5F9.toInt(),nodes(root).filterIsInstance<TextView>().first{it.text.toString()=="行-1"}.currentTextColor)}
    @Test fun lightModeResolvesForeground()=runTest{val root=render(state(1),320,380,save="day-host");assertEquals(0xFF172033.toInt(),nodes(root).filterIsInstance<TextView>().first{it.text.toString()=="行-1"}.currentTextColor)}
    @Test fun highPriorityAndRealReminderTimeAppearOnlyWithSpace()=runTest{val task=state(1).tasks.single().copy(priority=Priority.HIGH,reminder=ReminderSetting(true,615,-1));assertEquals("高优先级 · 提醒 提前1天 10:15",widgetTaskMetadata(task));val s=WidgetSnapshot(day,listOf(task));assertTrue(texts(render(s,320,380)).contains(widgetTaskMetadata(task)));assertFalse(texts(render(s,180,200)).contains(widgetTaskMetadata(task)))}
    @Test fun loadingNeverClaimsCompletion()=runTest{val t=texts(render(WidgetSnapshot(day,loading=true)));assertTrue(t.contains("加载中…"));assertFalse(t.any{it.startsWith("已完成")})}
    @Test fun restorePendingHidesTaskButtonsAndExplainsContinuation()=runTest{val root=render(state(2).copy(attention=WidgetAttention.RESTORE_PENDING));assertTrue(texts(root).contains(WidgetAttention.RESTORE_PENDING.message));assertFalse(nodes(root).any{it.contentDescription?.startsWith("完成：")==true});assertTrue(texts(root).contains("打开 App 处理"))}
    @Test fun safetyErrorDoesNotExposeTaskContentOrZeroSuccess()=runTest{val t=texts(render(state(2).copy(attention=WidgetAttention.RECOVERY_REQUIRED)));assertFalse(t.any{it.startsWith("行-")||it.startsWith("已完成")});assertTrue(t.contains(WidgetAttention.RECOVERY_REQUIRED.message))}
    @Test fun layoutPolicyRemainsBoundedForLargeDataAndInvalidFontScale(){for(w in listOf(180f,240f,320f,420f))for(s in listOf(1f,1.5f,2f,3f,Float.NaN)){val p=widgetLayoutPolicy(w,520f,s);assertTrue(p.visibleRows in 0..8);assertTrue(p.rowHeight>=48f)}}
}
