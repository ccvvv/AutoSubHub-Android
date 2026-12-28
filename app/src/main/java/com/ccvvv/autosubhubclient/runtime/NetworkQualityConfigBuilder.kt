package com.ccvvv.autosubhubclient.runtime

import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque

/**
 * Builds an isolated Network Quality config. Target CDN DNS queries use the
 * currently tested outbound; unrelated lookups have a TCP/443 DoH fallback.
 */
internal object NetworkQualityConfigBuilder {
    private const val PROXY_DNS_TAG = "network-quality-proxy-doh"
    private const val DIRECT_DNS_TAG = "network-quality-direct-doh"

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
            if (outbound.optString("tag") in requiredTags) {
                val retained = JSONObject(outbound.toString())
                if (retained.optString("tag") == "direct") {
                    // Force CDN edge-domain resolution through the isolated direct DoH server.
                    retained.put("domain_resolver", DIRECT_DNS_TAG)
                }
                filtered.put(retained)
            }
        }
        // DNS fallback only. route.final remains the tested node outbound.
        if (!requiredTags.contains("direct")) {
            filtered.put(
                JSONObject().put("type", "direct").put("tag", "direct")
                    .put("domain_resolver", DIRECT_DNS_TAG)
            )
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
        // Bootstrap node/outbound domain names through direct DoH. Using the
        // proxied DoH here would require the tested outbound before resolving it.
        route.put("default_domain_resolver", DIRECT_DNS_TAG)
        config.put("route", route)
        config.put("dns", dnsConfig(outboundTag))
        return config
    }

    internal fun dnsPathDiagnostics(outboundTag: String): JSONObject = JSONObject()
        .put("native_dns_target_domain", "mensura.cdn-apple.com")
        .put("native_dns_proxy_server", "8.8.8.8:443")
        .put("native_dns_proxy_protocol", "HTTPS_RFC8484")
        .put("native_dns_proxy_path", "/dns-query")
        .put("native_dns_proxy_tls_server_name", "dns.google")
        .put("native_dns_proxy_detour_configured", outboundTag)
        .put("native_dns_cname_direct_suffixes", JSONArray().put("aaplimg.com").put("cdn-apple.com"))
        .put("native_dns_direct_server", "223.5.5.5:443")
        .put("native_dns_direct_protocol", "HTTPS_RFC8484")
        .put("native_dns_direct_path", "/dns-query")
        .put("native_dns_direct_tls_server_name", "dns.alidns.com")
        .put("native_dns_final", DIRECT_DNS_TAG)
        .put("native_route_default_domain_resolver", DIRECT_DNS_TAG)
        .put("native_route_final_outbound", outboundTag)
        .put("diagnostic_scope", "serialized_config_intent; runtime outbound binding not proven")

    private fun dnsConfig(outboundTag: String): JSONObject {
        val proxyDoh = JSONObject()
            .put("type", "https").put("tag", PROXY_DNS_TAG)
            .put("server", "8.8.8.8").put("server_port", 443).put("path", "/dns-query")
            .put("tls", JSONObject().put("enabled", true).put("server_name", "dns.google"))
            .put("detour", outboundTag)
        val directDoh = JSONObject()
            .put("type", "https").put("tag", DIRECT_DNS_TAG)
            .put("server", "223.5.5.5").put("server_port", 443).put("path", "/dns-query")
            .put("tls", JSONObject().put("enabled", true).put("server_name", "dns.alidns.com"))
        val rules = JSONArray()
            .put(JSONObject().put("domain", JSONArray().put("mensura.cdn-apple.com"))
                .put("action", "route").put("server", PROXY_DNS_TAG))
            // CDN CNAME edge hosts must use direct DoH as well; routing this in
            // dns.rules is required (route.rules has no DNS server selector).
            .put(JSONObject().put("domain_suffix", JSONArray().put("aaplimg.com").put("cdn-apple.com"))
                .put("action", "route").put("server", DIRECT_DNS_TAG))
        return JSONObject().put("servers", JSONArray().put(proxyDoh).put(directDoh))
            .put("rules", rules).put("final", DIRECT_DNS_TAG).put("timeout", "3s")
    }
}
