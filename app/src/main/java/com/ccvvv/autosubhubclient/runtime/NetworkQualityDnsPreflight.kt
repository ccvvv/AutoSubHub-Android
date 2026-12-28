package com.ccvvv.autosubhubclient.runtime

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal enum class NetworkQualityDnsFailureStage {
    SOCKS_PROXY_CONNECT,
    SOCKS_NEGOTIATION,
    TARGET_TCP_CONNECT,
    TLS_HANDSHAKE,
    HTTP_REQUEST,
    HTTP_READ,
    DNS_RESPONSE_PARSE,
    DNS_RESOLUTION,
    DOH_HTTP_STATUS,
    PREFLIGHT_DEADLINE,
    PREFLIGHT_IO
}

internal data class NetworkQualityDnsPreflightTimings(
    val socksConnectMs: Long = 0,
    val socksNegotiationMs: Long = 0,
    val tcpConnectMs: Long = 0,
    val tlsHandshakeMs: Long = 0,
    val httpRequestMs: Long = 0,
    val httpReadMs: Long = 0,
    val totalPreflightMs: Long = 0,
    val phaseEvents: JSONArray = JSONArray()
) {
    fun toJson() = JSONObject()
        .put("socks_connect_ms", socksConnectMs)
        .put("socks_negotiation_ms", socksNegotiationMs)
        .put("tcp_connect_ms", tcpConnectMs)
        .put("tls_handshake_ms", tlsHandshakeMs)
        .put("http_request_ms", httpRequestMs)
        .put("http_read_ms", httpReadMs)
        .put("total_preflight_ms", totalPreflightMs)
        .put("phase_events", phaseEvents)
}

internal class NetworkQualityDnsPreflightException(
    val failureStage: NetworkQualityDnsFailureStage,
    message: String,
    val timings: NetworkQualityDnsPreflightTimings
) : IOException("failure_stage=${failureStage.name}: $message")

internal data class NetworkQualityDnsPreflightResult(
    val addresses: List<String>,
    val timings: NetworkQualityDnsPreflightTimings
)

/** Resolves the Network Quality host only through the already-selected local sing-box SOCKS outbound. */
internal object NetworkQualityDnsPreflight {
    private const val DOH_IP = "8.8.8.8"
    private const val DOH_HOST = "dns.google"
    private const val MAX_RESPONSE_BYTES = 64 * 1024
    private const val DEFAULT_TOTAL_BUDGET_MS = 4500
    private const val SOCKS_CONNECT_BUDGET_MS = 700
    private const val TARGET_CONNECT_BUDGET_MS = 900
    private const val TLS_BUDGET_MS = 1200
    private const val HTTP_BUDGET_MS = 1800

    private class Timings {
        var socks = 0L
        var socksNegotiation = 0L
        var tcp = 0L
        var tls = 0L
        var request = 0L
        var read = 0L
        val events = JSONArray()
        fun record(name: String, phaseStarted: Long, overallStarted: Long) {
            val phaseEnded = System.nanoTime()
            events.put(JSONObject()
                .put("phase", name)
                .put("started_elapsed_ms", TimeUnit.NANOSECONDS.toMillis(phaseStarted - overallStarted))
                .put("ended_elapsed_ms", TimeUnit.NANOSECONDS.toMillis(phaseEnded - overallStarted))
                .put("duration_ms", TimeUnit.NANOSECONDS.toMillis(phaseEnded - phaseStarted)))
        }
        fun snapshot(total: Long) = NetworkQualityDnsPreflightTimings(socks, socksNegotiation, tcp, tls, request, read, total, JSONArray(events.toString()))
    }

    fun resolve(loopbackPort: Int, timeoutMs: Int): List<String> =
        resolveWithDiagnostics(loopbackPort, timeoutMs).addresses

    fun resolveWithDiagnostics(loopbackPort: Int, timeoutMs: Int): NetworkQualityDnsPreflightResult {
        require(loopbackPort in 1024..65535)
        require(timeoutMs in 3000..5000)
        val started = System.nanoTime()
        val budget = minOf(timeoutMs, DEFAULT_TOTAL_BUDGET_MS)
        val deadline = started + TimeUnit.MILLISECONDS.toNanos(budget.toLong())
        val timings = Timings()
        try {
            var current = "mensura.cdn-apple.com"
            repeat(8) {
                val json = query(current, loopbackPort, deadline, timings, started)
                val status = json.optInt("Status", -1)
                if (status != 0) {
                    throw failure(NetworkQualityDnsFailureStage.DNS_RESOLUTION,
                        "DoH DNS status=$status for $current", started, timings)
                }
                val answers = json.optJSONArray("Answer")
                var cname: String? = null
                val ips = mutableListOf<String>()
                if (answers != null) for (i in 0 until answers.length()) {
                    val answer = answers.optJSONObject(i) ?: continue
                    when (answer.optInt("type")) {
                        1, 28 -> answer.optString("data").takeIf { it.isNotBlank() }?.let(ips::add)
                        5 -> answer.optString("data").trimEnd('.').takeIf { it.isNotBlank() }?.let { cname = it }
                    }
                }
                if (ips.isNotEmpty()) return NetworkQualityDnsPreflightResult(
                    ips.distinct(), timings.snapshot(elapsedMs(started))
                )
                current = cname ?: throw failure(NetworkQualityDnsFailureStage.DNS_RESOLUTION,
                    "DNS response contains no A/AAAA/CNAME record for $current", started, timings)
            }
            throw failure(NetworkQualityDnsFailureStage.DNS_RESOLUTION,
                "DNS CNAME chain exceeded 8 records", started, timings)
        } catch (e: NetworkQualityDnsPreflightException) {
            throw e
        } catch (e: StageFailure) {
            throw failure(e.stage, "${e.cause?.javaClass?.simpleName}: ${e.cause?.message}", started, timings)
        } catch (e: SocketTimeoutException) {
            throw failure(NetworkQualityDnsFailureStage.PREFLIGHT_DEADLINE,
                "preflight socket operation timed out: ${e.message}", started, timings)
        } catch (e: JSONException) {
            throw failure(NetworkQualityDnsFailureStage.DNS_RESPONSE_PARSE,
                "invalid DoH JSON: ${e.message}", started, timings)
        } catch (e: Exception) {
            throw failure(NetworkQualityDnsFailureStage.PREFLIGHT_IO,
                "${e.javaClass.simpleName}: ${e.message}", started, timings)
        }
    }

    private fun query(name: String, port: Int, deadline: Long, t: Timings, overallStarted: Long): JSONObject {
        val raw = Socket()
        var secure: SSLSocket? = null
        try {
            val socksStart = System.nanoTime()
            try {
                raw.connect(InetSocketAddress(InetAddress.getByName("::1"), port),
                    phaseTimeout(deadline, SOCKS_CONNECT_BUDGET_MS))
                raw.soTimeout = phaseTimeout(deadline, SOCKS_CONNECT_BUDGET_MS)
            } catch (e: Exception) {
                throw stageFailure(NetworkQualityDnsFailureStage.SOCKS_PROXY_CONNECT, e)
            } finally { t.socks += elapsedMs(socksStart); t.record("socks_connect", socksStart, overallStarted) }

            // Perform SOCKS5 negotiation explicitly so proxy setup and target CONNECT
            // have separate budgets, timing records and failure stages.
            val socksNegotiationStart = System.nanoTime()
            try {
                raw.soTimeout = phaseTimeout(deadline, SOCKS_CONNECT_BUDGET_MS)
                raw.getOutputStream().write(byteArrayOf(5, 1, 0))
                raw.getOutputStream().flush()
                val greeting = readExact(raw, 2)
                check(greeting[0].toInt() == 5 && greeting[1].toInt() == 0) {
                    "SOCKS5 proxy rejected no-auth negotiation"
                }
            } catch (e: Exception) {
                throw stageFailure(NetworkQualityDnsFailureStage.SOCKS_NEGOTIATION, e)
            } finally {
                t.socksNegotiation += elapsedMs(socksNegotiationStart)
                t.record("socks_negotiation", socksNegotiationStart, overallStarted)
            }

            val tcpStart = System.nanoTime()
            try {
                raw.soTimeout = phaseTimeout(deadline, TARGET_CONNECT_BUDGET_MS)
                raw.getOutputStream().write(byteArrayOf(5.toByte(), 1.toByte(), 0.toByte(), 1.toByte(), 8.toByte(), 8.toByte(), 8.toByte(), 8.toByte(), 1.toByte(), 187.toByte()))
                raw.getOutputStream().flush()
                val head = readExact(raw, 4)
                check(head[0].toInt() == 5 && head[1].toInt() == 0) {
                    "SOCKS5 target CONNECT rejected, reply=${head[1].toInt() and 0xff}"
                }
                val addressLength = when (head[3].toInt() and 0xff) {
                    1 -> 4
                    4 -> 16
                    3 -> readExact(raw, 1)[0].toInt() and 0xff
                    else -> error("Invalid SOCKS5 address type")
                }
                readExact(raw, addressLength + 2)
            } catch (e: SocketTimeoutException) {
                throw stageFailure(NetworkQualityDnsFailureStage.TARGET_TCP_CONNECT, e)
            } catch (e: Exception) {
                throw stageFailure(NetworkQualityDnsFailureStage.TARGET_TCP_CONNECT, e)
            } finally { t.tcp += elapsedMs(tcpStart); t.record("tcp_connect", tcpStart, overallStarted) }

            val tlsStart = System.nanoTime()
            try {
                val tlsSocket = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                    .createSocket(raw, DOH_HOST, 443, true) as SSLSocket
                secure = tlsSocket
                tlsSocket.soTimeout = phaseTimeout(deadline, TLS_BUDGET_MS)
                val parameters = tlsSocket.sslParameters
                parameters.serverNames = listOf(SNIHostName(DOH_HOST))
                parameters.endpointIdentificationAlgorithm = "HTTPS"
                tlsSocket.sslParameters = parameters
                runSocketOperationWithTimeout(tlsSocket, phaseTimeout(deadline, TLS_BUDGET_MS), "TLS handshake") {
                    tlsSocket.startHandshake()
                }
            } catch (e: Exception) {
                throw stageFailure(NetworkQualityDnsFailureStage.TLS_HANDSHAKE, e)
            } finally { t.tls += elapsedMs(tlsStart); t.record("tls_handshake", tlsStart, overallStarted) }

            val path = "/resolve?name=" + URLEncoder.encode(name, "UTF-8") + "&type=A"
            val request = "GET $path HTTP/1.1\r\nHost: $DOH_HOST\r\nAccept: application/dns-json\r\nConnection: close\r\n\r\n"
            val requestSocket = secure!!
            val requestStart = System.nanoTime()
            try {
                runSocketOperationWithTimeout(requestSocket, phaseTimeout(deadline, HTTP_BUDGET_MS), "HTTP request") {
                    requestSocket.outputStream.write(request.toByteArray(Charsets.US_ASCII))
                    requestSocket.outputStream.flush()
                }
            } catch (e: Exception) {
                throw stageFailure(NetworkQualityDnsFailureStage.HTTP_REQUEST, e)
            } finally { t.request += elapsedMs(requestStart); t.record("http_request", requestStart, overallStarted) }

            val readStart = System.nanoTime()
            val response = try {
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                while (true) {
                    secure!!.soTimeout = phaseTimeout(deadline, HTTP_BUDGET_MS)
                    val count = secure.inputStream.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                    if (output.size() > MAX_RESPONSE_BYTES) error("DoH response exceeds size limit")
                }
                output.toByteArray()
            } catch (e: SocketTimeoutException) {
                throw stageFailure(NetworkQualityDnsFailureStage.HTTP_READ, e)
            } catch (e: Exception) {
                throw stageFailure(NetworkQualityDnsFailureStage.HTTP_READ, e)
            } finally { t.read += elapsedMs(readStart); t.record("http_read", readStart, overallStarted) }

            val headerEnd = indexOf(response, byteArrayOf(13, 10, 13, 10))
            if (headerEnd < 0) throw stageFailure(NetworkQualityDnsFailureStage.DNS_RESPONSE_PARSE,
                IOException("Incomplete HTTP response headers"))
            val headers = response.copyOfRange(0, headerEnd).toString(Charsets.US_ASCII)
            val statusLine = headers.lineSequence().firstOrNull().orEmpty()
            if (!statusLine.contains(" 200 ")) throw stageFailure(NetworkQualityDnsFailureStage.DOH_HTTP_STATUS,
                IOException("DoH HTTP status: $statusLine"))
            val body = response.copyOfRange(headerEnd + 4, response.size)
            val decoded = try {
                if (headers.contains("transfer-encoding: chunked", true)) decodeChunked(body) else body
            } catch (e: Exception) {
                throw stageFailure(NetworkQualityDnsFailureStage.DNS_RESPONSE_PARSE, e)
            }
            return try { JSONObject(decoded.toString(Charsets.UTF_8)) }
            catch (e: Exception) { throw stageFailure(NetworkQualityDnsFailureStage.DNS_RESPONSE_PARSE, e) }
        } finally {
            runCatching { secure?.close() }
            runCatching { raw.close() }
        }
    }

    private fun runSocketOperationWithTimeout(
        socket: Socket,
        timeoutMs: Int,
        phaseName: String,
        operation: () -> Unit
    ) {
        val task = FutureTask<Unit> { operation(); Unit }
        Thread(task, "network-quality-preflight-$phaseName").apply {
            isDaemon = true
            start()
        }
        try {
            task.get(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            runCatching { socket.close() }
            task.cancel(true)
            throw SocketTimeoutException("$phaseName timed out after ${timeoutMs}ms")
        } catch (e: ExecutionException) {
            val cause = e.cause
            if (cause is Exception) throw cause
            throw IOException("$phaseName failed", cause)
        }
    }

    private fun readExact(socket: Socket, count: Int): ByteArray {
        val result = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = socket.getInputStream().read(result, offset, count - offset)
            if (read < 0) throw IOException("Unexpected EOF during SOCKS5 handshake")
            offset += read
        }
        return result
    }

    private fun phaseTimeout(deadline: Long, phaseBudgetMs: Int): Int {
        val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).toInt()
        if (remaining <= 0) throw SocketTimeoutException("total preflight deadline exceeded")
        return minOf(remaining, phaseBudgetMs).coerceAtLeast(1)
    }

    private fun stageFailure(stage: NetworkQualityDnsFailureStage, error: Exception): StageFailure {
        val resolvedStage = if (error is SocketTimeoutException &&
            error.message.orEmpty().contains("total preflight deadline", ignoreCase = true)) {
            NetworkQualityDnsFailureStage.PREFLIGHT_DEADLINE
        } else stage
        return StageFailure(resolvedStage, error)
    }

    private class StageFailure(val stage: NetworkQualityDnsFailureStage, cause: Exception) : IOException(cause)

    private fun failure(stage: NetworkQualityDnsFailureStage, message: String, started: Long, t: Timings) =
        NetworkQualityDnsPreflightException(stage, message, t.snapshot(elapsedMs(started)))

    private fun elapsedMs(start: Long) = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)

    private fun indexOf(bytes: ByteArray, needle: ByteArray): Int {
        for (i in 0..bytes.size - needle.size) {
            var match = true
            for (j in needle.indices) if (bytes[i + j] != needle[j]) { match = false; break }
            if (match) return i
        }
        return -1
    }

    private fun decodeChunked(bytes: ByteArray): ByteArray {
        val output = ByteArrayOutputStream()
        var offset = 0
        while (offset < bytes.size) {
            var end = offset
            while (end + 1 < bytes.size && !(bytes[end] == 13.toByte() && bytes[end + 1] == 10.toByte())) end++
            if (end + 1 >= bytes.size) throw IOException("Incomplete chunk header")
            val length = bytes.copyOfRange(offset, end).toString(Charsets.US_ASCII)
                .substringBefore(';').trim().toInt(16)
            if (length == 0) break
            val start = end + 2
            if (start + length > bytes.size) throw IOException("Incomplete chunk body")
            output.write(bytes, start, length)
            offset = start + length + 2
        }
        return output.toByteArray()
    }

}
