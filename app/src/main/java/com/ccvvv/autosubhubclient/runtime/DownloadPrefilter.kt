package com.ccvvv.autosubhubclient.runtime

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory

/** Three-second, serial-request download gate. Network Quality itself is not changed. */
internal object DownloadPrefilter {
    const val WINDOW_MS = 3_000L
    const val BYTE_LIMIT = 5_000_000L
    const val MIN_EARLY_STOP_ELAPSED_MS = 1_000L
    const val MIN_SPEED_MBPS = 40.0
    const val CONFIG_URL = "https://mensura.cdn-apple.com/api/v1/gm/config"

    data class Result(
        val status: String,
        val totalBytes: Long,
        val elapsedMs: Long,
        val avgSpeedMbps: Double,
        val requestCount: Int,
        val error: String? = null
    )

    /** Testable serial request loop. Stop early only after 5 MB, 1 second, and the 40 Mbps gate are all met. */
    fun measure(
        fetch: (remainingMs: Long, remainingBytes: Long) -> Long,
        nowMs: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) }
    ): Result {
        val started = nowMs()
        val deadline = started + WINDOW_MS
        var total = 0L
        var requestCount = 0
        var error: String? = null
        while (true) {
            val remainingMs = (deadline - nowMs()).coerceAtLeast(0L)
            if (remainingMs <= 0L) break
            val received = try {
                // Continue serial GETs until at least 5 MB is received. A fast node may
                // stop only after both the 1-second minimum and 40 Mbps gate are met.
                fetch(remainingMs, BYTE_LIMIT)
            } catch (failure: Exception) {
                error = failure.javaClass.simpleName + ": " + failure.message.orEmpty().take(400)
                0L
            }
            requestCount++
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
        return Result(status, total, elapsed, speed, requestCount, error)
    }

    /** Resolve Apple's per-session large-download URL through this node's own outbound. */
    fun resolveDownloadUrl(proxy: Proxy, timeoutMs: Long): String {
        val connection = URL(CONFIG_URL).openConnection(proxy) as HttpURLConnection
        try {
            val timeout = timeoutMs.coerceIn(1L, WINDOW_MS).toInt()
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
            return urls.optString("large_https_download_url")
                .takeIf { it.startsWith("https://") }
                ?: error("Apple config 缺少有效 large_https_download_url")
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
        // Resolve Apple's config before starting the throughput clock. Config lookup
        // latency is not download throughput; the measured download window remains 3 seconds.
        val configStarted = nowMs()
        val target = try {
            resolveDownloadUrl(proxy, WINDOW_MS)
        } catch (failure: Exception) {
            val elapsed = (nowMs() - configStarted).coerceAtLeast(1L)
            return Result(
                status = "prefilter_error",
                totalBytes = 0L,
                elapsedMs = elapsed,
                avgSpeedMbps = 0.0,
                requestCount = 0,
                error = failure.javaClass.simpleName + ": " + failure.message.orEmpty().take(400)
            )
        }
        return measure(fetch = { remainingMs, remainingBytes ->
            val deadline = nowMs() + remainingMs
            downloadOnce(target, proxy, deadline, remainingBytes, nowMs)
        }, nowMs = nowMs)
    }

    /** One GET per call; response bytes are consumed serially and capped at the remaining budget. */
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
            var received = 0L
            try {
                connection.inputStream.use { input ->
                    while (received < remainingBytes && nowMs() < deadlineMs) {
                        val count = input.read(buffer, 0,
                            minOf(buffer.size.toLong(), remainingBytes - received).toInt())
                        if (count < 0) break
                        if (count > 0) received += count
                    }
                }
            } catch (readError: java.io.IOException) {
                // Keep partial bytes delivered before the overall three-second window expired.
                if (received == 0L) throw readError
            }
            return received
            } finally {
                deadlineTask.cancel(false)
            }
        } finally {
            connection.disconnect()
        }
    }

    private val DEADLINE_EXECUTOR = Executors.newScheduledThreadPool(10,
        ThreadFactory { runnable -> Thread(runnable, "prefilter-deadline").apply { isDaemon = true } }
    )
}
