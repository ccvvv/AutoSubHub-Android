package com.ccvvv.autosubhubclient.runtime

import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.URL

/**
 * One-node sing-box smoke probe. Kept separate from PhoneProbeEngine so the
 * production Mihomo pipeline is untouched during the A/B experiment.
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
        val failureStage: String? = null
    )

    override fun test(proxy: Map<*, *>): Result {
        val port = ServerSocket(0).use { it.localPort }
        val converted = try { SingBoxConfigConverter.convert(proxy, port) } catch (error: Exception) {
            return Result(false, proxy["type"]?.toString().orEmpty(), port, null,
                error.message ?: error.javaClass.simpleName, "config_conversion")
        }
        var code: Int? = null
        var coreStarted = false
        try {
            core.start(converted.config.toString())
            coreStarted = true
            val connection = URL(TEST_URL).openConnection(
                Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port))
            ) as HttpURLConnection
            try {
                connection.connectTimeout = timeoutMs
                connection.readTimeout = timeoutMs
                connection.instanceFollowRedirects = false
                connection.requestMethod = "GET"
                code = connection.responseCode
                return Result(
                    passed = code == 204,
                    protocol = converted.protocol,
                    listenPort = port,
                    httpCode = code,
                    error = if (code == 204) null else "代理请求返回 HTTP $code（期望 204）",
                    failureStage = if (code == 204) null else "proxy_http"
                )
            } finally {
                connection.disconnect()
            }
        } catch (error: Exception) {
            return Result(
                passed = false,
                protocol = converted.protocol,
                listenPort = port,
                httpCode = code,
                error = error.message ?: error.javaClass.simpleName,
                failureStage = if (coreStarted) "proxy_request" else "core_start"
            )
        } finally {
            core.stop()
        }
    }

    companion object {
        private const val TEST_URL = "https://www.gstatic.com/generate_204"
    }
}
