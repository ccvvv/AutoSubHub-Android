package com.ccvvv.autosubhubclient.runtime

import org.json.JSONArray
import org.json.JSONObject

/**
 * Isolated sing-box A/B acceptance runner. TCP preflight is completed for the
 * selected manifest slice before any sing-box core is started. It never writes
 * to the production Mihomo receipt or runtime.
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
        val rows = selected.map { node ->
            JSONObject().put("node_id", node.nodeId)
                .put("engine", "sing-box")
                .put("node_id_source", node.nodeIdSource)
                .put("node_name", node.proxy["name"]?.toString().orEmpty())
                .put("protocol", node.proxy["type"]?.toString().orEmpty())
                .put("status", "pending")
        }

        // Stage 1: complete TCP reachability checks for all selected nodes first.
        val tcpResults = ArrayList<TcpPreflight.Result>(selected.size)
        selected.forEachIndexed { index, node ->
            onProgress("sing-box TCP 预检：${index + 1}/${selected.size} · ${node.proxy["name"] ?: node.nodeId}")
            val type = node.proxy["type"]?.toString()?.lowercase().orEmpty()
            val network = node.proxy["network"]?.toString()?.lowercase().orEmpty()
            val chained = node.proxy["dialer-proxy"]?.toString()?.isNotBlank() == true
            val udpOnly = type in setOf("hysteria", "hysteria2", "hy2", "tuic", "wireguard", "snell-udp")
            val endpoint = if (udpOnly || network == "quic" || chained) {
                TcpPreflight.Endpoint("", 0, false, when {
                    chained -> "chained_proxy_endpoint_not_direct"
                    network == "quic" -> "quic_transport"
                    else -> "udp_or_non_tcp_transport"
                })
            } else {
                val host = node.proxy["server"]?.toString()?.trim().orEmpty()
                val port = (node.proxy["port"] as? Number)?.toInt()
                    ?: node.proxy["port"]?.toString()?.toIntOrNull() ?: 0
                if (host.isBlank() || port !in 1..65535) {
                    TcpPreflight.Endpoint("", 0, false, "missing_or_invalid_server_port")
                } else TcpPreflight.Endpoint(host, port, true)
            }
            val tcp = runCatching { TcpPreflight.test(endpoint) }.getOrElse {
                TcpPreflight.Result("inconclusive", 0, it.javaClass.simpleName, it.message.orEmpty())
            }
            tcpResults.add(tcp)
            rows[index].put("tcp_check", JSONObject()
                .put("status", tcp.status)
                .put("endpoint_applicable", endpoint.applicable)
                .put("endpoint_reason", endpoint.reason)
                .put("elapsed_ms", tcp.elapsedMs)
                .put("error_type", tcp.errorType)
                .put("error_message", tcp.errorMessage))
            if (tcp.status == "failed") {
                rows[index].put("status", "failed").put("failure_stage", "tcp_preflight")
            } else rows[index].put("status", "tcp_passed")
        }

        // Stage 2: TCP survivors each receive the full sing-box node acceptance run.
        var passed = 0
        selected.forEachIndexed { index, node ->
            val row = rows[index]
            if (tcpResults[index].status == "failed") return@forEachIndexed
            onProgress("sing-box 完整测速：${index + 1}/${selected.size} · ${node.proxy["name"] ?: node.nodeId}")
            try {
                val result = probe.test(node.proxy)
                row.put("status", if (result.passed) "passed" else "failed")
                    .put("protocol", result.protocol)
                    .put("listen_port", result.listenPort)
                    .put("http_code", result.httpCode ?: JSONObject.NULL)
                    .put("failure_stage", result.failureStage ?: JSONObject.NULL)
                    .put("error", result.error ?: JSONObject.NULL)
                    .put("evidence", result.evidence)
                if (result.passed) passed++
            } catch (error: Exception) {
                row.put("status", "failed")
                    .put("failure_stage", "singbox_probe")
                    .put("error", error.message ?: error.javaClass.simpleName)
            }
        }
        rows.forEach { if (it.optString("status") == "tcp_passed") it.put("status", "failed").put("failure_stage", "not_tested") }
        val resultArray = JSONArray()
        rows.forEach { resultArray.put(it) }
        val receipt = JSONObject()
            .put("schema_version", 2)
            .put("experiment", "sing-box-full-ab")
            .put("engine", "sing-box")
            .put("status", "completed")
            .put("requested_count", nodes.size)
            .put("selected_count", selected.size)
            .put("tested_count", selected.size)
            .put("passed_count", passed)
            .put("failed_count", selected.size - passed)
            .put("tcp_preflight_completed_before_runtime", true)
            .put("application_required_passes", 3)
            .put("application_total_sites", 9)
            .put("streaming_required_yes", 1)
            .put("streaming_total_services", 6)
            .put("download_bytes", 5242880)
            .put("minimum_download_speed_bps", PhoneNodeStatusClassifier.MIN_DOWNLOAD_SPEED_BPS)
            .put("truncated", nodes.size > selected.size)
            .put("results", resultArray)
        return Outcome(nodes.size, selected.size, passed, receipt)
    }

    companion object {
        const val DEFAULT_MAX_NODES = 100
    }
}
