package com.dailyflow.app.widget

import android.content.Context

/** Local, bounded diagnostics for this Debug build. Records no task content. */
internal object K80RefreshTrace {
    private const val PREFS = "k80-formal-widget-refresh-trace"
    private const val EVENTS = "events"
    private const val MAX_EVENTS = 24
    private val lock = Any()

    fun record(context: Context, stage: String, id: Int? = null, detail: String = "") {
        if (!usesK80NativeWidget()) return
        runCatching {
            synchronized(lock) {
                val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val line = buildString {
                    append(java.time.LocalTime.now().withNano(0)).append(" ").append(stage)
                    if (id != null) append(" #").append(id)
                    if (detail.isNotEmpty()) append(" · ").append(detail)
                }
                val events = prefs.getString(EVENTS, "").orEmpty().lineSequence().filter(String::isNotBlank)
                prefs.edit().putString(EVENTS, (events + line).toList().takeLast(MAX_EVENTS).joinToString("\n")).apply()
            }
        }
    }

    fun report(context: Context): String = synchronized(lock) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(EVENTS, "").orEmpty()
    }

    fun errorTypes(error: Throwable): String =
        generateSequence(error) { it.cause }.take(4).joinToString(" / ") { it.javaClass.simpleName }
}
