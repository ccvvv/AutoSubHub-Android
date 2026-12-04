package com.ccvvv.autosubhubclient.runtime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
class TcpPreflightTest {
    @Test fun parsesTcpAndSkipsUdpOrUnknownProtocols() {
        val yaml = """
            proxies:
              - name: "TCP 节点"
                type: trojan
                server: example.com
                port: 443
              - name: h2
                type: hysteria2
                server: h2.example.com
                port: 443
              - name: quic-vless
                type: vless
                network: quic
                server: quic.example.com
                port: 443
              - name: unknown
                type: custom-protocol
                server: custom.example.com
                port: 1234
        """.trimIndent()
        val targets = TcpPreflight.parseTargets(yaml)
        assertEquals(setOf("TCP 节点"), targets.keys)
        assertEquals("trojan", targets.getValue("TCP 节点").protocol)
        assertEquals(443, targets.getValue("TCP 节点").port)
    }
    @Test fun onlyThreeTimeoutOrRefusedAttemptsAreDefinitiveFailure() {
        assertTrue(TcpPreflight.isDefinitiveFailure(listOf("timeout", "connection_refused", "timeout")))
        assertFalse(TcpPreflight.isDefinitiveFailure(listOf("timeout", "passed", "timeout")))
        assertFalse(TcpPreflight.isDefinitiveFailure(listOf("timeout", "inconclusive", "timeout")))
        assertFalse(TcpPreflight.isDefinitiveFailure(listOf("timeout", "timeout")))
    }
    @Test fun udpNodesAreSkippedNotFailed() { assertEquals("skipped", TcpPreflight.skipped("UDP").status) }
}
