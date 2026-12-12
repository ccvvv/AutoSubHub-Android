package com.ccvvv.autosubhubclient.runtime

import org.json.JSONArray
import org.json.JSONObject

/**
 * Isolated, sequential sing-box A/B runner. It accepts the exact raw proxy maps
 * parsed from the candidate YAML and the corresponding manifest node IDs.
 * It never changes Mihomo state or the production receipt.
 */
class SingBoxBatchExperiment(
    private val probe: SingBoxNodeProbe,
    private val maxNodes: Int = DEFAULT_MAX_NODES
) {
    data class NodeInput(val nodeId: String, val proxy: Map<*, *>, val nodeIdSource: String = "manifest")
    data class Outcome(val requested: Int, val tested: Int, val passed: Int, val receipt: JSONObject)

    init {
        require(maxNodes in 1..DEFAULT_MAX_NODES) {
            "sing-box A/B 单批上限为 $DEFAULT_MAX_NODES 个节点"
        }
    }

    fun run(nodes: List<NodeInput>, onProgress: (String) -> Unit = {}): Outcome {
        require(nodes.isNotEmpty()) { "sing-box A/B 节点列表为空" }
        require(nodes.map { it.nodeId }.all { it.isNotBlank() }) { "A/B 节点缺少原始 node_id" }
        require(nodes.map { it.nodeId }.toSet().size == nodes.size) { "A/B 输入包含重复 node_id" }

        val selected = nodes.take(maxNodes)
        val rows = JSONArray()
        var passed = 0
        selected.forEachIndexed { index, node ->
            onProgress("sing-box A/B：${index + 1}/${selected.size} · ${node.proxy["name"] ?: node.nodeId}")
            val row = JSONObject().put("node_id", node.nodeId)
                .put("engine", "sing-box")
                .put("node_id_source", node.nodeIdSource)
                .put("status", "failed")
            try {
                val result = probe.test(node.proxy)
                row.put("status", if (result.passed) "passed" else "failed")
                    .put("protocol", result.protocol)
                    .put("listen_port", result.listenPort)
                    .put("http_code", result.httpCode ?: JSONObject.NULL)
                    .put("failure_stage", result.failureStage ?: JSONObject.NULL)
                    .put("error", result.error ?: JSONObject.NULL)
                if (result.passed) passed++
            } catch (error: Exception) {
                row.put("failure_stage", "config_conversion")
                    .put("error", error.message ?: error.javaClass.simpleName)
            }
            rows.put(row)
        }
        val receipt = JSONObject()
            .put("schema_version", 1)
            .put("experiment", "sing-box-ab")
            .put("engine", "sing-box")
            .put("status", "completed")
            .put("requested_count", nodes.size)
            .put("selected_count", selected.size)
            .put("tested_count", rows.length())
            .put("passed_count", passed)
            .put("truncated", nodes.size > selected.size)
            .put("results", rows)
        return Outcome(nodes.size, rows.length(), passed, receipt)
    }

    companion object {
        const val DEFAULT_MAX_NODES = 100
    }
}
