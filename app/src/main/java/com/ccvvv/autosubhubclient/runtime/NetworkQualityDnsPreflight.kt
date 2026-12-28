package com.ccvvv.autosubhubclient.runtime

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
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
import java.net.IDN
import java.security.SecureRandom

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
        .put("preflight_dns_protocol", "RFC8484_DNS_MESSAGE")
        .put("preflight_doh_method", "POST")
        .put("preflight_doh_path", "/dns-query")
        .put("preflight_http_content_type", "application/dns-message")
        .put("preflight_doh_endpoint", "8.8.8.8:443")
        .put("preflight_doh_tls_server_name", "dns.google")
        .put("preflight_transport", "SOCKS5_LOOPBACK")
        .put("preflight_socks_target", "8.8.8.8:443")
        .put("preflight_cname_followup_doh_endpoint", "8.8.8.8:443")
        .put("preflight_native_cname_path_consistency", "initial_query_matches_proxy_doh; CNAME follow-ups stay on proxy DoH while native suffix rules use direct DoH")
        .put("preflight_outbound_binding_status", "loopback_inbound_only; tested_outbound_identity_not_runtime_verified")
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

/** Resolves the Network Quality host through the local sing-box SOCKS inbound; its runtime outbound binding is not proven here. */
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
            val addresses = resolveWireDnsChain("mensura.cdn-apple.com") { current ->
                query(current, loopbackPort, deadline, timings, started)
            }
            return NetworkQualityDnsPreflightResult(addresses, timings.snapshot(elapsedMs(started)))
        } catch (e: NetworkQualityDnsPreflightException) {
            throw e
        } catch (e: StageFailure) {
            val stage = if (System.nanoTime() >= deadline) NetworkQualityDnsFailureStage.PREFLIGHT_DEADLINE else e.stage
            throw failure(stage, "${e.cause?.javaClass?.simpleName}: ${e.cause?.message}", started, timings)
        } catch (e: SocketTimeoutException) {
            val stage = if (System.nanoTime() >= deadline) NetworkQualityDnsFailureStage.PREFLIGHT_DEADLINE
                else NetworkQualityDnsFailureStage.PREFLIGHT_IO
            throw failure(stage, "preflight socket operation timed out: ${e.message}", started, timings)
        } catch (e: JSONException) {
            throw failure(NetworkQualityDnsFailureStage.DNS_RESPONSE_PARSE,
                "invalid DNS wire response: ${e.message}", started, timings)
        } catch (e: DnsAnswerException) {
            val stage = if (System.nanoTime() >= deadline) NetworkQualityDnsFailureStage.PREFLIGHT_DEADLINE
                else NetworkQualityDnsFailureStage.DNS_RESOLUTION
            throw failure(stage, "DNS status=${e.dnsStatus ?: "invalid"}: ${e.message}", started, timings)
        } catch (e: Exception) {
            val stage = if (System.nanoTime() >= deadline) NetworkQualityDnsFailureStage.PREFLIGHT_DEADLINE
                else NetworkQualityDnsFailureStage.PREFLIGHT_IO
            throw failure(stage, "${e.javaClass.simpleName}: ${e.message}", started, timings)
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


    internal data class WireDnsQuery(val id: Int, val packet: ByteArray)

    internal fun buildWireDnsQuery(name: String, id: Int = SecureRandom().nextInt(0x10000)): WireDnsQuery {
        val asciiName = IDN.toASCII(name.trimEnd('.'), IDN.USE_STD3_ASCII_RULES)
        require(asciiName.isNotBlank() && asciiName.length <= 253) { "Invalid DNS query name" }
        val out = ByteArrayOutputStream()
        out.write((id ushr 8) and 255); out.write(id and 255)
        out.write(1); out.write(0); out.write(0); out.write(1)
        repeat(3) { out.write(0); out.write(0) }
        asciiName.split('.').forEach { label ->
            val bytes = label.toByteArray(Charsets.US_ASCII)
            require(bytes.isNotEmpty() && bytes.size <= 63) { "Invalid DNS label length" }
            out.write(bytes.size); out.write(bytes)
        }
        out.write(0); out.write(0); out.write(1); out.write(0); out.write(1)
        return WireDnsQuery(id, out.toByteArray())
    }

    internal fun parseWireDnsAnswer(packet: ByteArray, expectedId: Int, expectedName: String? = null): DnsAnswer {
        if (packet.size < 12) throw DnsAnswerException("DNS wire response shorter than header")
        fun u16(at: Int): Int {
            if (at < 0 || at + 2 > packet.size) throw DnsAnswerException("Truncated DNS field")
            return ((packet[at].toInt() and 255) shl 8) or (packet[at + 1].toInt() and 255)
        }
        if (u16(0) != expectedId) throw DnsAnswerException("DNS transaction ID mismatch")
        val flags = u16(2)
        if ((flags and 0x8000) == 0) throw DnsAnswerException("DNS packet is not a response")
        if ((flags and 0x7800) != 0) throw DnsAnswerException("Unsupported DNS opcode")
        val rcode = flags and 15
        val questions = u16(4)
        val answerCount = u16(6)
        if ((flags and 0x0200) != 0) throw DnsAnswerException("DNS response is truncated")
        if (questions != 1) throw DnsAnswerException("Unexpected DNS question count=$questions")
        fun decodeName(at: Int): Pair<String, Int> {
            var pos = at
            var next = -1
            var jumps = 0
            val labels = ArrayList<String>()
            while (true) {
                if (pos >= packet.size) throw DnsAnswerException("Truncated DNS name")
                val length = packet[pos].toInt() and 255
                if (length == 0) {
                    pos++
                    if (next < 0) next = pos
                    break
                }
                if ((length and 0xc0) == 0xc0) {
                    if (pos + 1 >= packet.size) throw DnsAnswerException("Truncated DNS compression pointer")
                    val pointer = ((length and 0x3f) shl 8) or (packet[pos + 1].toInt() and 255)
                    if (pointer >= packet.size || ++jumps > 16) throw DnsAnswerException("Invalid DNS compression pointer")
                    if (next < 0) next = pos + 2
                    pos = pointer
                } else {
                    if ((length and 0xc0) != 0 || length > 63 || pos + 1 + length > packet.size)
                        throw DnsAnswerException("Invalid DNS label")
                    labels.add(packet.copyOfRange(pos + 1, pos + 1 + length).toString(Charsets.US_ASCII))
                    pos += length + 1
                }
            }
            return labels.joinToString(".") to next
        }
        val (questionName, questionEnd) = decodeName(12)
        var offset = questionEnd
        if (offset + 4 > packet.size) throw DnsAnswerException("Truncated DNS question")
        val questionType = u16(offset)
        val questionClass = u16(offset + 2)
        if (expectedName != null && !questionName.equals(expectedName.trimEnd('.'), ignoreCase = true))
            throw DnsAnswerException("DNS question name mismatch")
        if (questionType != 1 || questionClass != 1) throw DnsAnswerException("Unexpected DNS question type/class")
        offset += 4
        val addresses = ArrayList<String>()
        var cname: String? = null
        repeat(answerCount) {
            offset = decodeName(offset).second
            if (offset + 10 > packet.size) throw DnsAnswerException("Truncated DNS resource record")
            val type = u16(offset)
            val clazz = u16(offset + 2)
            val length = u16(offset + 8)
            val data = offset + 10
            val end = data + length
            if (end > packet.size) throw DnsAnswerException("Truncated DNS RDATA")
            if (clazz == 1) when (type) {
                1 -> if (length == 4) addresses.add((0 until 4).joinToString(".") { (packet[data + it].toInt() and 255).toString() })
                28 -> if (length == 16) addresses.add(java.net.InetAddress.getByAddress(packet.copyOfRange(data, end)).hostAddress ?: throw DnsAnswerException("Invalid AAAA address"))
                5 -> {
                    val (target, consumed) = decodeName(data)
                    if (consumed > end) throw DnsAnswerException("CNAME exceeds RDATA length")
                    cname = target.trimEnd('.')
                }
            }
            offset = end
        }
        return DnsAnswer(addresses.distinct(), cname, rcode)
    }

    internal fun resolveWireDnsChain(initialName: String, query: (String) -> DnsAnswer): List<String> {
        var current = initialName
        repeat(8) {
            val answer = query(current)
            if (answer.status != 0) throw DnsAnswerException("DNS response status=${answer.status}", answer.status)
            if (answer.addresses.isNotEmpty()) return answer.addresses
            current = answer.cname ?: throw DnsAnswerException("DNS response contains no A/AAAA/CNAME record for $current")
        }
        throw DnsAnswerException("DNS CNAME chain exceeded 8 records")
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

    private fun query(name: String, port: Int, deadline: Long, t: Timings, overallStarted: Long): DnsAnswer {
        val raw = Socket()
        var secure: SSLSocket? = null
        try {
            val socksStart = System.nanoTime()
            try {
                raw.connect(InetSocketAddress(InetAddress.getByName("::1"), port),
                    phaseTimeout(deadline, SOCKS_CONNECT_BUDGET_MS))
                raw.soTimeout = phaseTimeout(deadline, SOCKS_CONNECT_BUDGET_MS)
            } catch (e: Exception) {
                throw stageFailure(NetworkQualityDnsFailureStage.SOCKS_PROXY_CONNECT, e, deadline)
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
                throw stageFailure(NetworkQualityDnsFailureStage.TLS_HANDSHAKE, e, deadline)
            } finally { t.tls += elapsedMs(tlsStart); t.record("tls_handshake", tlsStart, overallStarted) }

            val dnsQuery = buildWireDnsQuery(name)
            val requestBody = dnsQuery.packet
            val requestHeader = "POST /dns-query HTTP/1.1\r\nHost: $DOH_HOST\r\n" +
                "Accept: application/dns-message\r\nContent-Type: application/dns-message\r\n" +
                "Content-Length: ${requestBody.size}\r\nConnection: close\r\n\r\n"
            val request = requestHeader.toByteArray(Charsets.US_ASCII) + requestBody
            val requestSocket = secure!!
            val requestStart = System.nanoTime()
            try {
                val httpRequestDeadline = minOf(deadline,
                    System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(HTTP_BUDGET_MS.toLong()))
                runSocketOperationWithDeadline(requestSocket, httpRequestDeadline, deadline, "HTTP request") {
                    requestSocket.outputStream.write(request)
                    requestSocket.outputStream.flush()
                }
            } catch (e: Exception) {
                throw stageFailure(NetworkQualityDnsFailureStage.HTTP_REQUEST, e, deadline)
            } finally { t.request += elapsedMs(requestStart); t.record("http_request", requestStart, overallStarted) }

            val readStart = System.nanoTime()
            val decoded = try {
                readHttpResponseBody(secure!!, deadline, expectedContentType = "application/dns-message")
            } catch (e: HttpStatusException) {
                throw stageFailure(NetworkQualityDnsFailureStage.DOH_HTTP_STATUS, e, deadline)
            } catch (e: Exception) {
                throw stageFailure(NetworkQualityDnsFailureStage.HTTP_READ, e, deadline)
            } finally { t.read += elapsedMs(readStart); t.record("http_read", readStart, overallStarted) }
            return try { parseWireDnsAnswer(decoded, dnsQuery.id, name) }
            catch (e: Exception) { throw stageFailure(NetworkQualityDnsFailureStage.DNS_RESPONSE_PARSE, e, deadline) }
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
        if (System.nanoTime() >= totalDeadline ||
            (error is SocketTimeoutException && error.message.orEmpty().contains("total preflight deadline", ignoreCase = true))) {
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
        // Preserve the existing 700ms SOCKS greeting budget. The subsequent
        // CONNECT request/write + reply header + address share one 900ms deadline.
        val negotiationStart = System.nanoTime()
        val negotiationDeadline = minOf(totalDeadline,
            negotiationStart + TimeUnit.MILLISECONDS.toNanos(SOCKS_CONNECT_BUDGET_MS.toLong()))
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
        val connectDeadline = minOf(totalDeadline,
            connectStart + TimeUnit.MILLISECONDS.toNanos(TARGET_CONNECT_BUDGET_MS.toLong()))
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
        val initialNow = System.nanoTime()
        if (initialNow >= totalDeadline) throw SocketTimeoutException("total preflight deadline exceeded before $phaseName")
        if (initialNow >= phaseDeadline) throw SocketTimeoutException("$phaseName phase deadline exceeded before worker start")
        val task = FutureTask<Unit> { operation(); Unit }
        val worker = Thread(task, "network-quality-preflight-$phaseName").apply {
            isDaemon = true
            start()
        }

        fun joinWithinTotalDeadline(maxWaitMs: Long): Boolean {
            val remainingNanos = totalDeadline - System.nanoTime()
            if (remainingNanos <= 0L) return !worker.isAlive
            val waitMs = minOf(maxWaitMs, TimeUnit.NANOSECONDS.toMillis(remainingNanos))
            if (waitMs > 0L) worker.join(waitMs)
            return !worker.isAlive
        }

        fun cancelCloseAndJoin(): Boolean {
            runCatching { socket.close() }
            task.cancel(true)
            return joinWithinTotalDeadline(150L)
        }

        try {
            val now = System.nanoTime()
            val totalRemainingNanos = totalDeadline - now
            val cleanupReserveNanos = minOf(TimeUnit.MILLISECONDS.toNanos(150L), totalRemainingNanos.coerceAtLeast(0L) / 4L)
            val operationDeadline = if (phaseDeadline >= totalDeadline) totalDeadline - cleanupReserveNanos else phaseDeadline
            val effectiveDeadline = minOf(operationDeadline, totalDeadline)
            val remainingNanos = effectiveDeadline - now
            if (remainingNanos <= 0L) {
                throw SocketTimeoutException(
                    if (totalDeadline <= now) "total preflight deadline exceeded" else "$phaseName phase deadline exceeded"
                )
            }
            task.get(remainingNanos, TimeUnit.NANOSECONDS)
            if (!joinWithinTotalDeadline(100L)) {
                val exited = cancelCloseAndJoin()
                if (!exited) throw IOException("$phaseName completed but its helper thread did not exit after bounded cleanup")
            }
        } catch (e: TimeoutException) {
            val now = System.nanoTime()
            val totalExpired = now >= totalDeadline || phaseDeadline >= totalDeadline
            val exited = cancelCloseAndJoin()
            val cleanup = if (exited) "helper thread exited within total deadline" else "helper thread cleanup not confirmed within total deadline"
            val deadlineName = if (totalExpired) "total preflight deadline exceeded (cleanup reserve)" else "$phaseName phase deadline exceeded"
            throw SocketTimeoutException("$deadlineName; $cleanup")
        } catch (e: SocketTimeoutException) {
            val exited = cancelCloseAndJoin()
            val cleanup = if (exited) "helper thread exited within total deadline" else "helper thread cleanup not confirmed within total deadline"
            val deadlineName = if (System.nanoTime() >= totalDeadline) "total preflight deadline exceeded" else "$phaseName socket operation timed out"
            throw SocketTimeoutException("$deadlineName: ${e.message}; $cleanup")
        } catch (e: ExecutionException) {
            val cause = e.cause
            if (cause is SocketTimeoutException) {
                val exited = cancelCloseAndJoin()
                val cleanup = if (exited) "helper thread exited" else "helper thread cleanup failed after 150ms"
                throw SocketTimeoutException("$phaseName socket operation timed out: ${cause.message}; $cleanup")
            }
            joinWithinTotalDeadline(100L)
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

    internal fun readHttpResponseBody(socket: Socket, totalDeadline: Long, expectedContentType: String? = null): ByteArray {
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
        if (expectedContentType != null) {
            val actual = headers["content-type"].orEmpty().substringBefore(';').trim()
            if (!actual.equals(expectedContentType, ignoreCase = true)) {
                throw IOException("Unexpected DoH Content-Type: ${if (actual.isEmpty()) "<missing>" else actual}")
            }
        }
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

    private fun stageFailure(stage: NetworkQualityDnsFailureStage, error: Exception, totalDeadline: Long): StageFailure {
        val resolvedStage = if (System.nanoTime() >= totalDeadline ||
            (error is SocketTimeoutException && error.message.orEmpty().contains("total preflight deadline", ignoreCase = true))) {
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
