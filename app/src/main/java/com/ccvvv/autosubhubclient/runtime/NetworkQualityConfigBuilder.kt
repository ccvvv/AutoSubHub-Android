package com.ccvvv.autosubhubclient.runtime

import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque

/**
 * Builds a minimal no-inbound sing-box config for one Network Quality outbound.
 * Only the selected outbound and its dialer-proxy dependency chain are retained.
 */
internal object NetworkQualityConfigBuilder {
    fun forOutbound(configJson: String, outboundTag: String): JSONObject {
        require(outboundTag.isNotBlank()) { "Network Quality outboundTag 不能为空" }
        val config = JSONObject(configJson)
        val source = config.optJSONArray("outbounds") ?: error("Network Quality 配置缺少 outbounds")
        val byTag = LinkedHashMap<String, JSONObject>()
        for (index in 0 until source.length()) {
            val outbound = source.optJSONObject(index) ?: error("Network Quality outbound 格式无效")
            val tag = outbound.optString("tag").trim()
            require(tag.isNotEmpty() && byTag.put(tag, outbound) == null) {
                "Network Quality outbound tag 为空或重复：$tag"
            }
        }
        require(outboundTag in byTag) { "Network Quality 找不到指定 outbound：$outboundTag" }

        val requiredTags = LinkedHashSet<String>()
        val pending = ArrayDeque<String>()
        pending.addLast(outboundTag)
        while (pending.isNotEmpty()) {
            val tag = pending.removeFirst()
            if (!requiredTags.add(tag)) continue
            val outbound = byTag[tag] ?: error("Network Quality outbound 依赖缺失：$tag")
            val detour = outbound.optString("detour").trim()
            if (detour.isNotEmpty()) pending.addLast(detour)
        }

        val filtered = JSONArray()
        for (index in 0 until source.length()) {
            val outbound = source.getJSONObject(index)
            if (outbound.optString("tag") in requiredTags) filtered.put(outbound)
        }
        config.put("outbounds", filtered)
        config.remove("inbounds")
        config.optJSONObject("experimental")?.let { experimental ->
            experimental.remove("clash_api")
            if (experimental.length() == 0) config.remove("experimental")
        }
        val route = config.optJSONObject("route") ?: JSONObject()
        route.remove("rules")
        route.put("final", outboundTag)
        config.put("route", route)
        return config
    }
}
