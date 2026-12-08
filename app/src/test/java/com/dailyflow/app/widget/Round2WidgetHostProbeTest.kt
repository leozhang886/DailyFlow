package com.dailyflow.app.widget

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Build
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.glance.appwidget.ExperimentalGlanceRemoteViewsApi
import androidx.glance.appwidget.GlanceRemoteViews
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.DailyFlowApplication
import com.dailyflow.app.domain.Priority
import com.dailyflow.app.domain.ReminderSetting
import com.dailyflow.app.domain.TaskOccurrence
import java.io.File
import java.time.LocalDate
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestName
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@OptIn(ExperimentalGlanceRemoteViewsApi::class,ExperimentalCoroutinesApi::class)
abstract class Round2WidgetProbe {
    protected val app get()=ApplicationProvider.getApplicationContext<DailyFlowApplication>()
    protected val day=LocalDate.of(2026,11,7)
    @get:Rule val name=TestName()
    @Before fun main(){Dispatchers.setMain(UnconfinedTestDispatcher())}
    @After fun finish(){if(app.databaseWasInitialized)app.database.close();Dispatchers.resetMain()}
    private fun nodes(v:View):List<View> = listOf(v)+if(v is ViewGroup)(0 until v.childCount).flatMap{nodes(v.getChildAt(it))}else emptyList()
    private fun rect(root:ViewGroup,v:View)=Rect(0,0,v.width,v.height).also{if(v!==root)root.offsetDescendantRectToMyCoords(v,it)}
    private fun shown(v:View)=generateSequence(v){it.parent as? View}.all{it.visibility==View.VISIBLE}
    private fun inside(a:Rect,b:Rect)=a.left>=b.left-1&&a.top>=b.top-1&&a.right<=b.right+1&&a.bottom<=b.bottom+1&&a.width()>0&&a.height()>0
    private fun clip(root:ViewGroup,v:View):Rect {
        val visible=rect(root,root)
        for(p in generateSequence(v.parent as? ViewGroup){it.parent as? ViewGroup}) {
            val bounds=rect(root,p)
            if(p.clipToPadding){bounds.left+=p.paddingLeft;bounds.top+=p.paddingTop;bounds.right-=p.paddingRight;bounds.bottom-=p.paddingBottom}
            if((p.clipChildren||p.clipToPadding)&&!visible.intersect(bounds)){visible.setEmpty();break}
            if(p===root)break
        }
        return visible
    }
    protected fun tasks(n:Int=9,done:Int=0)=WidgetSnapshot(day,(1..n).map{TaskOccurrence("round2-$it",day,"审计：任务 $it <>&🙂 "+"中文长标题".repeat(14),"",it<=done,false,false,priority=Priority.HIGH,reminder=ReminderSetting(true,600))})
    protected suspend fun sample(w:Int,h:Int,dpi:Int,scale:Float,label:String,state:WidgetSnapshot,click:Boolean=false,night:Boolean=false):List<String> {
        RuntimeEnvironment.setQualifiers("w411dp-h891dp"+(if(night)"-night" else "")+"-${dpi}dpi")
        val cfg=Configuration(app.resources.configuration).apply{fontScale=scale}
        @Suppress("DEPRECATION") val metrics=DisplayMetrics().apply{setTo(app.resources.displayMetrics);scaledDensity=density*scale}
        @Suppress("DEPRECATION") app.resources.updateConfiguration(cfg,metrics)
        val dm=app.resources.displayMetrics
        val pxw=(w*dm.density).roundToInt();val pxh=(h*dm.density).roundToInt()
        val root=GlanceRemoteViews().compose(app,DpSize(w.dp,h.dp)){DailyWidgetContent(state)}.remoteViews.apply(app,null) as ViewGroup
        root.measure(View.MeasureSpec.makeMeasureSpec(pxw,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(pxh,View.MeasureSpec.EXACTLY));root.layout(0,0,pxw,pxh)
        val problems=mutableListOf<String>();val rows=JSONArray();val text=nodes(root).filterIsInstance<TextView>().filter{shown(it)&&it.text.isNotEmpty()}
        val footer=text.singleOrNull{it.text.startsWith("打开")||it.text.startsWith("还有 ")||it.text.toString()=="今日任务已完成 · 打开 App"}
        val footerTarget=footer?.let{f->generateSequence(f as View){it.parent as? View}.firstOrNull{it.hasOnClickListeners()}}
        val footerRect=footerTarget?.let{rect(root,it)}
        if(footerTarget==null||footerRect==null||!inside(footerRect,clip(root,footerTarget)))problems+="missing or clipped footer target $footerRect"
        for(v in text) {
            val s=v.text.toString();val r=rect(root,v);val visible=clip(root,v);val layout=v.layout
            val bottom=if(layout!=null&&layout.lineCount>0)layout.getLineBottom(layout.lineCount-1) else -1
            val room=v.height-v.compoundPaddingTop-v.compoundPaddingBottom
            val ellipses=if(layout==null)0 else (0 until layout.lineCount).sumOf{layout.getEllipsisCount(it)}
            val taskTitle=s.contains("审计：任务")
            if(!inside(r,visible))problems+="text outside visible ancestor: $s $r clip=$visible"
            if(bottom<0||bottom>room+1)problems+="text layout cut: $s needs $bottom px, has $room px"
            if(ellipses>0&&!taskTitle)problems+="status/navigation/metadata ellipsized: $s"
            if(footerRect!=null&&v!==footer&&Rect.intersects(footerRect,r))problems+="text overlaps footer target: $s"
            rows.put(JSONObject().put("text",s).put("rect",r.toShortString()).put("ancestorClip",visible.toShortString()).put("lineBottom",bottom).put("contentHeight",room).put("ellipsisCount",ellipses).put("textSizePx",v.textSize))
        }
        val strings=text.map{it.text.toString()}
        when {
            state.loading -> if(strings.none{it.contains("加载")}||strings.any{it.contains("暂无任务")||it.contains("全部完成")})problems+="loading label missing or wrong"
            state.attention!=null||state.error -> if(strings.none{it.contains("待同步")||it.contains("需处理")||it.contains("计数暂不可用")}||strings.any{it.contains("暂无任务")||it.contains("全部完成")||it.contains("审计：任务")})problems+="attention label missing or stale data exposed"
            state.allCompleted -> if(strings.none{it.contains("全部完成")||it.contains("今日任务已完成")})problems+="missing all-complete label"
            state.tasks.isEmpty() -> if(strings.none{it.contains("暂无任务")})problems+="missing empty label"
            else -> if(strings.none{it.contains("${state.completedCount} / ${state.tasks.size}")})problems+="wrong count"
        }
        val shadow=shadowOf(app);var route:String?=null
        if(click&&footerTarget!=null){while(shadow.nextStartedActivity!=null){};footerTarget.performClick();route=shadow.nextStartedActivity?.dataString;if(route!="dailyflow://widget/today")problems+="wrong footer route: $route"}
        val out=File(System.getProperty("user.dir"),"build/round2-layout-probes/${javaClass.simpleName}/${name.methodName}/$w-$h-$dpi-$scale-$label").apply{mkdirs()}
        val json=JSONObject().put("sdk",Build.VERSION.SDK_INT).put("widthDp",w).put("heightDp",h).put("fontScale",scale).put("densityDpi",dm.densityDpi).put("widthPx",pxw).put("heightPx",pxh).put("font14Px",TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP,14f,dm)).put("font14LinearPx",14f*dm.density*scale).put("state",label).put("tasks",state.tasks.size).put("completed",state.completedCount).put("footer",footer?.text?.toString()).put("footerTarget",footerRect?.toShortString()).put("footerRoute",route).put("texts",rows).put("problems",JSONArray(problems))
        File(out,"measurement.json").writeText(json.toString(),Charsets.UTF_8)
        if(problems.isNotEmpty()||click){val bmp=Bitmap.createBitmap(pxw,pxh,Bitmap.Config.ARGB_8888);root.draw(Canvas(bmp));File(out,"host-remoteviews.png").outputStream().use{bmp.compress(Bitmap.CompressFormat.PNG,100,it)};bmp.recycle()}
        return problems.map{"${Build.VERSION.SDK_INT}/$w×$h/$dpi dpi/$scale/$label: $it"}
    }
    protected suspend fun matrix(w:Int,h:Int,dpis:List<Int>) {
        val problems=mutableListOf<String>()
        val states=listOf("loading" to WidgetSnapshot(day,loading=true),"empty" to WidgetSnapshot(day),"complete" to tasks(3,3),"tasks" to tasks(9,2),"pending" to WidgetSnapshot(day,attention=WidgetAttention.RESTORE_PENDING))
        for(dpi in dpis)for(scale in listOf(1f,1.2f,1.5f,1.8f,2f))for((label,state) in states)
            problems+=sample(w,h,dpi,scale,label,state,click=label=="empty"&&scale==2f,night=label=="tasks")
        assertTrue(problems.joinToString("\n"),problems.isEmpty())
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class Round2WidgetDensityProbeTest:Round2WidgetProbe(){
    private val densities=listOf(240,420)
    @Test fun small()=runBlocking{matrix(180,200,densities)}
    @Test fun medium()=runBlocking{matrix(240,280,densities)}
    @Test fun large()=runBlocking{matrix(320,380,densities)}
    @Test fun extended()=runBlocking{matrix(420,520,densities)}
    @Test fun smallestHeightAtMediumWidth()=runBlocking{matrix(240,200,listOf(420))}
    @Test fun intermediateLargeFontAttentionFooter()=runBlocking{
        val problems=mutableListOf<String>()
        for(scale in listOf(2.25f,2.49f,2.5f,3f))for(attention in WidgetAttention.entries)
            problems+=sample(180,200,160,scale,attention.name,WidgetSnapshot(day,attention=attention))
        assertTrue(problems.joinToString("\n"),problems.isEmpty())
    }
    @Test fun populatedCountsRemainReadable()=runBlocking{
        val s=tasks(5000,4999);val problems=mutableListOf<String>()
        for((w,h) in listOf(180 to 200,240 to 280))for(scale in listOf(1.5f,1.8f,2f))problems+=sample(w,h,160,scale,"5000-tasks",s)
        assertTrue(problems.joinToString("\n"),problems.isEmpty())
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class Round2WidgetModernFontProbeTest:Round2WidgetProbe(){
    @Test fun small()=runBlocking{matrix(180,200,listOf(420))}
    @Test fun medium()=runBlocking{matrix(240,280,listOf(420))}
    @Test fun large()=runBlocking{matrix(320,380,listOf(420))}
    @Test fun extended()=runBlocking{matrix(420,520,listOf(420))}
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class Round2WidgetLoadTransitionTest:Round2WidgetProbe(){
    @Test fun loadingThenRoomTask()=runBlocking{
        app.repository.create("审计：任务来自 Room","",day)
        val frames=withTimeout(10000){app.widgetStates.observeDate(day).take(2).toList()}
        assertTrue(frames.first().loading);assertFalse(frames.last().loading);assertEquals("审计：任务来自 Room",frames.last().tasks.single().title)
        val problems=sample(240,280,160,1.5f,"from-flow-loading",frames.first())+sample(240,280,160,1.5f,"from-flow-ready",frames.last())
        assertTrue(problems.joinToString("\n"),problems.isEmpty())
    }
    @Test fun loadingThenReadFailure()=runBlocking{
        app.repository.create("审计：任务不应显示","",day)
        app.database.openHelper.writableDatabase.execSQL("DROP TABLE tasks")
        val frames=withTimeout(10000){app.widgetStates.observeDate(day).take(2).toList()}
        assertTrue(frames.first().loading);assertFalse(frames.last().loading);assertTrue(frames.last().error);assertEquals(WidgetAttention.RECOVERY_REQUIRED,frames.last().attention);assertTrue(frames.last().tasks.isEmpty())
        val problems=sample(180,200,160,2f,"from-flow-loading",frames.first())+sample(180,200,160,2f,"from-flow-error",frames.last(),click=true)
        assertTrue(problems.joinToString("\n"),problems.isEmpty())
    }
}
