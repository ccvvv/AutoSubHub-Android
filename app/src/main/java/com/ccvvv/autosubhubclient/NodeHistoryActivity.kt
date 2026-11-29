package com.ccvvv.autosubhubclient

import android.app.Activity
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import java.io.File

class NodeHistoryActivity : Activity() {
    private lateinit var query: EditText
    private lateinit var results: TextView
    private var rows = listOf<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (resources.displayMetrics.density * 16).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        root.addView(TextView(this).apply {
            text = "历史节点查询"
            textSize = 22f
        })
        root.addView(TextView(this).apply {
            text = "搜索本机保留的回执，可按节点名称、节点 ID、状态、失败阶段或任务编号查找。IP、端口和协议暂不支持。清除应用数据或卸载后删除的记录无法恢复。"
            textSize = 13f
        })
        query = EditText(this).apply {
            hint = "节点名称、节点 ID、状态、失败阶段、任务编号"
            setSingleLine(true)
        }
        root.addView(query)
        results = TextView(this).apply { textSize = 14f }
        val scroll = ScrollView(this).apply {
            addView(results, ViewGroup.LayoutParams(-1, -2))
        }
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
        val dirs = File(filesDir, "receipts").listFiles().orEmpty().filter { it.isDirectory }
        val found = mutableListOf<String>()
        dirs.sortedByDescending { it.lastModified() }.forEach { dir ->
            val receiptFile = File(dir, "receipt.json")
            if (!receiptFile.isFile) return@forEach
            try {
                val receipt = JSONObject(receiptFile.readText())
                val namesById = readNamesById(File(dir, "receipt.manifest.json"))
                val items = receipt.optJSONArray("results") ?: return@forEach
                for (i in 0 until items.length()) {
                    val item = items.optJSONObject(i) ?: continue
                    val nodeId = item.optString("node_id", "未知")
                    val nodeName = namesById[nodeId] ?: "未能从 manifest 还原名称"
                    val detail = buildString {
                        append("任务：").append(dir.name).append('\n')
                        append("节点名称：").append(nodeName).append('\n')
                        append("节点 ID：").append(nodeId).append('\n')
                        append("状态：").append(item.optString("status", "未知")).append('\n')
                        if (item.has("failure_stage")) append("失败阶段：").append(item.optString("failure_stage")).append('\n')
                        if (item.has("download_speed_bps")) append("下载速度：").append(item.optLong("download_speed_bps")).append(" B/s\n")
                        append("诊断：").append(item.toString(2))
                    }
                    found += detail
                }
            } catch (_: Exception) {
                found += "任务：${dir.name}\n回执读取失败（文件可能不完整）"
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

    private fun render(term: String) {
        val filtered = if (term.isBlank()) rows else rows.filter { it.contains(term.trim(), ignoreCase = true) }
        results.text = "找到 ${filtered.size} 条 / 共 ${rows.size} 条历史节点记录\n\n" +
            (filtered.take(500).joinToString("\n\n--------------------\n\n").ifEmpty { "没有匹配记录" })
    }
}
