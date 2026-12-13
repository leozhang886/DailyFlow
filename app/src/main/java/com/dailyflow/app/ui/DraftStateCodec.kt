package com.dailyflow.app.ui

import com.dailyflow.app.domain.*
import java.io.*
import java.time.*
import java.util.Base64

/** Small, versioned SavedState strings. Not a second task database. */
object DraftStateCodec {
    private fun DataOutputStream.optional(value: String?){writeBoolean(value!=null);if(value!=null)writeUTF(value)}
    private fun DataInputStream.optional():String?=if(readBoolean())readUTF() else null
    private fun DataOutputStream.rule(rule: RecurrenceRule?) {
        writeBoolean(rule != null)
        if (rule == null) return
        writeUTF(rule.frequency.name)
        writeInt(rule.interval)
        writeInt(rule.weekdays.fold(0) { mask, day -> mask or (1 shl (day.value - 1)) })
        optional(rule.untilDate?.toString())
        writeInt(rule.monthDay ?: 0)
    }
    private fun DataInputStream.rule(version: Int): RecurrenceRule? {
        if (!readBoolean()) return null
        val frequency = Frequency.valueOf(readUTF())
        val interval = readInt()
        val mask = readInt()
        val weekdays = DayOfWeek.entries.filter { mask and (1 shl (it.value - 1)) != 0 }.toSet()
        val until = optional()?.let(LocalDate::parse)
        val monthDay = if (version >= 3) readInt().takeUnless { it == 0 } else null
        return RecurrenceRule(frequency, interval, weekdays, until, monthDay)
    }
    private fun DataOutputStream.draft(d:TaskDraft){
        writeUTF(d.title);writeUTF(d.note);writeUTF(d.date.toString());writeInt(d.scheduledMinute?:-1);writeUTF(d.priority.name);rule(d.rule)
        writeBoolean(d.reminder!=null);d.reminder?.let{writeBoolean(it.enabled);writeInt(it.minute);writeInt(it.offsetDays)};writeBoolean(d.reminderEdited)
    }
    private fun DataInputStream.draft(version:Int):TaskDraft {
        val title=readUTF();val note=readUTF();val date=LocalDate.parse(readUTF());val minute=readInt();val priority=Priority.valueOf(readUTF());val recurrence=rule(version)
        val reminder=if(version>=2&&readBoolean())ReminderSetting(readBoolean(),readInt(),readInt())else null
        val edited=version>=2&&readBoolean()
        return TaskDraft(title,note,date,minute.takeIf{it>=0},priority,recurrence,reminder,edited)
    }
    private fun encode(writer:DataOutputStream.()->Unit):String?=try{val bytes=ByteArrayOutputStream();DataOutputStream(bytes).use{it.writeInt(3);writer(it)};val raw=bytes.toByteArray();if(raw.size>32000)null else Base64.getEncoder().encodeToString(raw)}catch(_:Exception){null}
    private fun <T> decode(value:String?,reader:DataInputStream.(Int)->T):T?=try{if(value==null || value.length>44000)null else DataInputStream(ByteArrayInputStream(Base64.getDecoder().decode(value))).use{val version=it.readInt();require(version in 1..3);val result=reader(it,version);require(it.available()==0);result}}catch(_:Exception){null}
    fun encodeEditor(e:EditorState?):String?=e?.let{encode{draft(e.draft);draft(e.original);optional(e.taskId);optional(e.occurrenceDate?.toString());writeUTF(e.scope.name)}}
    fun decodeEditor(s:String?):EditorState?=decode(s){version->EditorState(draft(version),draft(version),optional(),optional()?.let(LocalDate::parse),EditScope.valueOf(readUTF()))}
    private fun DataOutputStream.settings(settings: RuleSettings) {
        writeUTF(settings.effectiveFrom.toString())
        writeUTF(settings.frequency.name)
        writeUTF(settings.intervalText)
        writeInt(settings.weekdays.fold(0) { mask, day -> mask or (1 shl (day.value - 1)) })
        optional(settings.untilDate?.toString())
        writeInt(settings.monthDay ?: 0)
    }

    private fun DataInputStream.settings(version: Int): RuleSettings {
        val date = LocalDate.parse(readUTF())
        val frequency = Frequency.valueOf(readUTF())
        val interval = readUTF()
        val mask = readInt()
        val weekdays = DayOfWeek.entries.filter { mask and (1 shl (it.value - 1)) != 0 }.toSet()
        val until = optional()?.let(LocalDate::parse)
        val monthDay = if (version >= 3) readInt().takeUnless { it == 0 } else null
        return RuleSettings(date, frequency, interval, weekdays, until, monthDay)
    }

    fun encodeRule(form: RuleForm?): String? = form?.let {
        encode {
            writeUTF(form.series.taskId)
            writeUTF(form.series.title)
            writeUTF(form.series.startDate.toString())
            rule(form.series.rule)
            writeLong(form.series.revision)
            settings(form.settings)
            settings(form.original)
            writeInt(form.series.changes.size)
            for (change in form.series.changes) {
                writeUTF(change.effectiveFrom.toString())
                rule(change.rule)
            }
            optional(form.appointment?.effectiveFrom?.toString())
        }
    }

    fun decodeRule(value: String?): RuleForm? = decode(value) { version ->
        val id = readUTF()
        val title = readUTF()
        val start = LocalDate.parse(readUTF())
        val initial = requireNotNull(rule(version))
        val revision = readLong()
        val current = settings(version)
        val original = settings(version)
        val changes = if (version >= 3) {
            val count = readInt()
            require(count in 0..2000)
            List(count) { RuleChange(LocalDate.parse(readUTF()), requireNotNull(rule(version))) }
        } else emptyList()
        val appointment = if (version >= 3) optional()?.let { day ->
            changes.single { it.effectiveFrom == LocalDate.parse(day) }
        } else null
        RuleForm(SeriesSummary(id, title, start, initial, revision, changes), current, original, appointment)
    }
}
