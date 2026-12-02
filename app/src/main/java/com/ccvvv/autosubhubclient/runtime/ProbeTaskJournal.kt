package com.ccvvv.autosubhubclient.runtime

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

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
            "$"+"status：$"+"{doc.optInt("completed_count")}/$"+"{doc.optInt("total")} 个节点\n任务：$"+"{doc.optString("task_id")}\n快照：$"+"{doc.optString("candidate_commit")}"
        } catch (_: Exception) {
            "测速任务记录损坏，原文件已保留：$"+"{latest.name}"
        }
    }

    private fun read(taskId: String): JSONObject {
        val file = taskFile(taskId)
        check(file.isFile) { "Unknown probe task: $"+"taskId" }
        return JSONObject(file.readText())
    }

    private fun write(taskId: String, document: JSONObject) {
        atomicWrite(taskFile(taskId), (document.toString(2) + "\n").toByteArray(Charsets.UTF_8))
    }

    private fun taskFile(taskId: String): File {
        require(taskId.matches(Regex("^phone-[A-Za-z0-9-]{1,120}$")))
        return File(root, "$"+"taskId.json")
    }

    private fun atomicWrite(target: File, bytes: ByteArray) {
        val temporary = File(target.parentFile, target.name + ".tmp")
        FileOutputStream(temporary).use { output ->
            output.write(bytes)
            output.fd.sync()
        }
        if (target.exists() && !target.delete()) throw IllegalStateException("Cannot replace probe journal")
        if (!temporary.renameTo(target)) throw IllegalStateException("Cannot commit probe journal")
    }
}
