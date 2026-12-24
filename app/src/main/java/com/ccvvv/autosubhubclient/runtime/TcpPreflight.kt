package com.ccvvv.autosubhubclient.runtime

import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutionException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Direct TCP reachability preflight. DNS and connect phases have independent bounds. */
object TcpPreflight {
    data class Endpoint(val host: String, val port: Int, val applicable: Boolean, val reason: String = "")
    data class Result(
        val status: String,
        val elapsedMs: Long,
        val errorType: String = "",
        val errorMessage: String = "",
        val dnsElapsedMs: Long = 0,
        val connectElapsedMs: Long = 0,
        val attemptCount: Int = 0,
        val dnsQueueWaitMs: Long = 0,
        val dnsResolveMs: Long = 0
    )

    private const val DNS_TIMEOUT_MS = 5_000L
    private const val CONNECT_TIMEOUT_MS = 2_500
    private const val RETRY_DELAY_MS = 300L
    private const val MAX_ADDRESSES = 4
    private val dnsActive = AtomicInteger(0)
    private val dnsRejected = AtomicLong(0)
    private val dnsTimedOutInFlight = AtomicInteger(0)
    private val tcpActiveSockets = AtomicInteger(0)
    private val udpOnlyTypes = setOf("hysteria", "hysteria2", "tuic", "wireguard", "snell-udp")

    // A bounded, daemon DNS pool prevents a stuck platform resolver from creating
    // unbounded threads or blocking the TCP worker pool indefinitely.
    private val dnsExecutor = ThreadPoolExecutor(
        128, 128, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(512),
        ThreadFactory { task -> Thread(task, "AutoSubHub-DNS").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy()
    )

    fun endpoints(candidateYaml: String): Map<String, Endpoint> {
        val options = LoaderOptions().apply { maxAliasesForCollections = 50; codePointLimit = 5 * 1024 * 1024 }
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
                result[name] = Endpoint("", 0, false, when {
                    relay -> "chained_proxy_endpoint_not_direct"
                    network == "quic" -> "quic_transport"
                    else -> "udp_or_non_tcp_transport"
                })
                continue
            }
            val host = proxy["server"]?.toString()?.trim().orEmpty()
            val port = (proxy["port"] as? Number)?.toInt() ?: proxy["port"]?.toString()?.toIntOrNull() ?: 0
            require(host.isNotBlank() && port in 1..65535) { "节点 $name 缺少有效的 server/port，不能安全执行 TCP 预检" }
            result[name] = Endpoint(host, port, true)
        }
        return result
    }

    fun endpoints(records: Map<String, CandidateProxyValidator.ProxyRecord>): Map<String, Endpoint> {
        val result = LinkedHashMap<String, Endpoint>()
        for ((name, proxy) in records) {
            if (proxy.type in udpOnlyTypes || proxy.network == "quic" || proxy.chained) {
                result[name] = Endpoint("", 0, false, when {
                    proxy.chained -> "chained_proxy_endpoint_not_direct"
                    proxy.network == "quic" -> "quic_transport"
                    else -> "udp_or_non_tcp_transport"
                })
            } else result[name] = Endpoint(proxy.server, proxy.port, true)
        }
        return result
    }

    fun test(endpoint: Endpoint, timeoutMs: Int = CONNECT_TIMEOUT_MS): Result {
        require(timeoutMs in 100..15_000)
        if (!endpoint.applicable) return Result("not_applicable", 0, errorMessage = endpoint.reason)
        val started = System.nanoTime()
        val dnsStarted = System.nanoTime()
        val submittedAt = System.nanoTime()
        val queueWait = AtomicLong(-1L)
        val resolveTime = AtomicLong(-1L)
        // 0=queued, 1=running, 2=completed, 3=timed out while running.
        val taskState = AtomicInteger(0)
        val dnsFuture = try {
            dnsExecutor.submit<Array<InetAddress>> {
                val previous = taskState.getAndSet(1)
                if (previous == 3) return@submit emptyArray<InetAddress>()
                dnsActive.incrementAndGet()
                queueWait.set(elapsed(submittedAt))
                val resolveStarted = System.nanoTime()
                try {
                    InetAddress.getAllByName(endpoint.host)
                } finally {
                    resolveTime.set(elapsed(resolveStarted))
                    dnsActive.decrementAndGet()
                    val state = taskState.getAndSet(2)
                    if (state == 3) dnsTimedOutInFlight.decrementAndGet()
                }
            }
        } catch (e: RejectedExecutionException) {
            dnsRejected.incrementAndGet()
            return Result("inconclusive", elapsed(started), "DnsCapacityException",
                "DNS 解析队列已满，稍后重试", elapsed(dnsStarted), dnsQueueWaitMs = elapsed(dnsStarted))
        }
        val addresses = try {
            dnsFuture.get(DNS_TIMEOUT_MS, TimeUnit.MILLISECONDS).take(MAX_ADDRESSES)
        } catch (e: java.util.concurrent.TimeoutException) {
            val previous = taskState.getAndSet(3)
            if (previous == 1) dnsTimedOutInFlight.incrementAndGet()
            dnsFuture.cancel(true)
            // If the task had not started, remove its cancelled FutureTask immediately
            // so it does not occupy a bounded queue slot until a worker drains it.
            dnsExecutor.remove(dnsFuture)
            return Result("inconclusive", elapsed(started), "DnsTimeoutException",
                "DNS 总等待超过 ${DNS_TIMEOUT_MS}ms（包含排队与解析）", elapsed(dnsStarted),
                dnsQueueWaitMs = queueWait.get().coerceAtLeast(0), dnsResolveMs = resolveTime.get().coerceAtLeast(0))
        } catch (e: Exception) {
            val cause = if (e is ExecutionException) e.cause ?: e else e
            val type = if (cause is UnknownHostException) "UnknownHostException" else cause.javaClass.simpleName
            return Result("inconclusive", elapsed(started), type,
                cause.message.orEmpty().take(400), elapsed(dnsStarted),
                dnsQueueWaitMs = queueWait.get().coerceAtLeast(0), dnsResolveMs = resolveTime.get().coerceAtLeast(0))
        }
        val dnsMs = elapsed(dnsStarted)
        if (addresses.isEmpty()) return Result("inconclusive", elapsed(started),
            "UnknownHostException", "DNS 未返回地址", dnsMs, dnsQueueWaitMs = queueWait.get().coerceAtLeast(0), dnsResolveMs = resolveTime.get().coerceAtLeast(0))

        var connectMs = 0L
        var attempts = 0
        var lastError: Exception? = null
        for (address in addresses) {
            attempts++
            val attemptStarted = System.nanoTime()
            val first = connectOnce(address, endpoint.port, timeoutMs)
            connectMs += elapsed(attemptStarted)
            if (first == null) return Result("passed", elapsed(started), dnsElapsedMs = dnsMs,
                connectElapsedMs = connectMs, attemptCount = attempts,
                dnsQueueWaitMs = queueWait.get().coerceAtLeast(0), dnsResolveMs = resolveTime.get().coerceAtLeast(0))
            lastError = first
            if (first !is SocketTimeoutException) continue
            try { Thread.sleep(RETRY_DELAY_MS) } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return Result("inconclusive", elapsed(started), e.javaClass.simpleName,
                    "TCP 超时重试被中断", dnsMs, connectMs, attempts, queueWait.get().coerceAtLeast(0), resolveTime.get().coerceAtLeast(0))
            }
            attempts++
            val retryStarted = System.nanoTime()
            val retry = connectOnce(address, endpoint.port, timeoutMs)
            connectMs += elapsed(retryStarted)
            if (retry == null) return Result("passed", elapsed(started), dnsElapsedMs = dnsMs,
                connectElapsedMs = connectMs, attemptCount = attempts,
                dnsQueueWaitMs = queueWait.get().coerceAtLeast(0), dnsResolveMs = resolveTime.get().coerceAtLeast(0))
            lastError = retry
            if (retry !is SocketTimeoutException) break
        }
        val error = lastError ?: IllegalStateException("TCP 未执行连接尝试")
        val timedOut = error is SocketTimeoutException
        return Result(if (timedOut || error is java.net.ConnectException) "failed" else "inconclusive",
            elapsed(started), error.javaClass.simpleName, error.message.orEmpty().take(500),
            dnsMs, connectMs, attempts, queueWait.get().coerceAtLeast(0), resolveTime.get().coerceAtLeast(0))
    }

    fun runtimeMetrics(): Map<String, Int> = mapOf(
        "dns_active" to dnsActive.get(),
        "dns_queue_size" to dnsExecutor.queue.size,
        "dns_rejected_total" to dnsRejected.get().coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
        "dns_timed_out_in_flight" to dnsTimedOutInFlight.get(),
        "tcp_active_sockets" to tcpActiveSockets.get()
    )

    private fun connectOnce(address: InetAddress, port: Int, timeoutMs: Int): Exception? {
        tcpActiveSockets.incrementAndGet()
        return try {
            Socket().use { it.connect(InetSocketAddress(address, port), timeoutMs) }
            null
        } catch (e: Exception) { e }
        finally { tcpActiveSockets.decrementAndGet() }
    }

    private fun elapsed(started: Long): Long =
        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
}
