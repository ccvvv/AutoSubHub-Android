package com.ccvvv.autosubhubclient.runtime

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
        assertEquals(4, built.config!!.getJSONArray("outbounds").length())
        assertEquals(2, built.config.getJSONArray("inbounds").length())
        assertEquals(2, built.config!!.getJSONObject("route").getJSONArray("rules").length())
        val firstSelector = built.config.getJSONArray("outbounds").getJSONObject(2)
        assertEquals("selector", firstSelector.getString("type"))
        assertEquals(2, firstSelector.getJSONArray("outbounds").length())
        assertEquals("api-secret", built.config.getJSONObject("experimental")
            .getJSONObject("clash_api").getString("secret"))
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

    @Test fun rejectsMissingDialerProxyTarget() {
        val node = node("chained", 443).toMutableMap()
        node["dialer-proxy"] = "missing"
        val built = SingBoxBatchConfigBuilder.build(listOf(node), 1, 19090, 20000, "secret")
        assertTrue(built.config == null)
        assertTrue(built.unsupported["chained"].orEmpty().contains("dialer-proxy"))
    }
}
