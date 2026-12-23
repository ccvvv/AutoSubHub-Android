package com.ccvvv.autosubhubclient.runtime

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Crash-survivable markers for diagnosing native libbox failures. */
internal object ProbeDiagnostics {
    private const val DIRECTORY = "probe-diagnostics"
    private const val CURRENT = "last-run.log"
    private const val PREVIOUS = "previous-run.log"

    @Synchronized
    fun begin(filesDir: File, newTask: Boolean = true) {
        val dir = File(filesDir, DIRECTORY)
        if (!dir.exists()) dir.mkdirs()
        val current = File(dir, CURRENT)
        if (newTask && current.exists()) {
            val previous = File(dir, PREVIOUS)
            runCatching { if (previous.exists()) previous.delete() }
            runCatching { current.renameTo(previous) }
        }
        recordLocked(current, if (newTask) "run_started" else "batch_run_started", JSONObject())
    }

    @Synchronized
    fun record(filesDir: File, event: String, fields: JSONObject = JSONObject()) {
        val dir = File(filesDir, DIRECTORY)
        if (!dir.exists()) dir.mkdirs()
        recordLocked(File(dir, CURRENT), event, fields)
    }

    private fun recordLocked(file: File, event: String, fields: JSONObject) {
        val timestamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US).format(Date())
        val line = JSONObject().put("time", timestamp).put("event", event)
            .put("thread", Thread.currentThread().name).put("data", fields).toString()
        runCatching {
            FileOutputStream(file, true).bufferedWriter(Charsets.UTF_8).use { writer ->
                writer.append(line)
                writer.newLine()
                writer.flush()
            }
            FileOutputStream(file, true).use { stream -> stream.fd.sync() }
        }
    }
}
