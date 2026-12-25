package com.ccvvv.autosubhubclient.runtime

import android.os.Debug
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Samples app memory during large candidate preparation; it never changes heap limits or concurrency. */
internal class ProbeMemoryDiagnostics(private val emit: (String) -> Unit) {
    private val running = AtomicBoolean(false)
    @Volatile private var sampler: Thread? = null
    @Volatile private var peakJavaUsed = 0L
    @Volatile private var peakNativeAllocated = 0L
    @Volatile private var peakPssKb = 0L
    @Volatile private var sampleCount = 0L
    private var startedAt = 0L

    fun start(candidateCount: Int) {
        if (!running.compareAndSet(false, true)) return
        startedAt = SystemClock.elapsedRealtime()
        sample()
        emit("内存监控开始：候选节点 $candidateCount；采样间隔 100 ms")
        sampler = thread(name = "probe-memory-sampler", isDaemon = true) {
            while (running.get()) {
                try { sample(); Thread.sleep(SAMPLE_INTERVAL_MS) }
                catch (_: InterruptedException) { break }
            }
        }
    }

    fun mark(stage: String, parsedNodes: Int) {
        sample()
        emit("内存阶段：$stage；节点累计 $parsedNodes；${snapshotText()}")
    }

    fun finish(stage: String, parsedNodes: Int) {
        if (!running.compareAndSet(true, false)) return
        sampler?.interrupt()
        sampler?.join(500)
        sample()
        val elapsed = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0)
        emit("内存监控结束：$stage；节点累计 $parsedNodes；耗时 ${elapsed} ms；峰值 Java Heap ${mb(peakJavaUsed)} MB；峰值 Native Heap ${mb(peakNativeAllocated)} MB；峰值 PSS ${mb(peakPssKb * 1024)} MB；采样 ${sampleCount} 次")
    }

    private fun sample() {
        val runtime = Runtime.getRuntime()
        val javaUsed = (runtime.totalMemory() - runtime.freeMemory()).coerceAtLeast(0)
        val nativeAllocated = Debug.getNativeHeapAllocatedSize().coerceAtLeast(0)
        val pssKb = Debug.getPss().toLong().coerceAtLeast(0)
        if (javaUsed > peakJavaUsed) peakJavaUsed = javaUsed
        if (nativeAllocated > peakNativeAllocated) peakNativeAllocated = nativeAllocated
        if (pssKb > peakPssKb) peakPssKb = pssKb
        sampleCount++
    }

    private fun snapshotText(): String {
        val runtime = Runtime.getRuntime()
        val javaUsed = runtime.totalMemory() - runtime.freeMemory()
        val nativeAllocated = Debug.getNativeHeapAllocatedSize()
        val pssKb = Debug.getPss().toLong()
        return "Java Heap ${mb(javaUsed)} / ${mb(runtime.maxMemory())} MB；Native Heap ${mb(nativeAllocated)} MB；PSS ${mb(pssKb * 1024)} MB"
    }

    private fun mb(bytes: Long): String = String.format(java.util.Locale.US, "%.1f", bytes / 1024.0 / 1024.0)
    companion object { private const val SAMPLE_INTERVAL_MS = 100L }
}
