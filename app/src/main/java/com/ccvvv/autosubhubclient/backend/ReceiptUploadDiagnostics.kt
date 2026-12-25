package com.ccvvv.autosubhubclient.backend

import android.os.Debug
import android.os.Process
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Durable upload breadcrumbs; metadata only, never receipt contents or credentials. */
class ReceiptUploadDiagnostics(private val filesDir: File) {
    private val file = File(filesDir, FILE_NAME)
    private var activeStage: String? = null
    private var lastCompletedStage: String? = null
    private val events = JSONArray()

    @Synchronized
    fun begin(receipt: File, candidate: File, manifest: File) {
        activeStage = "初始化"
        lastCompletedStage = null
        while (events.length() > 0) events.remove(0)
        appendEvent("upload_started")
        persist(JSONObject()
            .put("status", "IN_PROGRESS").put("started_at", now()).put("pid", Process.myPid())
            .put("receipt_bytes", receipt.length()).put("candidate_bytes", candidate.length())
            .put("manifest_bytes", manifest.length()).put("active_stage", activeStage)
            .put("last_completed_stage", JSONObject.NULL).put("events", events))
    }

    @Synchronized
    fun stage(name: String) {
        activeStage?.let { lastCompletedStage = it }
        activeStage = name
        appendEvent("stage_started:$name")
        persist(JSONObject()
            .put("status", "IN_PROGRESS").put("updated_at", now()).put("pid", Process.myPid())
            .put("active_stage", activeStage)
            .put("last_completed_stage", lastCompletedStage ?: JSONObject.NULL).put("events", events))
    }

    @Synchronized
    fun complete() {
        activeStage?.let { lastCompletedStage = it }
        appendEvent("upload_completed")
        persist(JSONObject()
            .put("status", "COMPLETED").put("completed_at", now()).put("pid", Process.myPid())
            .put("active_stage", JSONObject.NULL)
            .put("last_completed_stage", lastCompletedStage ?: JSONObject.NULL).put("events", events))
    }

    @Synchronized
    fun failed(error: Exception) {
        appendEvent("upload_failed:" + error.javaClass.simpleName)
        persist(JSONObject()
            .put("status", "FAILED").put("failed_at", now()).put("pid", Process.myPid())
            .put("active_stage", activeStage ?: JSONObject.NULL)
            .put("last_completed_stage", lastCompletedStage ?: JSONObject.NULL)
            .put("error_type", error.javaClass.simpleName).put("events", events))
    }

    companion object {
        private const val FILE_NAME = "ssh-receipt-upload-diagnostic.json"

        @JvmStatic
        fun readInterrupted(filesDir: File): String? {
            val file = File(filesDir, FILE_NAME)
            if (!file.isFile) return null
            return runCatching {
                val data = JSONObject(file.readText(Charsets.UTF_8))
                if (data.optString("status") != "IN_PROGRESS") return null
                val active = data.optString("active_stage", "未知阶段")
                val completed = data.optString("last_completed_stage", "无")
                val pid = data.optInt("pid", -1)
                val receiptBytes = data.optLong("receipt_bytes", -1L)
                val candidateBytes = data.optLong("candidate_bytes", -1L)
                val manifestBytes = data.optLong("manifest_bytes", -1L)
                "检测到上次 SSH 回执上传进程异常中断：最后开始阶段=$active；最后完成阶段=$completed；PID=$pid；回执=${receiptBytes}B；候选快照=${candidateBytes}B；manifest=${manifestBytes}B。诊断文件已保留。"
            }.getOrNull()
        }
    }

    private fun appendEvent(value: String) {
        if (events.length() >= 30) events.remove(0)
        events.put(JSONObject().put("time", now()).put("event", value))
    }

    private fun persist(data: JSONObject) {
        val runtime = Runtime.getRuntime()
        data.put("memory_heap_used_bytes", runtime.totalMemory() - runtime.freeMemory())
            .put("memory_heap_max_bytes", runtime.maxMemory())
            .put("native_heap_allocated_bytes", Debug.getNativeHeapAllocatedSize())
        val temporary = File(filesDir, "$FILE_NAME.tmp")
        check(temporary.parentFile?.isDirectory == true || temporary.parentFile?.mkdirs() == true) {
            "无法创建上传诊断目录"
        }
        FileOutputStream(temporary).use { output ->
            output.write(data.toString().toByteArray(Charsets.UTF_8))
            output.fd.sync()
        }
        if (file.exists() && !file.delete()) error("无法替换上传诊断记录")
        check(temporary.renameTo(file)) { "无法保存上传诊断记录" }
    }

    private fun now(): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US).format(Date())
}
