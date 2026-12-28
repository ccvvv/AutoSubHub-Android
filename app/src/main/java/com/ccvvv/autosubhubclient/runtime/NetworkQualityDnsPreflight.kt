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
    SOCKS_CONNECT_REQUEST_WRITE,
    SOCKS_CONNECT_RESPONSE_HEADER,
    SOCKS_CONNECT_RESPONSE_ADDRESS,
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
    val socksConnectRequestWriteMs: Long = 0,
    val socksConnectResponseHeaderMs: Long = 0,
    val socksConnectResponseAddressMs: Long = 0,
    val socksConnectResponseStatus: Int? = null,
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
        .put("tcp_connect_semantics", "legacy alias for SOCKS5 CONNECT exchange; not Android Socket.connect duration")
        .put("socks_connect_request_write_ms", socksConnectRequestWriteMs)
        .put("socks_connect_response_header_ms", socksConnectResponseHeaderMs)
        .put("socks_connect_response_address_ms", socksConnectResponseAddressMs)
        .put("socks_connect_response_status", socksConnectResponseStatus ?: JSONObject.NULL)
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
        var connectWrite = 0L
        var connectHeader = 0L
        var connectAddress = 0L
        var connectStatus: Int? = null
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
        fun snapshot(total: Long) = NetworkQualityDnsPreflightTimings(
            socksConnectMs = socks,
            socksNegotiationMs = socksNegotiation,
            tcpConnectMs = tcp,
            socksConnectRequestWriteMs = connectWrite,
            socksConnectResponseHeaderMs = connectHeader,
            socksConnectResponseAddressMs = connectAddress,
            socksConnectResponseStatus = connectStatus,
            tlsHandshakeMs = tls,
            httpRequestMs = request,
            httpReadMs = read,
            totalPreflightMs = total,
            phaseEvents = JSONArray(events.toString())
        )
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
            val addresses = resolveDnsChain("mensura.cdn-apple.com") { current ->
                query(current, loopbackPort, deadline, timings, started)
            }
            return NetworkQualityDnsPreflightResult(addresses, timings.snapshot(elapsedMs(started)))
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
        } catch (e: DnsAnswerException) {
            throw failure(NetworkQualityDnsFailureStage.DNS_RESOLUTION,
                "DNS status=${e.dnsStatus ?: "invalid"}: ${e.message}", started, timings)
        } catch (e: Exception) {
            throw failure(NetworkQualityDnsFailureStage.PREFLIGHT_IO,
                "${e.javaClass.simpleName}: ${e.message}", started, timings)
        }
    }

    internal data class DnsAnswer(
        val addresses: List<String>,
        val cname: String?,
        val status: Int
    )

    internal class DnsAnswerException(message: String, val dnsStatus: Int? = null) : IOException(message)

    internal fun parseDnsAnswer(json: JSONObject): DnsAnswer {
        val status = json.optInt("Status", -1)
        if (status != 0) throw DnsAnswerException("DNS response status=$status", status)
        val answers = json.optJSONArray("Answer")
        var cname: String? = null
        val addresses = mutableListOf<String>()
        if (answers != null) for (index in 0 until answers.length()) {
            val answer = answers.optJSONObject(index) ?: continue
            when (answer.optInt("type")) {
                1, 28 -> answer.optString("data").takeIf { it.isNotBlank() }?.let(addresses::add)
                5 -> answer.optString("data").trimEnd('.').takeIf { it.isNotBlank() }?.let { cname = it }
            }
        }
        return DnsAnswer(addresses.distinct(), cname, status)
    }

    internal fun resolveDnsChain(
        initialName: String,
        query: (String) -> JSONObject
    ): List<String> {
        var current = initialName
        repeat(8) {
            val answer = parseDnsAnswer(query(current))
            if (answer.addresses.isNotEmpty()) return answer.addresses
            current = answer.cname ?: throw DnsAnswerException(
                "DNS response contains no A/AAAA/CNAME record for $current"
            )
        }
        throw DnsAnswerException("DNS CNAME chain exceeded 8 records")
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

            val exchange = try {
                establishSocks5Tunnel(raw, deadline) { phase, phaseStarted, duration, reply ->
                    when (phase) {
                        "negotiation" -> t.socksNegotiation += duration
                        "connect_write" -> t.connectWrite += duration
                        "connect_header" -> {
                            t.connectHeader += duration
                            if (reply != null) t.connectStatus = reply
                        }
                        "connect_address" -> t.connectAddress += duration
                    }
                    t.record("socks5_$phase", phaseStarted, overallStarted)
                }
            } catch (e: Socks5ConnectFailure) {
                t.connectStatus = e.responseStatus
                if (e.connectStartedAtNanos != null) {
                    t.tcp += e.connectElapsedMs
                    t.record("tcp_connect", e.connectStartedAtNanos, overallStarted)
                }
                throw StageFailure(e.failureStage, e)
            }
            t.connectStatus = exchange.responseStatus
            t.tcp += exchange.connectElapsedMs
            t.record("tcp_connect", exchange.connectStartedAtNanos, overallStarted)


            val tlsStart = System.nanoTime()
            try {
                val tlsSocket = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                    .createSocket(raw, DOH_HOST, 443, true) as SSLSocket
                secure = tlsSocket
                val tlsDeadline = minOf(deadline,
                    System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TLS_BUDGET_MS.toLong()))
                tlsSocket.soTimeout = phaseTimeout(tlsDeadline, Int.MAX_VALUE, deadline)
                val parameters = tlsSocket.sslParameters
                parameters.serverNames = listOf(SNIHostName(DOH_HOST))
                parameters.endpointIdentificationAlgorithm = "HTTPS"
                tlsSocket.sslParameters = parameters
                runSocketOperationWithDeadline(tlsSocket, tlsDeadline, deadline, "TLS handshake") {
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
                val httpRequestDeadline = minOf(deadline,
                    System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(HTTP_BUDGET_MS.toLong()))
                runSocketOperationWithDeadline(requestSocket, httpRequestDeadline, deadline, "HTTP request") {
                    requestSocket.outputStream.write(request.toByteArray(Charsets.US_ASCII))
                    requestSocket.outputStream.flush()
                }
            } catch (e: Exception) {
                throw stageFailure(NetworkQualityDnsFailureStage.HTTP_REQUEST, e)
            } finally { t.request += elapsedMs(requestStart); t.record("http_request", requestStart, overallStarted) }

            val readStart = System.nanoTime()
            val decoded = try {
                readHttpResponseBody(secure!!, deadline)
            } catch (e: HttpStatusException) {
                throw stageFailure(NetworkQualityDnsFailureStage.DOH_HTTP_STATUS, e)
            } catch (e: Exception) {
                throw stageFailure(NetworkQualityDnsFailureStage.HTTP_READ, e)
            } finally { t.read += elapsedMs(readStart); t.record("http_read", readStart, overallStarted) }
            return try { JSONObject(decoded.toString(Charsets.UTF_8)) }
            catch (e: Exception) { throw stageFailure(NetworkQualityDnsFailureStage.DNS_RESPONSE_PARSE, e) }
        } finally {
            runCatching { secure?.close() }
            runCatching { raw.close() }
        }
    }

    private fun resolveSocksFailureStage(
        requestedStage: NetworkQualityDnsFailureStage,
        error: Exception,
        totalDeadline: Long
    ): NetworkQualityDnsFailureStage =
        if (error is SocketTimeoutException &&
            (System.nanoTime() >= totalDeadline ||
                error.message.orEmpty().contains("total preflight deadline", ignoreCase = true))) {
            NetworkQualityDnsFailureStage.PREFLIGHT_DEADLINE
        } else requestedStage

    internal data class Socks5ConnectExchange(
        val connectStartedAtNanos: Long,
        val connectElapsedMs: Long,
        val responseStatus: Int?
    )

    internal class Socks5ConnectFailure(
        val failureStage: NetworkQualityDnsFailureStage,
        val responseStatus: Int?,
        val connectStartedAtNanos: Long? = null,
        val connectElapsedMs: Long = 0L,
        cause: Exception
    ) : IOException(cause.message ?: "SOCKS5 exchange failed", cause)

    /** Shared production/test SOCKS5 path. Every sub-operation uses the same absolute deadline. */
    internal fun establishSocks5Tunnel(
        socket: Socket,
        totalDeadline: Long,
        onTiming: (phase: String, phaseStartedNanos: Long, durationMs: Long, responseStatus: Int?) -> Unit = { _, _, _, _ -> }
    ): Socks5ConnectExchange {
        // The original 900ms SOCKS exchange budget is shared by greeting and
        // CONNECT; splitting phases must not multiply the end-to-end budget.
        val socksExchangeStart = System.nanoTime()
        val socksExchangeDeadline = minOf(totalDeadline,
            socksExchangeStart + TimeUnit.MILLISECONDS.toNanos(TARGET_CONNECT_BUDGET_MS.toLong()))
        val negotiationStart = System.nanoTime()
        val negotiationDeadline = socksExchangeDeadline
        try {
            runSocketOperationWithDeadline(socket, negotiationDeadline, totalDeadline, "SOCKS5 greeting write") {
                socket.getOutputStream().write(byteArrayOf(5, 1, 0))
                socket.getOutputStream().flush()
            }
            val greeting = readExact(socket, 2, negotiationDeadline, totalDeadline)
            if (greeting[0].toInt() != 5 || greeting[1].toInt() != 0) {
                throw IOException("SOCKS5 proxy rejected no-auth negotiation; version=${greeting[0].toInt() and 0xff}, method=${greeting[1].toInt() and 0xff}")
            }
        } catch (e: Exception) {
            throw Socks5ConnectFailure(resolveSocksFailureStage(NetworkQualityDnsFailureStage.SOCKS_NEGOTIATION, e, totalDeadline), null, cause = e)
        } finally {
            onTiming("negotiation", negotiationStart, elapsedMs(negotiationStart), null)
        }

        val connectStart = System.nanoTime()
        val connectDeadline = socksExchangeDeadline
        var responseStatus: Int? = null
        try {
            val writeStart = System.nanoTime()
            try {
                runSocketOperationWithDeadline(socket, connectDeadline, totalDeadline, "SOCKS CONNECT request write") {
                    socket.getOutputStream().write(byteArrayOf(5, 1, 0, 1, 8, 8, 8, 8, 1, 187.toByte()))
                    socket.getOutputStream().flush()
                }
            } catch (e: Exception) {
                throw Socks5ConnectFailure(resolveSocksFailureStage(NetworkQualityDnsFailureStage.SOCKS_CONNECT_REQUEST_WRITE, e, totalDeadline),
                    null, connectStart, elapsedMs(connectStart), e)
            } finally {
                onTiming("connect_write", writeStart, elapsedMs(writeStart), null)
            }

            val headerStart = System.nanoTime()
            val header = try {
                readExact(socket, 4, connectDeadline, totalDeadline)
            } catch (e: Exception) {
                throw Socks5ConnectFailure(resolveSocksFailureStage(NetworkQualityDnsFailureStage.SOCKS_CONNECT_RESPONSE_HEADER, e, totalDeadline),
                    null, connectStart, elapsedMs(connectStart), e)
            } finally {
                onTiming("connect_header", headerStart, elapsedMs(headerStart), responseStatus)
            }
            val version = header[0].toInt() and 0xff
            responseStatus = header[1].toInt() and 0xff
            if (version != 5 || responseStatus != 0) {
                throw Socks5ConnectFailure(
                    NetworkQualityDnsFailureStage.SOCKS_CONNECT_RESPONSE_HEADER,
                    responseStatus,
                    connectStart,
                    elapsedMs(connectStart),
                    IOException("SOCKS5 CONNECT rejected; version=$version, reply=$responseStatus")
                )
            }

            val addressStart = System.nanoTime()
            try {
                val addressLength = when (header[3].toInt() and 0xff) {
                    1 -> 4
                    4 -> 16
                    3 -> {
                        val length = readExact(socket, 1, connectDeadline, totalDeadline)[0].toInt() and 0xff
                        if (length == 0) throw IOException("SOCKS5 CONNECT returned an empty domain address")
                        length
                    }
                    else -> throw IOException("Invalid SOCKS5 address type: ${header[3].toInt() and 0xff}")
                }
                readExact(socket, addressLength + 2, connectDeadline, totalDeadline)
            } catch (e: Exception) {
                throw Socks5ConnectFailure(resolveSocksFailureStage(NetworkQualityDnsFailureStage.SOCKS_CONNECT_RESPONSE_ADDRESS, e, totalDeadline),
                    responseStatus, connectStart, elapsedMs(connectStart), e)
            } finally {
                onTiming("connect_address", addressStart, elapsedMs(addressStart), responseStatus)
            }
            return Socks5ConnectExchange(connectStart, elapsedMs(connectStart), responseStatus)
        } catch (e: Socks5ConnectFailure) {
            throw e
        }
    }

    private fun runSocketOperationWithTimeout(
        socket: Socket,
        timeoutMs: Int,
        phaseName: String,
        operation: () -> Unit
    ) {
        val operationDeadline = System.nanoTime() +
            TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(1).toLong())
        runSocketOperationWithDeadline(socket, operationDeadline, operationDeadline, phaseName, operation)
    }

    internal fun runSocketOperationWithDeadline(
        socket: Socket,
        phaseDeadline: Long,
        totalDeadline: Long,
        phaseName: String,
        operation: () -> Unit
    ) {
        val task = FutureTask<Unit> { operation(); Unit }
        val worker = Thread(task, "network-quality-preflight-$phaseName").apply {
            isDaemon = true
            start()
        }

        fun cancelCloseAndJoin(): Boolean {
            runCatching { socket.close() }
            task.cancel(true)
            worker.join(150L)
            return !worker.isAlive
        }

        try {
            val now = System.nanoTime()
            val effectiveDeadline = minOf(phaseDeadline, totalDeadline)
            val remainingNanos = effectiveDeadline - now
            if (remainingNanos <= 0L) {
                throw SocketTimeoutException(
                    if (totalDeadline <= now) "total preflight deadline exceeded" else "$phaseName phase deadline exceeded"
                )
            }
            task.get(remainingNanos, TimeUnit.NANOSECONDS)
            worker.join(100L)
            if (worker.isAlive) {
                val exited = cancelCloseAndJoin()
                if (!exited) throw IOException("$phaseName completed but its helper thread did not exit after bounded cleanup")
            }
        } catch (e: TimeoutException) {
            val now = System.nanoTime()
            val totalExpired = now >= totalDeadline
            val exited = cancelCloseAndJoin()
            val cleanup = if (exited) "helper thread exited" else "helper thread cleanup failed after 150ms"
            val deadlineName = if (totalExpired) "total preflight deadline exceeded" else "$phaseName phase deadline exceeded"
            throw SocketTimeoutException("$deadlineName; $cleanup")
        } catch (e: SocketTimeoutException) {
            val exited = cancelCloseAndJoin()
            val cleanup = if (exited) "helper thread exited" else "helper thread cleanup failed after 150ms"
            throw SocketTimeoutException("$phaseName socket operation timed out: ${e.message}; $cleanup")
        } catch (e: ExecutionException) {
            val cause = e.cause
            if (cause is SocketTimeoutException) {
                val exited = cancelCloseAndJoin()
                val cleanup = if (exited) "helper thread exited" else "helper thread cleanup failed after 150ms"
                throw SocketTimeoutException("$phaseName socket operation timed out: ${cause.message}; $cleanup")
            }
            worker.join(100L)
            if (cause is Exception) throw cause
            throw IOException("$phaseName failed", cause)
        } catch (e: InterruptedException) {
            val exited = cancelCloseAndJoin()
            Thread.currentThread().interrupt()
            throw IOException("$phaseName interrupted; helper thread exited=$exited", e)
        }
    }

    private fun readExact(socket: Socket, count: Int, phaseDeadline: Long, totalDeadline: Long): ByteArray {
        val result = ByteArray(count)
        var offset = 0
        while (offset < count) {
            socket.soTimeout = phaseTimeout(phaseDeadline, Int.MAX_VALUE, totalDeadline)
            val read = socket.getInputStream().read(result, offset, count - offset)
            if (read < 0) throw IOException("Unexpected EOF during SOCKS5 handshake")
            offset += read
        }
        return result
    }

    private fun phaseTimeout(deadline: Long, phaseBudgetMs: Int): Int =
        phaseTimeout(deadline, phaseBudgetMs, deadline)

    private fun phaseTimeout(phaseDeadline: Long, phaseBudgetMs: Int, totalDeadline: Long): Int {
        val now = System.nanoTime()
        val phaseRemainingNanos = phaseDeadline - now
        val totalRemainingNanos = totalDeadline - now
        if (phaseRemainingNanos <= 0L || totalRemainingNanos <= 0L) {
            throw SocketTimeoutException(
                if (totalRemainingNanos <= 0L) "total preflight deadline exceeded" else "SOCKS5 phase deadline exceeded")
        }
        // Round a positive sub-millisecond remainder up to 1ms; never pass a
        // zero SO_TIMEOUT while still inside the absolute deadline.
        val phaseRemainingMs = (phaseRemainingNanos + 999_999L) / 1_000_000L
        val totalRemainingMs = (totalRemainingNanos + 999_999L) / 1_000_000L
        val remaining = minOf(phaseRemainingMs, totalRemainingMs, phaseBudgetMs.toLong())
        return remaining.coerceAtMost(Int.MAX_VALUE.toLong()).coerceAtLeast(1).toInt()
    }

    internal class HttpStatusException(val statusCode: Int, message: String) : IOException(message)

    internal fun readHttpResponseBody(socket: Socket, totalDeadline: Long): ByteArray {
        val phaseDeadline = minOf(totalDeadline,
            System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(HTTP_BUDGET_MS.toLong()))
        var consumed = 0
        fun readByte(): Int {
            socket.soTimeout = phaseTimeout(phaseDeadline, Int.MAX_VALUE, totalDeadline)
            val value = socket.inputStream.read()
            if (value >= 0 && ++consumed > MAX_RESPONSE_BYTES) throw IOException("DoH response exceeds size limit")
            return value
        }
        fun readLine(): String {
            val bytes = ByteArrayOutputStream()
            while (true) {
                val b = readByte()
                if (b < 0) throw IOException("Unexpected EOF in HTTP line")
                if (b == 10) {
                    val raw = bytes.toByteArray()
                    if (raw.isEmpty() || raw.last() != 13.toByte()) throw IOException("Invalid HTTP line ending")
                    return raw.copyOf(raw.size - 1).toString(Charsets.US_ASCII)
                }
                bytes.write(b)
                if (bytes.size() > 8192) throw IOException("HTTP line exceeds size limit")
            }
        }
        fun readExactBody(length: Int): ByteArray {
            if (length < 0 || length > MAX_RESPONSE_BYTES) throw IOException("Invalid HTTP body length")
            val output = ByteArray(length)
            var offset = 0
            while (offset < length) {
                socket.soTimeout = phaseTimeout(phaseDeadline, Int.MAX_VALUE, totalDeadline)
                val count = socket.inputStream.read(output, offset, length - offset)
                if (count < 0) throw IOException("Incomplete HTTP body: expected $length bytes, received $offset")
                offset += count
                consumed += count
                if (consumed > MAX_RESPONSE_BYTES) throw IOException("DoH response exceeds size limit")
            }
            return output
        }

        val statusLine = readLine()
        val status = Regex("^HTTP/1\\.[01]\\s+(\\d{3})(?:\\s|$)").find(statusLine)
            ?.groupValues?.get(1)?.toIntOrNull() ?: throw IOException("Invalid HTTP status line: $statusLine")
        val headers = linkedMapOf<String, String>()
        while (true) {
            val line = readLine()
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon <= 0) throw IOException("Malformed HTTP response header")
            val key = line.substring(0, colon).trim().lowercase()
            val value = line.substring(colon + 1).trim()
            headers[key] = if (headers.containsKey(key)) headers.getValue(key) + ", " + value else value
        }
        if (status != 200) throw HttpStatusException(status, "DoH HTTP status=$status")
        val transferEncoding = headers["transfer-encoding"].orEmpty()
        if (transferEncoding.split(',').any { it.trim().equals("chunked", true) }) {
            val output = ByteArrayOutputStream()
            while (true) {
                val line = readLine()
                val sizeText = line.substringBefore(';').trim()
                val size = sizeText.toLongOrNull(16) ?: throw IOException("Invalid HTTP chunk length")
                if (size < 0 || size > MAX_RESPONSE_BYTES || output.size().toLong() + size > MAX_RESPONSE_BYTES) {
                    throw IOException("HTTP chunk exceeds size limit")
                }
                if (size == 0L) {
                    // A zero chunk is followed by zero or more trailer fields and an empty line.
                    while (true) {
                        val trailer = readLine()
                        if (trailer.isEmpty()) break
                        if (trailer.indexOf(':') <= 0) throw IOException("Malformed HTTP trailer")
                    }
                    break
                }
                output.write(readExactBody(size.toInt()))
                if (readByte() != 13 || readByte() != 10) throw IOException("Invalid HTTP chunk terminator")
            }
            return output.toByteArray()
        }
        val contentLength = headers["content-length"]
        if (contentLength != null) {
            val length = contentLength.toLongOrNull() ?: throw IOException("Invalid Content-Length")
            if (length < 0 || length > MAX_RESPONSE_BYTES) throw IOException("Content-Length exceeds size limit")
            return readExactBody(length.toInt())
        }
        val output = ByteArrayOutputStream()
        while (true) {
            socket.soTimeout = phaseTimeout(phaseDeadline, Int.MAX_VALUE, totalDeadline)
            val b = socket.inputStream.read()
            if (b < 0) break
            output.write(b)
            consumed++
            if (consumed > MAX_RESPONSE_BYTES) throw IOException("DoH response exceeds size limit")
        }
        return output.toByteArray()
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


internal object NetworkQualityPreflightExecution {
    fun execute(
        preflightResult: Result<NetworkQualityDnsPreflightResult>,
        timeoutMs: Int,
        onPreflightFailure: (failureStage: String, reason: String, timings: JSONObject) -> Unit = { _, _, _ -> },
        startNative: (NetworkQualityDnsPreflightResult) -> JSONObject
    ): JSONObject = preflightResult.fold(
        onSuccess = startNative,
        onFailure = { error ->
            val preflightError = error as? NetworkQualityDnsPreflightException
            val failureStage = preflightError?.failureStage?.name ?: "PREFLIGHT_IO"
            val timings = preflightError?.timings?.toJson() ?: JSONObject()
            val reason = error.message.orEmpty().take(500)
            onPreflightFailure(failureStage, reason, timings)
            JSONObject()
                .put("status", "preflight_failed")
                .put("dns_preflight", "failed")
                .put("dns_preflight_failure_stage", failureStage)
                .put("dns_preflight_timeout_ms", timeoutMs)
                .put("dns_preflight_error", reason)
                .put("dns_preflight_timings", timings)
        }
    )
}

}
