package com.ccvvv.autosubhubclient.runtime

import com.ccvvv.autosubhubclient.backend.CandidateSubscriptionBundle
import com.ccvvv.autosubhubclient.backend.NodeIdentity
import org.json.JSONArray
import org.json.JSONObject
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/** Downloads and pins a user-supplied Clash/Mihomo subscription as an immutable probe batch. */
class SubscriptionSourceImporter(private val workspace: File) {
    data class Imported(val bundle: CandidateSubscriptionBundle, val sourceHost: String, val skippedDuplicates: Int)

    fun import(urlText: String): Imported {
        val uri = java.net.URI(urlText.trim())
        require(uri.scheme.equals("https", true)) { "订阅源必须使用 HTTPS 地址" }
        require(!uri.host.isNullOrBlank() && uri.userInfo == null) { "订阅链接格式无效；不接受 URL 用户名/密码字段" }
        val raw = download(uri.toURL())
        val parsed = parseClash(raw)
        val sourceProxies = parsed["proxies"] as? List<*> ?: error("订阅内容不是 Clash/Mihomo 格式：缺少 proxies 列表")
        require(sourceProxies.isNotEmpty()) { "订阅源没有节点" }

        val unique = LinkedHashMap<String, MutableMap<String, Any?>>()
        val usedNames = HashSet<String>()
        var duplicates = 0
        sourceProxies.forEachIndexed { index, item ->
            val source = item as? Map<*, *> ?: error("订阅节点第 ${index + 1} 项不是对象")
            val proxy = LinkedHashMap<String, Any?>()
            source.forEach { (key, value) ->
                val name = key as? String ?: error("订阅节点字段名无效")
                proxy[name] = value
            }
            val originalName = proxy["name"]?.toString()?.trim().orEmpty()
            require(originalName.isNotBlank()) { "订阅节点第 ${index + 1} 项缺少名称" }
            proxy["name"] = originalName
            val fingerprint = NodeIdentity.fingerprint(proxy)
            if (unique.containsKey(fingerprint)) {
                duplicates++
                return@forEachIndexed
            }
            var finalName = originalName
            if (!usedNames.add(finalName)) {
                finalName = "$originalName [${fingerprint.take(6)}]"
                require(usedNames.add(finalName)) { "订阅节点名称冲突：$originalName" }
            }
            proxy["name"] = finalName
            unique[fingerprint] = proxy
        }
        require(unique.isNotEmpty()) { "订阅源没有可用的唯一节点" }

        val candidateRoot = linkedMapOf<String, Any>("proxies" to unique.values.toList())
        val yamlBytes = Yaml().dump(candidateRoot).toByteArray(Charsets.UTF_8)
        val sha256 = digest("SHA-256", yamlBytes)
        val candidateCommit = digest("SHA-1", yamlBytes)
        val nodes = JSONArray()
        unique.values.forEach { proxy ->
            val id = NodeIdentity.fingerprint(proxy)
            nodes.put(JSONObject()
                .put("node_id", id)
                .put("fingerprint", id)
                .put("name", proxy["name"].toString()))
        }
        val manifest = JSONObject()
            .put("schema_version", 1)
            .put("generated_at", utcNow())
            .put("candidate_sha256", sha256)
            .put("source_type", "user_subscription")
            .put("nodes", nodes)

        check(workspace.exists() || workspace.mkdirs()) { "无法创建订阅源测速目录" }
        val batchDir = File(workspace, "source-${UUID.randomUUID()}")
        check(batchDir.mkdirs()) { "无法创建订阅源测速批次目录" }
        val candidateFile = File(batchDir, "subscription.yaml")
        val manifestFile = File(batchDir, "manifest.json")
        try {
            candidateFile.writeBytes(yamlBytes)
            manifestFile.writeText(manifest.toString(2) + "\n", Charsets.UTF_8)
            val bundle = CandidateSubscriptionBundle(
                candidateCommit, candidateFile, manifestFile, sha256, yamlBytes.size, unique.size
            )
            return Imported(bundle, uri.host, duplicates)
        } catch (error: Exception) {
            batchDir.deleteRecursively()
            throw error
        }
    }

    private fun download(initialUrl: URL): ByteArray {
        var current = initialUrl
        repeat(MAX_REDIRECTS + 1) { redirectCount ->
            val currentUri = current.toURI()
            require(current.protocol.equals("https", true) &&
                !current.host.isNullOrBlank() && current.userInfo == null) {
                "订阅源重定向地址不安全：只允许 HTTPS"
            }
            val connection = (current.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15_000
                readTimeout = 60_000
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/yaml, text/yaml, text/plain, */*")
                setRequestProperty("User-Agent", "AutoSubHub-Android/0.2")
            }
            try {
                val status = connection.responseCode
                if (status in REDIRECT_CODES) {
                    require(redirectCount < MAX_REDIRECTS) { "订阅源重定向次数过多" }
                    val location = connection.getHeaderField("Location")
                        ?: error("订阅源重定向缺少目标地址")
                    val next = currentUri.resolve(location).toURL()
                    require(next.protocol.equals("https", true) &&
                        !next.host.isNullOrBlank() && next.userInfo == null) {
                        "订阅源重定向目标必须是 HTTPS，且不能包含用户名/密码"
                    }
                    current = next
                    return@repeat
                }
                require(status in 200..299) { "订阅源下载失败：HTTP $status" }
                val length = connection.contentLengthLong
                require(length <= MAX_SOURCE_BYTES) { "订阅文件超过 20 MiB 安全上限" }
                val output = ByteArrayOutputStream()
                connection.inputStream.use { input ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        require(output.size() + count <= MAX_SOURCE_BYTES) { "订阅文件超过 20 MiB 安全上限" }
                        output.write(buffer, 0, count)
                    }
                }
                return output.toByteArray().also { require(it.isNotEmpty()) { "订阅源返回空内容" } }
            } finally {
                connection.disconnect()
            }
        }
        error("订阅源重定向次数过多")
    }

    private fun parseClash(bytes: ByteArray): Map<*, *> {
        val options = LoaderOptions().apply {
            maxAliasesForCollections = 50
            codePointLimit = MAX_SOURCE_BYTES
            setAllowDuplicateKeys(false)
        }
        val yaml = Yaml(SafeConstructor(options))
        val text = String(bytes, Charsets.UTF_8).removePrefix("\uFEFF")
        val direct = runCatching { yaml.load<Any?>(text) as? Map<*, *> }.getOrNull()
        if (direct?.get("proxies") is List<*>) return direct

        val compact = text.trim().replace("\\s".toRegex(), "")
        val decoded = runCatching { Base64.getMimeDecoder().decode(compact) }.getOrNull()
            ?: runCatching { Base64.getUrlDecoder().decode(compact) }.getOrNull()
            ?: error("无法识别订阅内容；目前支持 Clash/Mihomo YAML 或其 Base64 编码")
        val decodedText = String(decoded, Charsets.UTF_8)
        val decodedRoot = runCatching { yaml.load<Any?>(decodedText) as? Map<*, *> }.getOrNull()
        if (decodedRoot?.get("proxies") is List<*>) return decodedRoot
        error("订阅内容不是 Clash/Mihomo YAML；当前版本暂不解析 V2Ray URI 列表")
    }

    private fun digest(algorithm: String, bytes: ByteArray): String =
        MessageDigest.getInstance(algorithm).digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun utcNow(): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date())

    companion object {
        private const val MAX_SOURCE_BYTES = 20 * 1024 * 1024
        private const val MAX_REDIRECTS = 5
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
    }
}
