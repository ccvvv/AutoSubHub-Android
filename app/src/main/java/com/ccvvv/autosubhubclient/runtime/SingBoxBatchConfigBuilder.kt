package com.ccvvv.autosubhubclient.runtime

import org.json.JSONArray
import org.json.JSONObject

/**
 * Builds one sing-box process for a complete candidate batch.
 * Each worker owns a mixed inbound and a Clash-API selector; selectors can
 * choose any supported node in this batch without restarting the core.
 */
object SingBoxBatchConfigBuilder {
    data class Built(
        val config: JSONObject?,
        val selectorTags: List<String>,
        val inboundPorts: List<Int>,
        val apiPort: Int,
        val secret: String,
        val nodeTagsByName: Map<String, String>,
        val unsupported: Map<String, String>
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
        val proxyMapByName = proxyMaps.associateBy { it["name"]?.toString()?.trim().orEmpty() }
        val converted = LinkedHashMap<String, JSONObject>()
        val unsupported = LinkedHashMap<String, String>()
        proxyMaps.forEachIndexed { index, proxy ->
            val name = names[index]
            try {
                converted[name] = SingBoxConfigConverter.convert(proxy, basePort)
                    .config.getJSONArray("outbounds").getJSONObject(0)
            } catch (error: Exception) {
                unsupported[name] = (error.message ?: error.javaClass.simpleName).take(500)
            }
        }

        val tags = converted.keys.mapIndexed { index, name -> name to "node-%05d".format(index) }.toMap()
        val outbounds = JSONArray()
        converted.forEach { (name, outbound) ->
            val tag = tags.getValue(name)
            outbound.put("tag", tag)
            val detourName = proxyMapByName.getValue(name)["dialer-proxy"]?.toString()?.trim().orEmpty()
            if (detourName.isNotEmpty()) {
                val detourTag = tags[detourName]
                if (detourTag == null || detourTag == tag) {
                    unsupported[name] = "dialer-proxy 引用了批次外、不支持或自身节点：$detourName"
                } else {
                    outbound.put("detour", detourTag)
                }
            }
        }
        unsupported.keys.forEach { converted.remove(it) }
        val detourByName = proxyMapByName.mapValues { (_, proxy) ->
            proxy["dialer-proxy"]?.toString()?.trim().orEmpty()
        }
        converted.keys.toList().forEach { startName ->
            val visited = mutableSetOf<String>()
            var current = startName
            while (current in converted) {
                if (!visited.add(current)) {
                    unsupported[startName] = "dialer-proxy 存在循环依赖"
                    converted.remove(startName)
                    break
                }
                val next = detourByName[current].orEmpty()
                if (next.isBlank() || next !in converted) break
                current = next
            }
        }
        var removedDependent: Boolean
        do {
            removedDependent = false
            converted.keys.toList().forEach { name ->
                val detourName = proxyMapByName.getValue(name)["dialer-proxy"]?.toString()?.trim().orEmpty()
                if (detourName.isNotEmpty() && detourName !in converted) {
                    unsupported[name] = "dialer-proxy 目标节点不可用：$detourName"
                    converted.remove(name)
                    removedDependent = true
                }
            }
        } while (removedDependent)
        val finalTags = converted.keys.mapIndexed { index, name -> name to "node-%05d".format(index) }.toMap()
        converted.forEach { (name, outbound) ->
            outbound.put("tag", finalTags.getValue(name))
            val detourName = proxyMapByName.getValue(name)["dialer-proxy"]?.toString()?.trim().orEmpty()
            if (detourName.isNotEmpty()) outbound.put("detour", finalTags.getValue(detourName))
            outbounds.put(outbound)
        }

        if (converted.isEmpty()) {
            return Built(null, emptyList(), emptyList(), apiPort, secret, emptyMap(), unsupported)
        }

        val selectorTags = (0 until workers).map { "probe-selector-%02d".format(it) }
        selectorTags.forEach { selectorTag ->
            val members = JSONArray()
            finalTags.values.forEach { members.put(it) }
            outbounds.put(
                JSONObject().put("type", "selector").put("tag", selectorTag)
                    .put("outbounds", members).put("default", finalTags.values.first())
                    .put("interrupt_exist_connections", true)
            )
        }

        val inbounds = JSONArray()
        val rules = JSONArray()
        val inboundPorts = (0 until workers).map { basePort + it }
        inboundPorts.forEachIndexed { worker, port ->
            val inboundTag = "probe-in-%02d".format(worker)
            inbounds.put(JSONObject().put("type", "mixed").put("tag", inboundTag)
                .put("listen", "127.0.0.1").put("listen_port", port))
            rules.put(JSONObject().put("inbound", JSONArray().put(inboundTag))
                .put("outbound", selectorTags[worker]))
        }

        val config = JSONObject()
            .put("log", JSONObject().put("level", "error"))
            .put("inbounds", inbounds)
            .put("outbounds", outbounds)
            .put("route", JSONObject().put("rules", rules).put("final", selectorTags.first()))
            .put("experimental", JSONObject().put("clash_api",
                JSONObject().put("external_controller", "127.0.0.1:$apiPort").put("secret", secret)))
        return Built(config, selectorTags, inboundPorts, apiPort, secret, finalTags, unsupported)
    }
}
