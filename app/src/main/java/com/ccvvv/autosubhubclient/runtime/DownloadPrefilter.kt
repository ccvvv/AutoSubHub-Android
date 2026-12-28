package com.ccvvv.autosubhubclient.runtime

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory

/** Three-second download prefilter. Warmup is isolated from formal measurement. */
internal object DownloadPrefilter {
    const val WINDOW_MS = 3_000L
    const val BYTE_LIMIT = 9_000_000L
    const val MIN_BYTES = 3_000_000L
    const val MIN_SPEED_BYTES_PER_SEC = 3_000_000.0
    const val CONFIG_TIMEOUT_MS = 5_000L
    const val WARMUP_ENABLED = true
    const val WARMUP_TIMEOUT_MS = 2_000L
    const val WARMUP_BYTES = 524_288L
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
        val unreachable: Boolean = false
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
        val finalUrl: String? = null
    )

    /** Warmup runs before the formal clock; its bytes and elapsed time are never included. */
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

        while (nowMs() < deadline && total < BYTE_LIMIT) {
            val remainingMs = (deadline - nowMs()).coerceAtLeast(0L)
            val remainingBytes = (BYTE_LIMIT - total).coerceAtLeast(0L)
            if (remainingMs <= 0L || remainingBytes <= 0L) break
            val chunk = try {
                fetch(remainingMs, remainingBytes)
            } catch (failure: Exception) {
                ChunkResult(0L, incomplete = true, error = errorText(failure),
                    errorType = failure.javaClass.simpleName)
            }
            requestCount++
            if (chunk.bytes > 0L) {
                total = (total + chunk.bytes).coerceAtMost(BYTE_LIMIT)
                consecutiveFailures = 0
                if (chunk.incomplete) incomplete = true
                if (chunk.error != null) {
                    error = chunk.error
                    errorType = chunk.errorType
                }
                continue
            }
            incomplete = incomplete || chunk.incomplete
            error = chunk.error ?: error
            errorType = chunk.errorType ?: errorType
            consecutiveFailures++
            if (consecutiveFailures >= 2) break
            if (chunk.error == null && chunk.errorType == null) break
            downloadRetryCount++
        }

        val elapsed = (nowMs() - started).coerceAtLeast(1L).coerceAtMost(WINDOW_MS)
        val speed = total * 1000.0 / elapsed
        val status = when {
            total == 0L -> "prefilter_error"
            total >= MIN_BYTES && speed >= MIN_SPEED_BYTES_PER_SEC -> "prefilter_passed"
            else -> "prefilter_failed"
        }
        return Result(status, total, elapsed, speed, requestCount, error, errorType,
            incomplete, configRetryCount, warmupResult, 0, downloadRetryCount, targetHost, finalUrl)
    }

    /** Resolve Apple's per-session URL; configuration lookup has its own 5-second timeout. */
    fun resolveDownloadUrl(proxy: Proxy, timeoutMs: Long = CONFIG_TIMEOUT_MS): String {
        val connection = URL(CONFIG_URL).openConnection(proxy) as HttpURLConnection
        try {
            val timeout = timeoutMs.coerceIn(1L, CONFIG_TIMEOUT_MS).toInt()
            connection.connectTimeout = timeout
            connection.readTimeout = timeout
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("Cache-Control", "no-cache")
            connection.setRequestProperty("User-Agent", "AutoSubHub-Download-Prefilter/1.0")
            val deadlineTask = DEADLINE_EXECUTOR.schedule(
                { connection.disconnect() }, timeout.toLong(), TimeUnit.MILLISECONDS
            )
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
                val target = urls.optString("large_https_download_url")
                val parsed = URL(target)
                check(parsed.protocol == "https" && parsed.host.isNotBlank()) {
                    "Apple config 缺少有效 large_https_download_url"
                }
                return parsed.toString()
            } finally {
                deadlineTask.cancel(false)
            }
        } finally {
            connection.disconnect()
        }
    }

    fun probe(
        proxy: Proxy,
        nowMs: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) }
    ): Result {
        var configRetryCount = 0
        var target: String? = null
        var configFailure: Exception? = null
        repeat(2) { attempt ->
            try {
                target = resolveDownloadUrl(proxy, CONFIG_TIMEOUT_MS)
                return@repeat
            } catch (failure: Exception) {
                configFailure = failure
                if (attempt == 0) configRetryCount++
            }
        }
        val resolved = target
        if (resolved == null) {
            val failure = configFailure ?: IllegalStateException("Apple config URL resolution failed")
            return Result(
                status = "prefilter_error", totalBytes = 0L, elapsedMs = 0L,
                speedBytesPerSec = 0.0, requestCount = 0, error = errorText(failure),
                errorType = failure.javaClass.simpleName, configRetryCount = configRetryCount
            )
        }
        val host = runCatching { URL(resolved).host }.getOrNull()
        return measure(
            warmup = { if (WARMUP_ENABLED) warmupOnce(resolved, proxy, nowMs) else WarmupResult() },
            fetch = { remainingMs, remainingBytes ->
                downloadOnce(resolved, proxy, nowMs() + remainingMs, remainingBytes, nowMs)
            },
            targetHost = host,
            finalUrl = resolved,
            configRetryCount = configRetryCount,
            nowMs = nowMs
        )
    }

    private fun warmupOnce(target: String, proxy: Proxy, nowMs: () -> Long): WarmupResult {
        val started = nowMs()
        val deadline = started + WARMUP_TIMEOUT_MS
        val connection = URL(target).openConnection(proxy) as HttpURLConnection
        var received = 0L
        var incomplete = false
        var error: String? = null
        var errorType: String? = null
        try {
            val timeout = WARMUP_TIMEOUT_MS.toInt()
            connection.connectTimeout = timeout
            connection.readTimeout = timeout
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("Cache-Control", "no-cache")
            connection.setRequestProperty("User-Agent", "AutoSubHub-Download-Prefilter/1.0")
            val deadlineTask = DEADLINE_EXECUTOR.schedule(
                { connection.disconnect() }, timeout.toLong(), TimeUnit.MILLISECONDS
            )
            try {
                val code = connection.responseCode
                check(code in 200..299) { "Apple warmup HTTP $code" }
                val buffer = ByteArray(16 * 1024)
                connection.inputStream.use { input ->
                    while (received < WARMUP_BYTES && nowMs() < deadline) {
                        val count = input.read(buffer, 0,
                            minOf(buffer.size.toLong(), WARMUP_BYTES - received).toInt())
                        if (count < 0) break
                        if (count > 0) received += count
                    }
                }
            } catch (failure: Exception) {
                incomplete = received > 0L
                error = errorText(failure)
                errorType = failure.javaClass.simpleName
            } finally {
                deadlineTask.cancel(false)
            }
        } catch (failure: Exception) {
            error = errorText(failure)
            errorType = failure.javaClass.simpleName
        } finally {
            connection.disconnect()
        }
        val elapsed = (nowMs() - started).coerceAtLeast(0L).coerceAtMost(WARMUP_TIMEOUT_MS)
        return WarmupResult(received, elapsed, error, errorType, incomplete, received == 0L)
    }

    /** A fresh GET is used for formal measurement; partial bytes survive a read interruption. */
    private fun downloadOnce(
        target: String,
        proxy: Proxy,
        deadlineMs: Long,
        remainingBytes: Long,
        nowMs: () -> Long
    ): ChunkResult {
        val remaining = (deadlineMs - nowMs()).coerceAtLeast(0L)
        if (remaining <= 0L || remainingBytes <= 0L) return ChunkResult(0L)
        val connection = URL(target).openConnection(proxy) as HttpURLConnection
        var received = 0L
        try {
            val timeout = remaining.coerceIn(1L, WINDOW_MS).toInt()
            connection.connectTimeout = timeout
            connection.readTimeout = timeout
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("Cache-Control", "no-cache")
            connection.setRequestProperty("User-Agent", "AutoSubHub-Download-Prefilter/1.0")
            val deadlineTask = DEADLINE_EXECUTOR.schedule(
                { connection.disconnect() }, timeout.toLong(), TimeUnit.MILLISECONDS
            )
            try {
                val code = connection.responseCode
                check(code in 200..299) { "Apple download HTTP $code" }
                val buffer = ByteArray(16 * 1024)
                connection.inputStream.use { input ->
                    while (received < remainingBytes && nowMs() < deadlineMs) {
                        val count = input.read(buffer, 0,
                            minOf(buffer.size.toLong(), remainingBytes - received).toInt())
                        if (count < 0) break
                        if (count > 0) received += count
                    }
                }
                return ChunkResult(received)
            } catch (failure: Exception) {
                if (received > 0L) return ChunkResult(received, incomplete = true,
                    error = errorText(failure), errorType = failure.javaClass.simpleName)
                throw failure
            } finally {
                deadlineTask.cancel(false)
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun errorText(failure: Throwable): String =
        failure.javaClass.simpleName + ": " + failure.message.orEmpty().take(400)

    private val DEADLINE_EXECUTOR = Executors.newScheduledThreadPool(10,
        ThreadFactory { runnable -> Thread(runnable, "prefilter-deadline").apply { isDaemon = true } }
    )
}
