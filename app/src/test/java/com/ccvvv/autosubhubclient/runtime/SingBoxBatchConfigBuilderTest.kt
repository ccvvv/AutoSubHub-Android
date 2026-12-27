package com.ccvvv.autosubhubclient.runtime

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SingBoxBatchConfigBuilderTest {
    private fun node(name: String, port: Int) = mapOf(
        "name" to name, "type" to "ss", "server" to "example.com",
        "port" to port, "cipher" to "aes-128-gcm", "password" to "secret"
    )

    @Test fun buildsOneInboundAndSelectorPerWorker() {
        val built = SingBoxBatchConfigBuilder.build(
            listOf(node("one", 443), node("two", 8443)), 2, 19090, 20000, "api-secret"
        )
        assertEquals(2, built.inboundPorts.size)
        assertEquals(2, built.selectorTags.size)
        val config = built.config!!
        assertEquals(4, config.getJSONArray("outbounds").length())
        assertEquals(2, config.getJSONArray("inbounds").length())
        for (i in 0 until config.getJSONArray("inbounds").length()) {
            assertEquals("::1", config.getJSONArray("inbounds").getJSONObject(i).getString("listen"))
        }
        assertEquals("[::1]:19090", config.getJSONObject("experimental")
            .getJSONObject("clash_api").getString("external_controller"))
        assertEquals(2, config.getJSONObject("route").getJSONArray("rules").length())
        val firstSelector = config.getJSONArray("outbounds").getJSONObject(2)
        assertEquals("selector", firstSelector.getString("type"))
        assertEquals(2, firstSelector.getJSONArray("outbounds").length())
        assertEquals("api-secret", config.getJSONObject("experimental")
            .getJSONObject("clash_api").getString("secret"))
        val smokeNodes = listOf(
            node("smoke-ss", 443),
            mapOf(
                "name" to "smoke-v2ray-plugin", "type" to "ss", "server" to "example.com",
                "port" to 443, "cipher" to "aes-128-gcm", "password" to "secret",
                "plugin" to "v2ray-plugin",
                "plugin-opts" to mapOf("mode" to "websocket", "host" to "cdn.example.com", "path" to "/ws")
            ),
            mapOf(
                "name" to "smoke-obfs-local", "type" to "ss", "server" to "example.com",
                "port" to 443, "cipher" to "aes-128-gcm", "password" to "secret",
                "plugin" to "obfs-local",
                "plugin-opts" to mapOf("mode" to "http", "host" to "cdn.example.com")
            ),
            mapOf("name" to "smoke-socks5", "type" to "socks5", "server" to "example.com", "port" to 1080),
            mapOf("name" to "smoke-http", "type" to "http", "server" to "example.com", "port" to 8080)
        )
        val smokeConfig = SingBoxBatchConfigBuilder.build(
            smokeNodes, 2, 19090, 20000, "smoke-secret"
        ).config!!
        val output = File("build/singbox-batch-smoke.json")
        check(output.parentFile?.let { it.mkdirs() || it.isDirectory } == true)
        output.writeText(smokeConfig.toString(2))
    }

    @Test fun supportsFortyParallelSelectorsWithoutChangingNodeOutboundCount() {
        val built = SingBoxBatchConfigBuilder.build(
            listOf(node("one", 443), node("two", 8443)),
            PhoneProbeStagePolicy.LIGHTWEIGHT_STAGE_WORKERS, 19090, 21000, "api-secret"
        )
        assertEquals(40, built.selectorTags.size)
        assertEquals(40, built.inboundPorts.size)
        val config = built.config!!
        assertEquals(40, config.getJSONArray("inbounds").length())
        assertEquals(42, config.getJSONArray("outbounds").length())
        assertEquals(40, config.getJSONObject("route").getJSONArray("rules").length())
    }

    @Test fun unsupportedNodeIsReportedWithoutDiscardingSupportedNodes() {
        val bad = node("bad", 443).toMutableMap()
        bad["type"] = "snell"
        val built = SingBoxBatchConfigBuilder.build(
            listOf(node("good", 8443), bad), 1, 19090, 20000, "secret"
        )
        assertEquals(1, built.nodeTagsByName.size)
        assertTrue(built.unsupported.containsKey("bad"))
        assertEquals("good", built.nodeTagsByName.keys.first())
    }

    @Test fun unsupportedVlessFlowIsExcludedWithoutBlockingOtherNodes() {
        val unsupportedFlow = mapOf(
            "name" to "bad-flow", "type" to "vless", "server" to "example.com",
            "port" to 443, "uuid" to "00000000-0000-0000-0000-000000000001",
            "flow" to "xtls-rprx-vision-udp443"
        )
        val built = SingBoxBatchConfigBuilder.build(
            listOf(node("good", 8443), unsupportedFlow), 1, 19090, 20000, "secret"
        )
        assertEquals(listOf("good"), built.nodeTagsByName.keys.toList())
        assertTrue(built.unsupported["bad-flow"].orEmpty().contains("xtls-rprx-vision-udp443"))
        assertEquals(2, built.config!!.getJSONArray("outbounds").length())
    }

    @Test fun rejectsMissingDialerProxyTarget() {
        val node = node("chained", 443).toMutableMap()
        node["dialer-proxy"] = "missing"
        val built = SingBoxBatchConfigBuilder.build(listOf(node), 1, 19090, 20000, "secret")
        assertTrue(built.config == null)
        assertTrue(built.unsupported["chained"].orEmpty().contains("dialer-proxy"))
    }

    @Test fun malformedWebSocketPathIsIsolatedFromSupportedBatchNodes() {
        val bad = mapOf(
            "name" to "bad-ws", "type" to "vless", "server" to "example.com",
            "port" to 443, "uuid" to "00000000-0000-0000-0000-000000000001",
            "network" to "ws", "ws-opts" to mapOf("path" to "/edge%--")
        )
        val built = SingBoxBatchConfigBuilder.build(
            listOf(node("good", 8443), bad), 1, 19090, 20000, "secret"
        )
        assertEquals(listOf("good"), built.nodeTagsByName.keys.toList())
        assertTrue(built.unsupported["bad-ws"].orEmpty().contains("非法百分号转义"))
        assertEquals(2, built.config!!.getJSONArray("outbounds").length())
    }

}
