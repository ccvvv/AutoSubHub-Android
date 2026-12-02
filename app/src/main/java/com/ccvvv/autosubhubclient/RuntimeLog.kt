package com.ccvvv.autosubhubclient

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Shared bounded log for diagnostics emitted by background screens. */
internal object RuntimeLog {
    private const val PREFS = "client_runtime_log"
    private const val KEY_LOG = "content"
    private const val MAX_CHARS = 240_000

    @Synchronized
    fun append(context: Context, message: String) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        val previous = prefs.getString(KEY_LOG, "").orEmpty()
        val entry = "[$timestamp] $message"
        val updated = (if (previous.isEmpty()) entry else "$previous\n$entry").takeLast(MAX_CHARS)
        prefs.edit().putString(KEY_LOG, updated).apply()
    }

    fun read(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_LOG, null) ?: "运行日志：等待操作"
}
