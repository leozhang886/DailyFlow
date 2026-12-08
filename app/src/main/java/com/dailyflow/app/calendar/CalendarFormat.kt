package com.dailyflow.app.calendar

import android.util.JsonReader
import android.util.JsonToken
import android.util.JsonWriter
import java.io.*
import java.net.URI
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.time.LocalDate
import java.time.DayOfWeek

class CalendarFailure(message:String):Exception(message)
internal fun calendarRequire(value:Boolean,message:String="年度日历文件无效，原数据未改变") { if(!value)throw CalendarFailure(message) }
data class CalendarSource(val title:String,val issuer:String,val documentNumber:String,val url:String,val publishedOn:String,val referenceSha256:String)
data class CalendarFileDay(val date:LocalDate,val type:CalendarDayType,val holidayName:String?,val evidenceRef:String?,
    val statutoryHoliday: Boolean? = null)
data class CalendarHolidayPeriod(
    val periodId: String, val title: String, val startDate: LocalDate, val endDate: LocalDate, val evidenceRef: String,
) {
    operator fun contains(date: LocalDate): Boolean = date in startDate..endDate
}
data class AnnualCalendar(val year:Int,val dataVersion:String,val sourceRefs:List<CalendarSource>,val days:List<CalendarFileDay>,
    val synthetic:Boolean=false, val formatVersion: Int = 1, val periods: List<CalendarHolidayPeriod>? = null) {
    val region:String get()="CN-MAINLAND"
}
class VerifiedCalendar internal constructor(
    value: AnnualCalendar,
    val datasetId: String,
    val archiveSha256: String,
    val verification: CalendarVerification = CalendarVerification(
        source = if (value.synthetic) CalendarSourceConfirmation.SYNTHETIC_TEST else CalendarSourceConfirmation.PENDING,
        integrity = CalendarIntegrityStatus.VERIFIED,
    ),
) {
    val value: AnnualCalendar = value.copy(
        sourceRefs = java.util.Collections.unmodifiableList(ArrayList(value.sourceRefs)),
        days = java.util.Collections.unmodifiableList(ArrayList(value.days)),
        periods = value.periods?.let { java.util.Collections.unmodifiableList(ArrayList(it)) },
    )
}

/** No URL is fetched. Hashes prove byte/content integrity, not the official publisher's signature. */
object CalendarFormat {
    const val MAX_BYTES=1024*1024
    private fun sha(bytes:ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it)}
    private fun JsonWriter.nullable(name:String,value:String?) { name(name);if(value==null)nullValue() else value(value) }
    private fun JsonWriter.sources(sources:List<CalendarSource>) {
        beginArray();for(s in sources){beginObject().name("title").value(s.title).name("issuer").value(s.issuer)
            .name("documentNumber").value(s.documentNumber).name("url").value(s.url).name("publishedOn").value(s.publishedOn)
            .name("referenceSha256").value(s.referenceSha256).endObject()};endArray()
    }
    fun sourcesJson(sources:List<CalendarSource>):String=StringWriter().also{out->JsonWriter(out).use{it.sources(sources)}}.toString()
    private fun JsonWriter.periods(value: List<CalendarHolidayPeriod>) {
        beginArray()
        for (period in value.sortedWith(compareBy({ it.startDate }, { it.endDate }, { it.periodId }))) {
            beginObject().name("periodId").value(period.periodId).name("title").value(period.title)
                .name("startDate").value(period.startDate.toString()).name("endDate").value(period.endDate.toString())
                .name("evidenceRef").value(period.evidenceRef).endObject()
        }
        endArray()
    }
    fun periodsJson(value: List<CalendarHolidayPeriod>): String =
        StringWriter().also { text -> JsonWriter(text).use { it.periods(value) } }.toString()
    fun decodePeriods(text: String): List<CalendarHolidayPeriod> = JsonReader(StringReader(text)).use { reader ->
        readPeriods(reader).also { calendarRequire(reader.peek() == JsonToken.END_DOCUMENT) }
    }
    private fun payload(value:AnnualCalendar,checksum:String?=null):ByteArray=StringWriter().also{out->JsonWriter(out).use{w->
        w.beginObject().name("formatVersion").value(value.formatVersion.toLong()).name("region").value(value.region).name("year").value(value.year.toLong())
            .name("dataVersion").value(value.dataVersion).name("synthetic").value(value.synthetic).name("sourceRefs");w.sources(value.sourceRefs)
        w.name("days").beginArray();for(d in value.days.sortedBy{it.date}){w.beginObject().name("date").value(d.date.toString()).name("type").value(d.type.name)
            w.nullable("holidayName",d.holidayName);w.nullable("evidenceRef",d.evidenceRef)
            if (value.formatVersion == 2) w.name("statutoryHoliday").value(checkNotNull(d.statutoryHoliday))
            w.endObject()
        };w.endArray()
        if (value.formatVersion == 2) {
            w.name("periods").periods(checkNotNull(value.periods))
        }
        if(checksum!=null)w.name("payloadSha256").value(checksum)
        w.endObject()
    }}.toString().toByteArray(Charsets.UTF_8)
    fun contentHash(value:AnnualCalendar):String=sha(payload(value))
    fun encode(value:AnnualCalendar):ByteArray=payload(value,contentHash(value))
    private fun JsonReader.fields(expected:Set<String>,optional:Set<String> = emptySet(),read:(String)->Unit) {
        val seen=mutableSetOf<String>();beginObject();while(hasNext()){val key=nextName();calendarRequire((key in expected || key in optional) && seen.add(key));read(key)}
        endObject();calendarRequire(seen.containsAll(expected))
    }
    private fun JsonReader.text(max:Int=500):String {calendarRequire(peek()==JsonToken.STRING);return nextString().also{calendarRequire(it.length<=max && it.none{c->c.isISOControl()})}}
    private fun JsonReader.nullText(max:Int=80):String?=if(peek()==JsonToken.NULL){nextNull();null}else text(max)
    private fun JsonReader.integer():Int {calendarRequire(peek()==JsonToken.NUMBER);val s=nextString();calendarRequire(s.matches(Regex("0|[1-9][0-9]*")));return s.toIntOrNull()?:throw CalendarFailure("年份超出支持范围")}
    private fun JsonReader.flag(): Boolean {
        calendarRequire(peek() == JsonToken.BOOLEAN)
        return nextBoolean()
    }
    private fun readSources(r:JsonReader):List<CalendarSource> {
        val list=mutableListOf<CalendarSource>();r.beginArray();while(r.hasNext()){
            calendarRequire(list.size<16);val values=mutableMapOf<String,String>()
            r.fields(setOf("title","issuer","documentNumber","url","publishedOn","referenceSha256")){key->values[key]=r.text(1000)}
            list+=CalendarSource(values.getValue("title"),values.getValue("issuer"),values.getValue("documentNumber"),values.getValue("url"),values.getValue("publishedOn"),values.getValue("referenceSha256"))
        };r.endArray();return list
    }
    fun decodeSources(text:String):List<CalendarSource> = JsonReader(StringReader(text)).use{r->val s=readSources(r);calendarRequire(r.peek()==JsonToken.END_DOCUMENT);s}
    fun verify(value:AnnualCalendar,allowSynthetic:Boolean=false) {
        calendarRequire(value.formatVersion in 1..2,"不支持的日历格式版本")
        val version2 = value.formatVersion == 2
        calendarRequire((value.periods != null) == version2, "日历格式与假期区间字段不匹配")
        calendarRequire(value.year in 1..9999 && value.dataVersion.isNotBlank() && value.dataVersion.length<=80)
        calendarRequire(!value.synthetic || allowSynthetic,"合成测试日历不能用于正式导入")
        calendarRequire(sourcesJson(value.sourceRefs).length<=30000,"来源元数据过长，无法保证完整备份")
        calendarRequire(value.sourceRefs.isNotEmpty() && value.sourceRefs.size<=16,"缺少可核对的年度来源")
        value.sourceRefs.forEach { s ->
            calendarRequire(s.title.isNotBlank() && s.title.length<=500 && s.issuer.isNotBlank() && s.issuer.length<=500 && s.documentNumber.isNotBlank() && s.documentNumber.length<=500)
            calendarRequire(s.referenceSha256.matches(Regex("[0-9a-f]{64}")),"来源校验信息缺失")
            LocalDate.parse(s.publishedOn)
            val uri=URI(s.url);val host=uri.host?.lowercase()
            calendarRequire(uri.scheme=="https" && uri.userInfo==null && uri.port==-1 && uri.fragment==null && host!=null && (host=="gov.cn" || host.endsWith(".gov.cn")),"来源须为可人工核对的政府HTTPS文档")
        }
        val first=LocalDate.of(value.year,1,1);val last=LocalDate.of(value.year,12,31)
        calendarRequire(value.days.size==first.lengthOfYear(),"年度日期不完整")
        calendarRequire(value.days.map{it.date}.toSet().size==value.days.size,"存在重复日期")
        value.days.forEach { d ->
            calendarRequire(d.date in first..last && d.type!=CalendarDayType.UNKNOWN,"年度范围或日期类型不完整")
            calendarRequire(d.holidayName==null || d.holidayName.isNotBlank() && d.holidayName.length<=80)
            val weekend=d.date.dayOfWeek in setOf(DayOfWeek.SATURDAY,DayOfWeek.SUNDAY)
            calendarRequire(when(d.type){CalendarDayType.NORMAL_WORKDAY,CalendarDayType.ADJUSTED_REST_DAY->!weekend;CalendarDayType.NORMAL_REST_DAY,CalendarDayType.MAKEUP_WORKDAY->weekend;else->true},"日期类型与星期冲突")
            if(d.type in setOf(CalendarDayType.LEGAL_HOLIDAY,CalendarDayType.ADJUSTED_REST_DAY,CalendarDayType.MAKEUP_WORKDAY))
                calendarRequire(!d.holidayName.isNullOrBlank() && d.evidenceRef?.toIntOrNull() in value.sourceRefs.indices,"特殊日期缺少来源关联")
            if(d.evidenceRef!=null)calendarRequire(d.evidenceRef.toIntOrNull() in value.sourceRefs.indices)
            calendarRequire((d.statutoryHoliday != null) == version2, "日历格式与法定节日字段不匹配")
            if (version2 && d.type == CalendarDayType.LEGAL_HOLIDAY) calendarRequire(d.statutoryHoliday == true)
            if (d.statutoryHoliday == true) {
                calendarRequire(d.type.workStatus == CalendarWorkStatus.REST && d.evidenceRef?.toIntOrNull() in value.sourceRefs.indices,
                    "法定节日标记与休息状态或来源冲突")
            }
        }
        value.periods?.let { verifyPeriods(it, value, first, last) }
    }

    private fun verifyPeriods(periods: List<CalendarHolidayPeriod>, value: AnnualCalendar, first: LocalDate, last: LocalDate) {
        calendarRequire(periods.size <= 32 && periods.map { it.periodId }.toSet().size == periods.size, "假期区间数量或标识无效")
        for (period in periods) {
            calendarRequire(period.periodId.isNotBlank() && period.periodId.length <= 120 && period.periodId.none { it.isISOControl() })
            calendarRequire(period.title.isNotBlank() && period.title.length <= 80 && period.title.none { it.isISOControl() })
            calendarRequire(period.startDate.year in 1..9999 && period.endDate.year in 1..9999 &&
                period.startDate <= period.endDate && period.startDate <= last && period.endDate >= first, "假期区间不覆盖声明年度")
            calendarRequire(period.evidenceRef.toIntOrNull() in value.sourceRefs.indices, "假期区间缺少有效来源")
            calendarRequire(value.days.none { it.date in period && it.type.workStatus != CalendarWorkStatus.REST },
                "假期区间与工作日安排冲突")
        }
        calendarRequire(periods.sortedBy { it.startDate }.zipWithNext().none { (a, b) -> a.endDate >= b.startDate },
            "假期区间重叠")
    }

    private fun readPeriods(reader: JsonReader): List<CalendarHolidayPeriod> = buildList {
        reader.beginArray()
        while (reader.hasNext()) {
            calendarRequire(size < 32)
            val fields = mutableMapOf<String, String>()
            reader.fields(setOf("periodId", "title", "startDate", "endDate", "evidenceRef")) {
                fields[it] = reader.text(120)
            }
            add(CalendarHolidayPeriod(
                fields.getValue("periodId"), fields.getValue("title"), LocalDate.parse(fields.getValue("startDate")),
                LocalDate.parse(fields.getValue("endDate")), fields.getValue("evidenceRef"),
            ))
        }
        reader.endArray()
    }
    fun decode(input:InputStream,allowSynthetic:Boolean=false,expectedArchiveSha256: String? = null):VerifiedCalendar {
        try {
            val out=ByteArrayOutputStream();val buf=ByteArray(8192);var size=0
            while(true){val n=input.read(buf);if(n<0)break;size+=n;calendarRequire(size<=MAX_BYTES,"日历文件超过1MiB上限");out.write(buf,0,n)}
            val bytes=out.toByteArray()
            val archiveSha = sha(bytes)
            calendarRequire(expectedArchiveSha256 == null || archiveSha == expectedArchiveSha256, "日历文件SHA-256校验失败")
            val decoder=Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            val text=decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString()
            var year=0;var version="";var sources=emptyList<CalendarSource>();val days=mutableListOf<CalendarFileDay>();var checksum="";var synthetic=false
            var formatVersion = 0
            var periods: List<CalendarHolidayPeriod>? = null
            JsonReader(StringReader(text)).use { r ->r.isLenient=false
                r.fields(setOf("formatVersion","region","year","dataVersion","synthetic","sourceRefs","days","payloadSha256"), setOf("periods")){key->when(key){
                    "formatVersion"->formatVersion=r.integer()
                    "region"->calendarRequire(r.text()=="CN-MAINLAND","不支持的日历地区")
                    "year"->year=r.integer();"dataVersion"->version=r.text(80)
                    "synthetic"->synthetic=r.flag()
                    "sourceRefs"->sources=readSources(r)
                    "payloadSha256"->checksum=r.text(64)
                    "periods"->periods=readPeriods(r)
                    "days"->{r.beginArray();while(r.hasNext()){
                        calendarRequire(days.size<366);var date:LocalDate?=null;var type:CalendarDayType?=null;var name:String?=null;var ref:String?=null
                        var statutory: Boolean? = null
                        r.fields(setOf("date","type","holidayName","evidenceRef"),setOf("statutoryHoliday")){k->when(k){"date"->date=LocalDate.parse(r.text(10));"type"->type=CalendarDayType.valueOf(r.text(40));"holidayName"->name=r.nullText();"evidenceRef"->ref=r.nullText(4);"statutoryHoliday"->statutory=r.flag()}}
                        days+=CalendarFileDay(checkNotNull(date),checkNotNull(type),name,ref,statutory)
                    };r.endArray()}
                }};calendarRequire(r.peek()==JsonToken.END_DOCUMENT)
            }
            val value=AnnualCalendar(year,version,sources,days,synthetic,formatVersion,periods);verify(value,allowSynthetic)
            calendarRequire(checksum.matches(Regex("[0-9a-f]{64}")) && checksum==contentHash(value),"日历内容SHA-256校验失败")
            return VerifiedCalendar(value,checksum,archiveSha)
        } catch(e:CalendarFailure){throw e} catch(_:Exception){throw CalendarFailure("日历读取或格式校验失败，原数据未改变")}
    }
}
