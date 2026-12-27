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
        val configElapsedMs: Long = 0L,
        val exceptionType: String? = null,
        val stackTrace: String? = null,
        val retryable: Boolean? = null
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

    /** Testable serial request loop. Transport failures never become low-speed rejections. */
    fun measure(
        fetch: (remainingMs: Long, remainingBytes: Long) -> Long,
        nowMs: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) },
        sleep: (Long) -> Unit = { Thread.sleep(it) }
    ): Result {
        var requestCount = 0
        var downloadAttempts = 0
        var retrySucceeded = 0
        var retryFailed = 0
        var lastError: String? = null
        var finalBytes = 0L
        var finalElapsedMs = 0L
        var finalFailure = false
        var lastFailure: Throwable? = null

        // A retry is a fresh, complete measurement window. Bytes from a failed
        // window are deliberately discarded so partial transfers cannot inflate
        // or corrupt the next attempt's throughput sample.
        for (windowAttempt in 0..MAX_RETRIES) {
            downloadAttempts++
            val started = nowMs()
            val deadline = started + WINDOW_MS
            var attemptBytes = 0L
            try {
                while (nowMs() < deadline) {
                    val remainingMs = (deadline - nowMs()).coerceAtLeast(0L)
                    if (remainingMs <= 0L) break
                    // BYTE_LIMIT is a per-request chunk size, not a total-window cap.
                    requestCount++
                    val received = fetch(remainingMs, BYTE_LIMIT)
                    if (received <= 0L) {
                        if (attemptBytes == 0L) {
                            throw IOException("download returned no data")
                        }
                        break
                    }
                    attemptBytes += minOf(received, BYTE_LIMIT)
                    val elapsed = (nowMs() - started).coerceAtLeast(1L)
                    val speedMbps = attemptBytes * 8.0 / elapsed / 1000.0
                    if (attemptBytes >= BYTE_LIMIT &&
                        elapsed >= MIN_EARLY_STOP_ELAPSED_MS &&
                        speedMbps >= MIN_SPEED_MBPS) {
                        break
                    }
                }
                if (attemptBytes <= 0L) throw IOException("download returned no data")
                finalBytes = attemptBytes
                finalElapsedMs = (nowMs() - started).coerceAtLeast(1L)
                finalFailure = false
                lastError = null
                if (windowAttempt > 0) retrySucceeded++
                break
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                if (failure is InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw failure
                }
                lastFailure = failure
                lastError = failure.javaClass.simpleName + ": " + failure.message.orEmpty().take(400)
                // Do not retain bytes from a failed measurement window.
                finalBytes = 0L
                finalElapsedMs = 0L
                finalFailure = true
                if (windowAttempt >= MAX_RETRIES || !isRetryable(failure)) {
                    if (windowAttempt > 0) retryFailed++
                    break
                }
                try {
                    sleep(RETRY_BACKOFF_MS)
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw interrupted
                }
            }
        }

        val speed = if (finalBytes > 0L && finalElapsedMs > 0L) {
            finalBytes * 8.0 / finalElapsedMs / 1000.0
        } else 0.0
        val status = when {
            finalFailure || finalBytes == 0L -> "prefilter_error"
            speed >= MIN_SPEED_MBPS -> "prefilter_passed"
            else -> "prefilter_failed"
        }
        return Result(
            status = status,
            totalBytes = finalBytes,
            elapsedMs = finalElapsedMs,
            avgSpeedMbps = speed,
            requestCount = requestCount,
            error = lastError,
            failureCategory = if (status == "prefilter_error") "download_failed" else null,
            downloadStats = RetryStats(downloadAttempts, retrySucceeded, retryFailed),
            exceptionType = lastFailure?.javaClass?.name,
            stackTrace = lastFailure?.let(::stackSummary),
            retryable = lastFailure?.let(::isRetryable)
        )
    }

    /** Resolve Apple's per-session URL through this node's outbound, with one transient-error retry. */
    fun resolveDownloadUrl(
        proxy: Proxy,
        connectTimeoutMs: Long = CONFIG_CONNECT_TIMEOUT_MS,
        readTimeoutMs: Long = CONFIG_READ_TIMEOUT_MS
    ): String {
        val (target, _) = withOneRetry(operation = {
            resolveDownloadUrlOnce(proxy, connectTimeoutMs, readTimeoutMs)
        })
        return target
    }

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
        val configResult = try {
            withOneRetry(operation = { resolveDownloadUrlOnce(proxy, CONFIG_CONNECT_TIMEOUT_MS, CONFIG_READ_TIMEOUT_MS) })
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            if (failure is InterruptedException) {
                Thread.currentThread().interrupt()
                throw failure
            }
            val exhausted = failure as? RetryExhaustedException
            val stats = exhausted?.stats ?: RetryStats(attempts = 1)
            return Result(
                status = "prefilter_error", totalBytes = 0L, elapsedMs = (nowMs() - configStarted).coerceAtLeast(0L),
                avgSpeedMbps = 0.0, requestCount = 0,
                error = (exhausted?.lastFailure ?: failure).let {
                    it.javaClass.simpleName + ": " + it.message.orEmpty().take(400)
                },
                failureCategory = "config_failed", configStats = stats,
                configElapsedMs = (nowMs() - configStarted).coerceAtLeast(0L),
                exceptionType = (exhausted?.lastFailure ?: failure).javaClass.name,
                stackTrace = stackSummary(exhausted?.lastFailure ?: failure),
                retryable = isRetryable(exhausted?.lastFailure ?: failure)
            )
        }
        val target = configResult.first
        // Freeze config timing before the independent download measurement starts.
        val configElapsedMs = (nowMs() - configStarted).coerceAtLeast(0L)
        val measured = measure(fetch = { remainingMs, remainingBytes ->
            val deadline = nowMs() + remainingMs
            downloadOnce(target, proxy, deadline, remainingBytes, nowMs)
        }, nowMs = nowMs)
        return measured.copy(configStats = configResult.second, configElapsedMs = configElapsedMs)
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
                connection.inputStream.use { input ->
                    while (received < remainingBytes && nowMs() < deadlineMs) {
                        val count = input.read(buffer,
                            0, minOf(buffer.size.toLong(), remainingBytes - received).toInt())
                        if (count < 0) break
                        if (count > 0) received += count
                    }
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

    private fun stackSummary(failure: Throwable): String {
        val writer = java.io.StringWriter()
        failure.printStackTrace(java.io.PrintWriter(writer))
        return writer.toString().lineSequence().take(12).joinToString("\\n").take(6000)
    }

    private val DEADLINE_EXECUTOR: ScheduledExecutorService = Executors.newScheduledThreadPool(10,
        ThreadFactory { runnable -> Thread(runnable, "prefilter-deadline").apply { isDaemon = true } }
    )
}
