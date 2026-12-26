package com.ccvvv.autosubhubclient.runtime

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
        assertEquals("1.1.1.1", dnsServers.getJSONObject(1).getString("server"))
        assertEquals("network-quality-direct-doh", dnsServers.getJSONObject(1).getString("tag"))
        assertEquals(2, dns.getJSONArray("rules").length())
        val outbounds = result.getJSONArray("outbounds")
        assertFalse(outbounds.getJSONObject(2).has("domain_resolver"))
        assertEquals(3, outbounds.length())
        assertEquals("node-target", outbounds.getJSONObject(0).getString("tag"))
        assertEquals("node-relay", outbounds.getJSONObject(1).getString("tag"))
        assertEquals("direct", outbounds.getJSONObject(2).getString("tag"))
        assertFalse((0 until outbounds.length()).any {
            outbounds.getJSONObject(it).optString("tag") == "node-unused"
        })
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
