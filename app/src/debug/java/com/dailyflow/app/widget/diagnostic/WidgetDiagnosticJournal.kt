package com.dailyflow.app.widget.diagnostic

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

internal data class DiagnosticSample(val widgetId: Int, val token: String)

internal enum class DiagnosticProbe { PANEL, FIXED, REAL }
internal enum class DiagnosticTransport { NONE, SERVICE, INLINE }

internal enum class DiagnosticEvent {
    PROVIDER_UPDATE, SNAPSHOT_READ, SNAPSHOT_READY, SNAPSHOT_BLOCKED, SNAPSHOT_TIMEOUT,
    REMOTE_VIEWS_BUILT, PAYLOAD_BYTES, UPDATE_SUBMITTED, REFRESH_REQUESTED, SERVICE_CREATED,
    FACTORY_REQUESTED, FACTORY_CREATED, FACTORY_REFRESHED, GET_COUNT, ROW_REQUESTED,
    ROW_RETURNED, ROW_MISSING, FACTORY_DESTROYED, ERROR,
}

internal class WidgetDiagnosticJournal(directory: File) {
    private val file = File(directory, "widget-diagnostic-v1.json")
    private val staging = File(directory, "widget-diagnostic-v1.next")

    fun begin(widgetId: Int, reason: String): DiagnosticSample {
        val sample = DiagnosticSample(widgetId, UUID.randomUUID().toString().take(16))
        trace(sample, DiagnosticProbe.PANEL, DiagnosticEvent.PROVIDER_UPDATE, detail = reason)
        return sample
    }

    fun trace(
        sample: DiagnosticSample?,
        probe: DiagnosticProbe,
        event: DiagnosticEvent,
        value: Int? = null,
        detail: String? = null,
    ) = synchronized(lock) {
        try {
            val state = readState()
            val samples = state.getJSONArray("samples")
            if (event == DiagnosticEvent.PROVIDER_UPDATE && sample != null) {
                for (index in (samples.length() - 1) downTo 0) {
                    if (samples.getJSONObject(index).getInt("id") == sample.widgetId) samples.remove(index)
                }
                samples.put(JSONObject().put("id", sample.widgetId).put("token", sample.token))
                if (samples.length() > MAX_SAMPLES) samples.remove(0)
            }
            if (sample != null && event in FACTORY_EVENTS) {
                for (index in 0 until samples.length()) {
                    val current = samples.getJSONObject(index)
                    if (current.getString("token") == sample.token) {
                        current.put(probe.name, true)
                        break
                    }
                }
            }
            val events = state.getJSONArray("events")
            val now = System.currentTimeMillis()
            val row = JSONObject().put("time", now).put("probe", probe.name).put("event", event.name)
            sample?.let { row.put("id", it.widgetId).put("token", it.token) }
            value?.let { row.put("value", it) }
            // Only fixed diagnostic labels and exception class names enter this field.
            detail?.let { row.put("detail", it.take(64).filter { c -> c.isLetterOrDigit() || c in "_-." }) }
            events.put(row)
            if (events.length() > MAX_EVENTS) events.remove(0)
            FileOutputStream(staging).use { stream ->
                stream.write(state.toString().toByteArray(Charsets.UTF_8))
                stream.fd.sync()
            }
            Files.move(staging.toPath(), file.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Exception) {
            writeFailed = true
        }
    }

    fun report(activeIds: IntArray): String = synchronized(lock) {
        try {
            val state = readState()
            val samples = state.getJSONArray("samples")
            val events = state.getJSONArray("events")
            buildString {
                appendLine("B 固定集合的 Factory 状态")
                if (activeIds.isEmpty()) appendLine("尚未添加诊断 Widget")
                for (id in activeIds.sorted()) {
                    val latest = (0 until samples.length()).map(samples::getJSONObject).lastOrNull { it.getInt("id") == id }
                    val status = when {
                        latest == null -> "暂无此次更新的记录"
                        latest.optBoolean(DiagnosticProbe.FIXED.name) -> "Factory callback recorded"
                        writeFailed -> "写入曾失败，回调状态未知"
                        else -> "Factory has not been invoked"
                    }
                    appendLine("Widget #$id / ${latest?.optString("token").orEmpty()} / $status")
                }
                if (writeFailed) appendLine("诊断日志曾写入失败，事件可能不完整。")
                appendLine()
                appendLine("本地事件（最近 ${events.length()} 条）")
                val format = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSS xxx").withZone(ZoneId.systemDefault())
                for (index in 0 until events.length()) {
                    val row = events.getJSONObject(index)
                    append(format.format(Instant.ofEpochMilli(row.getLong("time"))))
                    if (row.has("id")) append(" #${row.getInt("id")}/${row.getString("token")}")
                    append(" ${row.getString("probe")} ${row.getString("event")}")
                    if (row.has("value")) append(" value=${row.getInt("value")}")
                    if (row.has("detail")) append(" ${row.getString("detail")}")
                    appendLine()
                }
            }
        } catch (_: Exception) {
            "诊断日志读取失败，无法判断回调状态。"
        }
    }

    private fun readState(): JSONObject =
        if (file.exists()) JSONObject(file.readText(Charsets.UTF_8))
        else JSONObject().put("samples", JSONArray()).put("events", JSONArray())

    companion object {
        private const val MAX_EVENTS = 192
        private const val MAX_SAMPLES = 32
        private val FACTORY_EVENTS = setOf(DiagnosticEvent.FACTORY_REQUESTED, DiagnosticEvent.FACTORY_CREATED)
        // The diagnostic Activity, Provider and Service all run in the app's default process.
        // Binder callbacks can still arrive on different threads.
        private val lock = Any()
        private var writeFailed = false

        fun from(context: Context) = WidgetDiagnosticJournal(context.applicationContext.noBackupFilesDir)
    }
}
