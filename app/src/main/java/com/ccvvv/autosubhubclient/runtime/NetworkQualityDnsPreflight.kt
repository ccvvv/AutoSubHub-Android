package com.ccvvv.autosubhubclient.runtime

import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import org.json.JSONObject
import java.net.URLEncoder

/** Resolves the Network Quality host through the already-selected sing-box SOCKS outbound. */
internal object NetworkQualityDnsPreflight {
    private const val DOH_IP = "8.8.8.8"
    private const val DOH_HOST = "dns.google"
    private const val MAX_RESPONSE_BYTES = 64 * 1024

    fun resolve(loopbackPort: Int, timeoutMs: Int): List<String> {
        require(loopbackPort in 1024..65535)
        require(timeoutMs in 500..10000)
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        var current = "mensura.cdn-apple.com"
        repeat(8) {
            val remaining = ((deadline - System.nanoTime()) / 1_000_000L).toInt()
            check(remaining > 0) { "DNS 预检超时（${timeoutMs}ms）" }
            val json = query(current, loopbackPort, remaining)
            check(json.optInt("Status", -1) == 0) {
                "DoH 返回 DNS 状态 ${json.optInt("Status", -1)}"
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
            if (ips.isNotEmpty()) return ips.distinct()
            current = cname ?: error("DNS 响应没有 A/AAAA 或 CNAME 记录")
        }
        error("DNS CNAME 链超过 8 层")
    }

    private fun query(name: String, port: Int, deadline: Long): JSONObject {
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress(InetAddress.getByName("::1"), port))
        val raw = Socket(proxy)
        raw.connect(InetSocketAddress(DOH_IP, 443), remainingMs(deadline))
        raw.soTimeout = remainingMs(deadline)
        val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
            .createSocket(raw, DOH_HOST, 443, true) as SSLSocket
        ssl.soTimeout = remainingMs(deadline)
        val parameters = ssl.sslParameters
        parameters.serverNames = listOf(SNIHostName(DOH_HOST))
        parameters.endpointIdentificationAlgorithm = "HTTPS"
        ssl.sslParameters = parameters
        ssl.use { secure ->
            secure.soTimeout = remainingMs(deadline)
            secure.startHandshake()
            secure.soTimeout = remainingMs(deadline)
            val path = "/resolve?name=" + URLEncoder.encode(name, "UTF-8") + "&type=A"
            val request = "GET $path HTTP/1.1\r\nHost: $DOH_HOST\r\nAccept: application/dns-json\r\nConnection: close\r\n\r\n"
            secure.outputStream.write(request.toByteArray(Charsets.US_ASCII))
            secure.outputStream.flush()
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            while (true) {
                secure.soTimeout = remainingMs(deadline)
                val count = secure.inputStream.read(buffer)
                if (count < 0) break
                output.write(buffer, 0, count)
                check(output.size() <= MAX_RESPONSE_BYTES) { "DoH 响应超过大小限制" }
            }
            val response = output.toByteArray()
            val headerEnd = indexOf(response, byteArrayOf(13, 10, 13, 10))
            check(headerEnd >= 0) { "DoH HTTP 响应头不完整" }
            val headers = response.copyOfRange(0, headerEnd).toString(Charsets.US_ASCII)
            check(headers.lineSequence().firstOrNull()?.contains(" 200 ") == true) {
                "DoH HTTP 请求失败：${headers.lineSequence().firstOrNull().orEmpty()}"
            }
            val body = response.copyOfRange(headerEnd + 4, response.size)
            val decoded = if (headers.contains("transfer-encoding: chunked", true)) decodeChunked(body) else body
            return JSONObject(decoded.toString(Charsets.UTF_8))
        }
    }

    private fun remainingMs(deadline: Long): Int {
        val remaining = ((deadline - System.nanoTime()) / 1_000_000L).toInt()
        check(remaining > 0) { "DNS 预检超时" }
        return remaining.coerceAtLeast(1)
    }

    private fun indexOf(bytes: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty()) return 0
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
            if (end + 1 >= bytes.size) break
            val length = bytes.copyOfRange(offset, end).toString(Charsets.US_ASCII).substringBefore(';').trim().toInt(16)
            if (length == 0) break
            val start = end + 2
            check(start + length <= bytes.size) { "DoH chunk 数据不完整" }
            output.write(bytes, start, length)
            offset = start + length + 2
        }
        return output.toByteArray()
    }
}
