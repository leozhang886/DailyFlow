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
import org.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.*

/** Independently measure all visible content, including status bodies and the open-app target. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28],qualifiers="w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(ExperimentalGlanceRemoteViewsApi::class,ExperimentalCoroutinesApi::class)
class Phase2EWidgetProgressLayoutTest {
    private val app get()=ApplicationProvider.getApplicationContext<DailyFlowApplication>()
    private val day=LocalDate.of(2026,11,6)
    @get:Rule val name=org.junit.rules.TestName()
    @Before fun main(){Dispatchers.setMain(UnconfinedTestDispatcher())}
    @After fun reset(){Dispatchers.resetMain()}
    private fun nodes(v:View):List<View> = listOf(v)+if(v is ViewGroup)(0 until v.childCount).flatMap{nodes(v.getChildAt(it))}else emptyList()
    private fun tasks(done:Boolean=false,n:Int=1)=WidgetSnapshot(day,(1..n).map{TaskOccurrence("audit-$it",day,"审计长标题 $it <>&🙂 "+"中文".repeat(30),"",done,false,false,priority=Priority.HIGH,reminder=ReminderSetting(true,600))})
    private suspend fun verify(w:Int,h:Int,font:Float,state:WidgetSnapshot,night:Boolean=false,case:String="state") {
        RuntimeEnvironment.setQualifiers(if(night) "w411dp-h891dp-night" else "w411dp-h891dp")
        val cfg=Configuration(app.resources.configuration).apply{fontScale=font}
        @Suppress("DEPRECATION") val metrics=DisplayMetrics().apply{setTo(app.resources.displayMetrics);scaledDensity=density*font}
        @Suppress("DEPRECATION") app.resources.updateConfiguration(cfg,metrics)
        val result=GlanceRemoteViews().compose(app,DpSize(w.dp,h.dp)){DailyWidgetContent(state)}
        val root=result.remoteViews.apply(app,null) as ViewGroup;val pxw=(w*metrics.density).toInt();val pxh=(h*metrics.density).toInt()
        root.measure(View.MeasureSpec.makeMeasureSpec(pxw,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(pxh,View.MeasureSpec.EXACTLY));root.layout(0,0,pxw,pxh)
        val out=File(System.getProperty("user.dir"),"build/layout-fix-matrix/${name.methodName}/$case").apply{mkdirs()}
        val bitmap=Bitmap.createBitmap(pxw,pxh,Bitmap.Config.ARGB_8888);root.draw(Canvas(bitmap));File(out,"host-remoteviews.png").outputStream().use{bitmap.compress(Bitmap.CompressFormat.PNG,100,it)}
        val rows=JSONArray();val problems=mutableListOf<String>();var openTargets=0
        for(v in nodes(root).filterIsInstance<TextView>()) {
            if(v.visibility!=View.VISIBLE || v.text.isEmpty())continue
            val rect=Rect(0,0,v.width,v.height);root.offsetDescendantRectToMyCoords(v,rect)
            val text=v.text.toString();val row=JSONObject().put("text",text).put("rect",rect.toShortString()).put("width",v.width).put("height",v.height)
            val inside=rect.left>=0&&rect.top>=0&&rect.right<=pxw&&rect.bottom<=pxh&&v.width>0&&v.height>0
            row.put("insideWidget",inside)
            if(!inside)problems+="text outside widget: $text at ${rect.toShortString()}"
            val layout=v.layout
            if(layout!=null&&layout.lineCount>0){val textBottom=layout.getLineBottom(layout.lineCount-1);val contentHeight=v.height-v.compoundPaddingTop-v.compoundPaddingBottom;row.put("textLineBottom",textBottom).put("contentHeight",contentHeight)
                if(textBottom>contentHeight+1)problems+="text vertically clipped: $text ($textBottom > $contentHeight)"}
            if(!text.contains("审计长标题") && layout!=null && (0 until layout.lineCount).any { layout.getEllipsisCount(it)>0 }) problems+="status or navigation ellipsized: $text"
            if(text.contains("打开")) {
                var target:View=v;while(!target.hasOnClickListeners()&&target.parent is View)target=target.parent as View
                val bounds=Rect(0,0,target.width,target.height);root.offsetDescendantRectToMyCoords(target,bounds)
                if(target.hasOnClickListeners()&&bounds.top>=0&&bounds.bottom<=pxh&&bounds.width()>0&&bounds.height()>0)openTargets++
                row.put("clickTarget",bounds.toShortString()).put("clickable",target.hasOnClickListeners())
            }
            rows.put(row)
        }
        File(out,"measurement.json").writeText(JSONObject().put("source","Production DailyWidgetContent -> GlanceRemoteViews -> apply/measure/layout/draw under Robolectric SDK28 native graphics; not a Launcher screenshot").put("dpWidth",w).put("dpHeight",h).put("fontScale",font).put("night",night).put("loading",state.loading).put("attention",state.attention?.name).put("tasks",state.tasks.size).put("completed",state.completedCount).put("visibleOpenTargets",openTargets).put("texts",rows).put("problems",JSONArray(problems)).toString(),Charsets.UTF_8)
        val texts=nodes(root).filterIsInstance<TextView>().filter { it.visibility==View.VISIBLE }.map { it.text.toString() }
        if(state.loading) {
            assertTrue("Loading status lost",texts.any { it.contains("加载") })
            assertFalse("Loading presented as empty or complete",texts.any { it.contains("暂无任务") || it.contains("全部完成") || it.contains("今日任务已完成") })
        } else if(state.attention!=null || state.error) {
            assertTrue("Error or waiting status lost",texts.any { it.contains("需处理") || it.contains("待同步") || it.contains("计数暂不可用") })
            assertFalse("Error presented as successful empty list",texts.any { it.contains("暂无任务") || it.contains("全部完成") })
        } else if(state.allCompleted) {
            assertTrue("Exact complete progress missing",texts.any {
                Regex("[0-9]+[ ]*/[ ]*[0-9]+").find(it)?.value?.filterNot(Char::isWhitespace) ==
                    state.completedCount.toString() + "/" + state.tasks.size
            })
        } else if(state.tasks.isEmpty()) assertTrue("Empty status lost",texts.any { it.contains("暂无任务") })
        assertTrue("No fully visible open-app target; ${problems.joinToString()}",openTargets>0)
        assertTrue(problems.joinToString("\n"),problems.isEmpty())
    }
    private suspend fun matrix(w:Int,h:Int,font:Float) {
        val states=listOf("tasks" to tasks(false,9), "complete" to tasks(true,3),
            "loading" to WidgetSnapshot(day,loading=true),"empty" to WidgetSnapshot(day),
            "error" to WidgetSnapshot(day,error=true),
            "pending" to WidgetSnapshot(day,attention=WidgetAttention.RESTORE_PENDING))
        for((label,state) in states) verify(w,h,font,state,night=label=="tasks",case=label)
    }
    @Test fun smallFont1()=runTest{matrix(180,200,1f)}
    @Test fun smallFont1_2()=runTest{matrix(180,200,1.2f)}
    @Test fun smallFont1_5()=runTest{matrix(180,200,1.5f)}
    @Test fun smallFont1_8()=runTest{matrix(180,200,1.8f)}
    @Test fun smallFont2()=runTest{matrix(180,200,2f)}
    @Test fun smallFont3()=runTest{matrix(180,200,3f)}
    @Test fun mediumFont1()=runTest{matrix(240,280,1f)}
    @Test fun mediumFont1_2()=runTest{matrix(240,280,1.2f)}
    @Test fun mediumFont1_5()=runTest{matrix(240,280,1.5f)}
    @Test fun mediumFont1_8()=runTest{matrix(240,280,1.8f)}
    @Test fun mediumFont2()=runTest{matrix(240,280,2f)}
    @Test fun mediumFont3()=runTest{matrix(240,280,3f)}
    @Test fun largeFont1()=runTest{matrix(320,380,1f)}
    @Test fun largeFont1_2()=runTest{matrix(320,380,1.2f)}
    @Test fun largeFont1_5()=runTest{matrix(320,380,1.5f)}
    @Test fun largeFont1_8()=runTest{matrix(320,380,1.8f)}
    @Test fun largeFont2()=runTest{matrix(320,380,2f)}
    @Test fun largeFont3()=runTest{matrix(320,380,3f)}
    @Test fun extendedFont1()=runTest{matrix(420,520,1f)}
    @Test fun extendedFont1_2()=runTest{matrix(420,520,1.2f)}
    @Test fun extendedFont1_5()=runTest{matrix(420,520,1.5f)}
    @Test fun extendedFont1_8()=runTest{matrix(420,520,1.8f)}
    @Test fun extendedFont2()=runTest{matrix(420,520,2f)}
    @Test fun extendedFont3()=runTest{matrix(420,520,3f)}
    @Test fun minimumHeightFont1()=runTest{matrix(320,200,1f)}
    @Test fun minimumHeightFont1_2()=runTest{matrix(320,200,1.2f)}
    @Test fun minimumHeightFont1_5()=runTest{matrix(320,200,1.5f)}
    @Test fun minimumHeightFont1_8()=runTest{matrix(320,200,1.8f)}
    @Test fun minimumHeightFont2()=runTest{matrix(320,200,2f)}
    @Test fun minimumHeightFont3()=runTest{matrix(320,200,3f)}
    @Test fun wideFont1()=runTest{matrix(420,280,1f)}
    @Test fun wideFont1_2()=runTest{matrix(420,280,1.2f)}
    @Test fun wideFont1_5()=runTest{matrix(420,280,1.5f)}
    @Test fun wideFont1_8()=runTest{matrix(420,280,1.8f)}
    @Test fun wideFont2()=runTest{matrix(420,280,2f)}
    @Test fun wideFont3()=runTest{matrix(420,280,3f)}
    @Test fun narrowFont1()=runTest{matrix(180,380,1f)}
    @Test fun narrowFont1_2()=runTest{matrix(180,380,1.2f)}
    @Test fun narrowFont1_5()=runTest{matrix(180,380,1.5f)}
    @Test fun narrowFont1_8()=runTest{matrix(180,380,1.8f)}
    @Test fun narrowFont2()=runTest{matrix(180,380,2f)}
    @Test fun narrowFont3()=runTest{matrix(180,380,3f)}
}
