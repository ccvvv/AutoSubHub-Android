package com.ccvvv.autosubhubclient.runtime

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.util.concurrent.TimeUnit

/** Three-second, serial-request download gate. Network Quality itself is not changed. */
internal object DownloadPrefilter {
    const val WINDOW_MS = 3_000L
    const val BYTE_LIMIT = 1024L * 1024L
    const val MIN_SPEED_MBPS = 1.0
    const val CONFIG_URL = "https://mensura.cdn-apple.com/api/v1/gm/config"

    data class Result(
        val status: String,
        val totalBytes: Long,
        val elapsedMs: Long,
        val avgSpeedMbps: Double,
        val error: String? = null
    )

    /** Fetch callback performs exactly one serial GET and returns bytes received by that response. */
    fun measure(
        fetch: (remainingMs: Long, remainingBytes: Long) -> Long,
        nowMs: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) }
    ): Result {
        val started = nowMs()
        val deadline = started + WINDOW_MS
        var total = 0L
        var error: String? = null
        while (total < BYTE_LIMIT) {
            val remainingMs = (deadline - nowMs()).coerceAtLeast(0L)
            if (remainingMs <= 0L) break
            val remainingBytes = BYTE_LIMIT - total
            val received = try {
                fetch(remainingMs, remainingBytes)
            } catch (failure: Exception) {
                error = failure.javaClass.simpleName + ": " + failure.message.orEmpty()
                0L
            }
            if (received <= 0L) break
            total += received
        }
        val elapsed = (nowMs() - started).coerceAtLeast(1L)
        val speed = total * 8.0 / elapsed / 1000.0
        val status = when {
            total == 0L -> "prefilter_error"
            speed >= MIN_SPEED_MBPS -> "prefilter_passed"
            else -> "prefilter_failed"
        }
        return Result(status, total, elapsed, speed, error)
    }

    /** Resolve Apple's current large-download URL through this node's own outbound. */
    fun resolveDownloadUrl(proxy: Proxy): String {
        val connection = URL(CONFIG_URL).openConnection(proxy) as HttpURLConnection
        try {
            connection.connectTimeout = WINDOW_MS.toInt()
            connection.readTimeout = WINDOW_MS.toInt()
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("Cache-Control", "no-cache")
            connection.setRequestProperty("User-Agent", "AutoSubHub-Download-Prefilter/1.0")
            check(connection.responseCode in 200..299) { "Apple config HTTP ${connection.responseCode}" }
            val config = JSONObject(connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
            val urls = config.optJSONObject("urls") ?: error("Apple config 缺少 urls")
            return urls.optString("large_https_download_url")
                .takeIf { it.startsWith("https://") }
                ?: error("Apple config 缺少有效 large_https_download_url")
        } finally {
            connection.disconnect()
        }
    }

    fun probe(proxy: Proxy): Result {
        val target = try {
            resolveDownloadUrl(proxy)
        } catch (failure: Exception) {
            return Result("prefilter_error", 0L, 0L, 0.0,
                failure.javaClass.simpleName + ": " + failure.message.orEmpty())
        }
        return measure { remainingMs, remainingBytes ->
            downloadOnce(target, proxy, remainingMs, remainingBytes)
        }
    }

    private fun downloadOnce(target: String, proxy: Proxy, remainingMs: Long, remainingBytes: Long): Long {
        val connection = URL(target).openConnection(proxy) as HttpURLConnection
        try {
            val timeout = remainingMs.coerceIn(1L, WINDOW_MS).toInt()
            connection.connectTimeout = timeout
            connection.readTimeout = timeout
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("Cache-Control", "no-cache")
            connection.setRequestProperty("User-Agent", "AutoSubHub-Download-Prefilter/1.0")
            check(connection.responseCode in 200..299) { "Apple download HTTP ${connection.responseCode}" }
            val buffer = ByteArray(16 * 1024)
            var received = 0L
            try {
                connection.inputStream.use { input ->
                    while (received < remainingBytes) {
                        val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remainingBytes - received).toInt())
                        if (count < 0) break
                        if (count > 0) received += count
                    }
                }
            } catch (_: java.net.SocketTimeoutException) {
                // Preserve bytes already received when the three-second window expires mid-response.
            }
            return received
        } finally {
            connection.disconnect()
        }
    }
}
