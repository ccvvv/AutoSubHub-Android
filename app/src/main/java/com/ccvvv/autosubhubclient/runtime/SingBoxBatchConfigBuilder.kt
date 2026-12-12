package com.ccvvv.autosubhubclient.runtime

import org.json.JSONArray
import org.json.JSONObject

/**
 * Builds one sing-box process for a complete candidate batch.
 *
 * Every worker gets a dedicated mixed inbound and selector outbound. All
 * selectors can choose every node, while requests from one worker are routed
 * only through that worker's selector.
 */
object SingBoxBatchConfigBuilder {
    data class Built(
        val config: JSONObject,
        val selectorTags: List<String>,
        val inboundPorts: List<Int>,
        val apiPort: Int,
        val secret: String,
        val nodeTagsByName: Map<String, String>
    )

    fun build(
        proxyMaps: List<Map<*, *>>,
        workers: Int,
        apiPort: Int,
        basePort: Int,
        secret: String
    ): Built {
        require(proxyMaps.isNotEmpty()) { "sing-box 批次节点列表为空" }
        require(workers in 1..20) { "sing-box worker 数量无效" }
        require(apiPort in 1024..65535) { "sing-box API 端口无效" }
        require(basePort in 1024..(65535 - workers + 1)) { "sing-box mixed 端口范围无效" }
        require(secret.isNotBlank()) { "sing-box Clash API 密钥不能为空" }

        val names = proxyMaps.map { it["name"]?.toString()?.trim().orEmpty() }
        require(names.all { it.isNotBlank() } && names.size == names.toSet().size) {
            "sing-box 批次节点名称为空或重复"
        }
        val tags = names.indices.associate { index -> names[index] to "node-%05d".format(index) }
        val outbounds = JSONArray()
        proxyMaps.forEachIndexed { index, proxy ->
            val converted = SingBoxConfigConverter.convert(proxy, basePort)
            val outbound = converted.config.getJSONArray("outbounds").getJSONObject(0)
            val name = names[index]
            outbound.put("tag", tags.getValue(name))
            val detourName = proxy["dialer-proxy"]?.toString()?.trim().orEmpty()
            if (detourName.isNotEmpty()) {
                val detourTag = tags[detourName]
                    ?: throw IllegalArgumentException("节点 $name 引用了批次外或不存在的 dialer-proxy：$detourName")
                require(detourTag != tags.getValue(name)) { "节点 $name 不能将自身设为 dialer-proxy" }
                outbound.put("detour", detourTag)
            }
            outbounds.put(outbound)
        }

        val selectorTags = (0 until workers).map { "probe-selector-%02d".format(it) }
        selectorTags.forEach { selectorTag ->
            val members = JSONArray()
            tags.values.forEach { members.put(it) }
            outbounds.put(
                JSONObject()
                    .put("type", "selector")
                    .put("tag", selectorTag)
                    .put("outbounds", members)
                    .put("default", tags.values.first())
                    .put("interrupt_exist_connections", true)
            )
        }

        val inbounds = JSONArray()
        val rules = JSONArray()
        val inboundPorts = (0 until workers).map { basePort + it }
        inboundPorts.forEachIndexed { worker, port ->
            val inboundTag = "probe-in-%02d".format(worker)
            inbounds.put(
                JSONObject()
                    .put("type", "mixed")
                    .put("tag", inboundTag)
                    .put("listen", "127.0.0.1")
                    .put("listen_port", port)
            )
            rules.put(
                JSONObject()
                    .put("inbound", JSONArray().put(inboundTag))
                    .put("outbound", selectorTags[worker])
            )
        }

        val config = JSONObject()
            .put("log", JSONObject().put("level", "error"))
            .put("inbounds", inbounds)
            .put("outbounds", outbounds)
            .put("route", JSONObject().put("rules", rules).put("final", selectorTags.first()))
            .put("experimental", JSONObject().put("clash_api",
                JSONObject().put("external_controller", "127.0.0.1:$apiPort")
                    .put("secret", secret)))
        return Built(config, selectorTags, inboundPorts, apiPort, secret, tags)
    }
}
