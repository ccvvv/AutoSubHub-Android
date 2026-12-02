package com.ccvvv.autosubhubclient.runtime

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import android.util.AtomicFile

/** Crash-tolerant local journal. Each completed node is atomically persisted. */
class ProbeTaskJournal(filesDir: File) {
    private val root = File(filesDir, "probe-task-journal").apply { mkdirs() }

    @Synchronized
    fun start(taskId: String, candidateSha256: String, candidateCommit: String, total: Int, workers: Int) {
        require(total > 0)
        val now = System.currentTimeMillis()
        write(taskId, JSONObject()
            .put("schema_version", 1).put("task_id", taskId).put("status", "running")
            .put("candidate_sha256", candidateSha256).put("candidate_commit", candidateCommit)
            .put("total", total).put("workers", workers).put("completed_count", 0)
            .put("completed_node_ids", JSONArray()).put("results", JSONArray())
            .put("created_at_epoch_ms", now).put("updated_at_epoch_ms", now))
    }

    @Synchronized
    fun recordNode(taskId: String, row: JSONObject) {
        val document = read(taskId)
        check(document.optString("status") == "running") { "Probe task is not running: $taskId" }
        val nodeId = row.optString("node_id")
        require(nodeId.matches(Regex("(?i)^[a-f0-9]{64}$"))) { "Invalid node_id in probe checkpoint" }
        val results = document.optJSONArray("results") ?: JSONArray()
        val ids = document.optJSONArray("completed_node_ids") ?: JSONArray()
        if ((0 until ids.length()).any { ids.optString(it) == nodeId }) return
        results.put(JSONObject(row.toString()))
        ids.put(nodeId)
        document.put("results", results).put("completed_node_ids", ids)
            .put("completed_count", results.length())
            .put("last_completed_node_index", row.optInt("node_index"))
            .put("updated_at_epoch_ms", System.currentTimeMillis())
        write(taskId, document)
    }

    @Synchronized
    fun updateNode(taskId: String, row: JSONObject) {
        val document = read(taskId)
        val nodeId = row.optString("node_id")
        val results = document.optJSONArray("results") ?: JSONArray()
        for (i in 0 until results.length()) {
            if (results.getJSONObject(i).optString("node_id") == nodeId) {
                results.put(i, JSONObject(row.toString()))
                document.put("results", results).put("updated_at_epoch_ms", System.currentTimeMillis())
                write(taskId, document)
                return
            }
        }
        recordNode(taskId, row)
    }

    @Synchronized
    fun latestResumableTaskId(): String? =
        root.listFiles { file -> file.isFile && file.extension == "json" }.orEmpty()
            .sortedByDescending { it.lastModified() }
            .firstNotNullOfOrNull { file ->
                try {
                    val document = JSONObject(file.readText())
                    if (document.optString("status") in setOf("interrupted", "failed")) {
                        document.optString("task_id").takeIf { it.isNotBlank() }
                    } else null
                } catch (_: Exception) { null }
            }

    @Synchronized
    fun resume(taskId: String, candidateSha256: String, candidateCommit: String, total: Int, workers: Int): JSONArray {
        val document = read(taskId)
        require(document.optString("status") in setOf("interrupted", "failed")) {
            "Only interrupted or failed probe tasks can be resumed"
        }
        require(document.optString("candidate_sha256").equals(candidateSha256, true)) {
            "Candidate snapshot SHA changed; refusing to resume this task"
        }
        require(document.optString("candidate_commit") == candidateCommit && document.optInt("total") == total && document.optInt("workers") == workers) {
            "Candidate snapshot identity or node count changed; refusing to resume this task"
        }
        val results = document.optJSONArray("results") ?: JSONArray()
        val ids = HashSet<String>()
        for (i in 0 until results.length()) {
            val row = results.getJSONObject(i)
            val nodeId = row.optString("node_id")
            require(nodeId.matches(Regex("(?i)^[a-f0-9]{64}$")) && ids.add(nodeId)) {
                "Saved probe checkpoint contains an invalid or duplicate node_id"
            }
            require(row.optInt("node_index") in 1..total) {
                "Saved probe checkpoint contains an out-of-range node index"
            }
        }
        require(results.length() <= total) { "Saved probe checkpoint exceeds candidate node count" }
        val savedIds = document.optJSONArray("completed_node_ids") ?: JSONArray()
        val savedIdSet = (0 until savedIds.length()).map { savedIds.optString(it) }.toSet()
        require(savedIds.length() == ids.size && savedIdSet.size == savedIds.length() && savedIdSet == ids) {
            "Saved probe checkpoint node index does not match its result records"
        }
        document.put("status", "running").put("resumed_at_epoch_ms", System.currentTimeMillis())
            .put("updated_at_epoch_ms", System.currentTimeMillis())
        write(taskId, document)
        return JSONArray(results.toString())
    }

    @Synchronized
    fun finish(taskId: String, status: String, error: String? = null) {
        require(status in setOf("completed", "failed", "interrupted"))
        val document = read(taskId)
        document.put("status", status).put("updated_at_epoch_ms", System.currentTimeMillis())
        if (error.isNullOrBlank()) document.remove("error") else document.put("error", error.take(1000))
        write(taskId, document)
    }

    @Synchronized
    fun markRunningTasksInterrupted() {
        root.listFiles { file -> file.isFile && file.extension == "json" }.orEmpty().forEach { file ->
            try {
                val document = JSONObject(file.readText())
                if (document.optString("status") == "running") {
                    val now = System.currentTimeMillis()
                    document.put("status", "interrupted").put("interrupted_at_epoch_ms", now)
                        .put("updated_at_epoch_ms", now)
                    atomicWrite(file, (document.toString(2) + "\n").toByteArray(Charsets.UTF_8))
                }
            } catch (_: Exception) {
                // Preserve malformed evidence; never overwrite a damaged journal.
            }
        }
    }

    @Synchronized
    fun latestSummary(): String {
        val latest = root.listFiles { file -> file.isFile && file.extension == "json" }.orEmpty()
            .maxByOrNull { it.lastModified() } ?: return "尚无测速任务记录"
        return try {
            val doc = JSONObject(latest.readText())
            val status = when (doc.optString("status")) {
                "running" -> "运行中"
                "interrupted" -> "已中断（结果已保存）"
                "failed" -> "失败"
                "completed" -> "已完成"
                else -> "状态未知"
            }
            "$status：${doc.optInt("completed_count")}/${doc.optInt("total")} 个节点\n任务：${doc.optString("task_id")}\n快照：${doc.optString("candidate_commit")}"
        } catch (_: Exception) {
            "测速任务记录损坏，原文件已保留：${latest.name}"
        }
    }

    private fun read(taskId: String): JSONObject {
        val file = taskFile(taskId)
        check(file.isFile) { "Unknown probe task: $taskId" }
        return JSONObject(file.readText())
    }

    private fun write(taskId: String, document: JSONObject) {
        atomicWrite(taskFile(taskId), (document.toString(2) + "\n").toByteArray(Charsets.UTF_8))
    }

    private fun taskFile(taskId: String): File {
        require(taskId.matches(Regex("^phone-[A-Za-z0-9-]{1,120}$")))
        return File(root, "$taskId.json")
    }

    private fun atomicWrite(target: File, bytes: ByteArray) {
        val atomic = AtomicFile(target)
        val output = atomic.startWrite()
        try {
            output.write(bytes)
            atomic.finishWrite(output)
        } catch (error: Exception) {
            atomic.failWrite(output)
            throw error
        }
    }
}
