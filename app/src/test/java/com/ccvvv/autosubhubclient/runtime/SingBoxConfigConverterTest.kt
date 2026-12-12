package com.ccvvv.autosubhubclient.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SingBoxConfigConverterTest {
    @Test fun convertsHttpAndSocks5() {
        val socks = SingBoxConfigConverter.convert(
            mapOf(
                "name" to "socks", "type" to "socks5", "server" to "example.com",
                "port" to 1080, "username" to "user", "password" to "pass"
            ), 2088
        ).config.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("socks", socks.getString("type"))
        assertEquals("5", socks.getString("version"))
        assertEquals("user", socks.getString("username"))

        val http = SingBoxConfigConverter.convert(
            mapOf(
                "name" to "http", "type" to "http", "server" to "example.com",
                "port" to 8080, "username" to "user", "password" to "pass"
            ), 2089
        ).config.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("http", http.getString("type"))
        assertEquals("pass", http.getString("password"))
        assertFalse(http.has("tls"))
    }

    @Test fun convertsShadowsocks2022AndMixedInbound() {
        val converted = SingBoxConfigConverter.convert(
            mapOf(
                "name" to "ss2022", "type" to "ss", "server" to "example.com",
                "port" to 443, "cipher" to "2022-blake3-chacha20-poly1305",
                "password" to "test-password"
            ), 2080
        )
        val outbound = converted.config.getJSONArray("outbounds").getJSONObject(0)
        val inbound = converted.config.getJSONArray("inbounds").getJSONObject(0)
        assertEquals("shadowsocks", outbound.getString("type"))
        assertEquals("2022-blake3-chacha20-poly1305", outbound.getString("method"))
        assertEquals(2080, inbound.getInt("listen_port"))
        assertEquals("probe-outbound", converted.config.getJSONObject("route").getString("final"))
    }

    @Test fun convertsVlessRealityWebSocket() {
        val converted = SingBoxConfigConverter.convert(
            mapOf(
                "name" to "vless-reality", "type" to "vless", "server" to "example.com",
                "port" to 443, "uuid" to "00000000-0000-0000-0000-000000000001",
                "servername" to "cdn.example.com", "network" to "ws",
                "ws-opts" to mapOf("path" to "/edge", "headers" to mapOf("Host" to "cdn.example.com")),
                "reality-opts" to mapOf("public-key" to "public-key", "short-id" to "abcd")
            ), 2081
        )
        val outbound = converted.config.getJSONArray("outbounds").getJSONObject(0)
        val tls = outbound.getJSONObject("tls")
        assertTrue(tls.getBoolean("enabled"))
        assertEquals("cdn.example.com", tls.getString("server_name"))
        assertTrue(tls.getJSONObject("utls").getBoolean("enabled"))
        assertEquals("chrome", tls.getJSONObject("utls").getString("fingerprint"))
        assertEquals("abcd", tls.getJSONObject("reality").getString("short_id"))
        assertEquals("ws", outbound.getJSONObject("transport").getString("type"))
        assertEquals("/edge", outbound.getJSONObject("transport").getString("path"))
    }

    @Test fun rejectsUnsupportedShadowsocksCipherPerNode() {
        val error = runCatching {
            SingBoxConfigConverter.convert(
                mapOf(
                    "name" to "bad-cipher", "type" to "ss", "server" to "example.com",
                    "port" to 443, "cipher" to "not-a-cipher", "password" to "secret"
                ), 2092
            )
        }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
        assertTrue(error?.message.orEmpty().contains("cipher"))
    }

    @Test fun mapsShadowsocksPluginOptionsToSingBoxString() {
        val converted = SingBoxConfigConverter.convert(
            mapOf(
                "name" to "ss-plugin", "type" to "ss", "server" to "example.com",
                "port" to 443, "cipher" to "aes-128-gcm", "password" to "secret",
                "plugin" to "v2ray-plugin",
                "plugin-opts" to mapOf("mode" to "websocket", "host" to "cdn.example.com", "path" to "/ws")
            ), 2086
        )
        val outbound = converted.config.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("v2ray-plugin", outbound.getString("plugin"))
        assertEquals("mode=websocket;host=cdn.example.com;path=/ws", outbound.getString("plugin_opts"))
    }

    @Test fun mapsObfsLocalOptionsToSingBoxSyntax() {
        val converted = SingBoxConfigConverter.convert(
            mapOf(
                "name" to "ss-obfs", "type" to "ss", "server" to "example.com",
                "port" to 443, "cipher" to "aes-128-gcm", "password" to "secret",
                "plugin" to "obfs-local",
                "plugin-opts" to mapOf("mode" to "http", "host" to "cdn.example.com")
            ), 2090
        )
        val outbound = converted.config.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("obfs-local", outbound.getString("plugin"))
        assertEquals("obfs=http;obfs-host=cdn.example.com", outbound.getString("plugin_opts"))
    }

    @Test fun doesNotEnableTlsForPlainVless() {
        val converted = SingBoxConfigConverter.convert(
            mapOf(
                "name" to "vless-plain", "type" to "vless", "server" to "example.com",
                "port" to 443, "uuid" to "00000000-0000-0000-0000-000000000001"
            ), 2087
        )
        val outbound = converted.config.getJSONArray("outbounds").getJSONObject(0)
        assertFalse(outbound.has("tls"))
    }

    @Test fun convertsTrojanGrpcAndTls() {
        val converted = SingBoxConfigConverter.convert(
            mapOf(
                "name" to "trojan-grpc", "type" to "trojan", "server" to "example.com",
                "port" to 443, "password" to "secret", "network" to "grpc",
                "grpc-opts" to mapOf("grpc-service-name" to "gateway"),
                "sni" to "service.example.com"
            ), 2082
        )
        val outbound = converted.config.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("trojan", outbound.getString("type"))
        assertEquals("gateway", outbound.getJSONObject("transport").getString("service_name"))
        assertEquals("service.example.com", outbound.getJSONObject("tls").getString("server_name"))
    }

    @Test fun convertsHysteria2AndTuic() {
        val hy2 = SingBoxConfigConverter.convert(
            mapOf(
                "name" to "hy2", "type" to "hysteria2", "server" to "example.com",
                "port" to 443, "password" to "secret",
                "obfs" to mapOf("type" to "salamander", "password" to "obfs-secret")
            ), 2083
        ).config.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("hysteria2", hy2.getString("type"))
        assertEquals("salamander", hy2.getJSONObject("obfs").getString("type"))

        val tuic = SingBoxConfigConverter.convert(
            mapOf(
                "name" to "tuic", "type" to "tuic", "server" to "example.com",
                "port" to 443, "uuid" to "00000000-0000-0000-0000-000000000001",
                "password" to "secret", "congestion-controller" to "bbr"
            ), 2084
        ).config.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("tuic", tuic.getString("type"))
        assertEquals("bbr", tuic.getString("congestion_control"))
    }

    @Test fun rejectsUnsupportedTransportInsteadOfSilentlyChangingSemantics() {
        val error = runCatching {
            SingBoxConfigConverter.convert(
                mapOf(
                    "name" to "unsupported", "type" to "vless", "server" to "example.com",
                    "port" to 443, "uuid" to "00000000-0000-0000-0000-000000000001",
                    "network" to "h2"
                ), 2085
            )
        }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
        assertFalse(error?.message.orEmpty().isBlank())
    }
}
