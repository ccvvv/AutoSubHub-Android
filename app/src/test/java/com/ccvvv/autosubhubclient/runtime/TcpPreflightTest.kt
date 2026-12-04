package com.ccvvv.autosubhubclient.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TcpPreflightTest {
    @Test fun parsesTcpAndUdpProxyEndpoints() {
        val yaml = """
            proxies:
              - name: "tcp-node"
                type: vmess
                server: 192.0.2.10
                port: 443
              - name: "udp-node"
                type: hysteria2
                server: 192.0.2.20
                port: 443
        """.trimIndent()
        val endpoints = TcpPreflight.endpoints(yaml)
        assertEquals("192.0.2.10", endpoints.getValue("tcp-node").host)
        assertEquals(443, endpoints.getValue("tcp-node").port)
        assertTrue(endpoints.getValue("tcp-node").applicable)
        assertFalse(endpoints.getValue("udp-node").applicable)
    }

    @Test fun marksQuicAndChainedProxyAsNotApplicable() {
        val yaml = """
            proxies:
              - name: "quic-node"
                type: vless
                server: example.com
                port: 443
                network: quic
              - name: "relay-node"
                type: trojan
                server: example.org
                port: 443
                dialer-proxy: upstream
        """.trimIndent()
        val endpoints = TcpPreflight.endpoints(yaml)
        assertFalse(endpoints.getValue("quic-node").applicable)
        assertFalse(endpoints.getValue("relay-node").applicable)
    }
}
