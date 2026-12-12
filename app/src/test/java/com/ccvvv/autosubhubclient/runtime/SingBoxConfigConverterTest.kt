package com.ccvvv.autosubhubclient.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SingBoxConfigConverterTest {
    private fun convert(type: String, vararg fields: Pair<String, Any?>): SingBoxConfigConverter.Converted {
        val proxy = linkedMapOf<String, Any?>(
            "name" to "test-node",
            "type" to type,
            "server" to "example.com",
            "port" to 443
        )
        fields.forEach { (key, value) -> proxy[key] = value }
        return SingBoxConfigConverter.convert(proxy, 2080)
    }

    @Test
    fun shadowsocks2022CipherAndPasswordArePreserved() {
        val result = convert(
            "ss",
            "cipher" to "2022-blake3-chacha20-poly1305",
            "password" to "base64-secret"
        )
        val outbound = result.config.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("shadowsocks", outbound.getString("type"))
        assertEquals("2022-blake3-chacha20-poly1305", outbound.getString("method"))
        assertEquals("base64-secret", outbound.getString("password"))
    }

    @Test
    fun vlessRealityAndWebsocketFieldsAreMapped() {
        val result = convert(
            "vless",
            "uuid" to "00000000-0000-0000-0000-000000000000",
            "servername" to "cdn.example.com",
            "reality-opts" to mapOf("public-key" to "public-key", "short-id" to "abcd"),
            "network" to "ws",
            "ws-opts" to mapOf("path" to "/socket", "headers" to mapOf("Host" to "edge.example.com"))
        )
        val outbound = result.config.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("vless", outbound.getString("type"))
        assertEquals("cdn.example.com", outbound.getJSONObject("tls").getString("server_name"))
        assertEquals("public-key", outbound.getJSONObject("tls").getJSONObject("reality").getString("public_key"))
        assertEquals("/socket", outbound.getJSONObject("transport").getString("path"))
        assertEquals("edge.example.com", outbound.getJSONObject("transport").getJSONObject("headers").getString("Host"))
    }

    @Test
    fun trojanGrpcServiceNameIsMapped() {
        val result = convert(
            "trojan",
            "password" to "secret",
            "network" to "grpc",
            "grpc-opts" to mapOf("grpc-service-name" to "TunnelService")
        )
        val outbound = result.config.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("TunnelService", outbound.getJSONObject("transport").getString("service_name"))
        assertTrue(outbound.getJSONObject("tls").getBoolean("enabled"))
    }

    @Test
    fun hysteria2SalamanderObfsIsMapped() {
        val result = convert(
            "hysteria2",
            "password" to "secret",
            "obfs" to mapOf("type" to "salamander", "password" to "obfs-secret"),
            "up" to 100,
            "down" to 500
        )
        val outbound = result.config.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("salamander", outbound.getJSONObject("obfs").getString("type"))
        assertEquals("obfs-secret", outbound.getJSONObject("obfs").getString("password"))
        assertEquals(100, outbound.getInt("up_mbps"))
        assertEquals(500, outbound.getInt("down_mbps"))
    }

    @Test
    fun tuicCredentialsAndOptionsAreMapped() {
        val result = convert(
            "tuic",
            "uuid" to "00000000-0000-0000-0000-000000000000",
            "password" to "secret",
            "congestion-controller" to "bbr",
            "udp-relay-mode" to "native"
        )
        val outbound = result.config.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("bbr", outbound.getString("congestion_control"))
        assertEquals("native", outbound.getString("udp_relay_mode"))
    }

    @Test
    fun unsupportedProtocolFailsClosed() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            convert("ssr", "cipher" to "aes-128-gcm", "password" to "secret")
        }
        assertTrue(error.message!!.contains("不支持"))
    }

    @Test
    fun unsupportedTransportFailsClosed() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            convert(
                "vless",
                "uuid" to "00000000-0000-0000-0000-000000000000",
                "network" to "xhttp"
            )
        }
        assertTrue(error.message!!.contains("传输类型"))
    }

    @Test
    fun invalidPortFailsBeforeGeneratingConfig() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            SingBoxConfigConverter.convert(
                mapOf("name" to "bad", "type" to "ss", "server" to "example.com",
                    "port" to 443, "cipher" to "aes-128-gcm", "password" to "secret"),
                80
            )
        }
        assertTrue(error.message!!.contains("监听端口"))
    }

    @Test
    fun generatedConfigUsesLoopbackMixedInboundAndExplicitFinalOutbound() {
        val result = convert("ss", "cipher" to "aes-128-gcm", "password" to "secret")
        val inbound = result.config.getJSONArray("inbounds").getJSONObject(0)
        assertEquals("mixed", inbound.getString("type"))
        assertEquals("127.0.0.1", inbound.getString("listen"))
        assertEquals(2080, inbound.getInt("listen_port"))
        assertEquals(result.outboundTag, result.config.getJSONObject("route").getString("final"))
        assertFalse(inbound.getString("listen").equals("0.0.0.0"))
    }
}
