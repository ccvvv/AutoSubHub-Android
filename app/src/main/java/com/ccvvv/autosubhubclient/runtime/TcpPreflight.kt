package com.ccvvv.autosubhubclient.runtime

import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/** Direct TCP reachability preflight. This checks endpoint reachability, not proxy handshake validity. */
object TcpPreflight {
    data class Endpoint(val host: String, val port: Int, val applicable: Boolean, val reason: String = "")
    data class Result(val status: String, val elapsedMs: Long, val errorType: String = "", val errorMessage: String = "", val attemptCount: Int = 1)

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

    fun test(endpoint: Endpoint, timeoutMs: Int = 2500, maxAttempts: Int = 3): Result {
        require(timeoutMs in 100..15000)
        require(maxAttempts in 1..3)
        if (!endpoint.applicable) return Result("not_applicable", 0, errorMessage = endpoint.reason)
        val started = System.nanoTime()
        var lastError: Exception? = null
        for (attempt in 1..maxAttempts) {
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(endpoint.host, endpoint.port), timeoutMs)
                }
                return Result("passed", elapsed(started), attemptCount = attempt)
            } catch (e: Exception) {
                lastError = e
                val classification = PhoneProbeStagePolicy.classifyTcpFailure(e.javaClass.simpleName, e.message)
                // Retry only explicit endpoint timeout/refusal; DNS and local-network
                // failures are inconclusive and must not cause a false node rejection.
                if (classification != "failed_timeout" && classification != "failed_connection_refused") {
                    return Result("inconclusive", elapsed(started), e.javaClass.simpleName,
                        e.message.orEmpty().take(500), attempt)
                }
            }
        }
        val error = lastError
        return Result("failed", elapsed(started), error?.javaClass?.simpleName.orEmpty(),
            error?.message.orEmpty().take(500), maxAttempts)
    }

    private fun elapsed(started: Long): Long =
        java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
}
