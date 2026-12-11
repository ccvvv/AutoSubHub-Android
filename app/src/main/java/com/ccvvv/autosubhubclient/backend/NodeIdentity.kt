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

    /** Canonical display-name key shared by manifest and parsed YAML proxy entries. */
    fun canonicalName(value: String): String = value.trim()

    fun validateManifest(manifest: JSONObject): Map<String, String> {
        val nodes = manifest.optJSONArray("nodes")
            ?: error("manifest 缺少 nodes 列表")
        val idsByName = LinkedHashMap<String, String>()
        val usedIds = HashSet<String>()

        for (index in 0 until nodes.length()) {
            val node = nodes.getJSONObject(index)
            val rawName = node.optString("name", "")
            val name = canonicalName(rawName)
            val declared = node.optString("node_id", "").trim()
            require(name.isNotEmpty()) { "manifest 节点名称为空" }
            require(fullId.matches(declared)) {
                "manifest 节点身份必须是完整 64 位 SHA-256：$name"
            }
            require(!idsByName.containsKey(name)) { "manifest 节点名称规范化后重复：$name" }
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
