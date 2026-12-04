package com.ccvvv.autosubhubclient.runtime
import org.json.JSONArray
import org.json.JSONObject
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/** Fast TCP reachability preflight. Uncertain and UDP cases are never rejected here. */
object TcpPreflight {
    const val ATTEMPTS = 3
    const val CONNECT_TIMEOUT_MS = 2500
    const val RETRY_DELAY_MS = 600
    data class Target(val name: String, val protocol: String, val server: String, val port: Int)
    data class Attempt(val number: Int, val status: String, val elapsedMs: Long, val error: String? = null)
    data class Result(val status: String, val protocol: String? = null, val server: String? = null,
        val port: Int? = null, val attempts: List<Attempt> = emptyList(), val reason: String? = null) {
        val totalElapsedMs: Long get() = attempts.sumOf { it.elapsedMs }
        fun toJson(): JSONObject = JSONObject().put("status", status).put("protocol", protocol ?: JSONObject.NULL)
            .put("server", server ?: JSONObject.NULL).put("port", port ?: JSONObject.NULL)
            .put("attempt_count", attempts.size).put("attempts", JSONArray().apply {
                attempts.forEach { a -> put(JSONObject().put("number", a.number).put("status", a.status)
                    .put("elapsed_ms", a.elapsedMs).put("error", a.error ?: JSONObject.NULL)) }
            }).put("reason", reason ?: JSONObject.NULL).put("total_elapsed_ms", totalElapsedMs)
    }
    private val tcpProtocols = setOf("ss", "vmess", "vless", "trojan", "socks5", "http", "snell", "ssh", "anytls")
    private val definitiveFailures = setOf("timeout", "connection_refused")
    private val udpTransports = setOf("udp", "quic", "h3", "hysteria", "hysteria2")

    fun parseTargets(candidateYaml: String): Map<String, Target> {
        val options = LoaderOptions().apply { codePointLimit = 16 * 1024 * 1024; maxAliasesForCollections = 50 }
        val root = Yaml(SafeConstructor(options)).load<Any?>(candidateYaml) as? Map<*, *> ?: return emptyMap()
        val entries = root["proxies"] as? List<*> ?: return emptyMap()
        val targets = linkedMapOf<String, Target>()
        entries.forEach { entry ->
            val p = entry as? Map<*, *> ?: return@forEach
            val name = p["name"]?.toString() ?: return@forEach
            val protocol = p["type"]?.toString()?.lowercase() ?: return@forEach
            if (protocol !in tcpProtocols || p["network"]?.toString()?.lowercase() in udpTransports) return@forEach
            val server = p["server"]?.toString()?.trim().orEmpty()
            val port = when (val v = p["port"]) { is Number -> v.toInt(); else -> v?.toString()?.toIntOrNull() }
            if (server.isBlank() || port == null || port !in 1..65535) return@forEach
            targets[name] = Target(name, protocol, server, port)
        }
        return targets
    }
    fun skipped(reason: String) = Result(status = "skipped", reason = reason)
    fun isDefinitiveFailure(statuses: List<String>) = statuses.size == ATTEMPTS && statuses.all { it in definitiveFailures }

    fun test(target: Target): Result {
        val attempts = mutableListOf<Attempt>()
        repeat(ATTEMPTS) { index ->
            val started = System.nanoTime()
            val attempt = try {
                Socket().use { socket -> socket.tcpNoDelay = true; socket.connect(InetSocketAddress(target.server, target.port), CONNECT_TIMEOUT_MS) }
                Attempt(index + 1, "passed", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
            } catch (x: SocketTimeoutException) {
                Attempt(index + 1, "timeout", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), x.message.orEmpty().take(240))
            } catch (x: ConnectException) {
                val msg = x.message.orEmpty()
                Attempt(index + 1, if (msg.contains("refused", true)) "connection_refused" else "inconclusive",
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), msg.take(240))
            } catch (x: UnknownHostException) {
                Attempt(index + 1, "inconclusive", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), x.message.orEmpty().take(240))
            } catch (x: IOException) {
                Attempt(index + 1, "inconclusive", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), x.message.orEmpty().take(240))
            } catch (x: Exception) {
                Attempt(index + 1, "inconclusive", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), x.message.orEmpty().take(240))
            }
            attempts += attempt
            if (attempt.status == "passed") return Result("passed", target.protocol, target.server, target.port, attempts)
            if (index < ATTEMPTS - 1) Thread.sleep(RETRY_DELAY_MS.toLong())
        }
        val failed = isDefinitiveFailure(attempts.map { it.status })
        return Result(if (failed) "failed" else "inconclusive", target.protocol, target.server, target.port,
            attempts, if (failed) "TCP 连续三次超时或连接被拒绝" else "TCP 结果不确定，放行到第二批复核")
    }
}
