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
    data class Result(val status: String, val elapsedMs: Long, val errorType: String = "", val errorMessage: String = "")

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

    fun test(endpoint: Endpoint, timeoutMs: Int = 2500): Result {
        require(timeoutMs in 100..15000)
        if (!endpoint.applicable) return Result("not_applicable", 0, errorMessage = endpoint.reason)
        val started = System.nanoTime()
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(endpoint.host, endpoint.port), timeoutMs)
            }
            Result("passed", elapsed(started))
        } catch (e: Exception) {
            val classification = PhoneProbeStagePolicy.classifyTcpFailure(e.javaClass.simpleName, e.message)
            val status = when (classification) {
                "failed_timeout" -> "failed"
                "failed_connection_refused" -> "failed"
                "inconclusive_dns" -> "inconclusive"
                "inconclusive_network" -> "inconclusive"
                else -> "inconclusive"
            }
            Result(status, elapsed(started), e.javaClass.simpleName, e.message.orEmpty().take(500))
        }
    }

    private fun elapsed(started: Long): Long =
        java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
}
