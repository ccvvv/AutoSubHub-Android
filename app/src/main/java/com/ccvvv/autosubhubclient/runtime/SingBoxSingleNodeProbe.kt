package com.ccvvv.autosubhubclient.runtime

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * Isolated full acceptance probe for one node. The same sing-box instance and
 * loopback listener are used for application, exit-IP, download and streaming
 * requests. Production Mihomo code is not referenced or modified.
 */
fun interface SingBoxNodeProbe {
    fun test(proxy: Map<*, *>): SingBoxSingleNodeProbe.Result
}

class SingBoxSingleNodeProbe(
    private val core: SingBoxCoreManager,
    private val timeoutMs: Int = 7000
) : SingBoxNodeProbe {
    data class Result(
        val passed: Boolean,
        val protocol: String,
        val listenPort: Int,
        val httpCode: Int?,
        val error: String?,
        val failureStage: String? = null,
        val evidence: JSONObject = JSONObject()
    )

    override fun test(proxy: Map<*, *>): Result {
        val port = ServerSocket(0).use { it.localPort }
        val converted = try {
            SingBoxConfigConverter.convert(proxy, port)
        } catch (error: Exception) {
            return Result(false, proxy["type"]?.toString().orEmpty(), port, null,
                error.message ?: error.javaClass.simpleName, "config_conversion")
        }
        var started = false
        var lastCode: Int? = null
        val evidence = JSONObject()
        val localProxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port))
        try {
            core.start(converted.config.toString())
            started = true
            awaitListener(port)
            val appResults = JSONObject()
            val appTargets = linkedMapOf(
                "youtube" to "https://www.youtube.com/",
                "telegram" to "https://web.telegram.org/",
                "google" to "https://www.google.com/generate_204",
                "chatgpt" to "https://chatgpt.com/",
                "github" to "https://github.com/",
                "wikipedia" to "https://www.wikipedia.org/",
                "discord" to "https://discord.com/",
                "reddit" to "https://www.reddit.com/",
                "x" to "https://x.com/"
            )
            for ((name, target) in appTargets) {
                val result = checkApplication(name, target, localProxy)
                appResults.put(name, result)
                if (result.optInt("http_status", -1) >= 0) lastCode = result.optInt("http_status")
                val passed = (0 until appResults.length()).count {
                    appResults.getJSONObject(appResults.names().getString(it)).optString("status") == "passed"
                }
                if (!PhoneProbeStagePolicy.shouldContinueApplicationChecks(passed)) break
            }
            val appPassed = (0 until appResults.length()).count {
                appResults.getJSONObject(appResults.names().getString(it)).optString("status") == "passed"
            }
            val appGate = appPassed >= 3
            evidence.put("application_checks", appResults)
                .put("application_gate", JSONObject().put("required_passes", 3)
                    .put("total_sites", 9).put("tested_count", appResults.length())
                    .put("passed_count", appPassed).put("status", if (appGate) "passed" else "failed")
                    .put("stopped_early", appGate && appResults.length() < 9))

            if (!appGate) return Result(false, converted.protocol, port, lastCode,
                "9 个应用站点中通过不足 3 个", "application_checks", evidence)

            val exit = checkExitIp(localProxy)
            evidence.put("exit_ip_check", exit)
            if (exit.optString("status") != "passed") return Result(false, converted.protocol,
                port, lastCode, exit.optString("error_message"), "exit_ip", evidence)

            val download = checkDownload(localProxy)
            evidence.put("download_check", download)
            val speed = if (download.has("download_speed_bps")) download.optLong("download_speed_bps") else -1L
            val downloadGate = download.optString("status") == "passed" &&
                speed >= PhoneNodeStatusClassifier.MIN_DOWNLOAD_SPEED_BPS
            evidence.put("speed_gate", JSONObject()
                .put("minimum_bps", PhoneNodeStatusClassifier.MIN_DOWNLOAD_SPEED_BPS)
                .put("actual_bps", if (speed >= 0) speed else JSONObject.NULL)
                .put("status", if (downloadGate) "passed" else "failed"))
            if (!downloadGate) return Result(false, converted.protocol, port, lastCode,
                "下载测速未达到 500 KB/s 或下载失败", "download", evidence)

            val streamResults = JSONObject()
            val streamTargets = linkedMapOf(
                "netflix" to "https://www.netflix.com/title/80018499",
                "youtube_premium" to "https://www.youtube.com/premium",
                "disney_plus" to "https://www.disneyplus.com/",
                "bilibili" to "https://api.bilibili.com/x/web-interface/nav",
                "spotify" to "https://open.spotify.com/",
                "tiktok" to "https://www.tiktok.com/"
            )
            for ((name, target) in streamTargets) {
                val result = checkStreaming(name, target, localProxy)
                streamResults.put(name, result)
                if (result.optString("status") == "yes") break
            }
            val unlocks = (0 until streamResults.length()).count {
                streamResults.getJSONObject(streamResults.names().getString(it)).optString("status") == "yes"
            }
            val streamingGate = unlocks >= 1
            evidence.put("streaming_checks", streamResults)
                .put("streaming_gate", JSONObject().put("required_yes", 1)
                    .put("total_services", 6).put("tested_count", streamResults.length())
                    .put("passed_count", unlocks).put("status", if (streamingGate) "passed" else "failed")
                    .put("stopped_early", streamingGate && streamResults.length() < 6))
            return if (streamingGate) Result(true, converted.protocol, port, lastCode, null, null, evidence)
            else Result(false, converted.protocol, port, lastCode,
                "六项流媒体均未确认可用", "streaming", evidence)
        } catch (error: Exception) {
            return Result(false, converted.protocol, port, lastCode,
                error.message ?: error.javaClass.simpleName,
                if (!started) "core_start" else "proxy_request", evidence)
        } finally {
            core.stop()
        }
    }

    private fun checkApplication(name: String, target: String, proxy: Proxy): JSONObject {
        val first = appAttempt(name, target, proxy)
        if (!PhoneProbeRetryPolicy.shouldRetry(first.optString("status"))) {
            return first.put("attempt_count", 1)
        }
        val second = appAttempt(name, target, proxy)
        return second.put("attempt_count", 2).put("first_attempt", first)
            .put("retry_reason", first.optString("status"))
    }

    private fun appAttempt(name: String, target: String, proxy: Proxy): JSONObject {
        val start = System.nanoTime()
        var active: HttpURLConnection? = null
        return try {
            var url = URL(target)
            var redirects = 0
            var connection: HttpURLConnection
            while (true) {
                connection = url.openConnection(proxy) as HttpURLConnection
                active = connection
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 5000
                connection.readTimeout = 5000
                connection.setRequestProperty("User-Agent", "AutoSubHub-Android/0.1")
                val code = connection.responseCode
                if (code in REDIRECTS && redirects < 8 && connection.getHeaderField("Location") != null) {
                    val next = URL(url, connection.getHeaderField("Location"))
                    connection.disconnect()
                    active = null
                    url = next
                    redirects++
                } else break
            }
            val code = connection.responseCode
            val expected = if (name == "google") 204 else 200
            if (code != expected) {
                val status = if (code == 403 || code == 429) "service_restricted" else "http_rejected"
                return JSONObject().put("status", status).put("http_status", code)
                    .put("error_message", "$name HTTP $code")
                    .put("elapsed_ms", elapsed(start))
            }
            val host = url.host.removePrefix("www.").lowercase()
            val expectedHost = URL(target).host.removePrefix("www.").lowercase()
            val allowedHosts = mapOf(
                "youtube" to setOf("youtube.com", "youtube-nocookie.com"),
                "telegram" to setOf("telegram.org"),
                "google" to setOf("google.com"),
                "chatgpt" to setOf("chatgpt.com", "openai.com"),
                "github" to setOf("github.com"),
                "wikipedia" to setOf("wikipedia.org"),
                "discord" to setOf("discord.com"),
                "reddit" to setOf("reddit.com"),
                "x" to setOf("x.com", "twitter.com")
            )[name].orEmpty()
            check(host == expectedHost || host.endsWith(".$expectedHost") ||
                allowedHosts.any { host == it || host.endsWith(".$it") }) {
                "$name 重定向到非预期域名：$host"
            }
            val type = connection.getHeaderField("Content-Type").orEmpty().lowercase()
            val sample = if (name == "google") 0 else
                connection.inputStream.use { it.read(ByteArray(1024)).coerceAtLeast(0) }
            if (name != "google") {
                check(sample > 0) { "$name 返回空响应体" }
                check(type.contains("text/html") || type.contains("application/xhtml+xml")) {
                    "$name Content-Type 异常：$type"
                }
            }
            JSONObject().put("status", "passed").put("http_status", code)
                .put("redirect_count", redirects).put("content_type", type)
                .put("sample_bytes", sample).put("elapsed_ms", elapsed(start))
        } catch (error: Exception) {
            JSONObject().put("status", classify(error))
                .put("error_type", error.javaClass.simpleName)
                .put("error_message", error.message.orEmpty().take(400))
                .put("elapsed_ms", elapsed(start))
        } finally {
            active?.disconnect()
        }
    }

    private fun checkExitIp(proxy: Proxy): JSONObject {
        val start = System.nanoTime()
        var lastError: Exception? = null
        repeat(3) { attempt ->
            var active: HttpURLConnection? = null
            try {
                val connection = URL("https://www.cloudflare.com/cdn-cgi/trace")
                    .openConnection(proxy) as HttpURLConnection
                active = connection
                connection.connectTimeout = 5000
                connection.readTimeout = 5000
                val code = connection.responseCode
                check(code == 200) { "出口 IP HTTP $code" }
                val body = connection.inputStream.use { String(readBounded(it, 16384), Charsets.UTF_8) }
                val ip = Regex("(?m)^ip=([0-9a-fA-F:.]+)$").find(body)?.groupValues?.get(1)
                    ?: error("Cloudflare trace 缺少 ip 字段")
                check(isPublicIp(ip)) { "出口 IP 不是有效公网地址" }
                return JSONObject().put("status", "passed").put("provider", "cloudflare-trace")
                    .put("exit_ip", ip).put("http_status", code).put("attempt_count", attempt + 1)
                    .put("elapsed_ms", elapsed(start))
            } catch (error: Exception) {
                lastError = error
            } finally {
                active?.disconnect()
            }
            if (attempt < 2) Thread.sleep(1000)
        }
        return JSONObject().put("status", "failed").put("attempt_count", 3)
            .put("error_type", lastError?.javaClass?.simpleName ?: "UnknownError")
            .put("error_message", lastError?.message.orEmpty().take(400))
            .put("elapsed_ms", elapsed(start))
    }

    private fun checkDownload(proxy: Proxy): JSONObject {
        val started = System.nanoTime()
        val first = downloadAttempt(proxy)
        if (!PhoneProbeRetryPolicy.shouldRetry(first.optString("status"))) {
            return first.put("attempt_count", 1)
                .put("total_elapsed_ms", elapsed(started))
        }
        Thread.sleep(350)
        val second = downloadAttempt(proxy)
        return second.put("attempt_count", 2)
            .put("retry_reason", first.optString("status"))
            .put("first_attempt", first)
            .put("total_elapsed_ms", elapsed(started))
    }

    private fun downloadAttempt(proxy: Proxy): JSONObject {
        val expected = 5L * 1024 * 1024
        val start = System.nanoTime()
        var active: HttpURLConnection? = null
        return try {
            val connection = URL("https://speed.cloudflare.com/__down?bytes=$expected")
                .openConnection(proxy) as HttpURLConnection
            active = connection
            connection.connectTimeout = 5000
            connection.readTimeout = 5000
            connection.setRequestProperty("Accept-Encoding", "identity")
            check(connection.responseCode == 200) { "下载测速 HTTP ${connection.responseCode}" }
            var bytes = 0L
            connection.inputStream.use { input ->
                val buffer = ByteArray(65536)
                while (bytes < expected) {
                    val count = input.read(buffer, 0, minOf(buffer.size.toLong(), expected - bytes).toInt())
                    if (count < 0) break
                    bytes += count
                }
            }
            check(bytes == expected) { "下载不完整：$bytes/$expected" }
            val seconds = (System.nanoTime() - start) / 1_000_000_000.0
            val speed = if (seconds > 0) (bytes / seconds).toLong() else 0L
            JSONObject().put("status", "passed").put("downloaded_bytes", bytes)
                .put("expected_download_bytes", expected).put("elapsed_seconds", seconds)
                .put("download_speed_bps", speed)
        } catch (error: Exception) {
            JSONObject().put("status", classify(error))
                .put("error_type", error.javaClass.simpleName)
                .put("error_message", error.message.orEmpty().take(400))
        } finally {
            active?.disconnect()
        }
    }

    private fun checkStreaming(name: String, target: String, proxy: Proxy): JSONObject {
        val start = System.nanoTime()
        var active: HttpURLConnection? = null
        return try {
            val connection = URL(target).openConnection(proxy) as HttpURLConnection
            active = connection
            connection.instanceFollowRedirects = name != "disney_plus"
            connection.connectTimeout = 8000
            connection.readTimeout = 8000
            connection.setRequestProperty("User-Agent", "AutoSubHub-Streaming-Check/1.0")
            if (name == "bilibili") connection.setRequestProperty("Referer", "https://www.bilibili.com/")
            val code = connection.responseCode
            val limit = if (name == "youtube_premium" || name == "disney_plus") 200000 else 65536
            val stream = if (code in 200..399) connection.inputStream else connection.errorStream
            val body = stream?.use { readBounded(it, limit) } ?: ByteArray(0)
            StreamingVerdictClassifier.classify(name, code, body)
                .put("elapsed_ms", elapsed(start))
                .put("content_type", connection.getHeaderField("Content-Type").orEmpty())
                .put("final_url", connection.url.toString()).put("sample_bytes", body.size)
        } catch (error: Exception) {
            JSONObject().put("status", "unknown").put("confidence", "low")
                .put("detail", error.javaClass.simpleName + ": " + error.message.orEmpty().take(240))
                .put("elapsed_ms", elapsed(start))
        } finally {
            active?.disconnect()
        }
    }

    private fun awaitListener(port: Int) {
        val deadline = System.nanoTime() + 3_000_000_000L
        var lastError: Exception? = null
        while (System.nanoTime() < deadline) {
            try {
                Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 250) }
                return
            } catch (error: Exception) {
                lastError = error
                Thread.sleep(50)
            }
        }
        throw IllegalStateException("sing-box 本地 mixed 监听端口未就绪：${lastError?.message}")
    }

    private fun classify(error: Exception): String = when (error) {
        is java.net.SocketTimeoutException -> "timeout"
        is java.net.UnknownHostException -> "dns_failed"
        is java.net.ConnectException -> "connection_failed"
        is javax.net.ssl.SSLException -> "tls_failed"
        else -> "test_error"
    }

    private fun isPublicIp(value: String): Boolean {
        val address = try { InetAddress.getByName(value) } catch (_: Exception) { return false }
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress) return false
        val bytes = address.address.map { it.toInt() and 255 }
        if (bytes.size == 4) {
            val a = bytes[0]; val b = bytes[1]; val c = bytes[2]
            if (a == 0 || a == 10 || a == 127 || a >= 224 ||
                (a == 100 && b in 64..127) || (a == 169 && b == 254) ||
                (a == 172 && b in 16..31) || (a == 192 && (b == 168 || (b == 0 && c == 2))) ||
                (a == 198 && b in 18..19) || (a == 203 && b == 0 && c == 113)) return false
        } else if (bytes.size == 16) {
            if ((bytes[0].toInt() and 254) == 252 ||
                bytes[0].toInt() == 32 && bytes[1].toInt() == 1 &&
                bytes[2].toInt() == 13 && bytes[3].toInt() == 184) return false
        } else return false
        return true
    }

    private fun readBounded(input: java.io.InputStream, max: Int): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            val take = minOf(count, max - output.size())
            if (take > 0) output.write(buffer, 0, take)
            if (output.size() >= max) break
        }
        return output.toByteArray()
    }

    private fun elapsed(start: Long): Long =
        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)

    companion object {
        private val REDIRECTS = setOf(301, 302, 303, 307, 308)
    }
}
