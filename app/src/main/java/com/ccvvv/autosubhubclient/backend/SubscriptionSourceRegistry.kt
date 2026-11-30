package com.ccvvv.autosubhubclient.backend

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.security.MessageDigest

const val FIXED_SOURCE_BRANCH = "subscription-sources"
const val SOURCE_REGISTRY_PATH = "sources.json"

data class SubscriptionSource(
    val id: String,
    val name: String,
    val url: String,
    val enabled: Boolean = true
)

data class SubscriptionSourceRegistry(
    val sources: List<SubscriptionSource>,
    val updatedAt: String? = null,
    val nextId: Int = 1
)

object SubscriptionSourceRegistryCodec {
    fun parse(bytes: ByteArray): SubscriptionSourceRegistry {
        require(bytes.isNotEmpty() && bytes.size <= 2 * 1024 * 1024) {
            "订阅源配置为空或超过 2 MiB 安全上限"
        }
        val root = JSONObject(String(bytes, Charsets.UTF_8))
        require(root.optInt("schema_version") == 1) { "不支持的订阅源配置版本" }
        val array = root.optJSONArray("sources") ?: error("订阅源配置缺少 sources")
        val sources = (0 until array.length()).map { index ->
            val item = array.getJSONObject(index)
            SubscriptionSource(
                id = item.getString("id"),
                name = item.getString("name"),
                url = item.getString("url"),
                enabled = item.optBoolean("enabled", true)
            ).also { validateSource(it) }
        }
        require(sources.map { it.id }.toSet().size == sources.size) { "订阅源 ID 重复" }
        require(sources.map { it.url }.toSet().size == sources.size) { "订阅地址重复" }
        val maxId = sources.mapNotNull { it.id.removePrefix("source-").toIntOrNull() }.maxOrNull() ?: 0
        val nextId = maxOf(root.optInt("next_id", maxId + 1), maxId + 1)
        require(nextId > 0) { "订阅源 next_id 无效" }
        return SubscriptionSourceRegistry(
            sources,
            root.optString("updated_at").takeIf { it.isNotBlank() && it != "null" },
            nextId
        )
    }

    fun serialize(registry: SubscriptionSourceRegistry): ByteArray {
        require(registry.sources.map { it.id }.toSet().size == registry.sources.size) { "订阅源 ID 重复" }
        require(registry.sources.map { it.url }.toSet().size == registry.sources.size) { "订阅地址重复" }
        val array = JSONArray()
        registry.sources.forEach { source ->
            validateSource(source)
            array.put(JSONObject()
                .put("id", source.id)
                .put("name", source.name)
                .put("url", source.url)
                .put("enabled", source.enabled))
        }
        return JSONObject()
            .put("schema_version", 1)
            .put("updated_at", registry.updatedAt)
            .put("next_id", maxOf(registry.nextId, (registry.sources.mapNotNull { it.id.removePrefix("source-").toIntOrNull() }.maxOrNull() ?: 0) + 1))
            .put("sources", array)
            .toString(2)
            .plus("\n")
            .toByteArray(Charsets.UTF_8)
    }

    fun validateSource(source: SubscriptionSource) {
        require(source.id.matches(Regex("^source-[0-9]{3,}$"))) { "订阅源 ID 格式无效" }
        require(source.name.isNotBlank() && source.name.length <= 80) { "名称不能为空且不能超过 80 个字符" }
        require(source.url.length <= 4096) { "订阅地址过长" }
        val originalUrl = source.url.trim()
        val validationUrl = originalUrl
            .replace("{Ymd}", "20000101")
            .replace("{Y}", "2000")
            .replace("{mm}", "01")
        require(!validationUrl.contains("{") && !validationUrl.contains("}")) {
            "订阅地址包含不支持的占位符"
        }
        val uri = URI(validationUrl)
        require(uri.scheme.equals("https", true) && !uri.host.isNullOrBlank()) {
            "目前只允许 HTTPS 订阅地址"
        }
        require(uri.userInfo == null && uri.fragment == null) {
            "不能添加包含用户名、密码或片段的 URL"
        }
        val sensitiveQueryKeys = Regex("(?i)(^|[&;])(token|access_token|api[_-]?key|key|secret|password|passwd|auth|authorization|signature|sig)=?")
        require(uri.rawQuery.isNullOrBlank() || !sensitiveQueryKeys.containsMatchIn(uri.rawQuery)) {
            "URL 查询参数疑似包含访问凭据。为避免公开泄露，不能保存到公开订阅源仓库"
        }
        require(uri.host.lowercase() !in setOf("localhost", "127.0.0.1")) { "不允许本机地址" }
    }

    fun nextId(sources: List<SubscriptionSource>, nextIdFloor: Int = 1): String {
        val max = sources.mapNotNull { it.id.removePrefix("source-").toIntOrNull() }.maxOrNull() ?: 0
        return "source-" + maxOf(max + 1, nextIdFloor).toString().padStart(3, '0')
    }

    fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }
}
