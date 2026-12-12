package com.ccvvv.autosubhubclient.runtime

import org.json.JSONArray
import org.json.JSONObject

/**
 * Converts one Clash/Mihomo proxy map into a standalone sing-box config.
 *
 * The source subscription is never mutated. Unsupported protocols/options fail
 * closed instead of silently producing a different connection.
 */
object SingBoxConfigConverter {
    data class Converted(val config: JSONObject, val outboundTag: String, val protocol: String)

    private val shadowsocksCiphers = setOf(
        "2022-blake3-aes-128-gcm", "2022-blake3-aes-256-gcm", "2022-blake3-chacha20-poly1305",
        "none", "aes-128-gcm", "aes-192-gcm", "aes-256-gcm",
        "chacha20-ietf-poly1305", "xchacha20-ietf-poly1305",
        "aes-128-ctr", "aes-192-ctr", "aes-256-ctr",
        "aes-128-cfb", "aes-192-cfb", "aes-256-cfb", "rc4-md5",
        "chacha20-ietf", "xchacha20"
    )

    fun convert(proxy: Map<*, *>, listenPort: Int): Converted {
        require(listenPort in 1024..65535) { "sing-box 本地监听端口无效" }
        val name = required(proxy, "name")
        val type = required(proxy, "type").lowercase()
        val server = required(proxy, "server")
        val port = number(proxy, "port")
        val tag = "probe-outbound"
        val outbound = JSONObject().put("type", type).put("tag", tag)
            .put("server", server).put("server_port", port)

        when (type) {
            "socks", "socks5" -> {
                outbound.put("type", "socks")
                    .put("version", proxy["version"]?.toString()?.takeIf { it.isNotBlank() } ?: "5")
                proxy["username"]?.toString()?.takeIf { it.isNotBlank() }?.let { outbound.put("username", it) }
                proxy["password"]?.toString()?.takeIf { it.isNotBlank() }?.let { outbound.put("password", it) }
            }
            "http" -> {
                outbound.put("type", "http")
                proxy["username"]?.toString()?.takeIf { it.isNotBlank() }?.let { outbound.put("username", it) }
                proxy["password"]?.toString()?.takeIf { it.isNotBlank() }?.let { outbound.put("password", it) }
                if (truth(proxy["tls"])) outbound.put("tls", tls(proxy, defaultServerName = server))
            }
            "ss", "shadowsocks" -> {
                val cipher = required(proxy, "cipher")
                require(cipher in shadowsocksCiphers) { "sing-box 暂不支持 Shadowsocks cipher：$cipher" }
                outbound.put("type", "shadowsocks")
                    .put("method", cipher)
                    .put("password", required(proxy, "password"))
                val plugin = proxy["plugin"]?.toString()?.trim().orEmpty()
                if (plugin.isNotEmpty()) {
                    require(plugin == "obfs-local" || plugin == "v2ray-plugin") {
                        "sing-box 暂不支持 Shadowsocks 插件：$plugin"
                    }
                    val opts = proxy["plugin-opts"] as? Map<*, *> ?: emptyMap<Any, Any>()
                    outbound.put("plugin", if (plugin == "obfs-local") "obfs-local" else "v2ray-plugin")
                    val pluginOpts = when (plugin) {
                        "obfs-local" -> buildList {
                            add("obfs=${opts["mode"]?.toString()?.takeIf { it.isNotBlank() } ?: "http"}")
                            (opts["host"] ?: opts["obfs-host"])?.toString()
                                ?.takeIf { it.isNotBlank() }?.let { add("obfs-host=$it") }
                        }.joinToString(";")
                        "v2ray-plugin" -> buildList {
                            add("mode=${opts["mode"]?.toString()?.takeIf { it.isNotBlank() } ?: "websocket"}")
                            opts["host"]?.toString()?.takeIf { it.isNotBlank() }?.let { add("host=$it") }
                            opts["path"]?.toString()?.takeIf { it.isNotBlank() }?.let { add("path=$it") }
                            if (truth(opts["tls"])) add("tls")
                        }.joinToString(";")
                        else -> ""
                    }
                    if (pluginOpts.isNotBlank()) outbound.put("plugin_opts", pluginOpts)
                }
            }
            "trojan" -> {
                outbound.put("password", required(proxy, "password"))
                outbound.put("tls", tls(proxy, defaultServerName = server))
                applyTransport(outbound, proxy)
            }
            "vless" -> {
                outbound.put("uuid", required(proxy, "uuid"))
                proxy["flow"]?.toString()?.takeIf { it.isNotBlank() }?.let { outbound.put("flow", it) }
                val reality = proxy["reality-opts"] as? Map<*, *>
                val hasTls = truth(proxy["tls"]) || reality != null ||
                    proxy["servername"] != null || proxy["sni"] != null ||
                    !(proxy["alpn"] as? List<*>).isNullOrEmpty() || truth(proxy["skip-cert-verify"])
                if (hasTls) outbound.put("tls", tls(proxy, defaultServerName = server))
                applyTransport(outbound, proxy)
            }
            "vmess" -> {
                outbound.put("uuid", required(proxy, "uuid"))
                    .put("security", proxy["cipher"]?.toString()?.ifBlank { "auto" } ?: "auto")
                    .put("alter_id", numberOr(proxy, "alterId", 0))
                if (truth(proxy["tls"])) outbound.put("tls", tls(proxy, defaultServerName = server))
                applyTransport(outbound, proxy)
            }
            "hysteria2", "hy2" -> {
                outbound.put("type", "hysteria2")
                    .put("password", required(proxy, "password"))
                    .put("tls", tls(proxy, defaultServerName = server))
                val obfs = proxy["obfs"] as? Map<*, *>
                if (obfs != null) {
                    val obfsType = obfs["type"]?.toString().orEmpty()
                    require(obfsType == "salamander") { "不支持的 Hysteria2 obfs：$obfsType" }
                    outbound.put("obfs", JSONObject().put("type", "salamander")
                        .put("password", required(obfs, "password")))
                }
                proxy["up"]?.toString()?.toIntOrNull()?.let { outbound.put("up_mbps", it) }
                proxy["down"]?.toString()?.toIntOrNull()?.let { outbound.put("down_mbps", it) }
            }
            "tuic" -> {
                outbound.put("uuid", required(proxy, "uuid"))
                    .put("password", required(proxy, "password"))
                    .put("tls", tls(proxy, defaultServerName = server))
                proxy["congestion-controller"]?.toString()?.let { outbound.put("congestion_control", it) }
                proxy["udp-relay-mode"]?.toString()?.let { outbound.put("udp_relay_mode", it) }
            }
            else -> throw IllegalArgumentException("sing-box 暂不支持该节点协议：$type（$name）")
        }

        val inbound = JSONObject()
            .put("type", "mixed").put("tag", "probe-in")
            .put("listen", "127.0.0.1").put("listen_port", listenPort)
        val config = JSONObject()
            .put("log", JSONObject().put("level", "error"))
            .put("inbounds", JSONArray().put(inbound))
            .put("outbounds", JSONArray().put(outbound))
            .put("route", JSONObject().put("final", tag))
        return Converted(config, tag, type)
    }

    private fun tls(proxy: Map<*, *>, defaultServerName: String): JSONObject {
        val opts = proxy["reality-opts"] as? Map<*, *>
        val serverName = proxy["servername"]?.toString()
            ?: proxy["sni"]?.toString()
            ?: defaultServerName
        val tls = JSONObject().put("enabled", true).put("server_name", serverName)
            .put("insecure", truth(proxy["skip-cert-verify"]))
        val alpn = proxy["alpn"] as? List<*>
        if (!alpn.isNullOrEmpty()) tls.put("alpn", JSONArray(alpn))
        if (opts != null) {
            val publicKey = opts["public-key"]?.toString().orEmpty()
            val shortId = opts["short-id"]?.toString().orEmpty()
            require(publicKey.isNotBlank()) { "Reality 节点缺少 public-key" }
            // sing-box requires uTLS to be explicitly enabled for REALITY clients.
            // The Android ARM64 binary is built with the with_utls tag; that build
            // capability does not enable uTLS in an individual outbound config.
            tls.put("utls", JSONObject().put("enabled", true).put("fingerprint", "chrome"))
            tls.put("reality", JSONObject().put("enabled", true)
                .put("public_key", publicKey).put("short_id", shortId))
        }
        return tls
    }

    private fun applyTransport(outbound: JSONObject, proxy: Map<*, *>) {
        val network = proxy["network"]?.toString()?.lowercase().orEmpty()
        when (network) {
            "", "tcp" -> Unit
            "ws" -> {
                val opts = proxy["ws-opts"] as? Map<*, *> ?: emptyMap<Any, Any>()
                val headers = opts["headers"] as? Map<*, *>
                val ws = JSONObject().put("path", opts["path"]?.toString() ?: "/")
                headers?.get("Host")?.toString()?.let { ws.put("headers", JSONObject().put("Host", it)) }
                outbound.put("transport", JSONObject().put("type", "ws").put("path", ws.optString("path"))
                    .put("headers", ws.optJSONObject("headers") ?: JSONObject()))
            }
            "grpc" -> {
                val opts = proxy["grpc-opts"] as? Map<*, *> ?: emptyMap<Any, Any>()
                outbound.put("transport", JSONObject().put("type", "grpc")
                    .put("service_name", opts["grpc-service-name"]?.toString().orEmpty()))
            }
            else -> throw IllegalArgumentException("sing-box 暂不支持传输类型：$network")
        }
    }

    private fun required(map: Map<*, *>, key: String): String =
        map[key]?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw IllegalArgumentException("节点缺少必要字段：$key")

    private fun number(map: Map<*, *>, key: String): Int =
        numberOr(map, key, -1).also { require(it in 1..65535) { "节点端口无效：$key" } }

    private fun numberOr(map: Map<*, *>, key: String, fallback: Int): Int =
        (map[key] as? Number)?.toInt() ?: map[key]?.toString()?.toIntOrNull() ?: fallback

    private fun truth(value: Any?): Boolean =
        value == true || value?.toString()?.equals("true", true) == true
}
