package com.ccvvv.autosubhubclient

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.os.Build
import android.os.Debug
import android.os.Process
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Small synchronous, app-private diagnostic journal for receipt upload failures.
 * Every append is flushed and fd.sync()'d before returning.
 */
object UploadDiagnostics {
    private const val TAG = "UploadDiagnostics"
    private const val MAX_LOG_BYTES = 1024L * 1024L
    private const val MAX_FILES = 5
    private val lock = Any()
    @Volatile private var currentStage: String = "IDLE"
    @Volatile private var currentZipBytes: Long = -1L

    private fun directory(filesDir: File): File =
        File(filesDir, "upload_diag").apply { if (!exists()) mkdirs() }

    private fun timestamp(): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US).format(Date())

    fun setUploadContext(stage: String, zipBytes: Long? = null) {
        currentStage = stage
        if (zipBytes != null) currentZipBytes = zipBytes
    }

    fun log(filesDir: File, event: String, details: String = "") {
        synchronized(lock) {
            try {
                val dir = directory(filesDir)
                val file = File(dir, "upload_diag.log")
                if (file.isFile && file.length() >= MAX_LOG_BYTES) {
                    val rotated = File(dir, "upload_diag_${System.currentTimeMillis()}.log")
                    if (!file.renameTo(rotated)) {
                        Log.e(TAG, "Unable to rotate diagnostic log")
                    }
                }
                val line = "${timestamp()} event=$event thread=${Thread.currentThread().name}" +
                    if (details.isBlank()) "\n" else " $details\n"
                appendSynced(File(dir, "upload_diag.log"), line)
                prune(dir)
            } catch (error: Throwable) {
                Log.e(TAG, "Unable to persist diagnostic event=$event", error)
            }
        }
    }

    fun readRecentSummary(filesDir: File, maxChars: Int = 6000): String {
        val dir = directory(filesDir)
        val files = dir.listFiles()?.filter {
            it.isFile && (it.name == "upload_diag.log" ||
                it.name.startsWith("upload_diag_") && it.name.endsWith(".log") ||
                it.name.startsWith("crash_") && it.name.endsWith(".log"))
        }?.sortedByDescending { it.lastModified() }?.take(MAX_FILES).orEmpty()
        if (files.isEmpty()) return "尚无持久化上传诊断记录"
        return runCatching {
            files.asReversed().joinToString("\\n") { file ->
                val content = file.readText(Charsets.UTF_8).takeLast(maxChars / files.size)
                "===== ${file.name} =====\\n$content"
            }.takeLast(maxChars)
        }.getOrElse { "读取上传诊断日志失败：${it.javaClass.simpleName}" }
    }

    fun logCallsite(filesDir: File, event: String) {
        val trace = Throwable("Callsite: $event")
        log(filesDir, event, "callsite=${trace.stackTraceToString().replace('\n', '|')}")
    }

    fun logMemory(filesDir: File, event: String, zipBytes: Long = currentZipBytes, details: String = "") {
        val runtime = Runtime.getRuntime()
        val memory = Debug.MemoryInfo()
        Debug.getMemoryInfo(memory)
        val javaUsed = runtime.totalMemory() - runtime.freeMemory()
        log(
            filesDir, event,
            "stage=$currentStage zip_bytes=$zipBytes java_heap_used_bytes=$javaUsed " +
                "java_heap_max_bytes=${runtime.maxMemory()} java_heap_total_bytes=${runtime.totalMemory()} " +
                "java_heap_free_bytes=${runtime.freeMemory()} native_heap_allocated_bytes=${Debug.getNativeHeapAllocatedSize()} " +
                "native_heap_size_bytes=${Debug.getNativeHeapSize()} native_heap_free_bytes=${Debug.getNativeHeapFreeSize()} " +
                "pss_kb=${memory.totalPss} $details"
        )
    }

    fun recordProcessExitReasons(app: Application) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        try {
            val manager = app.getSystemService(ActivityManager::class.java) ?: return
            val exits = manager.getHistoricalProcessExitReasons(app.packageName, 0, 5)
            exits.forEachIndexed { index, info ->
                val reason = when (info.reason) {
                    ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
                    ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
                    ApplicationExitInfo.REASON_CRASH -> "CRASH"
                    ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
                    ApplicationExitInfo.REASON_ANR -> "ANR"
                    ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
                    ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
                    ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
                    ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
                    ApplicationExitInfo.REASON_OTHER -> "OTHER"
                    else -> "REASON_${info.reason}"
                }
                var trace = ""
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    runCatching {
                        info.traceInputStream?.bufferedReader()?.use { reader ->
                            val buffer = CharArray(12000)
                            val count = reader.read(buffer)
                            if (count > 0) String(buffer, 0, count) else ""
                        }
                    }.onSuccess { trace = it.orEmpty() }
                }
                log(
                    app.filesDir, "PROCESS_EXIT_HISTORY",
                    "index=$index reason=$reason reason_code=${info.reason} " +
                        "timestamp_ms=${info.timestamp} description=${safe(info.description.orEmpty())} " +
                        if (trace.isBlank()) "" else "trace=${safe(trace)}"
                )
            }
        } catch (error: Throwable) {
            log(app.filesDir, "PROCESS_EXIT_HISTORY_ERROR", "error=${safe(error.stackTraceToString())}")
        }
    }

    fun writeCrash(app: Application, thread: Thread, error: Throwable) {
        synchronized(lock) {
            val dir = directory(app.filesDir)
            val name = "crash_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.log"
            val file = File(dir, name)
            val runtime = Runtime.getRuntime()
            val memory = Debug.MemoryInfo()
            Debug.getMemoryInfo(memory)
            runCatching {
                FileOutputStream(file, true).use { stream ->
                    val writer = PrintWriter(BufferedWriter(OutputStreamWriter(stream, Charsets.UTF_8)))
                    writer.println("time=${timestamp()}")
                    writer.println("thread=${thread.name}")
                    writer.println("exception_type=${error.javaClass.name}")
                    writer.println("upload_stage=${currentStage}")
                    writer.println("zip_bytes=${currentZipBytes}")
                    writer.println("java_heap_max_bytes=${runtime.maxMemory()}")
                    writer.println("java_heap_total_bytes=${runtime.totalMemory()}")
                    writer.println("java_heap_free_bytes=${runtime.freeMemory()}")
                    writer.println("native_heap_allocated_bytes=${Debug.getNativeHeapAllocatedSize()}")
                    writer.println("native_heap_size_bytes=${Debug.getNativeHeapSize()}")
                    writer.println("native_heap_free_bytes=${Debug.getNativeHeapFreeSize()}")
                    writer.println("pss_kb=${memory.totalPss}")
                    writer.println()
                    error.printStackTrace(writer)
                    writer.flush()
                    stream.fd.sync()
                }
            }
            runCatching {
                appendSynced(
                    File(dir, "upload_diag.log"),
                    "${timestamp()} event=UNCAUGHT_EXCEPTION crash_file=$name stage=$currentStage zip_bytes=$currentZipBytes\n"
                )
            }
            prune(dir)
        }
    }

    private fun appendSynced(file: File, value: String) {
        FileOutputStream(file, true).use { stream ->
            stream.write(value.toByteArray(Charsets.UTF_8))
            stream.flush()
            stream.fd.sync()
        }
    }

    private fun prune(dir: File) {
        val files = dir.listFiles()?.filter {
            it.isFile && (it.name == "upload_diag.log" ||
                it.name.startsWith("upload_diag_") && it.name.endsWith(".log") ||
                it.name.startsWith("crash_") && it.name.endsWith(".log"))
        }?.sortedByDescending { it.lastModified() }.orEmpty()
        val active = files.firstOrNull { it.name == "upload_diag.log" }
        val keep = files.filterNot { it.name == "upload_diag.log" }.take(MAX_FILES - 1).toMutableSet()
        active?.let { keep.add(it) }
        files.filterNot { it in keep }.forEach { it.delete() }
    }

    private fun safe(value: String): String =
        value.replace('\n', '|').replace('\r', ' ').take(16000)
}

class AutoSubHubApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        UploadDiagnostics.recordProcessExitReasons(this)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { UploadDiagnostics.writeCrash(this, thread, error) }
            if (previous != null) {
                previous.uncaughtException(thread, error)
            } else {
                Process.killProcess(Process.myPid())
                kotlin.system.exitProcess(10)
            }
        }
        UploadDiagnostics.log(filesDir, "APPLICATION_START")
    }
}
