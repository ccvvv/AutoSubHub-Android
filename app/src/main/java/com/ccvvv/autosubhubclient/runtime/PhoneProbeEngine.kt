package com.ccvvv.autosubhubclient.runtime

import com.ccvvv.autosubhubclient.backend.CandidateSubscriptionBundle
import com.ccvvv.autosubhubclient.backend.NodeIdentity
import org.json.JSONArray
import org.json.JSONObject
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import java.net.URL
import android.util.Log
import android.content.Context
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

/** Native phone probe with sequential sing-box, application, streaming and transfer gates. */
class PhoneProbeEngine(private val appContext: Context, private val filesDir: File) {
    data class Outcome(val taskId: String, val receiptFile: File, val tested: Int,
        val total: Int, val passed: Int, val status: String)

    fun run(
        bundle: CandidateSubscriptionBundle,
        workers: Int,
        tcpWorkers: Int = DEFAULT_TCP_WORKERS,
        skipTcpPreflight: Boolean = false,
        tcpResults: Map<String, JSONObject> = emptyMap(),
        skipBatchWrapper: Boolean = false,
        stageOnly: String? = null,
        priorRows: Map<String, JSONObject> = emptyMap(),
        progressTargetIds: Set<String> = emptySet(),
        onProgress: (String) -> Unit = {}
    ): Outcome {
        require(workers in 1..PhoneProbeStagePolicy.LIGHTWEIGHT_STAGE_WORKERS)
        require(tcpWorkers in 1..MAX_TCP_WORKERS)
        val runtimeWorkers = maxOf(workers, DOWNLOAD_PREFILTER_WORKERS, NETWORK_QUALITY_WORKERS)
        if (bundle.candidateCount > BATCH_SIZE && !skipBatchWrapper) {
            val memoryDiagnostics = ProbeMemoryDiagnostics { line -> onProgress(line) }
            val originalHash = sha256(bundle.candidateFile)
            memoryDiagnostics.mark("候选文件流式 SHA-256 完成", bundle.candidateCount)
            require(originalHash.equals(bundle.candidateSha256, true)) { "候选订阅 SHA-256 不匹配" }
            memoryDiagnostics.start(bundle.candidateCount)
            val manifestRoot = File(filesDir, "probe-manifest-work/$originalHash")
            val manifestStore = try {
                StreamingManifestNodeStore.parse(bundle.manifestFile, manifestRoot) { count ->
                    if (count % 500 == 0) memoryDiagnostics.mark("Manifest 节点流式解析", count)
                }
            } catch (error: Throwable) {
                memoryDiagnostics.finish("Manifest 流式解析失败", 0)
                manifestRoot.deleteRecursively()
                throw error
            }
            val allNodes = manifestStore
            if (allNodes.length() != bundle.candidateCount) {
                allNodes.close()
                manifestRoot.deleteRecursively()
                memoryDiagnostics.finish("Manifest 节点数量不匹配", allNodes.length())
                error("候选节点数量与 manifest 不一致")
            }
            memoryDiagnostics.mark("Manifest 流式解析完成", allNodes.length())
            val parseRoot = File(filesDir, "probe-parse-work/$originalHash")
            val proxyStore = try {
                StreamingClashProxyStore.parse(bundle.candidateFile, parseRoot) { count ->
                    if (count % 500 == 0) memoryDiagnostics.mark("YAML 事件解析并暂存", count)
                }
            } catch (error: Throwable) {
                memoryDiagnostics.finish("YAML 流式解析失败", 0)
                parseRoot.deleteRecursively()
                allNodes.close()
                manifestRoot.deleteRecursively()
                throw error
            }
            var batchWorkRoot: File? = null
            try {
            memoryDiagnostics.mark("YAML 流式解析完成", proxyStore.orderedNames.size)
            require(proxyStore.orderedNames.size == bundle.candidateCount) { "候选 YAML 节点数量与任务数量不一致" }
            val batchRanges = (0 until allNodes.length()).toList().chunked(BATCH_SIZE)
            val checkpointRoot = File(filesDir, "probe-batch-checkpoints/$originalHash")
            val checkpointFile = File(checkpointRoot, "checkpoint.json")
            val existingCheckpoint = if (checkpointFile.isFile) {
                runCatching { JSONObject(checkpointFile.readText()) }.getOrNull()
            } else null
            val reusableCheckpoint = existingCheckpoint != null &&
                existingCheckpoint.optInt("checkpoint_version", -1) == 3 &&
                existingCheckpoint.optString("candidate_sha256") == originalHash &&
                existingCheckpoint.optString("candidate_commit") == bundle.candidateCommit &&
                existingCheckpoint.optInt("candidate_count", -1) == bundle.candidateCount &&
                existingCheckpoint.optInt("batch_size", -1) == BATCH_SIZE
            if (!reusableCheckpoint) checkpointRoot.deleteRecursively()
            check(checkpointRoot.mkdirs() || checkpointRoot.isDirectory) { "无法创建分批断点目录" }
            val checkpoint = if (reusableCheckpoint) existingCheckpoint!! else JSONObject()
                .put("checkpoint_version", 3)
                .put("candidate_sha256", originalHash)
                .put("candidate_commit", bundle.candidateCommit)
                .put("candidate_count", bundle.candidateCount)
                .put("batch_size", BATCH_SIZE)
                .put("task_id", "phone-" + UUID.randomUUID().toString())
                .put("completed_batches", JSONArray())
            val task = checkpoint.optString("task_id")
            val completedBatches = mutableSetOf<Int>()
            checkpoint.optJSONArray("completed_batches")?.let { saved ->
                for (i in 0 until saved.length()) {
                    val number = saved.optInt(i, -1)
                    if (number in 1..batchRanges.size && File(checkpointRoot, "batch-$number.json").isFile) {
                        completedBatches.add(number)
                    }
                }
            }
            val completedReceiptFile = File(filesDir, "receipts/$task/receipt.json")
            if (completedReceiptFile.isFile &&
                File(completedReceiptFile.parentFile, "receipt.candidate.yaml").isFile &&
                File(completedReceiptFile.parentFile, "receipt.manifest.json").isFile) {
                val completedReceipt = JSONObject(completedReceiptFile.readText())
                if (completedReceipt.optString("candidate_sha256") == originalHash) {
                    val summary = completedReceipt.optJSONObject("summary") ?: JSONObject()
                    checkpointRoot.deleteRecursively()
                    return Outcome(task, completedReceiptFile,
                        summary.optInt("tested"), summary.optInt("total"),
                        summary.optInt("passed"), "completed")
                }
            }
            val batchRoot = File(filesDir, "probe-batch-work/$task").apply { mkdirs() }
            batchWorkRoot = batchRoot
            val nodeIndexByName = allNodes.names.withIndex().associate { it.value to it.index }
            require(nodeIndexByName.size == allNodes.length()) { "manifest 节点名称规范化后重复" }
            val dependencyByName = proxyStore.dependencyByName
            val manifestNames = allNodes.names
            require(manifestNames.all { proxyStore.containsName(it) }) { "Manifest 与 YAML 节点身份集合不一致" }
            memoryDiagnostics.mark("节点身份与依赖索引构建完成", proxyStore.orderedNames.size)
                // GLOBAL STAGE A: all TCP batches must finish before any sing-box runtime starts.
                val tcpRowsById = LinkedHashMap<String, JSONObject>()
                var tcpStageCompleted = 0
                batchRanges.forEachIndexed { batchIndex, indexes ->
                    val batchNumber = batchIndex + 1
                    val tcpFile = File(checkpointRoot, "tcp-batch-$batchNumber.json")
                    val savedTcp = if (tcpFile.isFile) runCatching { JSONArray(tcpFile.readText()) }.getOrNull() else null
                    if (savedTcp != null && savedTcp.length() == indexes.size) {
                        for (i in 0 until savedTcp.length()) { val row = savedTcp.getJSONObject(i); tcpRowsById[row.getString("node_id")] = row }
                        tcpStageCompleted += indexes.size
                        onProgress("TCP 阶段第 " + batchNumber + "/" + batchRanges.size + " 批从断点恢复；批次进度 " + indexes.size + "/" + indexes.size + "；阶段累计 " + tcpStageCompleted + "/" + allNodes.length())
                        return@forEachIndexed
                    }
                    val targetNames = indexes.map { allNodes.nodeName(it) }
                    val includedIndexes = LinkedHashSet<Int>()
                    val dependencyQueue = java.util.ArrayDeque<String>()
                    targetNames.forEach { dependencyQueue.addLast(it) }
                    while (dependencyQueue.isNotEmpty()) {
                        val name = dependencyQueue.removeFirst()
                        val index = nodeIndexByName[name] ?: error("节点 " + name + " 引用了不在 manifest 中的 dialer-proxy")
                        if (includedIndexes.add(index)) { val dep = dependencyByName[name].orEmpty(); if (dep.isNotBlank()) dependencyQueue.addLast(dep) }
                    }
                    val includedNames = includedIndexes.sorted().map { allNodes.nodeName(it) }
                    val batchBytes = proxyStore.dumpBatchYaml(includedNames)
                    val batchCandidate = File(batchRoot, "tcp-candidate-" + batchNumber + ".yaml")
                    val batchManifestFile = File(batchRoot, "tcp-manifest-" + batchNumber + ".json")
                    batchCandidate.writeBytes(batchBytes)
                    val batchManifest = allNodes.subsetManifest(includedIndexes.sorted())
                    batchManifestFile.writeText(batchManifest.toString())
                    val batchNames = includedIndexes.sorted().map { allNodes.nodeName(it) }
                    val records = CandidateProxyValidator.parseAndMatch(String(batchBytes, Charsets.UTF_8), batchNames)
                    val endpoints = TcpPreflight.endpoints(records)
                    val tcpPool = Executors.newFixedThreadPool(minOf(tcpWorkers, targetNames.size))
                    val tcpBatchCompleted = java.util.concurrent.atomic.AtomicInteger(0)
                    val tcpBatchRows = try {
                        targetNames.map { name ->
                            val queuedAt = System.nanoTime()
                            tcpPool.submit(Callable {
                            val queueWaitMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - queuedAt)
                            val nodeId = allNodes.nodeId(nodeIndexByName.getValue(name))
                            val endpoint = endpoints[name] ?: error("找不到节点 TCP 端点：" + name)
                            val result = TcpPreflight.test(endpoint)
                            val passed = result.status != "failed"
                            val tcpRow = JSONObject().put("node_id", nodeId).put("status", if (passed) "tcp_passed" else "failed")
                                .put("failure_stage", if (passed) JSONObject.NULL else "tcp_preflight")
                                .put("tcp_check", JSONObject().put("status", result.status).put("endpoint_applicable", endpoint.applicable)
                                    .put("endpoint_reason", endpoint.reason).put("elapsed_ms", result.elapsedMs)
                                    .put("error_type", result.errorType).put("error_message", result.errorMessage)
                                    .put("dns_elapsed_ms", result.dnsElapsedMs)
                                    .put("dns_queue_wait_ms", result.dnsQueueWaitMs)
                                    .put("dns_resolve_ms", result.dnsResolveMs)
                                    .put("connect_elapsed_ms", result.connectElapsedMs)
                                    .put("attempt_count", result.attemptCount)
                                    .put("queue_wait_ms", queueWaitMs)
                                    .put("runtime_metrics", JSONObject(TcpPreflight.runtimeMetrics())))
                            val done = tcpBatchCompleted.incrementAndGet()
                            val stageDone = (tcpStageCompleted + done).coerceAtMost(allNodes.length())
                            val percent = stageDone * 100 / allNodes.length()
                            onProgress("正在测速:TCP / $name\n第 $batchNumber/${batchRanges.size} 批 · 批次进度 $done/${indexes.size}\n阶段累计 $stageDone/${allNodes.length()}\n阶段进度 $percent%")
                            tcpRow
                        }) }.map { it.get() }
                    } finally { stopExecutor(tcpPool) }
                    val byId = tcpBatchRows.associateBy { it.getString("node_id") }
                    val ordered = JSONArray()
                    indexes.forEach { index ->
                        val id = allNodes.nodeId(index)
                        val row = byId[id] ?: error("TCP 阶段回执缺少节点：" + id)
                        ordered.put(row); tcpRowsById[id] = row
                    }
                    atomicWrite(tcpFile, ordered.toString().toByteArray(Charsets.UTF_8))
                    tcpStageCompleted += indexes.size
                    batchCandidate.delete(); batchManifestFile.delete()
                    onProgress("TCP 阶段第 " + batchNumber + "/" + batchRanges.size + " 批完成；批次进度 " + indexes.size + "/" + indexes.size + "；阶段累计 " + tcpStageCompleted + "/" + allNodes.length())
                }
                require(tcpRowsById.size == bundle.candidateCount) { "全局 TCP 阶段回执不完整：" + tcpRowsById.size + "/" + bundle.candidateCount }
                checkpoint.put("completed_tcp_batches", JSONArray((1..batchRanges.size).toList()))
                atomicWrite(checkpointFile, (checkpoint.toString(2) + "\n").toByteArray(Charsets.UTF_8))
                val tcpInfoByName = (0 until allNodes.length()).associate { index ->
                    allNodes.nodeName(index) to (tcpRowsById[allNodes.nodeId(index)]?.optJSONObject("tcp_check") ?: JSONObject())
                }
                val stageDefinitions = listOf(
                    Triple("singbox_proxy", "tcp_passed", "singbox_passed"),
                    Triple("application", "singbox_passed", "application_passed"),
                    Triple("streaming", "application_passed", "streaming_passed"),
                    Triple("download_prefilter", "streaming_passed", "prefilter_passed"),
                    Triple("network_quality", "prefilter_passed", "passed")
                )
                var stageRowsById = LinkedHashMap<String, JSONObject>().apply { putAll(tcpRowsById) }
                stageDefinitions.forEach { (stageKey, requiredStatus, passedStatus) ->
                    val stageIndexes = (0 until allNodes.length()).filter { index ->
                        val id = allNodes.nodeId(index)
                        stageRowsById[id]?.optString("status") == requiredStatus
                    }
                    val stageRanges = stageIndexes.chunked(BATCH_SIZE)
                    onProgress("阶段开始：${stageKey}；待测 ${stageIndexes.size} 个节点，分为 ${stageRanges.size} 批")
                    var stageCompleted = 0
                    stageRanges.forEachIndexed { batchIndex, indexes ->
                        val batchNumber = batchIndex + 1
                        val batchNames = indexes.map { allNodes.nodeName(it) }
                        val selectedIds = indexes.map { allNodes.nodeId(it) }.toSet()
                        val stageFile = File(checkpointRoot, "${stageKey}-batch-${batchNumber}.json")
                        val savedStage = if (stageFile.isFile) runCatching { JSONObject(stageFile.readText()) }.getOrNull() else null
                        val savedTargets = savedStage?.optJSONArray("target_node_ids")
                        val savedRows = savedStage?.optJSONArray("results")
                        val savedTargetSet = savedTargets?.let { array ->
                            (0 until array.length()).map { array.getString(it) }.toSet()
                        }.orEmpty()
                        val savedRowsById = LinkedHashMap<String, JSONObject>()
                        if (savedRows != null) {
                            for (i in 0 until savedRows.length()) {
                                val row = savedRows.getJSONObject(i)
                                savedRowsById[row.getString("node_id")] = row
                            }
                        }
                        if (savedTargetSet == selectedIds && selectedIds.all { savedRowsById.containsKey(it) }) {
                            selectedIds.forEach { id -> stageRowsById[id] = savedRowsById.getValue(id) }
                            stageCompleted += indexes.size
                            onProgress("阶段 ${stageKey}：第 ${batchNumber}/${stageRanges.size} 批从断点恢复；批次进度 ${indexes.size}/${indexes.size}；阶段累计 ${stageCompleted}/${stageIndexes.size}；阶段累计 ${stageIndexes.size}/${stageIndexes.size}")
                            return@forEachIndexed
                        }

                        // Keep dialer-proxy dependencies in the batch config, while only
                        // the owning target IDs count toward this stage's completion total.
                        val includedIndexes = LinkedHashSet<Int>()
                        val dependencyQueue = java.util.ArrayDeque<String>()
                        batchNames.forEach { dependencyQueue.addLast(it) }
                        while (dependencyQueue.isNotEmpty()) {
                            val name = dependencyQueue.removeFirst()
                            val index = nodeIndexByName[name] ?: error("节点 ${name} 引用了不在 manifest 中的 dialer-proxy")
                            if (includedIndexes.add(index)) {
                                val dependency = dependencyByName[name].orEmpty()
                                if (dependency.isNotBlank()) dependencyQueue.addLast(dependency)
                            }
                        }
                        val includedNames = includedIndexes.sorted().map { allNodes.nodeName(it) }
                        val batchBytes = proxyStore.dumpBatchYaml(includedNames)
                        val batchCandidate = File(batchRoot, "${stageKey}-candidate-${batchNumber}.yaml")
                        val batchManifestFile = File(batchRoot, "${stageKey}-manifest-${batchNumber}.json")
                        batchCandidate.writeBytes(batchBytes)
                        val batchManifest = allNodes.subsetManifest(includedIndexes.sorted())
                        batchManifestFile.writeText(batchManifest.toString())
                        val batchBundle = CandidateSubscriptionBundle(
                            bundle.candidateCommit, batchCandidate, batchManifestFile,
                            sha256(batchBytes), batchBytes.size, includedIndexes.size
                        )
                        val priorById = includedNames.associate { name ->
                            val id = allNodes.nodeId(nodeIndexByName.getValue(name))
                            id to (stageRowsById[id] ?: tcpRowsById[id] ?: JSONObject().put("node_id", id).put("status", "tcp_passed"))
                        }
                        val runtimeTcpInfo = includedNames.associateWith { name ->
                            priorById[allNodes.nodeId(nodeIndexByName.getValue(name))]
                                ?.optJSONObject("tcp_check") ?: JSONObject()
                        }
                        onProgress("阶段 ${stageKey}：准备第 ${batchNumber}/${stageRanges.size} 批（${indexes.size} 个目标，含 ${includedIndexes.size - indexes.size} 个链式依赖）")
                        val batchCompletedProgress = java.util.concurrent.atomic.AtomicInteger(0)
                        val outcome = run(
                            batchBundle, workers, tcpWorkers,
                            skipTcpPreflight = true,
                            tcpResults = runtimeTcpInfo,
                            skipBatchWrapper = true,
                            stageOnly = stageKey,
                            priorRows = priorById,
                            progressTargetIds = selectedIds
                        ) { message ->
                            // Progress callbacks also carry ordinary per-node Network Quality
                            // logs. Those messages have no counter and must never reset it.
                            // Keep the highest reported completion count for this batch.
                            val localDone = Regex("""批次进度 (\d+)/(\d+)""").find(message)
                            val reportedDoneInBatch = localDone?.groupValues?.get(1)?.toIntOrNull()
                            if (reportedDoneInBatch != null) {
                                batchCompletedProgress.updateAndGet { previous ->
                                    maxOf(previous, reportedDoneInBatch.coerceIn(0, indexes.size))
                                }
                            }
                            if (message.startsWith("正在测速:")) {
                                val doneInBatch = batchCompletedProgress.get().coerceIn(0, indexes.size)
                                val completedOverall = (stageCompleted + doneInBatch).coerceIn(0, stageIndexes.size)
                                val overallPercent = if (stageIndexes.isEmpty()) 100 else completedOverall * 100 / stageIndexes.size
                                val detailLines = message.lines().filterNot {
                                    it.startsWith("批次进度 ") || it.startsWith("阶段累计 ") || it.startsWith("阶段进度 ")
                                }
                                onProgress(detailLines.joinToString("\n") + "\n" +
                                    "第 ${batchNumber}/${stageRanges.size} 批 · 批次进度 ${doneInBatch}/${indexes.size}\n" +
                                    "阶段累计 ${completedOverall}/${stageIndexes.size}\n阶段进度 ${overallPercent}%")
                            } else {
                                // Raw Network Quality diagnostics update the log only. Do not
                                // manufacture a stage/node progress event from a diagnostic line.
                                onProgress(message)
                            }
                        }
                        val batchReceipt = JSONObject(outcome.receiptFile.readText())
                        val batchRows = batchReceipt.getJSONArray("results")
                        val allBatchRows = JSONArray()
                        for (rowIndex in 0 until batchRows.length()) {
                            val row = batchRows.getJSONObject(rowIndex)
                            allBatchRows.put(row)
                            val rowId = row.getString("node_id")
                            if (rowId in selectedIds) stageRowsById[rowId] = row
                        }
                        val returnedTargets = selectedIds.count { targetId ->
                            (0 until allBatchRows.length()).any { allBatchRows.getJSONObject(it).optString("node_id") == targetId }
                        }
                        require(returnedTargets == indexes.size) {
                            "阶段 ${stageKey} 第 ${batchNumber} 批回执覆盖不完整：${returnedTargets}/${indexes.size}"
                        }
                        val checkpointEntry = JSONObject()
                            .put("stage", stageKey)
                            .put("target_node_ids", JSONArray(indexes.map { allNodes.nodeId(it) }))
                            .put("results", allBatchRows)
                        atomicWrite(stageFile, checkpointEntry.toString().toByteArray(Charsets.UTF_8))
                        checkpoint.put("completed_${stageKey}_batches", JSONArray((1..stageRanges.size).filter {
                            File(checkpointRoot, "${stageKey}-batch-${it}.json").isFile
                        }))
                        atomicWrite(checkpointFile, (checkpoint.toString(2) + "\n").toByteArray(Charsets.UTF_8))
                        outcome.receiptFile.parentFile?.deleteRecursively()
                        batchCandidate.delete()
                        batchManifestFile.delete()
                        stageCompleted += indexes.size
                        onProgress("阶段 ${stageKey}：第 ${batchNumber}/${stageRanges.size} 批完成；批次进度 ${indexes.size}/${indexes.size}；阶段累计 ${stageCompleted}/${stageIndexes.size}")
                    }
                    require(stageIndexes.all { index ->
                        val id = allNodes.nodeId(index)
                        stageRowsById[id] != null
                    }) { "阶段 ${stageKey} 结果不完整" }
                    if (stageKey == "download_prefilter") {
                        val prefilterRows = stageIndexes.mapNotNull { index ->
                            stageRowsById[allNodes.nodeId(index)]
                        }
                        val summary = PhoneProbeStagePolicy.downloadPrefilterSummary(prefilterRows)
                        val timestamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
                        onProgress(summary.logLines(timestamp))
                        require(summary.total == prefilterRows.size) {
                            "预筛速度统计覆盖不完整：${summary.total}/${prefilterRows.size}"
                        }
                    }
                    onProgress("阶段完成：${stageKey}；通过 ${stageIndexes.count { index ->
                        stageRowsById[allNodes.nodeId(index)]?.optString("status") == passedStatus
                    }}/${stageIndexes.size}")
                }
                val batchFiles = batchRanges.mapIndexed { index, indexes ->
                    val merged = JSONArray()
                    indexes.forEach { nodeIndex ->
                        val id = allNodes.nodeId(nodeIndex)
                        val row = tcpRowsById[id]?.takeIf { it.optString("status") == "failed" }
                            ?: stageRowsById[id]
                            ?: error("最终回执缺少节点：" + id)
                        merged.put(row)
                    }
                    val file = File(checkpointRoot, "final-batch-" + (index + 1) + ".json")
                    atomicWrite(file, merged.toString().toByteArray(Charsets.UTF_8))
                    file
                }
                var tested = 0
                var passed = 0
                batchFiles.forEach { batchFile ->
                    val saved = JSONArray(batchFile.readText())
                    tested += saved.length()
                    for (rowIndex in 0 until saved.length()) {
                        if (saved.getJSONObject(rowIndex).optString("status") == "passed") passed++
                    }
                }
                require(tested == bundle.candidateCount) {
                    "分批测速结果不完整：$tested/${bundle.candidateCount}"
                }
                val now = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US)
                    .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(java.util.Date())
                val receipt = JSONObject()
                    .put("schema_version", 2).put("status", "completed")
                    .put("task_id", task).put("created_at", now).put("completed_at", now)
                    .put("candidate_sha256", originalHash).put("candidate_commit", bundle.candidateCommit)
                    .put("candidate_commits", JSONArray().put(bundle.candidateCommit))
                    .put("candidate_batch_count", batchRanges.size)
                    .put("candidate_batch_size", BATCH_SIZE)
                    .put("queue_candidate_count", bundle.candidateCount)
                    .put("receipt_candidate_count", tested)
                    .put("candidate_source", "published-subscriptions candidate snapshot")
                    .put("device", "android").put("workers", workers)
                    .put("network_quality_workers", NETWORK_QUALITY_WORKERS)
                    .put("network_quality_max_runtime_seconds", NETWORK_QUALITY_MAX_RUNTIME_SECONDS)
                .put("network_quality_idle_timeout_seconds", NETWORK_QUALITY_IDLE_TIMEOUT_SECONDS)
                .put("network_quality_no_download_seconds", NETWORK_QUALITY_NO_DOWNLOAD_SECONDS)
                .put("network_quality_minimum_valid_speed_bps", NETWORK_QUALITY_MINIMUM_VALID_SPEED_BPS)
                .put("network_quality_minimum_valid_duration_seconds", NETWORK_QUALITY_MINIMUM_VALID_DURATION_SECONDS)
                .put("network_quality_low_speed_threshold_bps", NETWORK_QUALITY_LOW_SPEED_THRESHOLD_BPS)
                .put("network_quality_low_speed_duration_seconds", NETWORK_QUALITY_LOW_SPEED_DURATION_SECONDS)
                .put("network_quality_stable_seconds", NETWORK_QUALITY_STABLE_SECONDS)
                .put("network_quality_stable_threshold", NETWORK_QUALITY_STABLE_THRESHOLD)
                .put("network_quality_diagnostic_threshold_bps", NETWORK_QUALITY_DIAGNOSTIC_THRESHOLD_BPS)
                    .put("network_quality_idle_timeout_seconds", NETWORK_QUALITY_IDLE_TIMEOUT_SECONDS)
                    .put("network_quality_no_download_seconds", NETWORK_QUALITY_NO_DOWNLOAD_SECONDS)
                    .put("network_quality_low_speed_threshold_bps", NETWORK_QUALITY_LOW_SPEED_THRESHOLD_BPS)
                    .put("network_quality_low_speed_duration_seconds", NETWORK_QUALITY_LOW_SPEED_DURATION_SECONDS)
                    .put("network_quality_skip_upload", NETWORK_QUALITY_SKIP_UPLOAD)
                    .put("network_quality_download_stable_seconds", NETWORK_QUALITY_STABLE_SECONDS)
                    .put("network_quality_download_stable_threshold", NETWORK_QUALITY_STABLE_THRESHOLD)
                    .put("network_quality_engine", "runtime-detected-per-node")
                .put("network_quality_serial", true)
                    .put("network_quality_concurrency", NETWORK_QUALITY_WORKERS)
                .put("network_quality_http3", false)
                    .put("service_timeout_seconds", 5).put("service_retry_attempts", 1)
                    .put("streaming_timeout_seconds", 8)
                    .put("probe_pipeline", JSONArray().put("tcp").put("singbox_proxy").put("application_sites").put("streaming").put("download_prefilter").put("network_quality"))
                    .put("service_urls", JSONObject()
                        .put("youtube", "https://www.youtube.com/").put("telegram", "https://web.telegram.org/")
                        .put("google", "https://www.google.com/generate_204").put("chatgpt", "https://chatgpt.com/")
                        .put("github", "https://github.com/").put("wikipedia", "https://www.wikipedia.org/")
                        .put("discord", "https://discord.com/").put("reddit", "https://www.reddit.com/")
                        .put("x", "https://x.com/"))
                    .put("streaming_urls", JSONObject()
                        .put("netflix", "https://www.netflix.com/title/80018499")
                        .put("youtube_premium", "https://www.youtube.com/premium")
                        .put("disney_plus", "https://www.disneyplus.com/")
                        .put("bilibili", "https://api.bilibili.com/x/web-interface/nav")
                        .put("spotify", "https://open.spotify.com/").put("tiktok", "https://www.tiktok.com/"))
                    .put("summary", JSONObject().put("tested", tested)
                        .put("total", bundle.candidateCount).put("passed", passed)
                        .put("failed", tested - passed))
                val taskDir = File(filesDir, "receipts/$task")
                check(taskDir.mkdirs() || taskDir.isDirectory) { "无法创建最终回执目录" }
                val receiptFile = File(taskDir, "receipt.json")
                atomicWriteReceiptFromBatches(receiptFile, receipt, batchFiles)
                atomicCopy(bundle.candidateFile, File(taskDir, "receipt.candidate.yaml"))
                atomicCopy(bundle.manifestFile, File(taskDir, "receipt.manifest.json"))
                onProgress("全部批次完成：$tested/${bundle.candidateCount}；回执已生成")
                checkpointRoot.deleteRecursively()
                return Outcome(task, receiptFile, tested, bundle.candidateCount, passed, "completed")
            } finally {
                batchWorkRoot?.deleteRecursively()
                proxyStore.close()
                parseRoot.deleteRecursively()
                allNodes.close()
                manifestRoot.deleteRecursively()
                memoryDiagnostics.finish("大节点解析与分批测速结束", bundle.candidateCount)
            }
        }
        val candidateBytes = bundle.candidateFile.readBytes()
        val hash = sha256(candidateBytes)
        require(hash.equals(bundle.candidateSha256, true)) { "候选订阅 SHA-256 不匹配" }
        val manifest = JSONObject(bundle.manifestFile.readText())
        val nodeArray = manifest.getJSONArray("nodes")
        require(nodeArray.length() == bundle.candidateCount)
        // Use one canonical proxy-name key throughout the probe pipeline.
        // CandidateProxyValidator trims YAML names; manifest names must be normalized
        // here too, otherwise later getValue(name) lookups can fail on trailing spaces.
        val rawIds = NodeIdentity.validateManifest(manifest)
        val ids = LinkedHashMap<String, String>()
        rawIds.forEach { (rawName, id) ->
            val canonicalName = rawName.trim()
            require(canonicalName.isNotEmpty()) { "manifest 节点名称为空" }
            require(!ids.containsKey(canonicalName)) {
                "manifest 节点名称规范化后重复：$canonicalName"
            }
            ids[canonicalName] = id
        }
        val securityById = (0 until nodeArray.length()).associate { index ->
            val node = nodeArray.getJSONObject(index)
            val nodeId = node.getString("node_id")
            val security = node.optJSONObject("security") ?: JSONObject()
                .put("classification", "unknown")
                .put("config_only", true)
                .put("live_verified", false)
            nodeId to security
        }
        val names = ArrayList<String>()
        for (i in 0 until nodeArray.length()) {
            val canonicalName = nodeArray.getJSONObject(i).getString("name").trim()
            require(canonicalName.isNotEmpty()) { "manifest 节点名称为空" }
            require(canonicalName !in names) { "manifest 节点名称规范化后重复：$canonicalName" }
            names.add(canonicalName)
        }
        require(names.isNotEmpty()) { "manifest 节点列表为空" }
        // Bind raw Clash proxy maps to canonical manifest names for per-batch conversion.
        val proxyRecords = CandidateProxyValidator.parseAndMatch(String(candidateBytes, Charsets.UTF_8), names)
        val yamlRoot = Yaml(SafeConstructor(LoaderOptions().apply {
            maxAliasesForCollections = 50
            codePointLimit = 64 * 1024 * 1024
            setAllowDuplicateKeys(false)
        })).load<Any?>(String(candidateBytes, Charsets.UTF_8)) as? Map<*, *>
            ?: error("候选 YAML 根节点不是映射")
        val rawProxyMaps = yamlRoot["proxies"] as? List<*> ?: error("候选 YAML 缺少 proxies 列表")
        val proxyMapsByName = rawProxyMaps.associate { item ->
            val proxy = item as? Map<*, *> ?: error("候选代理配置不是映射")
            proxy["name"]?.toString()?.trim().orEmpty() to proxy
        }
        require(names.all { proxyMapsByName.containsKey(it) }) { "候选 YAML 节点无法映射到 sing-box 转换输入" }
        val namesById = ids.entries.associate { (name, id) -> id to name }
        val task = "phone-" + UUID.randomUUID().toString()
        val apiPort = allocateLoopbackPort()
        val basePort = reservePorts(runtimeWorkers, apiPort)
        val secret = UUID.randomUUID().toString().replace("-", "")
        val api = "http://[::1]:$apiPort"
        val tcpEndpoints = TcpPreflight.endpoints(proxyRecords)
        val pool = Executors.newFixedThreadPool(workers)
        val results = java.util.Collections.synchronizedList(mutableListOf<JSONObject>())
        var singBoxCore: SingBoxCoreManager? = null
        var builtConfig: SingBoxBatchConfigBuilder.Built? = null
        try {
            // Batch-stage pipeline: every node completes a whole stage before the next stage starts.
            val rowsById = linkedMapOf<String, JSONObject>()
            names.forEach { name ->
                val id = ids.getValue(name)
                val proxyRecord = proxyRecords.getValue(name)
                val row = JSONObject().put("node_id", id)
                    .put("config_identity", JSONObject()
                        .put("name", proxyRecord.name)
                        .put("server", proxyRecord.server)
                        .put("port", proxyRecord.port)
                        .put("type", proxyRecord.type)
                        .put("cipher", proxyRecord.cipher ?: JSONObject.NULL)
                        .put("network", proxyRecord.network)
                        .put("chained", proxyRecord.chained)
                        .put("password_present", proxyRecord.hasPassword))
                    .put("security", securityById[id] ?: JSONObject()
                        .put("classification", "unknown")
                        .put("config_only", true)
                        .put("live_verified", false))
                    .put("status", "pending")
                    .put("stage_timings_ms", JSONObject())
                priorRows[id]?.let { saved ->
                    val keys = saved.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        row.put(key, saved.get(key))
                    }
                }
                if (skipTcpPreflight) {
                    if (priorRows[id] == null) row.put("status", "tcp_passed")
                    tcpResults[name]?.let { if (!row.has("tcp_check")) row.put("tcp_check", it) }
                }
                if (row.optJSONObject("stage_timings_ms") == null) row.put("stage_timings_ms", JSONObject())
                rowsById[id] = row
                results.add(row)
            }

            fun runBatchStage(
                stageNames: List<String>,
                stageLabel: String,
                progressStart: Int,
                progressEnd: Int,
                stageTimingKey: String,
                stageWorkers: Int = workers,
                stageExecutor: ExecutorService = pool,
                action: (String, String, Proxy, JSONObject, JSONObject) -> Unit
            ) {
                if (stageNames.isEmpty()) {
                    onProgress("正在测速:$stageLabel 无待测节点\n阶段进度 $progressEnd%")
                    return
                }
                val nextIndex = java.util.concurrent.atomic.AtomicInteger(0)
                val completed = java.util.concurrent.atomic.AtomicInteger(0)
                val targetCompleted = java.util.concurrent.atomic.AtomicInteger(0)
                val progressTotal = if (progressTargetIds.isEmpty()) stageNames.size else
                    stageNames.count { ids.getValue(it) in progressTargetIds }
                val activeWorkers = minOf(stageWorkers, stageNames.size)
                val concurrencyStage = when (stageLabel) {
                    "TCP" -> "tcp"
                    "Sing-box实际代理" -> "singbox_proxy"
                    "应用站点" -> "application"
                    "快速下载预筛" -> "download_prefilter"
                    "Network Quality" -> "network_quality"
                    else -> stageLabel
                }
                onProgress("阶段并发配置：$concurrencyStage 配置并发=$stageWorkers；本批实际并发=$activeWorkers")
                Log.i("AutoSubHubProbe", "stage_concurrency stage=$concurrencyStage configured=$stageWorkers active=$activeWorkers")
                val completion = java.util.concurrent.ExecutorCompletionService<Unit>(stageExecutor)
                val stageQueuedAt = System.nanoTime()
                val futures = (0 until activeWorkers).map { worker ->
                    completion.submit(Callable {
                        val selector = builtConfig?.selectorTags?.getOrNull(worker)
                            ?: "probe-selector-%02d".format(worker)
                        val proxy = if (stageLabel == "TCP") Proxy.NO_PROXY else
                            Proxy(Proxy.Type.HTTP, InetSocketAddress("::1", basePort + worker))
                        while (true) {
                            val index = nextIndex.getAndIncrement()
                            if (index >= stageNames.size) break
                            val name = stageNames[index]
                            val row = rowsById.getValue(ids.getValue(name))
                            val stageTimes = row.getJSONObject("stage_timings_ms")
                            val stageStarted = System.nanoTime()
                            stageTimes.put("queue_wait_ms", TimeUnit.NANOSECONDS.toMillis(stageStarted - stageQueuedAt))
                            val before = (progressStart + completed.get() * (progressEnd - progressStart) / stageNames.size)
                                .coerceIn(progressStart, progressEnd)
                            val inProgressCounts = if (stageLabel == "Network Quality") "\n批次进度 ${targetCompleted.get()}/$progressTotal" else ""
                            onProgress("正在测速:$stageLabel / $name（进行中）$inProgressCounts\n阶段进度 $before%")
                            try {
                                action(name, selector, proxy, row, stageTimes)
                            } catch (e: ProbeInfrastructureException) {
                                throw e
                            } catch (e: Exception) {
                                val failureKind = PhoneProbeStagePolicy.classifyProbeFailure(
                                    "test_error", e.javaClass.simpleName, e.message
                                )
                                row.put("status", failureKind)
                                    .put("failure_reason", failureKind)
                                    .put("error", e.javaClass.simpleName)
                                    .put("error_message", e.message.orEmpty().take(500))
                                    .put("failure_stage", stageLabel)
                            } finally {
                                val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stageStarted)
                                stageTimes.put(stageTimingKey + "_ms", elapsed)
                                stageTimes.put("total_elapsed_ms", stageTimes.optLong("total_elapsed_ms") + elapsed)
                                stageTimes.put("total_elapsed_seconds", stageTimes.optLong("total_elapsed_ms") / 1000.0)
                                row.put("stage_timings_ms", stageTimes)
                                val failureReason = row.optString("failure_reason").ifBlank { "none" }
                                Log.i("AutoSubHubProbe", "stage=" + stageLabel + " node=" + name +
                                    " elapsed_ms=" + elapsed + " result=" + row.optString("status") +
                                    " failure_reason=" + failureReason)
                                val done = completed.incrementAndGet()
                                val progressDone = if (progressTargetIds.isEmpty() || ids.getValue(name) in progressTargetIds) {
                                    targetCompleted.incrementAndGet()
                                } else targetCompleted.get()
                                val percent = (progressStart + done * (progressEnd - progressStart) / stageNames.size)
                                    .coerceIn(progressStart, progressEnd)
                                val elapsedLabel = String.format(java.util.Locale.US, "%.1f", elapsed / 1000.0)
                                val failureReasonForLog = row.optString("failure_reason").ifBlank { "none" }
                                val resultLabel = if (row.optString("status") == "passed") "通过" else if (row.optString("status") == "failed") "失败" else row.optString("status")
                                onProgress("正在测速:$stageLabel / $name（用时 ${elapsedLabel}秒；$resultLabel；原因=$failureReasonForLog）\n批次进度 $progressDone/$progressTotal\n阶段进度 $percent%")
                            }
                        }
                    })
                }
                try {
                    repeat(activeWorkers) { completion.take().get() }
                } catch (e: java.util.concurrent.ExecutionException) {
                    // An infrastructure failure invalidates the whole stage. Stop queued
                    // work instead of allowing other workers to keep hammering sing-box.
                    futures.forEach { it.cancel(true) }
                    val cause = e.cause ?: e
                    if (cause is ProbeInfrastructureException) throw cause
                    throw ProbeInfrastructureException("测速阶段工作线程异常，已取消同阶段剩余任务", cause)
                } catch (e: InterruptedException) {
                    futures.forEach { it.cancel(true) }
                    Thread.currentThread().interrupt()
                    throw ProbeInfrastructureException("测速阶段等待被中断，已取消同阶段剩余任务", e)
                }
            }

            // Stage 1: finish TCP preflight for the complete manifest before sing-box starts.
            if (!skipTcpPreflight) {
                val tcpPool = Executors.newFixedThreadPool(tcpWorkers)
                try {
                    runBatchStage(names, "TCP", 0, 20, "tcp_stage", stageWorkers = tcpWorkers, stageExecutor = tcpPool) { name, _, _, row, stageTimes ->
                    val endpoint = tcpEndpoints[name]
                        ?: throw IllegalStateException("候选配置中找不到节点 TCP 端点：$name")
                    val tcpResult = TcpPreflight.test(endpoint)
                    stageTimes.put("tcp_preflight_ms", tcpResult.elapsedMs)
                    row.put("tcp_check", JSONObject().put("status", tcpResult.status)
                        .put("endpoint_applicable", endpoint.applicable)
                        .put("endpoint_reason", endpoint.reason)
                        .put("elapsed_ms", tcpResult.elapsedMs)
                        .put("error_type", tcpResult.errorType)
                        .put("error_message", tcpResult.errorMessage)
                        .put("dns_elapsed_ms", tcpResult.dnsElapsedMs)
                        .put("dns_queue_wait_ms", tcpResult.dnsQueueWaitMs)
                        .put("dns_resolve_ms", tcpResult.dnsResolveMs)
                        .put("connect_elapsed_ms", tcpResult.connectElapsedMs)
                        .put("attempt_count", tcpResult.attemptCount)
                        .put("runtime_metrics", JSONObject(TcpPreflight.runtimeMetrics())))
                    if (tcpResult.status == "failed") {
                        row.put("status", "failed").put("failure_stage", "tcp_preflight")
                    } else {
                        // not_applicable (UDP/QUIC/chained) remains eligible for sing-box proof.
                        row.put("status", "tcp_passed")
                    }
                    }
                } finally {
                    stopExecutor(tcpPool)
                }
    
            } else {
                // This invocation is executing one later stage of the global pipeline.
                // Preserve the prior gate status (singbox_passed/application_passed/
                // streaming_passed/passed); resetting it to tcp_passed prevents the
                // next stage's survivor filter from seeing these nodes.
                names.forEach { name ->
                    val id = ids.getValue(name)
                    val row = rowsById.getValue(id)
                    row.put("status", PhoneProbeStagePolicy.statusAfterSkippedTcp(
                        row.optString("status", "pending"),
                        priorRows.containsKey(id)
                    ))
                    tcpResults[name]?.let { if (!row.has("tcp_check")) row.put("tcp_check", it) }
                }
            }
            val tcpPassedNames = names.filter { name ->
                val row = rowsById.getValue(ids.getValue(name))
                row.optJSONObject("tcp_check")?.optString("status") != "failed"
            }
            if (tcpPassedNames.isNotEmpty()) {
                val built = SingBoxBatchConfigBuilder.build(
                    tcpPassedNames.map { proxyMapsByName.getValue(it) },
                    runtimeWorkers, apiPort, basePort, secret
                )
                builtConfig = built
                built.unsupported.forEach { (name, reason) ->
                    val row = rowsById.getValue(ids.getValue(name))
                    if (row.optString("status") != "failed") {
                        row.put("status", "failed")
                            .put("failure_stage", "singbox_config")
                            .put("singbox_config_error", reason)
                    }
                }
                if (built.config != null) {
                    singBoxCore = SingBoxCoreManager(appContext, "probe-$task")
                    singBoxCore!!.startBatch(built.config.toString(), built.inboundPorts, apiPort)
                    waitSingBoxApi(api, secret, singBoxCore!!)
                    onProgress("sing-box 批次核心已启动：支持节点 ${built.nodeTagsByName.size} 个；worker ${built.selectorTags.size} 个")
                }
            }
            val runtimeNames = tcpPassedNames.filter { builtConfig?.nodeTagsByName?.containsKey(it) == true }

            // Stage 2: prove a real request through the selected sing-box outbound.
            if (stageOnly == null || stageOnly == "singbox_proxy") {
            runBatchStage(runtimeNames.filter { rowsById.getValue(ids.getValue(it)).optString("status") == "tcp_passed" }, "Sing-box实际代理", 20, 35, "singbox_proxy_stage") { name, selector, proxy, row, stageTimes ->
                val stageStart = System.nanoTime()
                val runtimeSelection = selectSingBox(api, secret, selector, builtConfig!!.nodeTagsByName.getValue(name), name, proxyRecords.getValue(name).type)
                row.put("runtime_selection", runtimeSelection)
                val proxyCheck = checkProxyConnectivity(proxy)
                row.put("singbox_proxy_check", proxyCheck)
                stageTimes.put("singbox_proxy_check_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stageStart))
                if (proxyCheck.optString("status") == "passed") row.put("status", "singbox_passed")
                else {
                    val failureKind = PhoneProbeStagePolicy.classifyProbeFailure(
                        "failed", proxyCheck.optString("error_type"), proxyCheck.optString("error_message")
                    )
                    row.put("status", "failed").put("failure_stage", "singbox_proxy")
                        .put("failure_reason", failureKind)
                    onProgress("Sing-box 代理失败分类：$name；类型=$failureKind；错误=${proxyCheck.optString("error_type")}；详情=${proxyCheck.optString("error_message")}")
                }
            }
            }

            val singBoxPassedNames = runtimeNames.filter { rowsById.getValue(ids.getValue(it)).optString("status") in
                setOf("singbox_passed", "application_passed", "streaming_passed", "passed") }

            // Stage 3: application checks; only sing-box request survivors enter this stage.
            val appTargets = linkedMapOf(
                "youtube" to "https://www.youtube.com/",
                "telegram" to "https://web.telegram.org/",
                "google" to "https://www.google.com/generate_204",
                "chatgpt" to "https://chatgpt.com/",
                "github" to "https://github.com/",
                "wikipedia" to "https://www.wikipedia.org/",
                "discord" to "https://discord.com/",
                "reddit" to "https://www.reddit.com/",
                "x" to "https://x.com/"
            )
            if (stageOnly == null || stageOnly == "application") {
            runBatchStage(singBoxPassedNames.filter { rowsById.getValue(ids.getValue(it)).optString("status") == "singbox_passed" }, "应用站点", 35, 55, "application_stage") { name, selector, proxy, row, stageTimes ->
                val stageStart = System.nanoTime()
                selectSingBox(api, secret, selector, builtConfig!!.nodeTagsByName.getValue(name), name, proxyRecords.getValue(name).type)
                val apps = JSONObject()
                for ((key, url) in appTargets) {
                    apps.put(key, checkApp(key, url, proxy))
                    val successes = appTargets.keys.count { apps.optJSONObject(it)?.optString("status") == "passed" }
                    if (!PhoneProbeStagePolicy.shouldContinueApplicationChecks(successes)) break
                }
                stageTimes.put("application_checks_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stageStart))
                val appPassed = appTargets.keys.filter { apps.optJSONObject(it)?.optString("status") == "passed" }
                val appGate = PhoneProbeStagePolicy.applicationGate(appTargets.keys.map { apps.optJSONObject(it)?.optString("status") ?: "unknown" })
                row.put("application_checks", apps).put("application_gate",
                    JSONObject().put("required_passes", 3).put("total_sites", appTargets.size).put("tested_count", apps.length())
                        .put("stopped_early", apps.length() < appTargets.size && appGate == PhoneProbeStagePolicy.Gate.PASSED)
                        .put("passed_count", appPassed.size).put("passed_services", JSONArray(appPassed))
                        .put("status", if (appGate == PhoneProbeStagePolicy.Gate.PASSED) "passed" else "failed"))
                val appFailureCounts = appTargets.keys.mapNotNull { apps.optJSONObject(it) }
                    .map { check -> PhoneProbeStagePolicy.classifyProbeFailure(
                        check.optString("status"), check.optString("error_type"),
                        check.optString("error_message", check.optString("detail"))
                    ) }.groupingBy { it }.eachCount()
                onProgress("应用站点诊断：$name；通过=${appFailureCounts["passed"] ?: 0}；普通解锁/HTTP失败=${appFailureCounts["unlock_failed"] ?: 0}；timeout=${appFailureCounts["timeout"] ?: 0}；连接错误=${appFailureCounts["connection_error"] ?: 0}；连接数限制=${appFailureCounts["connection_limit"] ?: 0}；test_error=${appFailureCounts["test_error"] ?: 0}")
                if (appGate == PhoneProbeStagePolicy.Gate.PASSED) row.put("status", "application_passed")
                else {
                    val failureKind = listOf("connection_limit", "timeout", "connection_error", "test_error")
                        .firstOrNull { (appFailureCounts[it] ?: 0) > 0 } ?: "unlock_failed"
                    row.put("status", "failed").put("failure_stage", "application_checks")
                        .put("failure_reason", failureKind)
                }
            }
            }

            val applicationPassedNames = runtimeNames.filter { rowsById.getValue(ids.getValue(it)).optString("status") in
                setOf("application_passed", "streaming_passed", "passed") }

            // Stage 4: streaming checks; only application survivors enter this stage.
            val streamWorkers = PhoneProbeStagePolicy.streamingWorkers(workers, applicationPassedNames.size)
            if (stageOnly == null || stageOnly == "streaming") {
            onProgress("阶段并发配置：streaming 配置并发=$workers；本批实际并发=$streamWorkers")
            Log.i("AutoSubHubProbe", "stage_concurrency stage=streaming configured=$workers active=$streamWorkers")
            if (applicationPassedNames.isNotEmpty()) {
                val streamPool = Executors.newFixedThreadPool(streamWorkers)
                val streamProgress = java.util.concurrent.atomic.AtomicInteger(0)
                val streamTargetNames = applicationPassedNames.filter { progressTargetIds.isEmpty() || ids.getValue(it) in progressTargetIds }.toSet()
                val streamTargetProgress = java.util.concurrent.atomic.AtomicInteger(0)
                val streamTargetTotal = if (progressTargetIds.isEmpty()) applicationPassedNames.size else progressTargetIds.size
                try {
                    applicationPassedNames.chunked(streamWorkers).forEach { batch ->
                        val streamJobs = batch.mapIndexed { worker, name ->
                            name to streamPool.submit(Callable {
                                val streamStarted = System.nanoTime()
                                val streamPercent = (55 + streamProgress.get() * 20 / applicationPassedNames.size).coerceIn(55, 74)
                                onProgress("正在测速:流媒体 / $name\n阶段进度 $streamPercent%")
                                val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("::1", basePort + worker))
                                val selector = builtConfig!!.selectorTags[worker]
                                selectSingBox(api, secret, selector, builtConfig!!.nodeTagsByName.getValue(name), name, proxyRecords.getValue(name).type)
                                val targets = linkedMapOf(
                                    "netflix" to "https://www.netflix.com/title/80018499",
                                    "youtube_premium" to "https://www.youtube.com/premium",
                                    "disney_plus" to "https://www.disneyplus.com/",
                                    "bilibili" to "https://api.bilibili.com/x/web-interface/nav",
                                    "spotify" to "https://open.spotify.com/",
                                    "tiktok" to "https://www.tiktok.com/"
                                )
                                val streams = JSONObject()
                                for ((key, url) in targets) {
                                    streams.put(key, checkStreaming(key, url, proxy))
                                    val confirmed = streams.keys().asSequence().count { streams.optJSONObject(it)?.optString("status") == "yes" }
                                    if (!PhoneProbeStagePolicy.shouldContinueStreamingChecks(confirmed)) break
                                }
                                val yes = streams.keys().asSequence().count { streams.optJSONObject(it)?.optString("status") == "yes" }
                                val streamFailureCounts = streams.keys().asSequence().mapNotNull { streams.optJSONObject(it) }
                                    .map { check -> PhoneProbeStagePolicy.classifyProbeFailure(
                                        check.optString("status"), check.optString("error_type"),
                                        check.optString("detail", check.optString("error_message"))
                                    ) }.groupingBy { it }.eachCount()
                                val streamingGate = PhoneProbeStagePolicy.streamingGate(yes)
                                val streamingElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - streamStarted)
                                synchronized(results) {
                                    val row = results.first { it.optString("node_id") == ids[name] }
                                    row.put("streaming_checks", streams).put("streaming_elapsed_ms", streamingElapsedMs)
                                        .put("streaming_verdict", if (streamingGate == PhoneProbeStagePolicy.Gate.PASSED) "passed" else "failed")
                                        .put("streaming_gate", JSONObject().put("required_yes", 1).put("total_services", 6).put("tested_count", streams.length())
                                            .put("stopped_early", streams.length() < 6 && streamingGate == PhoneProbeStagePolicy.Gate.PASSED)
                                            .put("passed_count", yes).put("status", if (streamingGate == PhoneProbeStagePolicy.Gate.PASSED) "passed" else "failed"))
                                    if (streamingGate == PhoneProbeStagePolicy.Gate.PASSED) row.put("status", "streaming_passed")
                                    else {
                                        val failureKind = listOf("connection_limit", "timeout", "connection_error", "test_error")
                                            .firstOrNull { (streamFailureCounts[it] ?: 0) > 0 } ?: "unlock_failed"
                                        row.put("status", "failed").put("failure_stage", "streaming")
                                            .put("failure_reason", failureKind)
                                            .put("streaming_note", "六大流媒体均未确认解锁，节点判定失败")
                                    }
                                    onProgress("流媒体诊断：$name；解锁确认=$yes；普通解锁失败=${streamFailureCounts["unlock_failed"] ?: 0}；timeout=${streamFailureCounts["timeout"] ?: 0}；连接错误=${streamFailureCounts["connection_error"] ?: 0}；连接数限制=${streamFailureCounts["connection_limit"] ?: 0}；test_error=${streamFailureCounts["test_error"] ?: 0}")
                                }
                                val done = streamProgress.incrementAndGet()
                                val progressDone = if (name in streamTargetNames) streamTargetProgress.incrementAndGet() else streamTargetProgress.get()
                                val percent = (55 + done * 20 / applicationPassedNames.size).coerceIn(55, 75)
                                val elapsedLabel = String.format(java.util.Locale.US, "%.1f", streamingElapsedMs / 1000.0)
                                onProgress("正在测速:流媒体 / $name（用时 ${elapsedLabel}秒）\n批次进度 $progressDone/$streamTargetTotal\n阶段进度 $percent%")
                            })
                        }
                        streamJobs.forEach { (name, future) ->
                            try { future.get() } catch (e: Exception) {
                                val failureKind = PhoneProbeStagePolicy.classifyProbeFailure(
                                    "test_error", e.javaClass.simpleName, e.message
                                )
                                synchronized(results) {
                                    val row = results.first { it.optString("node_id") == ids[name] }
                                    row.put("streaming_checks", JSONObject().put("error", JSONObject()
                                        .put("status", failureKind).put("confidence", "low")
                                        .put("error_type", e.javaClass.simpleName)
                                        .put("detail", e.message.orEmpty().take(300))))
                                        .put("streaming_verdict", "failed")
                                        .put("streaming_gate", JSONObject().put("required_yes", 1).put("passed_count", 0).put("status", "failed"))
                                        .put("status", "failed").put("failure_stage", "streaming")
                                        .put("failure_reason", failureKind)
                                }
                                val done = streamProgress.incrementAndGet()
                                val progressDone = if (name in streamTargetNames) streamTargetProgress.incrementAndGet() else streamTargetProgress.get()
                                val percent = (55 + done * 20 / applicationPassedNames.size).coerceIn(55, 75)
                                onProgress("正在测速:流媒体 / $name（异常结束；原因=$failureKind；${e.javaClass.simpleName}: ${e.message.orEmpty().take(180)}）\n批次进度 $progressDone/$streamTargetTotal\n阶段进度 $percent%")
                            }
                        }
                    }
                } finally { stopExecutor(streamPool) }
            } else onProgress("正在测速:无节点进入流媒体阶段\n阶段进度 75%")
            }

            val streamingPassedNames = runtimeNames.filter { name ->
                (progressTargetIds.isEmpty() || ids.getValue(name) in progressTargetIds) &&
                    rowsById.getValue(ids.getValue(name)).optString("status") in setOf("streaming_passed", "prefilter_passed", "passed")
            }

            // Stage 5: lightweight Apple CDN download prefilter; it only selects NQ candidates.
            if (stageOnly == null || stageOnly == "download_prefilter") {
                val prefilterTargets = streamingPassedNames.filter {
                    rowsById.getValue(ids.getValue(it)).optString("status") == "streaming_passed"
                }
                if (prefilterTargets.isNotEmpty()) {
                    val prefilterWorkers = minOf(PhoneProbeStagePolicy.downloadPrefilterWorkers(prefilterTargets.size), builtConfig!!.selectorTags.size)
                    val prefilterPool = Executors.newFixedThreadPool(prefilterWorkers)
                    val passedCount = java.util.concurrent.atomic.AtomicInteger(0)
                    val failedCount = java.util.concurrent.atomic.AtomicInteger(0)
                    val errorCount = java.util.concurrent.atomic.AtomicInteger(0)
                    val belowThreeMBps = java.util.concurrent.atomic.AtomicInteger(0)
                    val threeToFiveMBps = java.util.concurrent.atomic.AtomicInteger(0)
                    val fiveToTenMBps = java.util.concurrent.atomic.AtomicInteger(0)
                    val tenToTwentyMBps = java.util.concurrent.atomic.AtomicInteger(0)
                    val twentyMBpsOrMore = java.util.concurrent.atomic.AtomicInteger(0)
                    try {
                        runBatchStage(prefilterTargets, "快速下载预筛", 75, 85, "download_prefilter_stage",
                            stageWorkers = prefilterWorkers, stageExecutor = prefilterPool) { name, selector, proxy, row, stageTimes ->
                            selectSingBox(api, secret, selector, builtConfig!!.nodeTagsByName.getValue(name), name, proxyRecords.getValue(name).type)
                            val started = System.nanoTime()
                            val eventStartedAt = System.currentTimeMillis()
                            val measured = DownloadPrefilter.probe(proxy)
                            val detail = JSONObject()
                                .put("status", measured.status)
                                .put("total_bytes", measured.totalBytes)
                                .put("elapsed_ms", measured.elapsedMs)
                                 .put("avg_speed_mbps", measured.avgSpeedMbps)
                                .put("avg_speed_MBps", measured.avgSpeedMbps / 8.0)
                                .put("threshold_mbps", DownloadPrefilter.MIN_SPEED_MBPS)
                                .put("threshold_MBps", DownloadPrefilter.MIN_SPEED_MBPS / 8.0)
                                .put("window_ms", DownloadPrefilter.WINDOW_MS)
                                .put("minimum_early_stop_elapsed_ms", DownloadPrefilter.MIN_EARLY_STOP_ELAPSED_MS)
                                .put("byte_limit", DownloadPrefilter.BYTE_LIMIT)
                                .put("request_round_count", measured.requestCount)
                                .put("failure_category", measured.failureCategory ?: JSONObject.NULL)
                                .put("config_connect_timeout_ms", DownloadPrefilter.CONFIG_CONNECT_TIMEOUT_MS)
                                .put("config_read_timeout_ms", DownloadPrefilter.CONFIG_READ_TIMEOUT_MS)
                                .put("config_elapsed_ms", measured.configElapsedMs)
                                .put("config_attempt_count", measured.configStats.attempts)
                                .put("config_retry_succeeded", measured.configStats.retrySucceeded)
                                .put("config_retry_failed", measured.configStats.retryFailed)
                                .put("download_attempt_count", measured.downloadStats.attempts)
                                .put("download_retry_succeeded", measured.downloadStats.retrySucceeded)
                                .put("download_retry_failed", measured.downloadStats.retryFailed)
                            measured.error?.let { detail.put("error", it) }
                            val observabilityEvent = PrefilterObservability.event(
                                nodeId = ids.getValue(name),
                                traceId = task,
                                status = measured.status,
                                speedMbps = measured.avgSpeedMbps,
                                totalBytes = measured.totalBytes,
                                elapsedMs = measured.elapsedMs,
                                configElapsedMs = measured.configElapsedMs,
                                configAttempts = measured.configStats.attempts,
                                configRetrySucceeded = measured.configStats.retrySucceeded,
                                configRetryFailed = measured.configStats.retryFailed,
                                downloadAttempts = measured.downloadStats.attempts,
                                downloadRetrySucceeded = measured.downloadStats.retrySucceeded,
                                downloadRetryFailed = measured.downloadStats.retryFailed,
                                requestCount = measured.requestCount,
                                error = measured.error,
                                failureCategory = measured.failureCategory,
                                exceptionType = measured.exceptionType,
                                stackTrace = measured.stackTrace,
                                retryable = measured.retryable,
                                startedAtEpochMs = eventStartedAt,
                                thresholdMbps = DownloadPrefilter.MIN_SPEED_MBPS,
                                windowMs = DownloadPrefilter.WINDOW_MS,
                                concurrency = prefilterWorkers
                            )
                            detail.put("observability_event", observabilityEvent)
                            onProgress("PREFILTER_EVENT_JSONL=" + observabilityEvent.toString())
                            row.put("download_prefilter", detail)
                                .put("avg_speed_mbps_prefilter", measured.avgSpeedMbps)
                            stageTimes.put("download_prefilter_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
                            if (measured.status == "prefilter_error") {
                                errorCount.incrementAndGet()
                            } else {
                                when {
                                    measured.avgSpeedMbps < 24.0 -> belowThreeMBps.incrementAndGet()
                                    measured.avgSpeedMbps < 40.0 -> threeToFiveMBps.incrementAndGet()
                                    measured.avgSpeedMbps < 80.0 -> fiveToTenMBps.incrementAndGet()
                                    measured.avgSpeedMbps < 160.0 -> tenToTwentyMBps.incrementAndGet()
                                    else -> twentyMBpsOrMore.incrementAndGet()
                                }
                            }
                            val passed = measured.status == "prefilter_passed"
                            if (passed) {
                                row.put("status", "prefilter_passed")
                                passedCount.incrementAndGet()
                            } else {
                                row.put("status", measured.status).put("failure_stage", "download_prefilter")
                                if (measured.status == "prefilter_failed") failedCount.incrementAndGet()
                            }
                            val speedMbps = String.format(java.util.Locale.US, "%.2f", measured.avgSpeedMbps)
                            val speedMBps = String.format(java.util.Locale.US, "%.2f", measured.avgSpeedMbps / 8.0)
                            val resultLabel = when (measured.status) {
                                "prefilter_passed" -> "通过"
                                "prefilter_failed" -> "低速淘汰"
                                else -> if (measured.failureCategory == "config_failed") "配置失败" else "下载失败"
                            }
                            onProgress("预筛节点：$name | 速度=${speedMbps} Mbps (${speedMBps} MB/s) | 字节=${measured.totalBytes} | 配置耗时=${measured.configElapsedMs}ms | 下载用时=${measured.elapsedMs}ms | 结果=$resultLabel | 配置重试成功/失败=${measured.configStats.retrySucceeded}/${measured.configStats.retryFailed} | 下载重试成功/失败=${measured.downloadStats.retrySucceeded}/${measured.downloadStats.retryFailed}")
                        }
                    } finally { stopExecutor(prefilterPool) }
                    val summary = PhoneProbeStagePolicy.downloadPrefilterSummary(
                        prefilterTargets.map { name -> rowsById.getValue(ids.getValue(name)) }
                    )
                    val timestamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
                    onProgress(summary.logLines(timestamp))
                    require(summary.total == prefilterTargets.size) {
                        "预筛速度统计覆盖不完整：${summary.total}/${prefilterTargets.size}"
                    }
                } else onProgress("快速下载预筛：无待筛节点")
            }

            val prefilterPassedNames = runtimeNames.filter { name ->
                (progressTargetIds.isEmpty() || ids.getValue(name) in progressTargetIds) &&
                    rowsById.getValue(ids.getValue(name)).optString("status") in setOf("prefilter_passed", "passed")
            }


            // Stage 6: official sing-box Network Quality gate, using the exact node outbound.
            if (stageOnly == null || stageOnly == "network_quality") {
            if (prefilterPassedNames.isNotEmpty()) {
                val qualityWorkers = minOf(NETWORK_QUALITY_WORKERS, streamingPassedNames.size)
                val qualityPool = Executors.newFixedThreadPool(qualityWorkers)
                try {
                    runBatchStage(prefilterPassedNames, "Network Quality", 85, 100, "network_quality_stage",
                        stageWorkers = qualityWorkers, stageExecutor = qualityPool) { name, selector, _, row, stageTimes ->
                        val outboundTag = builtConfig!!.nodeTagsByName.getValue(name)
                        val started = System.nanoTime()
                        onProgress("【Network Quality 开始】节点：$name；outbound：$outboundTag；原生测试最长运行 ${NETWORK_QUALITY_MAX_RUNTIME_SECONDS} 秒")
                        val qualityRuntimeConfig = NetworkQualityRuntimeConfig(
                            maxRuntimeSeconds = NETWORK_QUALITY_MAX_RUNTIME_SECONDS,
                            idleLatencyTimeoutSeconds = NETWORK_QUALITY_IDLE_TIMEOUT_SECONDS,
                            noDownloadSeconds = NETWORK_QUALITY_NO_DOWNLOAD_SECONDS,
                            lowSpeedThresholdBps = NETWORK_QUALITY_LOW_SPEED_THRESHOLD_BPS,
                            lowSpeedDurationSeconds = NETWORK_QUALITY_LOW_SPEED_DURATION_SECONDS,
                            concurrency = NETWORK_QUALITY_WORKERS,
                            skipUpload = NETWORK_QUALITY_SKIP_UPLOAD,
                            downloadStableSeconds = NETWORK_QUALITY_STABLE_SECONDS,
                            downloadStableThreshold = NETWORK_QUALITY_STABLE_THRESHOLD,
                            dnsPreflightTimeoutMs = NETWORK_QUALITY_DNS_PREFLIGHT_TIMEOUT_MS,
                            downloadMinimumValidSpeedBps = NETWORK_QUALITY_MINIMUM_VALID_SPEED_BPS,
                            downloadMinimumValidDurationSeconds = NETWORK_QUALITY_MINIMUM_VALID_DURATION_SECONDS,
                            downloadDiagnosticThresholdBps = NETWORK_QUALITY_DIAGNOSTIC_THRESHOLD_BPS
                        )
                        val workerIndex = builtConfig!!.selectorTags.indexOf(selector)
                        check(workerIndex >= 0) { "Network Quality 找不到当前 worker selector：$selector" }
                        selectSingBox(api, secret, selector, outboundTag, name, proxyRecords.getValue(name).type)
                        val dnsResult = runCatching {
                            NetworkQualityDnsPreflight.resolve(
                                builtConfig!!.inboundPorts[workerIndex],
                                qualityRuntimeConfig.dnsPreflightTimeoutMs
                            )
                        }
                        val probeResult = if (dnsResult.isSuccess) {
                            val ips = dnsResult.getOrThrow()
                            val dnsPath = if (outboundTag.equals("direct", ignoreCase = true)) "direct" else "outbound=$outboundTag"
                            onProgress("【Network Quality】节点：$name；DNS 预检：mensura.cdn-apple.com -> ${ips.joinToString(",")} via $dnsPath")
                            try {
                                singBoxCore!!.networkQuality(
                                    builtConfig!!.config!!.toString(),
                                    outboundTag,
                                    qualityRuntimeConfig
                                ) { line -> onProgress("【Network Quality】节点：$name；$line") }
                            } catch (error: Exception) {
                                onProgress("【Network Quality 失败】节点：$name；原因：${error.message.orEmpty().take(500)}")
                                throw error
                            }
                        } else {
                            val reason = dnsResult.exceptionOrNull()?.message.orEmpty().take(500)
                            onProgress("【Network Quality】节点：$name；DNS 预检失败：mensura.cdn-apple.com；$reason")
                            JSONObject().put("status", "dns_error")
                                .put("dns_preflight", "failed")
                                .put("dns_preflight_timeout_ms", qualityRuntimeConfig.dnsPreflightTimeoutMs)
                                .put("dns_preflight_error", reason)
                        }
                        val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                        val finalDownloadRpm = probeResult.optInt("download_rpm_final", 0)
                        probeResult.put("download_rpm", finalDownloadRpm)
                            .put("download_rpm_final", finalDownloadRpm)
                        val gate = PhoneProbeStagePolicy.networkQualityGate(probeResult)
                        val passed = gate == PhoneProbeStagePolicy.Gate.PASSED
                        stageTimes.put("network_quality_total_ms", elapsed)
                        row.put("network_quality_check", probeResult)
                            .put("network_quality_gate", JSONObject()
                                .put("status", if (passed) "passed" else "failed"))
                        val dnsError = probeResult.optString("status") == "dns_error"
                        row.put("status", if (dnsError) "dns_error" else if (passed) "passed" else "failed")
                        val failureReason = PhoneProbeStagePolicy.networkQualityFailureReason(
                            probeResult, NETWORK_QUALITY_DIAGNOSTIC_THRESHOLD_BPS
                        )
                        if (!passed) {
                            row.put("failure_stage", if (dnsError) "network_quality_dns" else "network_quality")
                                .put("failure_reason", failureReason ?: "network_quality_failed")
                            probeResult.put("failure_reason", failureReason ?: "network_quality_failed")
                        }

                        val meanDownloadBps = probeResult.optLong("download_capacity_mean_bps",
                            probeResult.optLong("download_capacity_bps", 0L))
                        val steadyDownloadBps = probeResult.optLong("download_capacity_last_2s_bps", 0L)
                        val peakDownloadBps = probeResult.optLong("download_capacity_peak_bps", 0L)
                        val downloadMBps = steadyDownloadBps / 8_000_000.0
                        val meanDownloadMBps = meanDownloadBps / 8_000_000.0
                        val peakDownloadMBps = peakDownloadBps / 8_000_000.0
                        val earlyStopped = probeResult.optBoolean("early_stop", false)
                        val uploadMBps = probeResult.optLong("upload_capacity_bps", 0L) / 8_000_000.0
                        val speedFormat = java.text.DecimalFormat("0.00", java.text.DecimalFormatSymbols(java.util.Locale.US))
                        val verdict = PhoneProbeStagePolicy.networkQualityVerdict(
                            probeResult, NETWORK_QUALITY_DIAGNOSTIC_THRESHOLD_BPS
                        )
                        probeResult.put("network_quality_verdict", verdict)
                        row.put("network_quality_verdict", verdict)
                        val decisionReason = PhoneProbeStagePolicy.networkQualityDecisionReason(
                            probeResult, NETWORK_QUALITY_DIAGNOSTIC_THRESHOLD_BPS
                        )
                        val uploadSummary = if (probeResult.optBoolean("skip_upload", false)) {
                            "上传测速：未执行（仅下载模式）"
                        } else if (earlyStopped) {
                            "上传测速：未执行（下载速度稳定后提前结束）"
                        } else {
                            "上传速度：${speedFormat.format(uploadMBps)} MB/s（${probeResult.optString("upload_capacity")}；精度 ${probeResult.optString("upload_capacity_accuracy")}）"
                        }
                        val responsivenessSummary = if (probeResult.optBoolean("skip_upload", false) || earlyStopped) {
                            "下载响应能力：${finalDownloadRpm} RPM"
                        } else {
                            "响应能力：下载 ${probeResult.optInt("download_rpm")} RPM（${probeResult.optString("download_rpm_accuracy")}）；上传 ${probeResult.optInt("upload_rpm")} RPM（${probeResult.optString("upload_rpm_accuracy")}）"
                        }
                        onProgress(
                            "【Network Quality 结果】节点：$name\n判定：$verdict；用时：${String.format(java.util.Locale.US, "%.1f", elapsed / 1000.0)} 秒\n" +
                                "判定依据：$decisionReason\n" +
                                "空闲延迟：${probeResult.optLong("idle_latency_ms", 0L)} ms\n" +
                                "最近2秒稳态均值：${speedFormat.format(downloadMBps)} MB/s（${String.format(java.util.Locale.US, "%.2f", steadyDownloadBps / 1_000_000.0)} Mbps）\n" +
                                "最终稳态下载 RPM：$finalDownloadRpm（门槛 ${PhoneProbeStagePolicy.NETWORK_QUALITY_MINIMUM_DOWNLOAD_RPM}）\n" +
                                "失败原因：${failureReason ?: "无"}\n" +
"稳态波动率：${String.format(java.util.Locale.US, "%.2f", probeResult.optDouble("download_variation_pct", Double.NaN))}%\n" +
                                "整窗均值：${speedFormat.format(meanDownloadMBps)} MB/s（${String.format(java.util.Locale.US, "%.2f", meanDownloadBps / 1_000_000.0)} Mbps）；" +
                                "峰值：${speedFormat.format(peakDownloadMBps)} MB/s（${String.format(java.util.Locale.US, "%.2f", peakDownloadBps / 1_000_000.0)} Mbps）\n" +
                                "$uploadSummary\n$responsivenessSummary"
                        )
                    }
                } finally {
                    stopExecutor(qualityPool)
                }
            } else onProgress("正在测速:无节点进入 Network Quality 阶段\n阶段进度 100%")
            }
            val ordered = synchronized(results) {
                results.sortedWith(
                    compareByDescending<JSONObject> { row -> row.optString("status") == "passed" }
                        .thenByDescending { row ->
                        row.optJSONObject("network_quality_check")?.optLong("download_capacity_last_2s_bps", 0L) ?: 0L
                    }.thenByDescending { row ->
                        row.optJSONObject("network_quality_check")?.let {
                            it.optInt("download_rpm_final", it.optInt("download_rpm", -1))
                        } ?: -1
                    }.thenBy { row ->
                        row.optJSONObject("network_quality_check")?.optDouble("download_variation_pct", Double.NaN)
                            ?.takeIf { it.isFinite() } ?: Double.POSITIVE_INFINITY
                    }.thenBy { row ->
                        row.optJSONObject("network_quality_check")?.optLong("idle_latency_ms", Long.MAX_VALUE)
                            ?.takeIf { it > 0L } ?: Long.MAX_VALUE
                    }
                )
            }
            val passedCount = ordered.count { it.optString("status") == "passed" }
            val now = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US)
                .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(java.util.Date())
            val receipt = JSONObject().put("schema_version", 2).put("status", if (ordered.size == names.size) "completed" else "partial")
                .put("task_id", task).put("created_at", now).put("completed_at", now)
                .put("candidate_sha256", hash).put("candidate_commit", bundle.candidateCommit)
                .put("candidate_commits", JSONArray().put(bundle.candidateCommit)).put("candidate_batch_count", 1)
                .put("candidate_batch_size", BATCH_SIZE)
                .put("queue_candidate_count", names.size).put("receipt_candidate_count", ordered.size)
                .put("candidate_source", "published-subscriptions candidate snapshot").put("device", "android")
                .put("workers", workers)
                .put("network_quality_workers", NETWORK_QUALITY_WORKERS)
                .put("network_quality_max_runtime_seconds", NETWORK_QUALITY_MAX_RUNTIME_SECONDS)
                .put("network_quality_engine", "runtime-detected-per-node")
                .put("probe_pipeline", JSONArray().put("tcp").put("singbox_proxy").put("application_sites").put("streaming").put("download_prefilter").put("network_quality"))
                .put("service_timeout_seconds", 5).put("service_retry_attempts", 1).put("streaming_timeout_seconds", 8)
                .put("confirmed_dead_requires_control_node", true)
                 .put("service_urls", JSONObject().put("youtube", "https://www.youtube.com/").put("telegram", "https://web.telegram.org/")
                    .put("google", "https://www.google.com/generate_204").put("chatgpt", "https://chatgpt.com/")
                    .put("github", "https://github.com/").put("wikipedia", "https://www.wikipedia.org/")
                    .put("discord", "https://discord.com/").put("reddit", "https://www.reddit.com/")
                    .put("x", "https://x.com/"))
                                .put("streaming_urls", JSONObject().put("netflix", "https://www.netflix.com/title/80018499")
                    .put("youtube_premium", "https://www.youtube.com/premium").put("disney_plus", "https://www.disneyplus.com/")
                    .put("bilibili", "https://api.bilibili.com/x/web-interface/nav").put("spotify", "https://open.spotify.com/").put("tiktok", "https://www.tiktok.com/"))
                 .put("summary", JSONObject().put("tested", ordered.size).put("total", names.size)
                    .put("passed", passedCount).put("failed", ordered.size - passedCount))
                .put("results", JSONArray(ordered))
            val taskDir = File(filesDir, "receipts/$task")
            check(taskDir.mkdirs()) { "无法创建回执目录" }
            val receiptFile = File(taskDir, "receipt.json")
            atomicWrite(receiptFile, (receipt.toString(2) + "\n").toByteArray(Charsets.UTF_8))
            atomicWrite(File(taskDir, "receipt.candidate.yaml"), candidateBytes)
            atomicWrite(File(taskDir, "receipt.manifest.json"), bundle.manifestFile.readBytes())
            onProgress("本地回执已生成：" + receiptFile.absolutePath)
            return Outcome(task, receiptFile, ordered.size, names.size, passedCount,
                if (ordered.size == names.size) "completed" else "partial")
        } finally {
            try {
                stopExecutor(pool)
            } finally {
                singBoxCore?.stop()
            }
        }
    }

    /** Stop probe workers before tearing down the sing-box batch core. */
    private fun stopExecutor(executor: ExecutorService) {
        executor.shutdownNow()
        check(executor.awaitTermination(10, TimeUnit.SECONDS)) {
            "测速工作线程未能在 10 秒内退出；拒绝释放 sing-box 运行环境"
        }
    }

    private fun waitSingBoxApi(api: String, secret: String, core: SingBoxCoreManager) {
        var last: Exception? = null
        repeat(12) {
            check(core.isRunning()) { "sing-box 批次核心提前退出" }
            try {
                apiCall("$api/version", secret, "GET")
                return
            } catch (error: Exception) {
                last = error
                Thread.sleep(250)
            }
        }
        throw ProbeInfrastructureException("sing-box Clash API 启动失败", last)
    }

    private fun selectSingBox(
        api: String,
        secret: String,
        selector: String,
        outboundTag: String,
        displayName: String,
        expectedType: String
    ): JSONObject {
        val encodedSelector = java.net.URLEncoder.encode(selector, "UTF-8").replace("+", "%20")
        val encodedTag = java.net.URLEncoder.encode(outboundTag, "UTF-8").replace("+", "%20")
        apiCall("$api/proxies/$encodedSelector", secret, "PUT",
            JSONObject().put("name", outboundTag).toString().toByteArray())
        val selected = try {
            JSONObject(String(apiCall("$api/proxies/$encodedSelector", secret, "GET"), Charsets.UTF_8))
        } catch (error: Exception) {
            throw ProbeInfrastructureException("sing-box selector 响应 JSON 无法解析：$selector", error)
        }
        check(selected.optString("now") == outboundTag) {
            "sing-box selector 未切换到目标节点：$displayName"
        }
        val all = selected.optJSONArray("all")
            ?: throw ProbeInfrastructureException("sing-box selector 未返回候选 outbound 列表：$selector")
        val available = (0 until all.length()).map { all.optString(it) }
        check(outboundTag in available) { "sing-box selector 不包含目标 outbound：$displayName" }
        val node = try {
            JSONObject(String(apiCall("$api/proxies/$encodedTag", secret, "GET"), Charsets.UTF_8))
        } catch (error: Exception) {
            throw ProbeInfrastructureException("sing-box 目标 outbound 运行时对象无法解析：$displayName", error)
        }
        val runtimeType = node.optString("type").trim().lowercase()
        val expected = expectedType.trim().lowercase()
        val aliases = mapOf("ss" to "shadowsocks", "hy2" to "hysteria2", "socks5" to "socks")
        val typeMatches = runtimeType == expected ||
            runtimeType == aliases[expected] || aliases[runtimeType] == expected
        check(runtimeType.isNotBlank() && typeMatches) {
            "sing-box 目标 outbound 类型不匹配：$displayName expected=$expected actual=$runtimeType"
        }
        return JSONObject().put("status", "passed")
            .put("core", "sing-box").put("selector", selector)
            .put("selected_name", displayName).put("selected_outbound", outboundTag)
            .put("runtime_type", runtimeType)
    }

    private class ProbeInfrastructureException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

    /**
     * Classifies HTTP and transport failures from the sing-box-routed request. A returned 4xx (except controller/auth
     * errors) means this selected proxy failed the URL probe; transport/controller
     * failures abort the task so they are never recorded as a bad node.
     */
    private fun classifyProbeException(error: Throwable): String {
        val message = error.message.orEmpty()
        val httpCode = Regex("""HTTP\s+(\d{3})""").find(message)
            ?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (httpCode == 403 || httpCode == 429) return "service_restricted"
        if (httpCode != null) return "http_rejected"
        if (message.contains("redirected to unexpected host", true) ||
            message.contains("content type invalid", true) ||
            message.contains("empty body", true)) return "http_rejected"

        var current: Throwable? = error
        while (current != null) {
            when (current) {
                is SocketTimeoutException -> return "timeout"
                is UnknownHostException -> return "dns_failed"
                is SSLException -> return "tls_failed"
                is SocketException -> return "connection_failed"
            }
            current = current.cause
        }
        if (message.contains("下载不完整")) return "incomplete"
        return "test_error"
    }

    /**
     * Talks to the Sing-box controller over a raw IPv6 loopback socket.
     * Android cleartext policy blocks HttpURLConnection for this local HTTP
     * endpoint on some devices. A raw socket avoids that policy path while
     * the strict URL validation below prevents connecting anywhere except ::1.
     */
    private fun apiCall(url: String, secret: String, method: String, body: ByteArray? = null): ByteArray {
        val endpoint = URL(url)
        require(endpoint.protocol == "http" && endpoint.host.removePrefix("[").removeSuffix("]") == "::1") {
            "sing-box API 只允许通过 IPv6 loopback HTTP 访问"
        }
        require(endpoint.userInfo == null && endpoint.ref == null) { "sing-box API URL 不允许 user-info 或 fragment" }
        require(method == "GET" || method == "POST" || method == "PUT" || method == "DELETE") {
            "sing-box API HTTP method 不受支持：$method"
        }
        val port = if (endpoint.port >= 0) endpoint.port else 80
        val path = (endpoint.file.ifEmpty { "/" }).let { if (it.startsWith("/")) it else "/$it" }
        val socket = java.net.Socket()
        try {
            socket.connect(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(
                0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1
            )), port), 8000)
            socket.soTimeout = 8000
            val output = socket.getOutputStream()
            val headers = buildString {
                append(method).append(' ').append(path).append(" HTTP/1.1\r\n")
                append("Host: [::1]:").append(port).append("\r\n")
                append("Authorization: Bearer ").append(secret).append("\r\n")
                append("Connection: close\r\n")
                if (body != null) {
                    append("Content-Type: application/json\r\n")
                    append("Content-Length: ").append(body.size).append("\r\n")
                }
                append("\r\n")
            }
            output.write(headers.toByteArray(Charsets.US_ASCII))
            if (body != null) output.write(body)
            output.flush()

            val input = java.io.BufferedInputStream(socket.getInputStream())
            fun readLine(limit: Int = 16 * 1024): String {
                val line = ByteArrayOutputStream()
                var previous = -1
                while (line.size() <= limit) {
                    val next = input.read()
                    if (next < 0) throw java.io.IOException("sing-box API 响应头意外结束")
                    if (previous == 13 && next == 10) {
                        val bytes = line.toByteArray()
                        return String(bytes, 0, (bytes.size - 1).coerceAtLeast(0), Charsets.US_ASCII)
                    }
                    line.write(next)
                    previous = next
                }
                throw java.io.IOException("sing-box API 响应行超过限制")
            }

            val statusLine = readLine()
            val statusMatch = Regex("^HTTP/1\\.[01] ([0-9]{3})(?: .*)?$").matchEntire(statusLine)
                ?: throw java.io.IOException("sing-box API 状态行无效：$statusLine")
            val code = statusMatch.groupValues[1].toInt()
            val responseHeaders = LinkedHashMap<String, String>()
            var headerBytes = statusLine.length
            while (true) {
                val line = readLine()
                headerBytes += line.length
                if (headerBytes > 64 * 1024) throw java.io.IOException("sing-box API 响应头超过 64 KiB")
                if (line.isEmpty()) break
                val split = line.indexOf(':')
                if (split <= 0) throw java.io.IOException("sing-box API 响应头格式无效")
                val name = line.substring(0, split).trim().lowercase()
                val value = line.substring(split + 1).trim()
                responseHeaders[name] = listOfNotNull(responseHeaders[name], value).joinToString(", ")
            }

            // /proxies/{selector} can contain thousands of nodes. Read the
            // complete body, but never accept a truncated response over 4 MiB.
            val bytes = when {
                code == 204 || code == 304 || method == "HEAD" -> ByteArray(0)
                responseHeaders["transfer-encoding"]?.lowercase()?.split(',')?.any { it.trim() == "chunked" } == true -> {
                    val out = ByteArrayOutputStream()
                    while (true) {
                        val sizeLine = readLine(1024).substringBefore(';').trim()
                        val size = sizeLine.toLongOrNull(16)
                            ?: throw java.io.IOException("sing-box API chunk 长度无效")
                        if (size == 0L) {
                            while (readLine().isNotEmpty()) { /* consume trailers */ }
                            break
                        }
                        if (size > MAX_API_RESPONSE_BYTES || out.size().toLong() + size > MAX_API_RESPONSE_BYTES) {
                            throw ProbeInfrastructureException("sing-box API 响应超过 4 MiB 上限，拒绝解析不完整数据")
                        }
                        var remaining = size
                        val buffer = ByteArray(8192)
                        while (remaining > 0) {
                            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                            if (count < 0) throw java.io.IOException("sing-box API chunk 数据意外结束")
                            out.write(buffer, 0, count)
                            remaining -= count
                        }
                        if (input.read() != 13 || input.read() != 10) throw java.io.IOException("sing-box API chunk 终止符无效")
                    }
                    out.toByteArray()
                }
                responseHeaders["content-length"] != null -> {
                    val length = responseHeaders["content-length"]!!.toLongOrNull()
                        ?: throw java.io.IOException("sing-box API Content-Length 无效")
                    if (length > MAX_API_RESPONSE_BYTES) throw ProbeInfrastructureException("sing-box API 响应超过 4 MiB 上限，拒绝解析不完整数据")
                    val out = ByteArrayOutputStream(length.toInt())
                    val buffer = ByteArray(8192)
                    var remaining = length
                    while (remaining > 0) {
                        val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                        if (count < 0) throw java.io.IOException("sing-box API 响应体意外结束")
                        out.write(buffer, 0, count)
                        remaining -= count
                    }
                    out.toByteArray()
                }
                else -> bounded(input, MAX_API_RESPONSE_BYTES + 1).also {
                    if (it.size > MAX_API_RESPONSE_BYTES) throw ProbeInfrastructureException("sing-box API 响应超过 4 MiB 上限，拒绝解析不完整数据")
                }
            }
            check(code in 200..299) { "sing-box API HTTP $code: " + String(bytes, Charsets.UTF_8).take(300) }
            return bytes
        } finally {
            socket.close()
        }
    }

    private fun checkApp(name: String, target: String, proxy: Proxy): JSONObject {
        val started = System.nanoTime()
        val first = checkAppAttempt(name, target, proxy)
        if (!PhoneProbeRetryPolicy.shouldRetry(first.optString("status"))) {
            return first.put("attempt_count", 1)
                .put("total_elapsed_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
        }
        // Retry transient transport failures once; policy/HTTP rejections are not retried.
        val second = checkAppAttempt(name, target, proxy)
        return second.put("attempt_count", 2)
            .put("retry_reason", "first_attempt_timeout")
            .put("first_attempt", first)
            .put("total_elapsed_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
    }

    private fun checkAppAttempt(name: String, target: String, proxy: Proxy): JSONObject {
        val start = System.nanoTime()
        var active: HttpURLConnection? = null
        return try {
            var url = URL(target); var redirects = 0
            var c: HttpURLConnection
            while (true) {
                c = url.openConnection(proxy) as HttpURLConnection
                active = c
                c.instanceFollowRedirects = false; c.connectTimeout = 5000; c.readTimeout = 5000
                c.setRequestProperty("User-Agent", "AutoSubHub-Android/0.1")
                val code = c.responseCode
                if (code in REDIRECTS && redirects < 8 && c.getHeaderField("Location") != null) {
                    val next = URL(url, c.getHeaderField("Location")); c.disconnect(); active = null; url = next; redirects++
                } else break
            }
            val code = c.responseCode
            val expectedCode = if (name == "google") 204 else 200
            if (code != expectedCode) {
                val resultStatus = if (code == 403 || code == 429) "service_restricted" else "http_rejected"
                active?.disconnect()
                return JSONObject().put("status", resultStatus).put("http_status", code)
                    .put("error_type", "http_rejected")
                    .put("error_message", "$name returned HTTP $code")
                    .put("elapsed_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start))
            }
            val host = url.host.removePrefix("www.").lowercase()
            val original = URL(target).host.removePrefix("www.").lowercase()
            val allowed = mapOf(
                "youtube" to setOf("youtube.com", "youtube-nocookie.com"),
                "telegram" to setOf("telegram.org"),
                "google" to setOf("google.com"),
                "chatgpt" to setOf("chatgpt.com", "openai.com"),
                "github" to setOf("github.com"),
                "wikipedia" to setOf("wikipedia.org"),
                "discord" to setOf("discord.com"),
                "reddit" to setOf("reddit.com"),
                "x" to setOf("x.com", "twitter.com")
            )[name].orEmpty()
            check(host == original || host.endsWith(".$original") || allowed.any { host == it || host.endsWith(".$it") }) {
                "$name redirected to unexpected host: $host"
            }
            val type = c.getHeaderField("Content-Type").orEmpty().lowercase()
            val sample = if (name == "google") 0 else c.inputStream.use { it.read(ByteArray(1024)).coerceAtLeast(0) }
            if (name != "google") {
                check(sample > 0) { "$name returned empty body" }
                check(type.contains("text/html") || type.contains("application/xhtml+xml")) { "$name content type invalid: $type" }
            }
            val result = JSONObject().put("status", "passed").put("status_code", code).put("redirect_count", redirects).put("content_type", type).put("sample_bytes", sample)
                .put("elapsed_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start))
            active?.disconnect()
            result
        } catch (e: Exception) {
            active?.disconnect()
            JSONObject().put("status", classifyProbeException(e))
                .put("error", e.javaClass.simpleName)
                .put("error_type", e.javaClass.simpleName)
                .put("error_message", e.message.orEmpty().take(500))
                .put("elapsed_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start))
        }
    }

    /** Verify an actual HTTP transaction through the selected sing-box listener; no IP discovery or DIRECT fallback. */
    private fun checkProxyConnectivity(proxy: Proxy): JSONObject {
        val started = System.nanoTime()
        var active: HttpURLConnection? = null
        return try {
            val connection = URL("https://www.google.com/generate_204").openConnection(proxy) as HttpURLConnection
            active = connection
            connection.connectTimeout = 5000
            connection.readTimeout = 5000
            connection.setRequestProperty("User-Agent", "AutoSubHub-SingBox-Probe/1.0")
            val code = connection.responseCode
            check(code == 204) { "Sing-box 实际代理请求 HTTP $code" }
            JSONObject().put("status", "passed").put("http_status", code)
                .put("elapsed_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
        } catch (error: Exception) {
            JSONObject().put("status", "failed").put("error_type", error.javaClass.simpleName)
                .put("error_message", error.message.orEmpty().take(400))
                .put("elapsed_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
        } finally { active?.disconnect() }
    }

    private fun checkStreaming(name: String, target: String, proxy: Proxy): JSONObject {
        val started = System.nanoTime()
        var active: HttpURLConnection? = null
        return try {
            val c = URL(target).openConnection(proxy) as HttpURLConnection
            active = c
            c.instanceFollowRedirects = name != "disney_plus"
            c.connectTimeout = 8000
            c.readTimeout = 8000
            c.setRequestProperty("User-Agent", "AutoSubHub-Streaming-Check/1.0")
            if (name == "bilibili") c.setRequestProperty("Referer", "https://www.bilibili.com/")
            val code = c.responseCode
            val limit = when (name) {
                "youtube_premium", "disney_plus" -> 200_000
                "bilibili" -> 65_536
                else -> 65_536
            }
            val stream = if (code in 200..399) c.inputStream else c.errorStream
            val body = stream?.use { bounded(it, limit) } ?: ByteArray(0)
            val contentType = c.getHeaderField("Content-Type").orEmpty()
            val finalUrl = c.url.toString()
            c.disconnect()
            active = null
            StreamingVerdictClassifier.classify(name, code, body).put("elapsed_ms",
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
                .put("content_type", contentType)
                .put("final_url", finalUrl)
                .put("sample_bytes", body.size)
        } catch (e: Exception) {
            active?.disconnect()
            JSONObject().put("status", "unknown").put("confidence", "low")
                .put("detail", e.javaClass.simpleName + ": " + e.message.orEmpty().take(240))
                .put("elapsed_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
        }
    }

    /**
     * Allocate ports on the same IPv6 loopback interface used by sing-box.
     * Android may apply different socket policy to IPv4 and IPv6 loopback.
     */
    private fun allocateLoopbackPort(): Int {
        return ServerSocket().use { socket ->
            socket.reuseAddress = false
            socket.bind(InetSocketAddress(InetAddress.getByName("::1"), 0))
            socket.localPort
        }
    }

    private fun reservePorts(count: Int, excluded: Int): Int {
        val loopback = InetAddress.getByName("::1")
        repeat(80) {
            val p = allocateLoopbackPort()
            if (p !in 1024..(65535 - count + 1) || excluded in p until (p + count)) {
                return@repeat
            }

            // The first free port does not prove that the following worker ports
            // are free. Probe the entire contiguous range before starting sing-box;
            // otherwise a later inbound (for example probe-in-04) can fail at bind.
            val reservations = ArrayList<ServerSocket>(count)
            val rangeAvailable = try {
                for (port in p until (p + count)) {
                    val socket = ServerSocket()
                    try {
                        socket.reuseAddress = false
                        socket.bind(InetSocketAddress(loopback, port))
                        reservations.add(socket)
                    } catch (error: Exception) {
                        socket.close()
                        throw error
                    }
                }
                true
            } catch (_: Exception) {
                false
            } finally {
                reservations.forEach { socket ->
                    try { socket.close() } catch (_: Exception) { }
                }
            }

            if (rangeAvailable) return p
        }
        error("无法分配完整连续的 IPv6 本地测速端口范围")
    }

    private fun bounded(input: java.io.InputStream, max: Int): ByteArray {
        val out = ByteArrayOutputStream(); val buf = ByteArray(8192)
        while (true) { val n = input.read(buf); if (n < 0) break
            val take = minOf(n, max - out.size()); if (take > 0) out.write(buf, 0, take)
            if (out.size() >= max) break
        }
        return out.toByteArray()
    }

    private fun atomicWriteReceiptFromBatches(file: File, metadata: JSONObject, batchFiles: List<File>) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        try {
            java.io.BufferedWriter(java.io.OutputStreamWriter(tmp.outputStream(), Charsets.UTF_8)).use { writer ->
                val prefix = metadata.toString()
                check(prefix.endsWith("}")) { "回执元数据 JSON 格式错误" }
                writer.write(prefix.substring(0, prefix.length - 1))
                writer.write(",\"results\":[")
                var first = true
                batchFiles.forEach { batchFile ->
                    val rows = JSONArray(batchFile.readText())
                    for (index in 0 until rows.length()) {
                        if (!first) writer.write(",")
                        writer.write(rows.getJSONObject(index).toString())
                        first = false
                    }
                }
                writer.write("]}")
                writer.flush()
            }
            java.nio.file.Files.move(tmp.toPath(), file.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
    }

    private fun atomicWrite(file: File, bytes: ByteArray) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        try {
            tmp.outputStream().use { it.write(bytes); it.flush() }
            java.nio.file.Files.move(tmp.toPath(), file.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } finally { tmp.delete() }
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }
    
    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun atomicCopy(source: File, target: File) {
        target.parentFile?.let { check(it.mkdirs() || it.isDirectory) }
        val tmp = File(target.parentFile, target.name + ".tmp")
        source.inputStream().buffered().use { input ->
            tmp.outputStream().buffered().use { output -> input.copyTo(output) }
        }
        java.nio.file.Files.move(tmp.toPath(), target.toPath(),
            java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }

    companion object {
        private const val DOWNLOAD_PREFILTER_WORKERS = PhoneProbeStagePolicy.DOWNLOAD_PREFILTER_WORKERS
        private const val NETWORK_QUALITY_WORKERS = PhoneProbeStagePolicy.NETWORK_QUALITY_WORKERS
        private const val NETWORK_QUALITY_MAX_RUNTIME_SECONDS = 20
        private const val NETWORK_QUALITY_IDLE_TIMEOUT_SECONDS = 10
        private const val NETWORK_QUALITY_NO_DOWNLOAD_SECONDS = 3
        private const val NETWORK_QUALITY_LOW_SPEED_THRESHOLD_BPS = 10_000L
        private const val NETWORK_QUALITY_LOW_SPEED_DURATION_SECONDS = 10
        private const val NETWORK_QUALITY_SKIP_UPLOAD = true
        private const val NETWORK_QUALITY_STABLE_SECONDS = 2
        private const val NETWORK_QUALITY_STABLE_THRESHOLD = 5.0
        private const val NETWORK_QUALITY_DNS_PREFLIGHT_TIMEOUT_MS = 3000
        private const val NETWORK_QUALITY_MINIMUM_VALID_SPEED_BPS = 100_000L
        private const val NETWORK_QUALITY_MINIMUM_VALID_DURATION_SECONDS = 2
        private const val NETWORK_QUALITY_DIAGNOSTIC_THRESHOLD_BPS = 40_000_000L
        private const val MAX_API_RESPONSE_BYTES = 4 * 1024 * 1024
        private const val BATCH_SIZE = 1000
        private const val DEFAULT_TCP_WORKERS = 300
        private const val MAX_TCP_WORKERS = 300
        private val REDIRECTS = setOf(301, 302, 303, 307, 308)
    }
}
