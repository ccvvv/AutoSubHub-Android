package com.ccvvv.autosubhubclient.runtime

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkQualityConfigBuilderTest {
    @Test fun retainsOnlyExactOutboundAndItsDetourChainWithoutInboundListeners() {
        val config = JSONObject()
            .put("inbounds", JSONArray().put(JSONObject().put("type", "mixed").put("listen_port", 12345)))
            .put("outbounds", JSONArray()
                .put(JSONObject().put("type", "trojan").put("tag", "node-target").put("detour", "node-relay"))
                .put(JSONObject().put("type", "shadowsocks").put("tag", "node-relay").put("detour", "direct"))
                .put(JSONObject().put("type", "vmess").put("tag", "node-unused"))
                .put(JSONObject().put("type", "selector").put("tag", "probe-selector-00"))
                .put(JSONObject().put("type", "direct").put("tag", "direct").put("domain_resolver", "system")))
            .put("route", JSONObject()
                .put("rules", JSONArray().put(JSONObject().put("inbound", "probe-in-00")))
                .put("final", "probe-selector-00"))
            .put("experimental", JSONObject().put("clash_api", JSONObject().put("external_controller", "[::1]:19090")))

        val result = NetworkQualityConfigBuilder.forOutbound(config.toString(), "node-target")
        assertNull(result.optJSONArray("inbounds"))
        assertNull(result.optJSONObject("experimental"))
        assertEquals("node-target", result.getJSONObject("route").getString("final"))
        assertEquals("network-quality-direct-doh", result.getJSONObject("route").getString("default_domain_resolver"))
        assertNull(result.getJSONObject("route").optJSONArray("rules"))
        val dns = result.getJSONObject("dns")
        assertEquals("network-quality-direct-doh", dns.getString("final"))
        val dnsServers = dns.getJSONArray("servers")
        assertEquals("node-target", dnsServers.getJSONObject(0).getString("detour"))
        assertEquals("https", dnsServers.getJSONObject(0).getString("type"))
        assertEquals("8.8.8.8", dnsServers.getJSONObject(0).getString("server"))
        assertFalse(dnsServers.getJSONObject(1).has("detour"))
        assertEquals("223.5.5.5", dnsServers.getJSONObject(1).getString("server"))
        assertEquals("dns.alidns.com", dnsServers.getJSONObject(1).getJSONObject("tls").getString("server_name"))
        assertEquals("/dns-query", dnsServers.getJSONObject(1).getString("path"))
        assertFalse((0 until dnsServers.length()).any { dnsServers.getJSONObject(it).optString("server") == "8.8.4.4" })
        assertEquals("network-quality-direct-doh", dnsServers.getJSONObject(1).getString("tag"))

        val dnsRules = dns.getJSONArray("rules")
        assertEquals(2, dnsRules.length())
        assertEquals("mensura.cdn-apple.com", dnsRules.getJSONObject(0)
            .getJSONArray("domain").getString(0))
        assertEquals("network-quality-proxy-doh", dnsRules.getJSONObject(0).getString("server"))
        assertEquals("aaplimg.com", dnsRules.getJSONObject(1)
            .getJSONArray("domain_suffix").getString(0))
        assertEquals("cdn-apple.com", dnsRules.getJSONObject(1)
            .getJSONArray("domain_suffix").getString(1))
        assertEquals("route", dnsRules.getJSONObject(1).getString("action"))
        assertEquals("network-quality-direct-doh", dnsRules.getJSONObject(1).getString("server"))

        val outbounds = result.getJSONArray("outbounds")
        assertEquals("network-quality-direct-doh", outbounds.getJSONObject(2).getString("domain_resolver"))
        assertEquals(3, outbounds.length())
        assertEquals("node-target", outbounds.getJSONObject(0).getString("tag"))
        assertEquals("node-relay", outbounds.getJSONObject(1).getString("tag"))
        assertEquals("direct", outbounds.getJSONObject(2).getString("tag"))
        assertFalse((0 until outbounds.length()).any {
            outbounds.getJSONObject(it).optString("tag") == "node-unused"
        })
    }

    @Test fun dnsPathDiagnosticsExposeConfigIntentWithoutClaimingRuntimeBinding() {
        val diagnostics = NetworkQualityConfigBuilder.dnsPathDiagnostics("node-target")
        assertEquals("mensura.cdn-apple.com", diagnostics.getString("native_dns_target_domain"))
        assertEquals("8.8.8.8:443", diagnostics.getString("native_dns_proxy_server"))
        assertEquals("HTTPS_RFC8484", diagnostics.getString("native_dns_proxy_protocol"))
        assertEquals("node-target", diagnostics.getString("native_dns_proxy_detour_configured"))
        assertEquals("223.5.5.5:443", diagnostics.getString("native_dns_direct_server"))
        assertEquals("network-quality-direct-doh", diagnostics.getString("native_dns_final"))
        assertEquals("node-target", diagnostics.getString("native_route_final_outbound"))
        assertEquals("aaplimg.com", diagnostics.getJSONArray("native_dns_cname_direct_suffixes").getString(0))
        assertTrue(diagnostics.getString("diagnostic_scope").contains("runtime outbound binding not proven"))
    }

    @Test fun addsDirectOutboundWithExplicitDirectDohResolverWhenDetourChainDoesNotContainIt() {
        val config = JSONObject().put("outbounds", JSONArray().put(
            JSONObject().put("type", "trojan").put("tag", "node-target")))

        val result = NetworkQualityConfigBuilder.forOutbound(config.toString(), "node-target")
        val outbounds = result.getJSONArray("outbounds")
        val direct = outbounds.getJSONObject(outbounds.length() - 1)
        assertEquals("direct", direct.getString("tag"))
        assertEquals("network-quality-direct-doh", direct.getString("domain_resolver"))
    }

    @Test fun rejectsUnknownOutboundAndMissingDetourDependencies() {
        val noTarget = JSONObject().put("outbounds", JSONArray().put(
            JSONObject().put("type", "trojan").put("tag", "one")))
        assertFalse(runCatching {
            NetworkQualityConfigBuilder.forOutbound(noTarget.toString(), "missing")
        }.isSuccess)

        val missingDetour = JSONObject().put("outbounds", JSONArray().put(
            JSONObject().put("type", "trojan").put("tag", "one").put("detour", "missing")))
        assertFalse(runCatching {
            NetworkQualityConfigBuilder.forOutbound(missingDetour.toString(), "one")
        }.isSuccess)
    }
}
