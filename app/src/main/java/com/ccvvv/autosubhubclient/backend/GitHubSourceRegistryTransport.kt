package com.ccvvv.autosubhubclient.backend

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class SubscriptionSourceSnapshot(
    val registry: SubscriptionSourceRegistry,
    val rawBytes: ByteArray,
    val sha256: String
)

/** Public-read transport for the source registry; never sends credentials to GitHub. */
class GitHubSourceRegistryTransport(
    private val config: BackendConfig,
    private val connectTimeoutMs: Int = 12_000,
    private val readTimeoutMs: Int = 20_000
) {
    init {
        config.validate()
        require(connectTimeoutMs in 1..120_000 && readTimeoutMs in 1..120_000)
    }

    fun read(): SubscriptionSourceSnapshot {
        val (owner, repo) = config.ownerAndRepository
        val url = "https://raw.githubusercontent.com/$owner/$repo/$FIXED_SOURCE_BRANCH/$SOURCE_REGISTRY_PATH"
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = readTimeoutMs
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("User-Agent", "AutoSubHub-Android-SourceManager/1.0")
            val status = connection.responseCode
            require(status in 200..299) {
                "订阅源配置读取失败（HTTP $status）；未修改本地或远端数据"
            }
            val output = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    require(total <= 2 * 1024 * 1024) { "订阅源配置超过 2 MiB 安全上限" }
                    output.write(buffer, 0, count)
                }
            }
            val bytes = output.toByteArray()
            val parsed = SubscriptionSourceRegistryCodec.parse(bytes)
            return SubscriptionSourceSnapshot(parsed, bytes, SubscriptionSourceRegistryCodec.sha256(bytes))
        } finally {
            connection.disconnect()
        }
    }
}
