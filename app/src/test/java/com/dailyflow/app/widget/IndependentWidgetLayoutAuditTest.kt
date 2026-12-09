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
class IndependentWidgetLayoutAuditTest {
    private val app get()=ApplicationProvider.getApplicationContext<DailyFlowApplication>()
    private val day=LocalDate.of(2026,11,6)
    @get:Rule val name=org.junit.rules.TestName()
    @Before fun main(){Dispatchers.setMain(UnconfinedTestDispatcher())}
    @After fun reset(){Dispatchers.resetMain()}
    private fun nodes(v:View):List<View> = listOf(v)+if(v is ViewGroup)(0 until v.childCount).flatMap{nodes(v.getChildAt(it))}else emptyList()
    private fun tasks(done:Boolean=false,n:Int=1)=WidgetSnapshot(day,(1..n).map{TaskOccurrence("audit-$it",day,"审计长标题 $it <>&🙂 "+"中文".repeat(30),"",done,false,false,priority=Priority.HIGH,reminder=ReminderSetting(true,600))})
    private suspend fun verify(w:Int,h:Int,font:Float,state:WidgetSnapshot,night:Boolean=false) {
        if(night)RuntimeEnvironment.setQualifiers("w411dp-h891dp-night")
        val cfg=Configuration(app.resources.configuration).apply{fontScale=font}
        @Suppress("DEPRECATION") val metrics=DisplayMetrics().apply{setTo(app.resources.displayMetrics);scaledDensity=density*font}
        @Suppress("DEPRECATION") app.resources.updateConfiguration(cfg,metrics)
        val result=GlanceRemoteViews().compose(app,DpSize(w.dp,h.dp)){DailyWidgetContent(state)}
        val root=result.remoteViews.apply(app,null) as ViewGroup;val pxw=(w*metrics.density).toInt();val pxh=(h*metrics.density).toInt()
        root.measure(View.MeasureSpec.makeMeasureSpec(pxw,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(pxh,View.MeasureSpec.EXACTLY));root.layout(0,0,pxw,pxh)
        val out=File(System.getProperty("user.dir"),"build/independent-widget-audit/layout/${name.methodName}").apply{mkdirs()}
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
            if(text.contains("打开")) {
                var target:View=v;while(!target.hasOnClickListeners()&&target.parent is View)target=target.parent as View
                val bounds=Rect(0,0,target.width,target.height);root.offsetDescendantRectToMyCoords(target,bounds)
                if(target.hasOnClickListeners()&&bounds.top>=0&&bounds.bottom<=pxh&&bounds.width()>0&&bounds.height()>0)openTargets++
                row.put("clickTarget",bounds.toShortString()).put("clickable",target.hasOnClickListeners())
            }
            rows.put(row)
        }
        File(out,"measurement.json").writeText(JSONObject().put("source","Production DailyWidgetContent -> GlanceRemoteViews -> apply/measure/layout/draw under Robolectric SDK28 native graphics; not a Launcher screenshot").put("dpWidth",w).put("dpHeight",h).put("fontScale",font).put("night",night).put("loading",state.loading).put("attention",state.attention?.name).put("tasks",state.tasks.size).put("completed",state.completedCount).put("visibleOpenTargets",openTargets).put("texts",rows).put("problems",JSONArray(problems)).toString(),Charsets.UTF_8)
        assertTrue("No fully visible open-app target; ${problems.joinToString()}",openTargets>0)
        assertTrue(problems.joinToString("\n"),problems.isEmpty())
    }
    @Test fun compactNormalEmptyKeepsAllContentAndOpenEntryVisible()=runTest{verify(180,200,1f,WidgetSnapshot(day))}
    @Test fun compactDoubleFontEmptyKeepsOpenEntryVisible()=runTest{verify(180,200,2f,WidgetSnapshot(day))}
    @Test fun compactExtremeFontEmptyKeepsOpenEntryVisible()=runTest{verify(180,200,3f,WidgetSnapshot(day))}
    @Test fun compactExtremeFontLoadingKeepsOpenEntryVisible()=runTest{verify(180,200,3f,WidgetSnapshot(day,loading=true))}
    @Test fun mediumExtremeFontEmptyKeepsOpenEntryVisible()=runTest{verify(240,280,3f,WidgetSnapshot(day))}
    @Test fun mediumExtremeFontLoadingKeepsOpenEntryVisible()=runTest{verify(240,280,3f,WidgetSnapshot(day,loading=true))}
    @Test fun compactAllCompletedDoubleFontDoesNotClipCompletionFooter()=runTest{verify(180,200,2f,tasks(true))}
    @Test fun compactAllCompletedNormalFontDoesNotClipFooter()=runTest{verify(180,200,1f,tasks(true))}
    @Test fun mediumAllCompletedAndLongTitlesRemainWithinBounds()=runTest{verify(240,280,1f,tasks(true,3))}
    @Test fun largeNightLongTitlesMetadataAndFooterRemainWithinBounds()=runTest{verify(320,380,1f,tasks(false,9),true)}
    @Test fun extendedEightRowsIncludeFullyVisibleOpenEntry()=runTest{verify(420,520,1f,tasks(false,12))}
    @Test fun compactExtremeFontRecoveryStateHasVisibleAction()=runTest{verify(180,200,3f,WidgetSnapshot(day,attention=WidgetAttention.RECOVERY_REQUIRED))}
}
