package com.ccvvv.autosubhubclient.runtime

import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor

/** Parses candidate YAML safely and binds entries to manifest names. Credentials are never returned. */
object CandidateProxyValidator {
    data class ProxyRecord(val name: String, val server: String, val port: Int, val type: String, val cipher: String?, val hasPassword: Boolean, val network: String, val chained: Boolean)

    private val ss2022Ciphers = setOf(
        "2022-blake3-aes-128-gcm", "2022-blake3-aes-256-gcm", "2022-blake3-chacha20-poly1305"
    )

    fun parseAndMatch(candidateYaml: String, manifestNames: List<String>): Map<String, ProxyRecord> {
        // Manifest names originate from JSON and may contain trailing whitespace that
        // YAML-side parsing already removes. Normalize both sides before set comparison.
        val expectedNames = manifestNames.map { it.trim() }
        require(expectedNames.isNotEmpty() && expectedNames.all { it.isNotEmpty() } &&
            expectedNames.size == expectedNames.toSet().size) {
            "manifest 节点名称为空或规范化后重复"
        }
        val options = LoaderOptions().apply { maxAliasesForCollections = 50; codePointLimit = 16 * 1024 * 1024; setAllowDuplicateKeys(false) }
        val root = Yaml(SafeConstructor(options)).load<Any?>(candidateYaml) as? Map<*, *> ?: error("候选 YAML 根节点不是映射")
        val proxies = root["proxies"] as? List<*> ?: error("候选 YAML 缺少 proxies 列表")
        val records = LinkedHashMap<String, ProxyRecord>()
        for ((index, item) in proxies.withIndex()) {
            val proxy = item as? Map<*, *> ?: error("proxies[$index] 不是映射")
            val name = proxy["name"]?.toString()?.trim().orEmpty()
            require(name.isNotEmpty()) { "proxies[$index] 缺少 name" }
            require(!records.containsKey(name)) { "候选 YAML 节点名称重复：$name" }
            val type = proxy["type"]?.toString()?.trim()?.lowercase().orEmpty()
            require(type.isNotEmpty()) { "节点 $name 缺少 type" }
            require(type !in setOf("direct", "reject", "reject-drop", "pass", "dns")) { "节点 $name 不是可测速的出站代理类型：$type" }
            val server = proxy["server"]?.toString()?.trim().orEmpty()
            require(server.isNotEmpty()) { "节点 $name 缺少 server" }
            val port = proxy["port"]?.toString()?.trim()?.toIntOrNull() ?: 0
            require(port in 1..65535) { "节点 $name 的 port 无效" }
            val cipher = proxy["cipher"]?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            val hasPassword = proxy["password"]?.toString()?.isNotBlank() == true
            if (type == "ss") {
                require(!cipher.isNullOrBlank()) { "Shadowsocks 节点 $name 缺少 cipher" }
                require(hasPassword) { "Shadowsocks 节点 $name 缺少 password" }
                if (cipher.startsWith("2022-")) require(cipher in ss2022Ciphers) { "Shadowsocks 2022 节点 $name 使用不支持的 cipher：$cipher" }
            }
            records[name] = ProxyRecord(name, server, port, type, cipher, hasPassword, proxy["network"]?.toString()?.trim()?.lowercase().orEmpty(), proxy["dialer-proxy"]?.toString()?.isNotBlank() == true)
        }
        val expected = expectedNames.toSet()
        val actual = records.keys
        val missing = expected - actual
        val unexpected = actual - expected
        require(missing.isEmpty() && unexpected.isEmpty()) { "manifest 与候选 YAML 节点集合不一致；缺少=" + missing.take(5) + "，多出=" + unexpected.take(5) }
        return records
    }
}
