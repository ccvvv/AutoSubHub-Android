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
            text = "仅搜索本机仍保留的测速回执；卸载或清除应用数据后删除的记录无法恢复。"
            textSize = 13f
        })
        query = EditText(this).apply {
            hint = "搜索节点名称、IP、端口、协议、状态或任务编号"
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
                val items = receipt.optJSONArray("results") ?: return@forEach
                for (i in 0 until items.length()) {
                    val item = items.optJSONObject(i) ?: continue
                    val detail = buildString {
                        append("任务：").append(dir.name).append('\n')
                        append("节点 ID：").append(item.optString("node_id", "未知")).append('\n')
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

    private fun render(term: String) {
        val filtered = if (term.isBlank()) rows else rows.filter { it.contains(term.trim(), ignoreCase = true) }
        results.text = "找到 ${filtered.size} 条 / 共 ${rows.size} 条历史节点记录\n\n" +
            (filtered.take(500).joinToString("\n\n--------------------\n\n").ifEmpty { "没有匹配记录" })
    }
}
