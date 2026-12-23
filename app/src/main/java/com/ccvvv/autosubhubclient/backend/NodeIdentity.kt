package com.ccvvv.autosubhubclient.backend

import org.json.JSONObject

/**
 * Validates the manifest-side node identities without parsing candidate YAML.
 *
 * The candidate bytes are pinned by candidate_sha256. Mihomo is the sole YAML
 * parser for the actual proxy configuration. The backend-generated manifest
 * supplies the canonical full SHA-256 identity for each node.
 */
object NodeIdentity {
    private val fullId = Regex("^[a-f0-9]{64}$")

    /** Matches scripts/node_identity.py: sorted compact UTF-8 JSON, excluding display name. */
    fun fingerprint(proxy: Map<*, *>): String {
        val identity = proxy.entries
            .filter { it.key?.toString() != "name" }
            .associate { (key, value) ->
                require(key is String) { "节点配置包含非字符串字段名" }
                key to value
            }
        val canonical = canonicalJson(identity)
        return java.security.MessageDigest.getInstance("SHA-256")
            .digest(canonical.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    private fun canonicalJson(value: Any?): String = when (value) {
        null -> "null"
        is String -> JSONObject.quote(value)
        is Boolean -> if (value) "true" else "false"
        is Byte, is Short, is Int, is Long -> value.toString()
        is Float -> {
            require(value.isFinite()) { "节点配置包含非有限数字" }
            value.toString()
        }
        is Double -> {
            require(value.isFinite()) { "节点配置包含非有限数字" }
            value.toString()
        }
        is Number -> value.toString()
        is Map<*, *> -> value.entries
            .sortedBy { it.key?.toString().orEmpty() }
            .joinToString(",", "{", "}") { entry ->
                val key = entry.key as? String ?: error("节点配置包含非字符串字段名")
                JSONObject.quote(key) + ":" + canonicalJson(entry.value)
            }
        is Iterable<*> -> value.joinToString(",", "[", "]") { canonicalJson(it) }
        is Array<*> -> value.joinToString(",", "[", "]") { canonicalJson(it) }
        else -> error("节点配置包含不支持的 JSON 类型：${value.javaClass.simpleName}")
    }

    fun validateManifest(manifest: JSONObject): Map<String, String> {
        val nodes = manifest.optJSONArray("nodes")
            ?: error("manifest 缺少 nodes 列表")
        val idsByName = LinkedHashMap<String, String>()
        val usedIds = HashSet<String>()

        for (index in 0 until nodes.length()) {
            val node = nodes.getJSONObject(index)
            val name = node.optString("name", "")
            val declared = node.optString("node_id", "").trim()
            require(name.isNotBlank() && name.trim().isNotEmpty()) { "manifest 节点名称为空" }
            require(fullId.matches(declared)) {
                "manifest 节点身份必须是完整 64 位 SHA-256：$name"
            }
            require(!idsByName.containsKey(name)) { "manifest 节点名称重复：$name" }
            require(usedIds.add(declared)) { "manifest 包含重复 SHA-256 指纹：$name" }
            if (node.has("fingerprint")) {
                require(node.optString("fingerprint", "") == declared) {
                    "manifest fingerprint 与 node_id 不一致：$name"
                }
            }
            idsByName[name] = declared
        }
        return idsByName
    }
}
