package com.ccvvv.autosubhubclient.runtime

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit

/** Ten-second bounded download prefilter. Warmup and formal sampling share one response stream. */
internal object DownloadPrefilter {
    const val WINDOW_MS = 10_000L
    const val OBSERVE_ONLY_MS = 3_000L
    const val SAMPLE_INTERVAL_MS = 1_000L
    const val STABLE_WINDOW_MS = 2_000L
    const val MIN_SPEED_BYTES_PER_SEC = 3_000_000.0
    const val MIN_SPEED_MBPS = 24.0
    const val CONFIG_TIMEOUT_MS = 5_000L
    const val WARMUP_ENABLED = true
    const val WARMUP_TIMEOUT_MS = 2_000L
    const val WARMUP_BYTES = 524_288L
    const val BYTE_LIMIT = Long.MAX_VALUE // No fixed byte cap; the 10-second deadline is authoritative.
    const val CONFIG_URL = "https://mensura.cdn-apple.com/api/v1/gm/config"

    data class ChunkResult(
        val bytes: Long,
        val incomplete: Boolean = false,
        val error: String? = null,
        val errorType: String? = null
    )

    data class WarmupResult(
        val bytes: Long = 0L,
        val elapsedMs: Long = 0L,
        val error: String? = null,
        val errorType: String? = null,
        val incomplete: Boolean = false,
        val unreachable: Boolean = false,
        val sameResponseStream: Boolean = false
    )

    data class Result(
        val status: String,
        val totalBytes: Long,
        val elapsedMs: Long,
        val speedBytesPerSec: Double,
        val requestCount: Int,
        val error: String? = null,
        val errorType: String? = null,
        val incomplete: Boolean = false,
        val configRetryCount: Int = 0,
        val warmup: WarmupResult = WarmupResult(),
        val warmupRetryCount: Int = 0,
        val downloadRetryCount: Int = 0,
        val targetHost: String? = null,
        val finalUrl: String? = null,
        val initialSpeedBytesPerSec: Double = 0.0,
        val steadySpeedBytesPerSec: Double = 0.0,
        val windowExtended: Boolean = false
    ) {
        // Compatibility/reporting field only. All decisions use bytes per second.
        val avgSpeedMbps: Double get() = speedBytesPerSec * 8.0 / 1_000_000.0
    }

    private data class Sample(val bytes: Long, val elapsedMs: Long) {
        val speedBytesPerSec: Double get() = bytes * 1000.0 / elapsedMs.coerceAtLeast(1L)
    }

    private class DownloadSession(
        val connection: HttpURLConnection,
        val input: java.io.InputStream,
        val finalUrl: String
    ) : AutoCloseable {
        override fun close() {
            runCatching { input.close() }
            connection.disconnect()
        }
    }

    /**
     * Samples in one-second slices. No rejection is possible during the first three seconds.
     * Thereafter the latest two-second rolling throughput must meet the threshold to pass.
     */
    fun measure(
        fetch: (remainingMs: Long, remainingBytes: Long) -> ChunkResult,
        warmup: () -> WarmupResult = { WarmupResult() },
        targetHost: String? = null,
        finalUrl: String? = null,
        configRetryCount: Int = 0,
        nowMs: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) }
    ): Result {
        val warmupResult = if (WARMUP_ENABLED) runCatching { warmup() }.getOrElse {
            WarmupResult(error = errorText(it), errorType = it.javaClass.simpleName, unreachable = true)
        } else WarmupResult()
        val started = nowMs()
        val deadline = started + WINDOW_MS
        var total = 0L
        var requestCount = 0
        var downloadRetryCount = 0
        var consecutiveFailures = 0
        var error: String? = null
        var errorType: String? = null
        var incomplete = false
        val samples = ArrayList<Sample>()
        var passedEarly = false

        while (nowMs() < deadline) {
            val before = nowMs()
            val remainingMs = (deadline - before).coerceAtLeast(0L)
            if (remainingMs <= 0L) break
            val sliceMs = minOf(SAMPLE_INTERVAL_MS, remainingMs)
            val chunk = try {
                fetch(sliceMs, Long.MAX_VALUE - total)
            } catch (failure: Exception) {
                ChunkResult(0L, incomplete = true, error = errorText(failure),
                    errorType = failure.javaClass.simpleName)
            }
            requestCount++
            val after = nowMs()
            val sampleElapsed = (after - before).coerceAtLeast(1L)
            samples.add(Sample(chunk.bytes.coerceAtLeast(0L), sampleElapsed))
            if (chunk.bytes > 0L) {
                total += chunk.bytes
                consecutiveFailures = 0
            } else if (chunk.error != null || chunk.errorType != null) {
                consecutiveFailures++
                downloadRetryCount++
            }
            incomplete = incomplete || chunk.incomplete
            error = chunk.error ?: error
            errorType = chunk.errorType ?: errorType

            val elapsed = (after - started).coerceAtLeast(0L)
            if (elapsed >= OBSERVE_ONLY_MS + STABLE_WINDOW_MS && samples.size >= 2) {
                val lastTwo = samples.takeLast(2)
                val steady = lastTwo.sumOf { it.bytes } * 1000.0 /
                    lastTwo.sumOf { it.elapsedMs }.coerceAtLeast(1L)
                if (!incomplete && steady >= MIN_SPEED_BYTES_PER_SEC) {
                    passedEarly = true
                    break
                }
            }
            if (consecutiveFailures >= 2) break
        }

        val elapsed = (nowMs() - started).coerceAtLeast(1L).coerceAtMost(WINDOW_MS)
        val average = total * 1000.0 / elapsed
        val initialSamples = ArrayList<Sample>()
        var initialElapsedMs = 0L
        for (sample in samples) {
            if (initialElapsedMs + sample.elapsedMs > OBSERVE_ONLY_MS) break
            initialSamples.add(sample)
            initialElapsedMs += sample.elapsedMs
        }
        val initialSpeed = if (initialSamples.isNotEmpty()) {
            initialSamples.sumOf { it.bytes } * 1000.0 /
                initialSamples.sumOf { it.elapsedMs }.coerceAtLeast(1L)
        } else 0.0
        val lastSamples = samples.takeLast(2)
        val steadySpeed = if (lastSamples.size == 2) {
            lastSamples.sumOf { it.bytes } * 1000.0 /
                lastSamples.sumOf { it.elapsedMs }.coerceAtLeast(1L)
        } else 0.0
        val status = when {
            total == 0L -> "prefilter_error"
            (passedEarly || elapsed >= WINDOW_MS) && steadySpeed >= MIN_SPEED_BYTES_PER_SEC && !incomplete -> "prefilter_passed"
            else -> "prefilter_failed"
        }
        return Result(
            status = status, totalBytes = total, elapsedMs = elapsed,
            speedBytesPerSec = average, requestCount = requestCount,
            error = error, errorType = errorType, incomplete = incomplete,
            configRetryCount = configRetryCount, warmup = warmupResult,
            downloadRetryCount = downloadRetryCount, targetHost = targetHost,
            finalUrl = finalUrl, initialSpeedBytesPerSec = initialSpeed,
            steadySpeedBytesPerSec = steadySpeed,
            windowExtended = elapsed > OBSERVE_ONLY_MS
        )
    }

    fun resolveDownloadUrl(proxy: Proxy, timeoutMs: Long = CONFIG_TIMEOUT_MS): String {
        val connection = URL(CONFIG_URL).openConnection(proxy) as HttpURLConnection
        try {
            val timeout = timeoutMs.coerceIn(1L, CONFIG_TIMEOUT_MS).toInt()
            connection.connectTimeout = timeout
            connection.readTimeout = timeout
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("Cache-Control", "no-cache")
            connection.setRequestProperty("User-Agent", "AutoSubHub-Download-Prefilter/1.0")
            val deadlineTask = DEADLINE_EXECUTOR.schedule({ connection.disconnect() }, timeout.toLong(), TimeUnit.MILLISECONDS)
            try {
                val code = connection.responseCode
                check(code in 200..299) { "Apple config HTTP $code" }
                val bytes = connection.inputStream.use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(4096)
                    while (out.size() <= 128 * 1024) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        out.write(buffer, 0, count)
                    }
                    check(out.size() <= 128 * 1024) { "Apple config 响应超过 128 KiB" }
                    out.toByteArray()
                }
                val urls = JSONObject(String(bytes, Charsets.UTF_8)).optJSONObject("urls")
                    ?: error("Apple config 缺少 urls")
                val parsed = URL(urls.optString("large_https_download_url"))
                check(parsed.protocol == "https" && parsed.host.isNotBlank()) {
                    "Apple config 缺少有效 large_https_download_url"
                }
                return parsed.toString()
            } finally { deadlineTask.cancel(false) }
        } finally { connection.disconnect() }
    }

    fun probe(
        proxy: Proxy,
        nowMs: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) }
    ): Result {
        var configRetryCount = 0
        var target: String? = null
        var configFailure: Exception? = null
        for (attempt in 0..1) {
            try {
                target = resolveDownloadUrl(proxy, CONFIG_TIMEOUT_MS)
                break
            } catch (failure: Exception) {
                configFailure = failure
                if (attempt == 0) configRetryCount++
            }
        }
        val resolved = target
        if (resolved == null) {
            val failure = configFailure ?: IllegalStateException("Apple config URL resolution failed")
            return Result("prefilter_error", 0L, 0L, 0.0, 0,
                error = errorText(failure), errorType = failure.javaClass.simpleName,
                configRetryCount = configRetryCount)
        }

        var session: DownloadSession? = null
        var warmupResult = WarmupResult()
        fun openSession(timeoutMs: Long): DownloadSession {
            val connection = URL(resolved).openConnection(proxy) as HttpURLConnection
            val timeout = timeoutMs.coerceIn(1L, WINDOW_MS).toInt()
            val openDeadline = DEADLINE_EXECUTOR.schedule(
                { connection.disconnect() }, timeout.toLong(), TimeUnit.MILLISECONDS
            )
            try {
                connection.connectTimeout = minOf(timeout, CONFIG_TIMEOUT_MS.toInt())
                connection.readTimeout = timeout
                connection.instanceFollowRedirects = true
                connection.setRequestProperty("Cache-Control", "no-cache")
                connection.setRequestProperty("User-Agent", "AutoSubHub-Download-Prefilter/1.0")
                val code = connection.responseCode
                check(code in 200..299) { "Apple download HTTP $code" }
                val input = connection.inputStream
                openDeadline.cancel(false)
                return DownloadSession(connection, input, connection.url.toString())
            } catch (failure: Exception) {
                openDeadline.cancel(false)
                connection.disconnect()
                throw failure
            }
        }

        val result = measure(
            warmup = {
                if (!WARMUP_ENABLED) return@measure WarmupResult()
                val started = nowMs()
                var received = 0L
                try {
                    session = openSession(WARMUP_TIMEOUT_MS)
                    val active = session!!
                    val warmupRemainingMs = (WARMUP_TIMEOUT_MS - (nowMs() - started)).coerceAtLeast(1L)
                    active.connection.readTimeout = warmupRemainingMs.toInt()
                    val buffer = ByteArray(16 * 1024)
                    while (received < WARMUP_BYTES && nowMs() - started < WARMUP_TIMEOUT_MS) {
                        val count = active.input.read(buffer, 0,
                            minOf(buffer.size.toLong(), WARMUP_BYTES - received).toInt())
                        if (count < 0) break
                        if (count > 0) received += count
                    }
                    active.connection.readTimeout = SAMPLE_INTERVAL_MS.toInt()
                    warmupResult = WarmupResult(received, (nowMs() - started).coerceAtMost(WARMUP_TIMEOUT_MS), sameResponseStream = true)
                } catch (failure: Exception) {
                    session?.close()
                    session = null
                    warmupResult = WarmupResult(received,
                        (nowMs() - started).coerceAtMost(WARMUP_TIMEOUT_MS),
                        errorText(failure), failure.javaClass.simpleName,
                        incomplete = received > 0L, unreachable = received == 0L)
                }
                warmupResult
            },
            fetch = { remainingMs, _ ->
                val fetchStarted = nowMs()
                var received = 0L
                try {
                    if (session == null) session = openSession(minOf(remainingMs, CONFIG_TIMEOUT_MS))
                    val active = session!!
                    val leftMs = (remainingMs - (nowMs() - fetchStarted)).coerceAtLeast(0L)
                    if (leftMs <= 0L) return@measure ChunkResult(0L)
                    active.connection.readTimeout = leftMs.coerceIn(1L, SAMPLE_INTERVAL_MS).toInt()
                    val buffer = ByteArray(32 * 1024)
                    while (nowMs() - fetchStarted < remainingMs) {
                        val count = active.input.read(buffer)
                        if (count < 0) {
                            active.close()
                            session = null
                            break
                        }
                        if (count > 0) received += count
                    }
                    ChunkResult(received)
                } catch (failure: SocketTimeoutException) {
                    ChunkResult(received)
                } catch (failure: Exception) {
                    val failed = session
                    session = null
                    failed?.close()
                    ChunkResult(received, incomplete = true, error = errorText(failure),
                        errorType = failure.javaClass.simpleName)
                }
            },
            targetHost = URL(resolved).host,
            finalUrl = resolved,
            configRetryCount = configRetryCount,
            nowMs = nowMs
        )
        session?.close()
        return result.copy(
            warmup = warmupResult,
            finalUrl = session?.finalUrl ?: resolved
        )
    }

    private fun errorText(failure: Throwable): String =
        failure.javaClass.simpleName + ": " + failure.message.orEmpty().take(400)

    private val DEADLINE_EXECUTOR = Executors.newScheduledThreadPool(4,
        ThreadFactory { runnable -> Thread(runnable, "prefilter-deadline").apply { isDaemon = true } }
    )
}
