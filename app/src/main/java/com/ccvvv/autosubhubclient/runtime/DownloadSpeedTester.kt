package com.ccvvv.autosubhubclient.runtime

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.net.SocketTimeoutException
import java.net.SocketException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/**
 * Clean-room Kotlin implementation of NextBox's bounded download measurement behavior.
 * The selected node is always used through its local sing-box HTTP proxy.
 */
internal class DownloadSpeedTester {
    private data class Source(val name: String, val url: String)

    private data class Measurement(
        val source: String,
        val status: String,
        val bytes: Long = 0,
        val elapsedMs: Long = 0,
        val speedBps: Long = 0,
        val httpStatus: Int? = null,
        val errorType: String? = null,
        val errorMessage: String? = null
    ) {
        fun toJson(): JSONObject {
            val json = JSONObject()
                .put("source", source)
                .put("status", status)
                .put("bytes", bytes)
                .put("elapsed_ms", elapsedMs)
                .put("speed_bps", speedBps)
            httpStatus?.let { json.put("http_status", it) }
            errorType?.let { json.put("error_type", it) }
            errorMessage?.let { json.put("error_message", it) }
            return json
        }
    }

    fun test(proxy: Proxy): JSONObject {
        val measurements = mutableListOf<Measurement>()
        for (source in SOURCES) {
            val measurement = measure(source, proxy)
            measurements += measurement
            // NextBox only falls back when the primary download fails, not merely
            // because a valid transfer happens to be slower than the acceptance gate.
            if (measurement.status == "measured") break
        }
        val result = measurements.lastOrNull { it.status == "measured" }
        val passed = result != null && result.speedBps >= MIN_SPEED_BPS
        val sourceResults = JSONArray()
        measurements.forEach { sourceResults.put(it.toJson()) }
        return JSONObject()
            .put("status", if (passed) "passed" else "failed")
            .put("source", result?.source ?: JSONObject.NULL)
            .put("download_bytes", result?.bytes ?: 0L)
            .put("download_elapsed_ms", result?.elapsedMs ?: 0L)
            .put("download_speed_bps", result?.speedBps ?: 0L)
            .put("min_speed_bps", MIN_SPEED_BPS)
            .put("max_bytes", MAX_BYTES)
            .put("timeout_ms", TIMEOUT_MS)
            .put("attempt_count", measurements.size)
            .put("source_results", sourceResults)
            .put("failure_reason", when {
                passed -> JSONObject.NULL
                result != null -> "speed_below_minimum"
                else -> "all_sources_failed"
            })
    }

    private fun measure(source: Source, proxy: Proxy): Measurement {
        var connection: HttpURLConnection? = null
        return try {
            val requestStartedNanos = System.nanoTime()
            connection = URL(source.url).openConnection(proxy) as HttpURLConnection
            connection.instanceFollowRedirects = true
            connection.connectTimeout = HEADER_TIMEOUT_MS
            connection.readTimeout = HEADER_TIMEOUT_MS
            connection.setRequestProperty("User-Agent", "AutoSubHub-Android/0.1")
            connection.setRequestProperty("Accept-Encoding", "identity")
            connection.setRequestProperty("Cache-Control", "no-cache")
            val code = connection.responseCode
            val requestElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - requestStartedNanos)
            // Bound idle reads so a stalled body cannot overrun the 10-second transfer window.
            connection.readTimeout = (TIMEOUT_MS - requestElapsedMs)
                .coerceAtLeast(1L).coerceAtMost(MAX_IDLE_READ_MS.toLong()).toInt()
            if (code != HttpURLConnection.HTTP_OK) {
                return Measurement(
                    source.name,
                    "http_failed",
                    httpStatus = code,
                    errorType = if (code == 429) "rate_limited" else "http_rejected",
                    errorMessage = "HTTP $code"
                )
            }

            val input = connection.inputStream
            val buffer = ByteArray(BUFFER_SIZE)
            var totalBytes = 0L
            var startedNanos = 0L
            var completedNanos = 0L
            val marks = mutableListOf<Pair<Long, Long>>()
            input.use { stream ->
                while (totalBytes < MAX_BYTES) {
                    if (startedNanos != 0L &&
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos) >= TIMEOUT_MS) break
                    val remaining = (MAX_BYTES - totalBytes).coerceAtMost(buffer.size.toLong()).toInt()
                    val count = try {
                        stream.read(buffer, 0, remaining)
                    } catch (timeout: SocketTimeoutException) {
                        if (totalBytes == 0L) throw timeout else break
                    } catch (error: Exception) {
                        if (totalBytes == 0L) throw error else break
                    }
                    val now = System.nanoTime()
                    if (count < 0) break
                    if (count > 0) {
                        if (startedNanos == 0L) startedNanos = now
                        totalBytes += count.toLong()
                        val sinceStartMs = TimeUnit.NANOSECONDS.toMillis(now - startedNanos)
                        if (marks.isEmpty() || sinceStartMs - marks.last().first >= SAMPLE_INTERVAL_MS) {
                            marks += sinceStartMs to totalBytes
                        }
                        if (sinceStartMs >= TIMEOUT_MS) break
                    }
                }
                completedNanos = System.nanoTime()
            }

            if (totalBytes <= 0L || startedNanos == 0L) {
                return Measurement(source.name, "empty", errorType = "no_data",
                    errorMessage = "下载响应没有数据")
            }

            val totalElapsedMs = TimeUnit.NANOSECONDS.toMillis(completedNanos - startedNanos)
                .coerceAtLeast(1L)
            // Exclude up to the first second of ramp-up, or one third of a short
            // transfer, matching NextBox's steady-state speed calculation.
            val skipMs = minOf(1000L, totalElapsedMs / 3L)
            val earlyMark = marks.lastOrNull { it.first <= skipMs } ?: (0L to 0L)
            val measuredBytes = totalBytes - earlyMark.second
            val measuredMs = totalElapsedMs - earlyMark.first
            val speed = if (measuredMs >= 100L && measuredBytes > 0L) {
                rate(measuredBytes, measuredMs)
            } else {
                rate(totalBytes, totalElapsedMs)
            }
            Measurement(source.name, "measured", totalBytes, totalElapsedMs, speed, code)
        } catch (error: Exception) {
            var cause: Throwable? = error
            var errorType = error.javaClass.simpleName
            while (cause != null) {
                when (cause) {
                    is SocketTimeoutException -> { errorType = "timeout"; break }
                    is UnknownHostException -> { errorType = "dns_failed"; break }
                    is SSLException -> { errorType = "tls_failed"; break }
                    is SocketException -> { errorType = "connection_failed"; break }
                }
                cause = cause.cause
            }
            Measurement(source.name, errorType, errorType = errorType,
                errorMessage = error.message.orEmpty().take(400))
        } finally {
            connection?.disconnect()
        }
    }

    private fun rate(bytes: Long, elapsedMs: Long): Long =
        (bytes * 1000L) / elapsedMs.coerceAtLeast(50L)

    companion object {
        const val MIN_SPEED_BPS = 200L * 1024L
        const val MAX_BYTES = 10L * 1024L * 1024L
        const val TIMEOUT_MS = 10_000L
        private const val HEADER_TIMEOUT_MS = 10_000
        private const val BUFFER_SIZE = 64 * 1024
        private const val MAX_IDLE_READ_MS = 1_000
        private const val SAMPLE_INTERVAL_MS = 50L
        private val SOURCES = listOf(
            Source("cloudflare", "https://speed.cloudflare.com/__down?bytes=10485760"),
            Source("cachefly", "https://cachefly.cachefly.net/100mb.test")
        )
    }
}
