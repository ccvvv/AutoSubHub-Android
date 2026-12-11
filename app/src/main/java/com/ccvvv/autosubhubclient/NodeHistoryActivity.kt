package com.ccvvv.autosubhubclient

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.view.View
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.ArrayAdapter
import android.widget.TextView
import org.json.JSONObject
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import java.io.File

class NodeHistoryActivity : Activity() {
    private lateinit var query: EditText
    private lateinit var results: LinearLayout
    private lateinit var receiptPicker: Spinner
    private var rows = listOf<Row>()
    private var selectedReceipt = -1
    private data class Row(val receiptIndex: Int, val text: String, val endpoint: String?)

    private data class Endpoint(val server: String?, val port: String?, val protocol: String?)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (resources.displayMetrics.density * 16).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        root.addView(TextView(this).apply { text = "历史节点查询"; textSize = 22f })
        root.addView(TextView(this).apply {
            text = "搜索本机保留的回执，可按名称、节点 ID、状态、失败阶段、任务编号、IP/域名、端口或协议查找。仅显示连接元数据，不显示认证信息。清除应用数据或卸载后删除的记录无法恢复。"
            textSize = 13f
        })
        receiptPicker = Spinner(this)
        root.addView(receiptPicker)
        query = EditText(this).apply {
            hint = "名称、ID、状态、任务编号、IP/域名、端口、协议"
            setSingleLine(true)
        }
        root.addView(query)
        results = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply { addView(results, ViewGroup.LayoutParams(-1, -2)) }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        query.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = render(s?.toString().orEmpty())
            override fun afterTextChanged(s: Editable?) {}
        })
        loadHistory()
    }

    private fun loadHistory() {
        val dirs = File(filesDir, "receipts").listFiles().orEmpty().filter { it.isDirectory && File(it, "receipt.json").isFile }.sortedByDescending { it.lastModified() }
        receiptPicker.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("全部回执") + dirs.map { it.name })
        receiptPicker.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) { selectedReceipt = -1; render(query.text.toString()) }
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) { selectedReceipt = position - 1; render(query.text.toString()) }
        }
        val found = mutableListOf<Row>()
        dirs.forEachIndexed { receiptIndex, dir ->
            val receiptFile = File(dir, "receipt.json")
            if (!receiptFile.isFile) return@forEachIndexed
            try {
                val receipt = JSONObject(receiptFile.readText())
                val namesById = readNamesById(File(dir, "receipt.manifest.json"))
                val endpointsByName = readEndpoints(File(dir, "receipt.candidate.yaml"))
                val items = receipt.optJSONArray("results") ?: return@forEachIndexed
                for (i in 0 until items.length()) {
                    val item = items.optJSONObject(i) ?: continue
                    val nodeId = item.optString("node_id", "未知")
                    val nodeName = namesById[nodeId] ?: "未能从 manifest 还原名称"
                    val endpoint = namesById[nodeId]?.let(endpointsByName::get)
                    val details = buildString {
                        append("任务：").append(dir.name).append('\n')
                        append("节点名称：").append(nodeName).append('\n')
                        append("节点 ID：").append(nodeId).append('\n')
                        append("服务器：").append(endpoint?.server ?: "未知/无法解析").append('\n')
                        append("端口：").append(endpoint?.port ?: "未知/无法解析").append('\n')
                        append("协议：").append(endpoint?.protocol ?: "未知/无法解析").append('\n')
                        append("状态：").append(item.optString("status", "未知")).append('\n')
                        val security = item.optJSONObject("security")
                        if (security != null) {
                            val label = when (security.optString("classification", "unknown")) {
                                "encrypted" -> "加密"
                                "unencrypted" -> "未加密"
                                else -> "未知"
                            }
                            append("加密分类：").append(label).append('\n')
                            val encryptionStatus = when (security.optString("encryption_status", "unknown")) {
                                "enabled" -> "当前配置已启用"
                                "not_enabled" -> "当前配置未启用"
                                else -> "未知"
                            }
                            val capability = when (security.optString("encryption_capability", "unknown")) {
                                "native_protocol", "native_cipher" -> "协议原生支持加密"
                                "optional_tls" -> "协议支持可选 TLS"
                                "optional_tls_or_reality" -> "协议支持 TLS/REALITY"
                                else -> "未知"
                            }
                            append("加密状态：").append(encryptionStatus).append('\n')
                            append("协议能力：").append(capability).append('\n')
                            append("服务端支持：").append(
                                if (security.optString("server_support") == "confirmed_by_protocol" ||
                                    security.optString("server_support") == "confirmed_by_active_config") "配置已证明支持"
                                else "尚无法确认"
                            ).append('\n')
                            append("证书校验：").append(
                                when (security.optString("certificate_verification", "unknown")) {
                                    "disabled" -> "已关闭（有中间人风险）"
                                    "enabled_or_default" -> "启用或使用默认行为"
                                    else -> "不适用或未知"
                                }
                            ).append('\n')
                            append("识别依据：").append(security.optString("reason", "无分类说明")).append('\n')
                            append("验证状态：").append(
                                if (security.optBoolean("live_verified", false)) "已实时验证" else "仅配置识别，未实时验证"
                            ).append('\n')
                        }
                        if (item.has("failure_stage")) append("失败阶段：").append(item.optString("failure_stage")).append('\n')
                        val downloadCheck = item.optJSONObject("download_check")
                        val speedGate = item.optJSONObject("speed_gate")
                        val speed = if (downloadCheck?.has("download_speed_bps") == true)
                            downloadCheck.optLong("download_speed_bps")
                        else item.optLong("download_speed_bps", -1L)
                        if (speed >= 0L) {
                            append("下载速度：").append(String.format(java.util.Locale.US, "%.1f", speed / 1000.0))
                                .append(" KB/s（门槛 500 KB/s）\n")
                        } else append("下载速度：未测速\n")
                        val verdict = speedGate?.optString("status")
                            ?: downloadCheck?.optString("status")
                            ?: "not_run"
                        append("下载测速：").append(
                            if (verdict == "passed") "通过"
                            else if (verdict == "failed" || verdict in setOf("timeout", "connection_failed", "dns_failed", "tls_failed", "incomplete")) "失败"
                            else "未执行（前置检查未通过）"
                        ).append('\n')
                        if (downloadCheck?.optBoolean("boundary_recheck_used", false) == true) {
                            append("边界复测：已追加 1 秒采样\n")
                        }
                        append("诊断：").append(item.toString(2))
                    }
                    found += Row(receiptIndex, details, endpoint?.takeIf { !it.server.isNullOrBlank() && !it.port.isNullOrBlank() }?.let { "${it.server}:${it.port}" })
                }
            } catch (_: Exception) {
                found += Row(receiptIndex, "任务：${dir.name}\n回执读取失败（文件可能不完整）", null)
            }
        }
        rows = found
        render(query.text.toString())
    }

    private fun readNamesById(manifestFile: File): Map<String, String> {
        if (!manifestFile.isFile) return emptyMap()
        val nodes = JSONObject(manifestFile.readText()).optJSONArray("nodes") ?: return emptyMap()
        val names = HashMap<String, String>()
        for (i in 0 until nodes.length()) {
            val node = nodes.optJSONObject(i) ?: continue
            val id = node.optString("node_id").takeIf { it.isNotBlank() } ?: continue
            val name = node.optString("name").takeIf { it.isNotBlank() } ?: continue
            names[id] = name
        }
        return names
    }

    // Parse the candidate with the same YAML library used by the probe engine.
    // Read only non-secret endpoint metadata; never copy credentials into history.
    private fun readEndpoints(file: File): Map<String, Endpoint> {
        if (!file.isFile) return emptyMap()
        return try {
            val options = LoaderOptions().apply {
                maxAliasesForCollections = 50
                codePointLimit = 5 * 1024 * 1024
            }
            val root = Yaml(SafeConstructor(options)).load<Any?>(file.readText()) as? Map<*, *>
                ?: return emptyMap()
            val proxies = root["proxies"] as? List<*> ?: return emptyMap()
            val output = HashMap<String, Endpoint>()
            for (entry in proxies) {
                val proxy = entry as? Map<*, *> ?: continue
                val name = proxy["name"]?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val server = proxy["server"]?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                val port = when (val rawPort = proxy["port"]) {
                    is Number -> rawPort.toInt().toString()
                    null -> null
                    else -> rawPort.toString().trim().takeIf { it.isNotEmpty() }
                }
                val protocol = proxy["type"]?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                if (server != null || port != null || protocol != null) {
                    output[name] = Endpoint(server, port, protocol)
                }
            }
            output
        } catch (_: Exception) {
            // Keep history readable even if an old or malformed candidate cannot be parsed.
            emptyMap()
        }
    }

    private fun render(term: String) {
        val scoped = if (selectedReceipt < 0) rows else rows.filter { it.receiptIndex == selectedReceipt }
        val filtered = if (term.isBlank()) scoped else scoped.filter { it.text.contains(term.trim(), ignoreCase = true) }
        results.removeAllViews()
        results.addView(TextView(this).apply {
            text = "找到 ${filtered.size} 条 / 当前回执范围共 ${scoped.size} 条历史节点记录"
            textSize = 14f
            setPadding(0, 12, 0, 12)
        })
        if (filtered.isEmpty()) {
            results.addView(TextView(this).apply { text = "没有匹配记录"; setPadding(0, 12, 0, 12) })
            return
        }
        filtered.take(500).forEach { row ->
            val card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(12, 12, 12, 12) }
            row.endpoint?.let { endpoint ->
                card.addView(Button(this).apply {
                    text = "复制服务器:端口（$endpoint）"
                    setOnClickListener {
                        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText("节点端点", endpoint))
                        text = "已复制：$endpoint"
                    }
                })
            }
            card.addView(Button(this).apply {
                text = "复制完整回执信息"
                setOnClickListener {
                    val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("节点回执信息", row.text))
                    text = "已复制完整回执信息"
                }
            })
            card.addView(TextView(this).apply { text = row.text; textSize = 13f })
            results.addView(card, LinearLayout.LayoutParams(-1, -2))
            results.addView(View(this), LinearLayout.LayoutParams(-1, 1))
        }
    }
}
