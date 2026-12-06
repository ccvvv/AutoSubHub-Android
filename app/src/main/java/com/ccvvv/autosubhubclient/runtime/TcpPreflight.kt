package com.ccvvv.autosubhubclient.runtime

import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/** Direct TCP reachability preflight. This checks endpoint reachability, not proxy handshake validity. */
object TcpPreflight {
    data class Endpoint(val host: String, val port: Int, val applicable: Boolean, val reason: String = "")
    data class Result(val status: String, val elapsedMs: Long, val errorType: String = "", val errorMessage: String = "")

    private const val RETRY_DELAY_MS = 300L
    private val udpOnlyTypes = setOf("hysteria", "hysteria2", "tuic", "wireguard", "snell-udp")

    fun endpoints(candidateYaml: String): Map<String, Endpoint> {
        val options = LoaderOptions().apply {
            maxAliasesForCollections = 50
            codePointLimit = 5 * 1024 * 1024
        }
        val root = Yaml(SafeConstructor(options)).load<Any?>(candidateYaml) as? Map<*, *>
            ?: error("候选 YAML 根节点不是映射")
        val proxies = root["proxies"] as? List<*> ?: error("候选 YAML 缺少 proxies 列表")
        val result = LinkedHashMap<String, Endpoint>()
        for (entry in proxies) {
            val proxy = entry as? Map<*, *> ?: continue
            val name = proxy["name"]?.toString()?.takeIf { it.isNotBlank() } ?: continue
            val type = proxy["type"]?.toString()?.lowercase().orEmpty()
            val network = proxy["network"]?.toString()?.lowercase().orEmpty()
            val relay = proxy["dialer-proxy"]?.toString()?.isNotBlank() == true
            if (type in udpOnlyTypes || network == "quic" || relay) {
                result[name] = Endpoint("", 0, false,
                    when {
                        relay -> "chained_proxy_endpoint_not_direct"
                        network == "quic" -> "quic_transport"
                        else -> "udp_or_non_tcp_transport"
                    })
                continue
            }
            val host = proxy["server"]?.toString()?.trim().orEmpty()
            val port = (proxy["port"] as? Number)?.toInt()
                ?: proxy["port"]?.toString()?.toIntOrNull()
                ?: 0
            require(host.isNotBlank() && port in 1..65535) {
                "节点 $name 缺少有效的 server/port，不能安全执行 TCP 预检"
            }
            result[name] = Endpoint(host, port, true)
        }
        return result
    }

    /** Build TCP preflight endpoints from the already validated candidate records. */
    fun endpoints(records: Map<String, CandidateProxyValidator.ProxyRecord>): Map<String, Endpoint> {
        val result = LinkedHashMap<String, Endpoint>()
        for ((name, proxy) in records) {
            if (proxy.type in udpOnlyTypes || proxy.network == "quic" || proxy.chained) {
                result[name] = Endpoint("", 0, false,
                    when {
                        proxy.chained -> "chained_proxy_endpoint_not_direct"
                        proxy.network == "quic" -> "quic_transport"
                        else -> "udp_or_non_tcp_transport"
                    })
            } else {
                result[name] = Endpoint(proxy.server, proxy.port, true)
            }
        }
        return result
    }

    /**
     * One TCP connect attempt normally. Only a connection timeout receives one
     * additional attempt after a short pause; success and connection-refused
     * outcomes are final immediately.
     */
    fun test(endpoint: Endpoint, timeoutMs: Int = 2500): Result {
        require(timeoutMs in 100..15000)
        if (!endpoint.applicable) return Result("not_applicable", 0, errorMessage = endpoint.reason)

        val started = System.nanoTime()
        val first = connectOnce(endpoint, timeoutMs)
        if (first == null) return Result("passed", elapsed(started))

        val firstClassification = classify(first)
        if (firstClassification != "failed_timeout") {
            return failureResult(first, firstClassification, started)
        }

        try {
            Thread.sleep(RETRY_DELAY_MS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return Result("inconclusive", elapsed(started), e.javaClass.simpleName,
                "TCP timeout retry interrupted")
        }

        val second = connectOnce(endpoint, timeoutMs)
        if (second == null) return Result("passed", elapsed(started))

        val secondClassification = classify(second)
        return failureResult(second, secondClassification, started)
    }

    /** Returns null on success, otherwise the caught exception. */
    private fun connectOnce(endpoint: Endpoint, timeoutMs: Int): Exception? {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(endpoint.host, endpoint.port), timeoutMs)
            }
            null
        } catch (e: Exception) {
            e
        }
    }

    private fun classify(error: Exception): String =
        PhoneProbeStagePolicy.classifyTcpFailure(error.javaClass.simpleName, error.message)

    private fun failureResult(error: Exception, classification: String, started: Long): Result {
        val status = when (classification) {
            "failed_timeout", "failed_connection_refused" -> "failed"
            else -> "inconclusive"
        }
        return Result(status, elapsed(started), error.javaClass.simpleName,
            error.message.orEmpty().take(500))
    }

    private fun elapsed(started: Long): Long =
        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
}
