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
                val flow = proxy["flow"]?.toString()?.trim().orEmpty()
                if (flow.isNotEmpty()) {
                    require(flow == "xtls-rprx-vision") {
                        "sing-box 不支持 VLESS flow：$flow（仅支持 xtls-rprx-vision）"
                    }
                    outbound.put("flow", flow)
                }
                val reality = (proxy["reality-opts"] ?: proxy["reality_opts"]) as? Map<*, *>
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
            "anytls" -> {
                outbound.put("type", "anytls")
                    .put("password", required(proxy, "password"))
                    .put("tls", tls(proxy, defaultServerName = server))
            }
            "hysteria" -> {
                outbound.put("type", "hysteria")
                    .put("tls", tls(proxy, defaultServerName = server))
                val authStr = (proxy["auth-str"] ?: proxy["auth_str"])?.toString()?.takeIf { it.isNotBlank() }
                val auth = proxy["auth"]?.toString()?.takeIf { it.isNotBlank() }
                when {
                    authStr != null -> outbound.put("auth_str", authStr)
                    auth != null -> outbound.put("auth", auth)
                    proxy["password"]?.toString()?.isNotBlank() == true ->
                        outbound.put("auth_str", proxy["password"].toString())
                    else -> throw IllegalArgumentException("Hysteria 节点缺少 auth-str/auth/password")
                }
                proxy["up"]?.toString()?.takeIf { it.isNotBlank() }?.let {
                    val numeric = it.toIntOrNull()
                    if (numeric != null) outbound.put("up_mbps", numeric) else outbound.put("up", it)
                }
                proxy["down"]?.toString()?.takeIf { it.isNotBlank() }?.let {
                    val numeric = it.toIntOrNull()
                    if (numeric != null) outbound.put("down_mbps", numeric) else outbound.put("down", it)
                }
                proxy["obfs"]?.toString()?.takeIf { it.isNotBlank() }?.let { outbound.put("obfs", it) }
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
        val opts = (proxy["reality-opts"] ?: proxy["reality_opts"]) as? Map<*, *>
        val serverName = proxy["servername"]?.toString()
            ?: proxy["sni"]?.toString()
            ?: defaultServerName
        val tls = JSONObject().put("enabled", true).put("server_name", serverName)
            .put("insecure", truth(proxy["skip-cert-verify"]))
        val alpn = proxy["alpn"] as? List<*>
        if (!alpn.isNullOrEmpty()) tls.put("alpn", JSONArray(alpn))
        if (opts != null) {
            val publicKey = (opts["public-key"] ?: opts["public_key"] ?:
                proxy["public-key"] ?: proxy["public_key"])?.toString().orEmpty()
            val shortId = (opts["short-id"] ?: opts["short_id"] ?:
                proxy["short-id"] ?: proxy["short_id"])?.toString().orEmpty()
            require(publicKey.isNotBlank()) { "Reality 节点缺少 public-key" }
            // Reality clients require uTLS explicitly; the with_utls build tag only enables capability.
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
                val wsPath = opts["path"]?.toString() ?: "/"
                validateUrlPathEscapes(wsPath, "WS path")
                val ws = JSONObject().put("path", wsPath)
                headers?.get("Host")?.toString()?.let { ws.put("headers", JSONObject().put("Host", it)) }
                outbound.put("transport", JSONObject().put("type", "ws").put("path", ws.optString("path"))
                    .put("headers", ws.optJSONObject("headers") ?: JSONObject()))
            }
            "grpc" -> {
                val opts = proxy["grpc-opts"] as? Map<*, *> ?: emptyMap<Any, Any>()
                outbound.put("transport", JSONObject().put("type", "grpc")
                    .put("service_name", opts["grpc-service-name"]?.toString().orEmpty()))
            }
            "http" -> {
                val opts = proxy["http-opts"] as? Map<*, *> ?: emptyMap<Any, Any>()
                val pathValue = opts["path"]
                val path = when (pathValue) {
                    is List<*> -> pathValue.firstOrNull()?.toString()
                    null -> null
                    else -> pathValue.toString()
                }
                val rawHeaders = opts["headers"] as? Map<*, *> ?: emptyMap<Any, Any>()
                val hostValue = rawHeaders.entries.firstOrNull {
                    it.key?.toString()?.equals("Host", true) == true
                }?.value
                val hosts = when (hostValue) {
                    is List<*> -> hostValue.mapNotNull { it?.toString()?.takeIf { it.isNotBlank() } }
                    null -> emptyList()
                    else -> listOf(hostValue.toString()).filter { it.isNotBlank() }
                }
                val headers = JSONObject()
                rawHeaders.forEach { (key, value) ->
                    if (key != null && !key.toString().equals("Host", true) && value != null) {
                        headers.put(key.toString(), value.toString())
                    }
                }
                val http = JSONObject().put("type", "http")
                if (!path.isNullOrBlank()) {
                    validateUrlPathEscapes(path, "HTTP transport path")
                    http.put("path", path)
                }
                if (hosts.isNotEmpty()) http.put("host", JSONArray(hosts))
                if (headers.length() > 0) http.put("headers", headers)
                outbound.put("transport", http)
            }
            "raw" -> {
                val opts = proxy["raw-opts"] as? Map<*, *> ?: emptyMap<Any, Any>()
                val headerType = opts["header"]?.toString()?.lowercase()
                    ?: opts["header-type"]?.toString()?.lowercase()
                require(headerType.isNullOrBlank() || headerType == "none") {
                    "sing-box raw transport 暂不支持 header 类型：$headerType"
                }
                // Raw without a packet header uses the default TCP stream.
            }
            else -> throw IllegalArgumentException("sing-box 暂不支持传输类型：$network")
        }
    }

    /** Reject malformed percent escapes without rewriting valid URL-encoded bytes. */
    private fun validateUrlPathEscapes(path: String, field: String) {
        val malformed = Regex("%(?![0-9A-Fa-f]{2})").find(path)
        require(malformed == null) {
            "$field 包含非法百分号转义（位置 ${malformed?.range?.first}）；原始值未修改"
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
