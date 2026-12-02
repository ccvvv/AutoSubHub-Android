package com.ccvvv.autosubhubclient.runtime

import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Crash-tolerant phone probe journal.
 * Each node result is an independent atomic file, avoiding rewriting a growing
 * 900+ node JSON document after every completion.
 */
class ProbeTaskJournal(filesDir: File) {
    private val root = File(filesDir, "probe-task-journal").apply { mkdirs() }

    @Synchronized
    fun start(taskId: String, candidateSha256: String, candidateCommit: String, total: Int, workers: Int) {
        require(total > 0)
        val now = System.currentTimeMillis()
        val directory = nodeDirectory(taskId)
        if (!directory.exists() && !directory.mkdirs()) {
            throw IllegalStateException("Cannot create probe checkpoint directory")
        }
        write(taskId, JSONObject()
            .put("schema_version", 1)
            .put("task_id", taskId)
            .put("status", "running")
            .put("candidate_sha256", candidateSha256)
            .put("candidate_commit", candidateCommit)
            .put("total", total)
            .put("workers", workers)
            .put("completed_count", 0)
            .put("created_at_epoch_ms", now)
            .put("updated_at_epoch_ms", now))
    }

    @Synchronized
    fun recordNode(taskId: String, row: JSONObject) {
        val document = read(taskId)
        check(document.optString("status") == "running") { "Probe task is not running: " + taskId }
        val nodeId = validatedNodeId(row)
        val target = File(nodeDirectory(taskId), nodeId.lowercase() + ".json")
        if (target.isFile) return
        atomicWrite(target, (JSONObject(row.toString()).toString(2) + "\n").toByteArray(Charsets.UTF_8))
        refreshCount(document, taskId, row.optInt("node_index"))
    }

    @Synchronized
    fun updateNode(taskId: String, row: JSONObject) {
        val nodeId = validatedNodeId(row)
        val target = File(nodeDirectory(taskId), nodeId.lowercase() + ".json")
        if (!target.isFile) {
            recordNode(taskId, row)
            return
        }
        atomicWrite(target, (JSONObject(row.toString()).toString(2) + "\n").toByteArray(Charsets.UTF_8))
        val document = read(taskId)
        document.put("updated_at_epoch_ms", System.currentTimeMillis())
        write(taskId, document)
    }

    @Synchronized
    fun latestResumableTaskId(): String? =
        metadataFiles().sortedByDescending { it.lastModified() }.firstNotNullOfOrNull { file ->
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
        require(document.optString("candidate_commit") == candidateCommit &&
            document.optInt("total") == total && document.optInt("workers") == workers) {
            "Candidate snapshot identity, node count, or original concurrency changed; refusing to resume this task"
        }

        val rows = JSONArray()
        val ids = HashSet<String>()
        val nodeFiles = nodeDirectory(taskId).listFiles { file -> file.isFile && file.extension == "json" }.orEmpty()
        for (file in nodeFiles) {
            val row = JSONObject(file.readText())
            val nodeId = validatedNodeId(row).lowercase()
            require(file.nameWithoutExtension.equals(nodeId, true) && ids.add(nodeId)) {
                "Saved probe checkpoint contains a mismatched or duplicate node_id"
            }
            require(row.optInt("node_index") in 1..total) {
                "Saved probe checkpoint contains an out-of-range node index"
            }
            rows.put(row)
        }
        require(rows.length() <= total) { "Saved probe checkpoint exceeds candidate node count" }
        val ordered = (0 until rows.length()).map { rows.getJSONObject(it) }.sortedBy { it.optInt("node_index") }
        val resultArray = JSONArray()
        ordered.forEach { resultArray.put(it) }

        document.put("completed_count", resultArray.length())
            .put("status", "running")
            .put("resumed_at_epoch_ms", System.currentTimeMillis())
            .put("updated_at_epoch_ms", System.currentTimeMillis())
        write(taskId, document)
        return resultArray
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
        metadataFiles().forEach { file ->
            try {
                val document = JSONObject(file.readText())
                if (document.optString("status") == "running") {
                    val now = System.currentTimeMillis()
                    document.put("status", "interrupted")
                        .put("interrupted_at_epoch_ms", now)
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
        val latest = metadataFiles().maxByOrNull { it.lastModified() }
            ?: return "尚无测速任务记录"
        return try {
            val doc = JSONObject(latest.readText())
            val status = when (doc.optString("status")) {
                "running" -> "运行中"
                "interrupted" -> "已中断（结果已保存，可继续）"
                "failed" -> "失败（已保存结果，可继续）"
                "completed" -> "已完成"
                else -> "状态未知"
            }
            val count = nodeDirectory(doc.optString("task_id"))
                .listFiles { file -> file.isFile && file.extension == "json" }.orEmpty().size
            status + "：" + count + "/" + doc.optInt("total") + " 个节点\n任务：" +
                doc.optString("task_id") + "\n快照：" + doc.optString("candidate_commit")
        } catch (_: Exception) {
            "测速任务记录损坏，原文件已保留：" + latest.name
        }
    }

    private fun validatedNodeId(row: JSONObject): String {
        val nodeId = row.optString("node_id")
        require(nodeId.matches(Regex("(?i)^[a-f0-9]{64}$"))) {
            "Invalid node_id in probe checkpoint"
        }
        return nodeId
    }

    private fun refreshCount(document: JSONObject, taskId: String, lastIndex: Int) {
        val count = nodeDirectory(taskId)
            .listFiles { file -> file.isFile && file.extension == "json" }.orEmpty().size
        document.put("completed_count", count)
            .put("last_completed_node_index", lastIndex)
            .put("updated_at_epoch_ms", System.currentTimeMillis())
        write(taskId, document)
    }

    private fun metadataFiles(): List<File> =
        root.listFiles { file -> file.isFile && file.extension == "json" }.orEmpty().toList()

    private fun read(taskId: String): JSONObject {
        val file = taskFile(taskId)
        check(file.isFile) { "Unknown probe task: " + taskId }
        return JSONObject(file.readText())
    }

    private fun write(taskId: String, document: JSONObject) {
        atomicWrite(taskFile(taskId), (document.toString(2) + "\n").toByteArray(Charsets.UTF_8))
    }

    private fun taskFile(taskId: String): File {
        require(taskId.matches(Regex("^phone-[A-Za-z0-9-]{1,120}$")))
        return File(root, taskId + ".json")
    }

    private fun nodeDirectory(taskId: String): File {
        require(taskId.matches(Regex("^phone-[A-Za-z0-9-]{1,120}$")))
        return File(root, taskId + "-nodes")
    }

    private fun atomicWrite(target: File, bytes: ByteArray) {
        val parent = target.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw IllegalStateException("Cannot create probe checkpoint directory")
        }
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
