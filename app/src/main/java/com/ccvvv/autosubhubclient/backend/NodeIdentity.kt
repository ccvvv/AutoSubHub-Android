package com.ccvvv.autosubhubclient.backend

import org.json.JSONObject
import java.math.BigDecimal
import java.math.BigInteger
import java.security.MessageDigest

/**
 * Android port of scripts/node_identity.py.
 *
 * Identity is the complete proxy object except the mutable display name,
 * serialized like Python json.dumps(ensure_ascii=false, sort_keys=true,
 * separators=(",", ":")) before SHA-256.
 */
object NodeIdentity {
    private val fullId = Regex("^[a-f0-9]{64}$")

    fun fingerprint(proxy: Map<*, *>): String {
        val identity = LinkedHashMap<String, Any?>()
        proxy.forEach { (key, value) ->
            require(key is String) { "节点配置包含非字符串字段名" }
            if (key != "name") identity[key] = value
        }
        val canonical = canonicalJson(identity)
        return MessageDigest.getInstance("SHA-256")
            .digest(canonical.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    private fun canonicalJson(value: Any?): String = when (value) {
        null -> "null"
        is String -> JSONObject.quote(value)
        is Boolean -> if (value) "true" else "false"
        is Byte, is Short, is Int, is Long, is BigInteger -> value.toString()
        is Float -> pythonFloat(value.toString().toDouble())
        is Double -> pythonFloat(value)
        is BigDecimal -> error("节点配置包含非 JSON 数字类型")
        is Number -> error("节点配置包含不支持的数字类型：${value.javaClass.simpleName}")
        is Map<*, *> -> {
            val entries = value.entries.map { entry ->
                val key = entry.key as? String ?: error("节点配置包含非字符串字段名")
                key to entry.value
            }.sortedWith { left, right -> compareCodePoints(left.first, right.first) }
            entries.joinToString(",", "{", "}") { (key, item) ->
                JSONObject.quote(key) + ":" + canonicalJson(item)
            }
        }
        is Iterable<*> -> value.joinToString(",", "[", "]") { canonicalJson(it) }
        is Array<*> -> value.joinToString(",", "[", "]") { canonicalJson(it) }
        else -> error("节点配置包含不支持的 JSON 类型：${value.javaClass.simpleName}")
    }

    /** Match Python's float repr thresholds and exponent spelling. */
    private fun pythonFloat(value: Double): String {
        require(value.isFinite()) { "节点配置包含非有限数字" }
        if (value == 0.0) return if (java.lang.Double.doubleToRawLongBits(value) < 0) "-0.0" else "0.0"
        val absolute = kotlin.math.abs(value)
        val decimal = BigDecimal(value.toString()).stripTrailingZeros()
        if (absolute >= 1e-4 && absolute < 1e16) {
            val plain = decimal.toPlainString()
            return if (plain.contains('.')) plain else "$plain.0"
        }
        val scientific = decimal.toString()
        val marker = scientific.indexOf('E')
        if (marker < 0) {
            // Defensive fallback; values outside Python's fixed-notation range
            // should normally have an exponent in BigDecimal.toString().
            return scientific
        }
        val mantissa = scientific.substring(0, marker)
        val exponent = scientific.substring(marker + 1).toInt()
        val sign = if (exponent >= 0) "+" else "-"
        val digits = kotlin.math.abs(exponent).toString().padStart(2, '0')
        return "${mantissa}e${sign}${digits}"
    }

    /** Python sorts Unicode strings by code point; UTF-16 String order differs for supplementary characters. */
    private fun compareCodePoints(left: String, right: String): Int {
        var li = 0
        var ri = 0
        while (li < left.length && ri < right.length) {
            val lc = left.codePointAt(li)
            val rc = right.codePointAt(ri)
            if (lc != rc) return lc.compareTo(rc)
            li += Character.charCount(lc)
            ri += Character.charCount(rc)
        }
        return when {
            li == left.length && ri == right.length -> 0
            li == left.length -> -1
            ri == right.length -> 1
            else -> 0
        }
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
