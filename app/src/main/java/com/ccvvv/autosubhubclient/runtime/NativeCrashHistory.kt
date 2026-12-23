package com.ccvvv.autosubhubclient.runtime

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * Collects Android's post-mortem process exit metadata. Native SIGSEGV/SIGABRT
 * cannot be caught by Kotlin; Android exposes the tombstone trace on next launch.
 */
internal object NativeCrashHistory {
    private const val PREFS = "native_crash_history"
    private const val KEY_LAST_REPORTED = "last_reported_timestamp"
    private const val MAX_TRACE_BYTES = 2 * 1024 * 1024

    fun collect(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val lastReported = prefs.getLong(KEY_LAST_REPORTED, 0L)
        val manager = app.getSystemService(ActivityManager::class.java) ?: return
        val exits = runCatching {
            manager.getHistoricalProcessExitReasons(app.packageName, 0, 8)
        }.getOrElse {
            ProbeDiagnostics.record(app.filesDir, "native_exit_history_read_failed",
                JSONObject().put("error", it.javaClass.name).put("message", it.message.orEmpty()))
            return
        }
        val fresh = exits.filter { it.timestamp > lastReported }.sortedBy { it.timestamp }
        if (fresh.isEmpty()) return

        val dir = File(app.filesDir, "probe-diagnostics").apply { mkdirs() }
        val summary = JSONArray()
        var newest = lastReported
        fresh.forEachIndexed { index, info ->
            newest = maxOf(newest, info.timestamp)
            val item = JSONObject()
                .put("timestamp", info.timestamp)
                .put("reason", info.reason)
                .put("reason_name", reasonName(info.reason))
                .put("status", info.status)
                .put("importance", info.importance)
                .put("process", info.processName.orEmpty())
                .put("description", info.description.orEmpty().take(2000))
                .put("pss_kb", info.pss)
                .put("rss_kb", info.rss)
            summary.put(item)
            runCatching { info.traceInputStream?.use { input ->
                val file = File(dir, "native-exit-${info.timestamp}.tombstone.pb")
                val digest = MessageDigest.getInstance("SHA-256")
                val header = java.io.ByteArrayOutputStream()
                var total = 0
                FileOutputStream(file).use { output ->
                    val buffer = ByteArray(8192)
                    while (total < MAX_TRACE_BYTES) {
                        val count = input.read(buffer, 0, minOf(buffer.size, MAX_TRACE_BYTES - total))
                        if (count <= 0) break
                        output.write(buffer, 0, count)
                        digest.update(buffer, 0, count)
                        if (header.size() < 32) header.write(buffer, 0, minOf(count, 32 - header.size()))
                        total += count
                    }
                }
                if (total > 0) {
                    item.put("trace_file", file.name)
                    item.put("trace_bytes", total)
                    item.put("trace_sha256", digest.digest().joinToString("") { "%02x".format(it) })
                    item.put("trace_header_hex", header.toByteArray().joinToString("") { "%02x".format(it) })
                    item.put("trace_format", "protobuf-binary")
                } else {
                    file.delete()
                }
            } }.onFailure {
                item.put("trace_read_error", it.javaClass.name + ": " + it.message.orEmpty())
            }
        }
        ProbeDiagnostics.record(app.filesDir, "android_historical_process_exits",
            JSONObject().put("count", summary.length()).put("items", summary))
        prefs.edit().putLong(KEY_LAST_REPORTED, newest).apply()
    }

    private fun reasonName(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_CRASH -> "CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
        ApplicationExitInfo.REASON_OTHER -> "OTHER"
        else -> "UNKNOWN"
    }
}
