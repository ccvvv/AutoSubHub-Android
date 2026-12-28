package com.ccvvv.autosubhubclient.runtime

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.ConnectException
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Apple CDN prefilter. Config discovery is independent from the 3-second throughput window. */
internal object DownloadPrefilter {
    const val WINDOW_MS = 3_000L
    const val BYTE_LIMIT = 5_000_000L
    const val MIN_EARLY_STOP_ELAPSED_MS = 1_000L
    const val MIN_SPEED_MBPS = 40.0
    const val CONFIG_URL = "https://mensura.cdn-apple.com/api/v1/gm/config"

    // Independently tunable: neither value is coupled to WINDOW_MS.
    const val CONFIG_CONNECT_TIMEOUT_MS = 5_000L
    const val CONFIG_READ_TIMEOUT_MS = 8_000L
    const val RETRY_BACKOFF_MS = 250L
    const val MAX_RETRIES = 1

    data class RetryStats(
        val attempts: Int = 0,
        val retrySucceeded: Int = 0,
        val retryFailed: Int = 0
    )

    data class Result(
        val status: String,
        val totalBytes: Long,
        val elapsedMs: Long,
        val avgSpeedMbps: Double,
        val requestCount: Int,
        val error: String? = null,
        val failureCategory: String? = null,
        val configStats: RetryStats = RetryStats(),
        val downloadStats: RetryStats = RetryStats(),
        val configElapsedMs: Long = 0L
    )

    internal class HttpStatusException(val statusCode: Int) :
        IOException("HTTP $statusCode")

    internal fun isWindowDeadlineDisconnect(
        deadlineDisconnectTriggered: Boolean,
        nowMs: Long,
        deadlineMs: Long
    ): Boolean = deadlineDisconnectTriggered || nowMs >= deadlineMs

    internal fun isRetryable(failure: Throwable): Boolean {
        if (failure is CancellationException || failure is InterruptedException) return false
        if (failure is HttpStatusException) return failure.statusCode in 500..599
        if (failure is SocketTimeoutException || failure is SocketException || failure is ConnectException) return true
        if (failure is UnknownHostException) {
            val message = failure.message.orEmpty().lowercase()
            return listOf("temporary", "temporarily", "try again", "servfail", "dns timeout", "timed out")
                .any { message.contains(it) }
        }
        if (failure is javax.net.ssl.SSLHandshakeException) {
            val message = failure.message.orEmpty().lowercase()
            return listOf("closed", "reset", "timeout", "timed out", "eof", "peer shut down", "unexpected end")
                .any { message.contains(it) }
        }
        return false
    }

    /** Small generic seam keeps retry policy deterministic and directly unit-testable. */
    internal fun <T> withOneRetry(
        operation: () -> T,
        retryable: (Throwable) -> Boolean = ::isRetryable,
        sleep: (Long) -> Unit = { Thread.sleep(it) }
    ): Pair<T, RetryStats> {
        return try {
            operation() to RetryStats(attempts = 1)
        } catch (first: Exception) {
            if (!retryable(first)) throw first
            try {
                sleep(RETRY_BACKOFF_MS)
                operation() to RetryStats(attempts = 2, retrySucceeded = 1)
            } catch (second: Exception) {
                if (second is InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw second
                }
                if (second is CancellationException) throw second
                throw RetryExhaustedException(first, second, RetryStats(2, retryFailed = 1))
            }
        }
    }

    internal class RetryExhaustedException(
        val firstFailure: Throwable,
        val lastFailure: Throwable,
        val stats: RetryStats
    ) : IOException(lastFailure.message, lastFailure)

    /** Legacy contract: one continuous three-second window; partial bytes remain usable. */
    fun measure(
        fetch: (remainingMs: Long, remainingBytes: Long) -> Long,
        nowMs: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) },
        sleep: (Long) -> Unit = { Thread.sleep(it) }
    ): Result {
        val started = nowMs()
        val deadline = started + WINDOW_MS
        var total = 0L
        var requestCount = 0
        var downloadAttempts = 0
        var error: String? = null

        while (true) {
            val remainingMs = (deadline - nowMs()).coerceAtLeast(0L)
            if (remainingMs <= 0L) break
            val received = try {
                requestCount++
                downloadAttempts++
                fetch(remainingMs, BYTE_LIMIT)
            } catch (failure: Exception) {
                error = failure.javaClass.simpleName + ": " + failure.message.orEmpty().take(400)
                0L
            }
            if (received <= 0L) break
            total += received
            val elapsedSoFar = (nowMs() - started).coerceAtLeast(1L)
            val speedSoFar = total * 8.0 / elapsedSoFar / 1000.0
            if (total >= BYTE_LIMIT && elapsedSoFar >= MIN_EARLY_STOP_ELAPSED_MS &&
                speedSoFar >= MIN_SPEED_MBPS) break
        }

        val elapsed = (nowMs() - started).coerceAtLeast(1L)
        val speed = total * 8.0 / elapsed / 1000.0
        val status = when {
            total == 0L -> "prefilter_error"
            speed >= MIN_SPEED_MBPS -> "prefilter_passed"
            else -> "prefilter_failed"
        }
        return Result(
            status = status,
            totalBytes = total,
            elapsedMs = elapsed,
            avgSpeedMbps = speed,
            requestCount = requestCount,
            error = error,
            failureCategory = if (total == 0L) "download_failed" else null,
            downloadStats = RetryStats(attempts = downloadAttempts)
        )
    }

    /** Resolve Apple's per-session URL through this node's outbound, with one transient-error retry. */
    fun resolveDownloadUrl(
        proxy: Proxy,
        connectTimeoutMs: Long = WINDOW_MS,
        readTimeoutMs: Long = connectTimeoutMs
    ): String = resolveDownloadUrlOnce(
        proxy,
        connectTimeoutMs.coerceIn(1L, WINDOW_MS),
        readTimeoutMs.coerceIn(1L, WINDOW_MS)
    )

    private fun resolveDownloadUrlOnce(proxy: Proxy, connectTimeoutMs: Long, readTimeoutMs: Long): String {
        val connection = URL(CONFIG_URL).openConnection(proxy) as HttpURLConnection
        try {
            connection.connectTimeout = connectTimeoutMs.coerceAtLeast(1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            connection.readTimeout = readTimeoutMs.coerceAtLeast(1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("Cache-Control", "no-cache")
            connection.setRequestProperty("User-Agent", "AutoSubHub-Download-Prefilter/1.0")
            val code = connection.responseCode
            if (code !in 200..299) throw HttpStatusException(code)
            val bytes = connection.inputStream.use { input ->
                val out = ByteArrayOutputStream()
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
            return urls.optString("large_https_download_url")
                .takeIf { it.startsWith("https://") }
                ?: error("Apple config 缺少有效 large_https_download_url")
        } finally {
            connection.disconnect()
        }
    }

    fun probe(
        proxy: Proxy,
        nowMs: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) }
    ): Result {
        val configStarted = nowMs()
        val target = try {
            // Preserve the pre-#138 contract: config discovery has its own bounded
            // timeout, but does not retry or consume the download measurement window.
            resolveDownloadUrl(proxy, WINDOW_MS, WINDOW_MS)
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            if (failure is InterruptedException) {
                Thread.currentThread().interrupt()
                throw failure
            }
            val configElapsedMs = (nowMs() - configStarted).coerceAtLeast(1L)
            return Result(
                status = "prefilter_error",
                totalBytes = 0L,
                elapsedMs = configElapsedMs,
                avgSpeedMbps = 0.0,
                requestCount = 0,
                error = failure.javaClass.simpleName + ": " + failure.message.orEmpty().take(400),
                failureCategory = "config_failed",
                configStats = RetryStats(attempts = 1),
                configElapsedMs = configElapsedMs
            )
        }
        val configElapsedMs = (nowMs() - configStarted).coerceAtLeast(0L)
        val measured = measure(fetch = { remainingMs, remainingBytes ->
            val deadline = nowMs() + remainingMs
            downloadOnce(target, proxy, deadline, remainingBytes, nowMs)
        }, nowMs = nowMs)
        return measured.copy(
            configStats = RetryStats(attempts = 1),
            configElapsedMs = configElapsedMs
        )
    }

    private fun downloadOnce(
        target: String,
        proxy: Proxy,
        deadlineMs: Long,
        remainingBytes: Long,
        nowMs: () -> Long
    ): Long {
        val remaining = (deadlineMs - nowMs()).coerceAtLeast(0L)
        if (remaining <= 0L) return 0L
        val connection = URL(target).openConnection(proxy) as HttpURLConnection
        var received = 0L
        try {
            val timeout = remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt().coerceAtLeast(1)
            connection.connectTimeout = timeout
            connection.readTimeout = timeout
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("Cache-Control", "no-cache")
            connection.setRequestProperty("User-Agent", "AutoSubHub-Download-Prefilter/1.0")
            val deadlineDisconnectTriggered = AtomicBoolean(false)
            val deadlineTask = DEADLINE_EXECUTOR.schedule(
                {
                    deadlineDisconnectTriggered.set(true)
                    connection.disconnect()
                }, timeout.toLong(), TimeUnit.MILLISECONDS
            )
            try {
                val code = connection.responseCode
                if (code !in 200..299) throw HttpStatusException(code)
                val buffer = ByteArray(16 * 1024)
                try {
                    connection.inputStream.use { input ->
                        while (received < remainingBytes && nowMs() < deadlineMs) {
                            val count = input.read(buffer,
                                0, minOf(buffer.size.toLong(), remainingBytes - received).toInt())
                            if (count < 0) break
                            if (count > 0) received += count
                        }
                    }
                } catch (readError: IOException) {
                    // Legacy behavior: bytes received before a mid-stream close remain
                    // part of this window. Only a zero-byte read failure is an error.
                    if (received == 0L) throw readError
                }
                return received
            } catch (failure: IOException) {
                // The timer deliberately disconnects at the end of the measurement window.
                // Preserve bytes already received; do not misclassify our own deadline as a
                // remote Socket closed failure and trigger a misleading retry.
                if (isWindowDeadlineDisconnect(deadlineDisconnectTriggered.get(), nowMs(), deadlineMs)) return received
                throw failure
            } finally {
                deadlineTask.cancel(false)
            }
        } finally {
            connection.disconnect()
        }
    }

    private val DEADLINE_EXECUTOR: ScheduledExecutorService = Executors.newScheduledThreadPool(10,
        ThreadFactory { runnable -> Thread(runnable, "prefilter-deadline").apply { isDaemon = true } }
    )
}
