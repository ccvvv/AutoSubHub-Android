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
 * Independent, bounded download-speed verification through the selected sing-box HTTP proxy.
 * Connection establishment and TLS negotiation happen before the transfer timer starts.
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
            if (measurement.status == "measured" && measurement.speedBps >= MIN_SPEED_BPS) break
        }
        val best = measurements.filter { it.status == "measured" }.maxByOrNull { it.speedBps }
        val passed = best != null && best.speedBps >= MIN_SPEED_BPS
        val sources = JSONArray()
        measurements.forEach { sources.put(it.toJson()) }
        return JSONObject()
            .put("status", if (passed) "passed" else "failed")
            .put("source", best?.source ?: JSONObject.NULL)
            .put("download_bytes", best?.bytes ?: 0L)
            .put("download_elapsed_ms", best?.elapsedMs ?: 0L)
            .put("download_speed_bps", best?.speedBps ?: 0L)
            .put("min_speed_bps", MIN_SPEED_BPS)
            .put("max_bytes", MAX_BYTES)
            .put("timeout_ms", TIMEOUT_MS)
            .put("attempt_count", measurements.size)
            .put("source_results", sources)
            .put("failure_reason", when {
                passed -> JSONObject.NULL
                best != null -> "speed_below_minimum"
                else -> "all_sources_failed"
            })
    }

    private fun measure(source: Source, proxy: Proxy): Measurement {
        var connection: HttpURLConnection? = null
        return try {
            connection = URL(source.url).openConnection(proxy) as HttpURLConnection
            connection.instanceFollowRedirects = true
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.setRequestProperty("User-Agent", "AutoSubHub-Android/0.1")
            connection.setRequestProperty("Accept-Encoding", "identity")
            connection.setRequestProperty("Cache-Control", "no-cache")
            val code = connection.responseCode
            if (code !in 200..299) {
                return Measurement(
                    source.name,
                    if (code == 429) "rate_limited" else if (code == 403) "restricted" else "http_failed",
                    httpStatus = code,
                    errorType = "http_rejected",
                    errorMessage = "HTTP $code"
                )
            }
            val input = connection.inputStream
            val started = System.nanoTime()
            var total = 0L
            val buffer = ByteArray(BUFFER_SIZE)
            input.use { stream ->
                while (total < MAX_BYTES) {
                    if (TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) >= TIMEOUT_MS) break
                    val remaining = (MAX_BYTES - total).coerceAtMost(buffer.size.toLong()).toInt()
                    val count = stream.read(buffer, 0, remaining)
                    if (count < 0) break
                    if (count > 0) total += count
                }
            }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started).coerceAtLeast(1)
            val speedBps = (total * 1000L) / elapsedMs
            if (total <= 0L) {
                Measurement(source.name, "empty", elapsedMs = elapsedMs,
                    errorType = "empty_response", errorMessage = "下载响应为空")
            } else {
                Measurement(source.name, "measured", total, elapsedMs, speedBps, code)
            }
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

    companion object {
        const val MIN_SPEED_BPS = 200L * 1024L
        const val MAX_BYTES = 10L * 1024L * 1024L
        const val TIMEOUT_MS = 10_000L
        private const val CONNECT_TIMEOUT_MS = 5_000
        private const val READ_TIMEOUT_MS = 3_000
        private const val BUFFER_SIZE = 32 * 1024
        private val SOURCES = listOf(
            Source("cloudflare", "https://speed.cloudflare.com/__down?bytes=10485760"),
            Source("cachefly", "https://cachefly.cachefly.net/10mb.test")
        )
    }
}
