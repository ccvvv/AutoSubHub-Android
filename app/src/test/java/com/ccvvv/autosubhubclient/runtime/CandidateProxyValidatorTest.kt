package com.ccvvv.autosubhubclient.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CandidateProxyValidatorTest {
    @Test fun parsesQuotedShadowsocks2022AndNumericPort() {
        val yaml = """
            proxies:
              - name: "DE node: 7"
                type: ss
                server: "edge.example.net"
                port: 443
                cipher: 2022-blake3-chacha20-poly1305
                password: "secret-material"
        """.trimIndent()

        val record = CandidateProxyValidator.parseAndMatch(yaml, listOf("DE node: 7")).getValue("DE node: 7")
        assertEquals("edge.example.net", record.server)
        assertEquals(443, record.port)
        assertEquals("ss", record.type)
        assertEquals("2022-blake3-chacha20-poly1305", record.cipher)
        assertTrue(record.hasPassword)
    }

    @Test fun rejectsManifestYamlNameMismatch() {
        val yaml = """
            proxies:
              - name: node-in-yaml
                type: ss
                server: edge.example.net
                port: "443"
                cipher: aes-128-gcm
                password: secret
        """.trimIndent()

        val error = runCatching {
            CandidateProxyValidator.parseAndMatch(yaml, listOf("different-manifest-name"))
        }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
    }

    @Test fun defersMissingShadowsocksCredentialsToPerNodeConversion() {
        val yaml = """
            proxies:
              - name: node
                type: ss
                server: edge.example.net
                port: 443
                cipher: 2022-blake3-chacha20-poly1305
        """.trimIndent()

        val record = CandidateProxyValidator.parseAndMatch(yaml, listOf("node")).getValue("node")
        assertEquals("2022-blake3-chacha20-poly1305", record.cipher)
        assertTrue(!record.hasPassword)
        val error = runCatching {
            SingBoxConfigConverter.convert(
                mapOf(
                    "name" to "node", "type" to "ss", "server" to "edge.example.net",
                    "port" to 443, "cipher" to "2022-blake3-chacha20-poly1305"
                ), 2091
            )
        }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
        assertTrue(error?.message.orEmpty().contains("password"))
    }
}
