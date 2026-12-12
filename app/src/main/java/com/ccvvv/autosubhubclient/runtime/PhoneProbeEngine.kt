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
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

/** Native phone probe with config identity, Mihomo selection, exit-IP, app, transfer and streaming gates. */
class PhoneProbeEngine(private val core: MihomoCoreManager, private val filesDir: File) {
    data class Outcome(val taskId: String, val receiptFile: File, val tested: Int,
        val total: Int, val passed: Int, val status: String)

    fun run(
        bundle: CandidateSubscriptionBundle,
        workers: Int,
        tcpWorkers: Int = DEFAULT_TCP_WORKERS,
        skipTcpPreflight: Boolean = false,
        tcpResults: Map<String, JSONObject> = emptyMap(),
        skipBatchWrapper: Boolean = false,
        onProgress: (String) -> Unit = {}
    ): Outcome {
        require(workers in 1..20)
        require(tcpWorkers in 1..MAX_TCP_WORKERS)
        if (bundle.candidateCount > BATCH_SIZE && !skipBatchWrapper) {
            val originalBytes = bundle.candidateFile.readBytes()
            val originalHash = sha256(originalBytes)
            require(originalHash.equals(bundle.candidateSha256, true)) { "候选订阅 SHA-256 不匹配" }
            val manifest = JSONObject(bundle.manifestFile.readText())
            val allNodes = manifest.getJSONArray("nodes")
            require(allNodes.length() == bundle.candidateCount) { "候选节点数量与 manifest 不一致" }
            val yamlOptions = LoaderOptions().apply {
                maxAliasesForCollections = 50
                codePointLimit = 64 * 1024 * 1024
                setAllowDuplicateKeys(false)
            }
            val yamlRoot = Yaml(SafeConstructor(yamlOptions)).load<Any?>(String(originalBytes, Charsets.UTF_8)) as? Map<*, *>
                ?: error("候选 YAML 根节点不是映射")
            val originalProxies = yamlRoot["proxies"] as? List<*>
                ?: error("候选 YAML 缺少 proxies 列表")
            val proxyByName = LinkedHashMap<String, Any?>()
            originalProxies.forEachIndexed { index, item ->
                val proxy = item as? Map<*, *> ?: error("proxies[$index] 不是映射")
                val rawName = proxy["name"]?.toString().orEmpty()
                val canonicalName = rawName.trim()
                require(canonicalName.isNotEmpty() && proxyByName.put(canonicalName, item) == null) {
                    "候选 YAML 节点名称为空或规范化后重复：$canonicalName"
                }
            }
            val batchRanges = (0 until allNodes.length()).toList().chunked(BATCH_SIZE)
            val checkpointRoot = File(filesDir, "probe-batch-checkpoints/$originalHash")
            val checkpointFile = File(checkpointRoot, "checkpoint.json")
            val existingCheckpoint = if (checkpointFile.isFile) {
                runCatching { JSONObject(checkpointFile.readText()) }.getOrNull()
            } else null
            val reusableCheckpoint = existingCheckpoint != null &&
                existingCheckpoint.optInt("checkpoint_version", -1) == 2 &&
                existingCheckpoint.optString("candidate_sha256") == originalHash &&
                existingCheckpoint.optString("candidate_commit") == bundle.candidateCommit &&
                existingCheckpoint.optInt("candidate_count", -1) == bundle.candidateCount &&
                existingCheckpoint.optInt("batch_size", -1) == BATCH_SIZE
            if (!reusableCheckpoint) checkpointRoot.deleteRecursively()
            check(checkpointRoot.mkdirs() || checkpointRoot.isDirectory) { "无法创建分批断点目录" }
            val checkpoint = if (reusableCheckpoint) existingCheckpoint!! else JSONObject()
                .put("checkpoint_version", 2)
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
            val nodeIndexByName = (0 until allNodes.length()).associate {
                allNodes.getJSONObject(it).getString("name").trim() to it
            }
            require(nodeIndexByName.size == allNodes.length()) { "manifest 节点名称规范化后重复" }
            val uniqueNodeIds = (0 until allNodes.length()).map { allNodes.getJSONObject(it).getString("node_id") }.toSet()
            require(uniqueNodeIds.size == allNodes.length()) { "manifest 包含重复 node_id" }
            val dependencyByName = proxyByName.mapValues { (_, value) ->
                (value as? Map<*, *>)?.get("dialer-proxy")?.toString()?.trim().orEmpty()
            }
            try {
                // GLOBAL STAGE A: all TCP batches must finish before any Mihomo runtime starts.
                val tcpRowsById = LinkedHashMap<String, JSONObject>()
                batchRanges.forEachIndexed { batchIndex, indexes ->
                    val batchNumber = batchIndex + 1
                    val tcpFile = File(checkpointRoot, "tcp-batch-$batchNumber.json")
                    val savedTcp = if (tcpFile.isFile) runCatching { JSONArray(tcpFile.readText()) }.getOrNull() else null
                    if (savedTcp != null && savedTcp.length() == indexes.size) {
                        for (i in 0 until savedTcp.length()) { val row = savedTcp.getJSONObject(i); tcpRowsById[row.getString("node_id")] = row }
                        onProgress("TCP 阶段第 " + batchNumber + "/" + batchRanges.size + " 批从断点恢复")
                        return@forEachIndexed
                    }
                    val targetNames = indexes.map { allNodes.getJSONObject(it).getString("name").trim() }
                    val includedIndexes = LinkedHashSet<Int>()
                    val dependencyQueue = java.util.ArrayDeque<String>()
                    targetNames.forEach { dependencyQueue.addLast(it) }
                    while (dependencyQueue.isNotEmpty()) {
                        val name = dependencyQueue.removeFirst()
                        val index = nodeIndexByName[name] ?: error("节点 " + name + " 引用了不在 manifest 中的 dialer-proxy")
                        if (includedIndexes.add(index)) { val dep = dependencyByName[name].orEmpty(); if (dep.isNotBlank()) dependencyQueue.addLast(dep) }
                    }
                    val includedNames = includedIndexes.sorted().map { allNodes.getJSONObject(it).getString("name").trim() }
                    val selectedProxies = includedNames.map { name -> proxyByName[name] ?: error("候选 YAML 找不到节点：" + name) }
                    val batchYamlRoot = LinkedHashMap<Any?, Any?>()
                    yamlRoot.forEach { (key, value) -> batchYamlRoot[key] = value }
                    batchYamlRoot["proxies"] = selectedProxies
                    val batchBytes = Yaml().dump(batchYamlRoot).toByteArray(Charsets.UTF_8)
                    val batchCandidate = File(batchRoot, "tcp-candidate-" + batchNumber + ".yaml")
                    val batchManifestFile = File(batchRoot, "tcp-manifest-" + batchNumber + ".json")
                    batchCandidate.writeBytes(batchBytes)
                    val batchManifest = JSONObject()
                    val manifestKeys = manifest.keys()
                    while (manifestKeys.hasNext()) { val key = manifestKeys.next(); if (key != "nodes") batchManifest.put(key, manifest.get(key)) }
                    val subsetNodes = JSONArray()
                    includedIndexes.sorted().forEach { subsetNodes.put(allNodes.getJSONObject(it)) }
                    batchManifest.put("nodes", subsetNodes)
                    batchManifestFile.writeText(batchManifest.toString())
                    val batchNames = (0 until subsetNodes.length()).map { subsetNodes.getJSONObject(it).getString("name").trim() }
                    val records = CandidateProxyValidator.parseAndMatch(String(batchBytes, Charsets.UTF_8), batchNames)
                    val endpoints = TcpPreflight.endpoints(records)
                    val tcpPool = Executors.newFixedThreadPool(minOf(tcpWorkers, targetNames.size))
                    val tcpBatchRows = try {
                        targetNames.map { name -> tcpPool.submit(Callable {
                            val node = allNodes.getJSONObject(nodeIndexByName.getValue(name))
                            val endpoint = endpoints[name] ?: error("找不到节点 TCP 端点：" + name)
                            val result = TcpPreflight.test(endpoint)
                            val passed = result.status != "failed"
                            JSONObject().put("node_id", node.getString("node_id")).put("status", if (passed) "tcp_passed" else "failed")
                                .put("failure_stage", if (passed) JSONObject.NULL else "tcp_preflight")
                                .put("tcp_check", JSONObject().put("status", result.status).put("endpoint_applicable", endpoint.applicable)
                                    .put("endpoint_reason", endpoint.reason).put("elapsed_ms", result.elapsedMs)
                                    .put("error_type", result.errorType).put("error_message", result.errorMessage))
                        }) }.map { it.get() }
                    } finally { stopExecutor(tcpPool) }
                    val byId = tcpBatchRows.associateBy { it.getString("node_id") }
                    val ordered = JSONArray()
                    indexes.forEach { index ->
                        val id = allNodes.getJSONObject(index).getString("node_id")
                        val row = byId[id] ?: error("TCP 阶段回执缺少节点：" + id)
                        ordered.put(row); tcpRowsById[id] = row
                    }
                    atomicWrite(tcpFile, ordered.toString().toByteArray(Charsets.UTF_8))
                    batchCandidate.delete(); batchManifestFile.delete()
                    onProgress("TCP 阶段第 " + batchNumber + "/" + batchRanges.size + " 批完成（" + indexes.size + " 个目标）")
                }
                require(tcpRowsById.size == bundle.candidateCount) { "全局 TCP 阶段回执不完整：" + tcpRowsById.size + "/" + bundle.candidateCount }
                checkpoint.put("completed_tcp_batches", JSONArray((1..batchRanges.size).toList()))
                atomicWrite(checkpointFile, (checkpoint.toString(2) + "\n").toByteArray(Charsets.UTF_8))
                val tcpInfoByName = (0 until allNodes.length()).associate { index ->
                    val node = allNodes.getJSONObject(index)
                    node.getString("name").trim() to (tcpRowsById[node.getString("node_id")]?.optJSONObject("tcp_check") ?: JSONObject())
                }
                val runtimeIndexes = (0 until allNodes.length()).filter { index ->
                    val id = allNodes.getJSONObject(index).getString("node_id")
                    tcpRowsById[id]?.optString("status") == "tcp_passed"
                }
                val runtimeRanges = runtimeIndexes.chunked(BATCH_SIZE)
                onProgress("全部 TCP 批次已完成；通过 TCP 的 " + runtimeIndexes.size + " 个节点重新分批，开始 Mihomo 真实代理阶段")
                runtimeRanges.forEachIndexed { batchIndex, indexes ->
                    val batchNumber = batchIndex + 1
                    val savedBatchFile = File(checkpointRoot, "runtime-batch-$batchNumber.json")
                    if (savedBatchFile.isFile && runCatching { JSONArray(savedBatchFile.readText()).length() == indexes.size }.getOrDefault(false)) {
                        val resumedPercent = (batchNumber * 100 / runtimeRanges.size).coerceIn(0, 100)
                        onProgress("第 $batchNumber/${runtimeRanges.size} 批已从本地断点恢复：$resumedPercent%")
                        return@forEachIndexed
                    }
                                        val batchNames = indexes.map { allNodes.getJSONObject(it).getString("name").trim() }
                    val selectedIds = indexes.map { allNodes.getJSONObject(it).getString("node_id") }.toSet()
                    // Keep dialer-proxy dependencies beside the nodes that reference them.
                    // Dependencies may be tested again in their own batch, but only their
                    // owning batch contributes their row to the final 24k-node receipt.
                    val includedIndexes = LinkedHashSet<Int>()
                    val dependencyQueue = java.util.ArrayDeque<String>()
                    batchNames.forEach { dependencyQueue.addLast(it) }
                    while (dependencyQueue.isNotEmpty()) {
                        val name = dependencyQueue.removeFirst()
                        val index = nodeIndexByName[name] ?: error("节点 $name 引用了不在 manifest 中的 dialer-proxy")
                        if (includedIndexes.add(index)) {
                            val dependency = dependencyByName[name].orEmpty()
                            if (dependency.isNotBlank()) dependencyQueue.addLast(dependency)
                        }
                    }
                    val includedNames = includedIndexes.sorted().map { allNodes.getJSONObject(it).getString("name").trim() }
                    val selectedProxies = includedNames.map { name ->
                        proxyByName[name] ?: error("候选 YAML 找不到 manifest 节点：$name")
                    }
                    val batchYamlRoot = LinkedHashMap<Any?, Any?>()
                    yamlRoot.forEach { (key, value) -> batchYamlRoot[key] = value }
                    batchYamlRoot["proxies"] = selectedProxies
                    val batchYaml = Yaml().dump(batchYamlRoot)
                    val batchCandidate = File(batchRoot, "candidate-$batchNumber.yaml")
                    val batchManifestFile = File(batchRoot, "manifest-$batchNumber.json")
                    val batchBytes = batchYaml.toByteArray(Charsets.UTF_8)
                    batchCandidate.writeBytes(batchBytes)
                    // Copy only manifest metadata; never clone the complete 24k-node array per batch.
                    val batchManifest = JSONObject()
                    val manifestKeys = manifest.keys()
                    while (manifestKeys.hasNext()) {
                        val key = manifestKeys.next()
                        if (key != "nodes") batchManifest.put(key, manifest.get(key))
                    }
                    val subsetNodes = JSONArray()
                    includedIndexes.sorted().forEach { subsetNodes.put(allNodes.getJSONObject(it)) }
                    batchManifest.put("nodes", subsetNodes)
                    batchManifestFile.writeText(batchManifest.toString())
                    val batchBundle = CandidateSubscriptionBundle(
                        bundle.candidateCommit, batchCandidate, batchManifestFile,
                        sha256(batchBytes), batchBytes.size, includedIndexes.size
                    )
                    onProgress("准备测速：第 $batchNumber/${runtimeRanges.size} 批（${indexes.size} 个目标节点，含 ${includedIndexes.size - indexes.size} 个链式依赖）")
                    val runtimeTcpInfo = batchNames.associateWith { tcpInfoByName[it] ?: JSONObject() }
                    val outcome = run(batchBundle, workers, tcpWorkers,
                        skipTcpPreflight = true, tcpResults = runtimeTcpInfo, skipBatchWrapper = true) { message ->
                        val mapped = Regex("""(\d{1,3})%""").replace(message) { match ->
                            val local = match.groupValues[1].toInt().coerceIn(0, 100)
                            val global = (((batchIndex * 100) + local) / runtimeRanges.size).coerceIn(0, 100)
                            "$global%"
                        }
                        onProgress("第 $batchNumber/${runtimeRanges.size} 批：$mapped")
                    }
                    val batchReceipt = JSONObject(outcome.receiptFile.readText())
                    val batchRows = batchReceipt.getJSONArray("results")
                    val selectedRows = JSONArray()
                    for (rowIndex in 0 until batchRows.length()) {
                        val row = batchRows.getJSONObject(rowIndex)
                        if (row.optString("node_id") in selectedIds) selectedRows.put(row)
                    }
                    require(selectedRows.length() == indexes.size) {
                        "第 $batchNumber 批回执覆盖不完整：${selectedRows.length()}/${indexes.size}"
                    }
                    // Persist each completed batch before releasing its temporary Mihomo files.
                    atomicWrite(savedBatchFile, selectedRows.toString().toByteArray(Charsets.UTF_8))
                    checkpoint.put("completed_runtime_batches", JSONArray((1..runtimeRanges.size).filter {
                        File(checkpointRoot, "runtime-batch-$it.json").isFile
                    }))
                    atomicWrite(checkpointFile, (checkpoint.toString(2) + "\n").toByteArray(Charsets.UTF_8))
                    outcome.receiptFile.parentFile?.deleteRecursively()
                    batchCandidate.delete()
                    batchManifestFile.delete()
                    onProgress("第 $batchNumber/${runtimeRanges.size} 批已保存：${indexes.size}/${indexes.size}")
                }
                val runtimeRowsById = LinkedHashMap<String, JSONObject>()
                runtimeRanges.forEachIndexed { index, indexes ->
                    val saved = JSONArray(File(checkpointRoot, "runtime-batch-" + (index + 1) + ".json").readText())
                    require(saved.length() == indexes.size) { "真实代理阶段断点回执数量不匹配" }
                    for (i in 0 until saved.length()) {
                        val row = saved.getJSONObject(i)
                        runtimeRowsById[row.getString("node_id")] = row
                    }
                }
                val batchFiles = batchRanges.mapIndexed { index, indexes ->
                    val merged = JSONArray()
                    indexes.forEach { nodeIndex ->
                        val id = allNodes.getJSONObject(nodeIndex).getString("node_id")
                        val row = tcpRowsById[id]?.takeIf { it.optString("status") == "failed" }
                            ?: runtimeRowsById[id]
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
                    .put("min_speed_bps", PhoneNodeStatusClassifier.MIN_DOWNLOAD_SPEED_BPS)
                    .put("service_timeout_seconds", 5).put("service_retry_attempts", 1)
                    .put("streaming_timeout_seconds", 8)
                    .put("exit_ip_timeout_ms", 5000).put("exit_ip_retry_attempts", 3)
                    .put("exit_ip_retry_interval_ms", 1000)
                    .put("service_urls", JSONObject()
                        .put("youtube", "https://www.youtube.com/").put("telegram", "https://web.telegram.org/")
                        .put("google", "https://www.google.com/generate_204").put("chatgpt", "https://chatgpt.com/")
                        .put("github", "https://github.com/").put("wikipedia", "https://www.wikipedia.org/")
                        .put("discord", "https://discord.com/").put("reddit", "https://www.reddit.com/")
                        .put("x", "https://x.com/"))
                    .put("download_url", "https://speed.cloudflare.com/__down?bytes=5242880")
                    .put("max_download_bytes", 5242880)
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
                atomicWrite(File(taskDir, "receipt.candidate.yaml"), originalBytes)
                atomicWrite(File(taskDir, "receipt.manifest.json"), bundle.manifestFile.readBytes())
                onProgress("全部批次完成：$tested/${bundle.candidateCount}；回执已生成")
                checkpointRoot.deleteRecursively()
                return Outcome(task, receiptFile, tested, bundle.candidateCount, passed, "completed")
            } finally {
                batchRoot.deleteRecursively()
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
        val mihomoNamesByCanonical = LinkedHashMap<String, String>()
        for (i in 0 until nodeArray.length()) {
            val rawName = nodeArray.getJSONObject(i).getString("name")
            val canonicalName = rawName.trim()
            require(canonicalName.isNotEmpty()) { "manifest 节点名称为空" }
            require(mihomoNamesByCanonical.put(canonicalName, rawName) == null) {
                "manifest 节点名称规范化后重复：$canonicalName"
            }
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
        val dir = File(filesDir, "singbox").apply { mkdirs() }
        val apiPort = ServerSocket(0).use { it.localPort }
        val basePort = reservePorts(workers, apiPort)
        val secret = UUID.randomUUID().toString().replace("-", "")
        val api = "http://127.0.0.1:$apiPort"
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
                    .put("status", "pending").put("download_speed_bps", 0)
                    .put("stage_timings_ms", JSONObject())
                if (skipTcpPreflight) {
                    row.put("status", "tcp_passed")
                    tcpResults[name]?.let { row.put("tcp_check", it) }
                }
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
                    onProgress("正在测速:$stageLabel 无待测节点\n＊－－－－－－－－－－ $progressEnd%")
                    return
                }
                val nextIndex = java.util.concurrent.atomic.AtomicInteger(0)
                val completed = java.util.concurrent.atomic.AtomicInteger(0)
                val activeWorkers = minOf(stageWorkers, stageNames.size)
                val completion = java.util.concurrent.ExecutorCompletionService<Unit>(stageExecutor)
                val futures = (0 until activeWorkers).map { worker ->
                    completion.submit(Callable {
                        val selector = builtConfig?.selectorTags?.getOrNull(worker)
                            ?: "probe-selector-%02d".format(worker)
                        val proxy = if (stageLabel == "TCP") Proxy.NO_PROXY else
                            Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", basePort + worker))
                        while (true) {
                            val index = nextIndex.getAndIncrement()
                            if (index >= stageNames.size) break
                            val name = stageNames[index]
                            val row = rowsById.getValue(ids.getValue(name))
                            val stageTimes = row.getJSONObject("stage_timings_ms")
                            val stageStarted = System.nanoTime()
                            val before = (progressStart + completed.get() * (progressEnd - progressStart) / stageNames.size)
                                .coerceIn(progressStart, progressEnd)
                            onProgress("正在测速:$stageLabel / $name\n＊－－－－－－－－－－ $before%")
                            try {
                                action(name, selector, proxy, row, stageTimes)
                            } catch (e: ProbeInfrastructureException) {
                                throw e
                            } catch (e: Exception) {
                                row.put("status", "test_error")
                                    .put("error", e.javaClass.simpleName)
                                    .put("error_message", e.message.orEmpty().take(500))
                                    .put("failure_stage", stageLabel)
                            } finally {
                                val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stageStarted)
                                stageTimes.put(stageTimingKey + "_ms", elapsed)
                                stageTimes.put("total_elapsed_ms", stageTimes.optLong("total_elapsed_ms") + elapsed)
                                stageTimes.put("total_elapsed_seconds", stageTimes.optLong("total_elapsed_ms") / 1000.0)
                                row.put("stage_timings_ms", stageTimes)
                                Log.i("AutoSubHubProbe", "stage=" + stageLabel + " node=" + name +
                                    " elapsed_ms=" + elapsed + " result=" + row.optString("status"))
                                val done = completed.incrementAndGet()
                                val percent = (progressStart + done * (progressEnd - progressStart) / stageNames.size)
                                    .coerceIn(progressStart, progressEnd)
                                val elapsedLabel = String.format(java.util.Locale.US, "%.1f", elapsed / 1000.0)
                                val speedLabel = if (row.has("download_speed_bps")) {
                                    String.format(java.util.Locale.US, "%.0f KB/s", row.optLong("download_speed_bps") / 1000.0)
                                } else "未测速"
                                val resultLabel = if (row.optString("status") == "passed") "通过" else if (row.optString("status") == "failed") "失败" else row.optString("status")
                                val nodeDetail = if (stageLabel == "应用+下载") "；下载 $speedLabel；$resultLabel" else ""
                                onProgress("正在测速:$stageLabel / $name（用时 ${elapsedLabel}秒$nodeDetail）\n＊－－－－－－－－－－ $percent%")
                            }
                        }
                    })
                }
                try {
                    repeat(activeWorkers) { completion.take().get() }
                } catch (e: java.util.concurrent.ExecutionException) {
                    // An infrastructure failure invalidates the whole stage. Stop queued
                    // work instead of allowing other workers to keep hammering Mihomo.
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
                    runBatchStage(names, "TCP", 0, 25, "tcp_stage", stageWorkers = tcpWorkers, stageExecutor = tcpPool) { name, _, _, row, stageTimes ->
                    val endpoint = tcpEndpoints[name]
                        ?: throw IllegalStateException("候选配置中找不到节点 TCP 端点：$name")
                    val tcpResult = TcpPreflight.test(endpoint)
                    stageTimes.put("tcp_preflight_ms", tcpResult.elapsedMs)
                    row.put("tcp_check", JSONObject().put("status", tcpResult.status)
                        .put("endpoint_applicable", endpoint.applicable)
                        .put("endpoint_reason", endpoint.reason)
                        .put("elapsed_ms", tcpResult.elapsedMs)
                        .put("error_type", tcpResult.errorType)
                        .put("error_message", tcpResult.errorMessage))
                    if (tcpResult.status == "failed") {
                        row.put("status", "failed").put("failure_stage", "tcp_preflight")
                    } else {
                        // not_applicable (UDP/QUIC/chained) remains eligible for Mihomo proof.
                        row.put("status", "tcp_passed")
                    }
                    }
                } finally {
                    stopExecutor(tcpPool)
                }
    
            } else {
                names.forEach { name ->
                    val row = rowsById.getValue(ids.getValue(name))
                    row.put("status", "tcp_passed")
                    tcpResults[name]?.let { row.put("tcp_check", it) }
                }
            }
            val tcpPassedNames = names.filter { rowsById.getValue(ids.getValue(it)).optString("status") == "tcp_passed" }
            if (tcpPassedNames.isNotEmpty()) {
                val built = SingBoxBatchConfigBuilder.build(
                    tcpPassedNames.map { proxyMapsByName.getValue(it) },
                    workers, apiPort, basePort, secret
                )
                builtConfig = built
                built.unsupported.forEach { (name, reason) ->
                    rowsById.getValue(ids.getValue(name))
                        .put("status", "failed")
                        .put("failure_stage", "singbox_config")
                        .put("singbox_config_error", reason)
                }
                if (built.config != null) {
                    singBoxCore = SingBoxCoreManager(appContext, "probe-$task")
                    singBoxCore!!.startBatch(built.config.toString(), built.inboundPorts, apiPort)
                    waitSingBoxApi(api, secret, singBoxCore!!)
                    onProgress("sing-box 批次核心已启动：支持节点 ${built.nodeTagsByName.size} 个；worker ${built.selectorTags.size} 个")
                }
            }
            val runtimeNames = tcpPassedNames.filter { builtConfig?.nodeTagsByName?.containsKey(it) == true }

            // Stage 2: TCP survivors with supported sing-box configs proceed to application checks.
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
            runBatchStage(runtimeNames, "应用+下载", 25, 75, "application_download_stage") { name, selector, proxy, row, stageTimes ->
                var stageStart = System.nanoTime()
                val runtimeSelection = selectSingBox(api, secret, selector, builtConfig!!.nodeTagsByName.getValue(name), name, proxyRecords.getValue(name).type)
                row.put("runtime_selection", runtimeSelection)
                val apps = JSONObject()
                for ((key, url) in appTargets) {
                    apps.put(key, checkApp(key, url, proxy))
                    val successes = appTargets.keys.count { apps.optJSONObject(it)?.optString("status") == "passed" }
                    if (!PhoneProbeStagePolicy.shouldContinueApplicationChecks(successes)) break
                }
                stageTimes.put("application_checks_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stageStart))
                val appPassed = appTargets.keys.filter { apps.optJSONObject(it)?.optString("status") == "passed" }
                val appGate = PhoneProbeStagePolicy.applicationGate(
                    appTargets.keys.map { apps.optJSONObject(it)?.optString("status") ?: "unknown" })
                row.put("application_checks", apps).put("application_gate",
                    JSONObject().put("required_passes", 3).put("total_sites", appTargets.size)
                        .put("tested_count", apps.length()).put("stopped_early", apps.length() < appTargets.size && appGate == PhoneProbeStagePolicy.Gate.PASSED)
                        .put("passed_count", appPassed.size).put("passed_services", JSONArray(appPassed))
                        .put("status", if (appGate == PhoneProbeStagePolicy.Gate.PASSED) "passed" else "failed"))
                // This request traverses the selected sing-box worker inbound and outbound.
                val exitResult = checkExitIp(proxy)
                row.put("exit_ip_check", exitResult)
                if (appGate != PhoneProbeStagePolicy.Gate.PASSED) {
                    row.put("status", "failed").put("failure_stage", "application_checks")
                } else if (exitResult.optString("status") != "passed") {
                    row.put("status", "failed").put("failure_stage", "exit_ip")
                } else {
                    stageStart = System.nanoTime()
                    val transferBytes = 5242880L
                    row.put("download_probe_bytes", transferBytes)
                    val downloadResult = try {
                        var attempts = 1
                        var firstFailure: Exception? = null
                        val transfer = try {
                            download(proxy, transferBytes)
                        } catch (first: Exception) {
                            val firstStatus = classifyProbeException(first)
                            if (!PhoneProbeRetryPolicy.shouldRetry(firstStatus)) throw first
                            firstFailure = first
                            attempts = 2
                            Thread.sleep(350)
                            try { download(proxy, transferBytes) }
                            catch (second: Exception) { second.addSuppressed(first); throw second }
                        }
                        val (bytes, seconds) = transfer
                        val speed = if (seconds > 0.0) (bytes / seconds).toLong() else 0L
                        row.put("downloaded_bytes", bytes).put("expected_download_bytes", transferBytes)
                            .put("elapsed_seconds", seconds).put("download_speed_bps", speed)
                        val result = JSONObject().put("status", "passed").put("downloaded_bytes", bytes)
                            .put("expected_download_bytes", transferBytes).put("elapsed_seconds", seconds)
                            .put("download_speed_bps", speed)
                            .put("attempt_count", attempts)
                        firstFailure?.let { result.put("retry_reason", classifyProbeException(it)) }
                        result
                    } catch (e: Exception) {
                        JSONObject().put("status", classifyProbeException(e))
                            .put("error_type", e.javaClass.simpleName)
                            .put("error_message", e.message.orEmpty().take(500))
                    }
                    stageTimes.put("download_total_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stageStart))
                    row.put("download_check", downloadResult)
                    val speed = if (downloadResult.has("download_speed_bps")) downloadResult.optLong("download_speed_bps") else null
                    val downloadGate = PhoneProbeStagePolicy.downloadGate(
                        downloadResult.optString("status"), speed,
                        PhoneNodeStatusClassifier.MIN_DOWNLOAD_SPEED_BPS)
                    row.put("speed_gate", JSONObject()
                        .put("minimum_bps", PhoneNodeStatusClassifier.MIN_DOWNLOAD_SPEED_BPS)
                        .put("status", if (downloadGate == PhoneProbeStagePolicy.Gate.PASSED) "passed" else "failed"))
                    row.put("status", if (downloadGate == PhoneProbeStagePolicy.Gate.PASSED) "passed" else "failed")
                    if (downloadGate != PhoneProbeStagePolicy.Gate.PASSED) row.put("failure_stage", "download")
                }
            }
            val basePassed = synchronized(results) { results.filter { it.optString("status") == "passed" } }
            val streamNames = basePassed.map { row -> namesById[row.optString("node_id")] ?: error("回执结果缺少有效 node_id") }
            if (streamNames.isNotEmpty()) {
                val streamWorkers = PhoneProbeStagePolicy.streamingWorkers(workers, streamNames.size)
                val streamPool = Executors.newFixedThreadPool(streamWorkers)
                val streamProgress = java.util.concurrent.atomic.AtomicInteger(0)
                try {
                    streamNames.chunked(streamWorkers).forEach { batch ->
                        val streamJobs = batch.mapIndexed { worker, name ->
                            name to streamPool.submit(Callable {
                                val streamStarted = System.nanoTime()
                                val streamPercent = (75 + streamProgress.get() * 25 / streamNames.size).coerceIn(75, 99)
                                onProgress("正在测速:$name\n＊－－－－－－－－－－ $streamPercent%")
                                val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", basePort + worker))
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
                                val streamingGate = PhoneProbeStagePolicy.streamingGate(yes)
                                val streamingElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - streamStarted)
                                synchronized(results) {
                                    val row = results.first { it.optString("node_id") == ids[name] }
                                    row.put("streaming_checks", streams).put("streaming_elapsed_ms", streamingElapsedMs)
                                        .put("streaming_verdict", if (streamingGate == PhoneProbeStagePolicy.Gate.PASSED) "passed" else "failed")
                                        .put("streaming_gate", JSONObject().put("required_yes", 1).put("total_services", 6).put("tested_count", streams.length())
                                            .put("stopped_early", streams.length() < 6 && streamingGate == PhoneProbeStagePolicy.Gate.PASSED)
                                            .put("passed_count", yes).put("status", if (streamingGate == PhoneProbeStagePolicy.Gate.PASSED) "passed" else "failed"))
                                         
                                    if (streamingGate != PhoneProbeStagePolicy.Gate.PASSED) {
                                        row.put("status", "failed")
                                            .put("failure_stage", "streaming")
                                            .put("streaming_note", "六大流媒体均未确认解锁，节点判定失败")
                                    }
                                }
                                val done = streamProgress.incrementAndGet()
                                val percent = (75 + done * 25 / streamNames.size).coerceIn(75, 100)
                                val elapsedLabel = String.format(java.util.Locale.US, "%.1f", streamingElapsedMs / 1000.0)
                                val finalRow = synchronized(results) { results.first { it.optString("node_id") == ids[name] } }
                                val speedLabel = if (finalRow.has("download_speed_bps")) {
                                    String.format(java.util.Locale.US, "%.0f KB/s", finalRow.optLong("download_speed_bps") / 1000.0)
                                } else "未测速"
                                val finalStatus = if (finalRow.optString("status") == "passed") "通过" else "失败"
                                onProgress("正在测速:$name（下载 $speedLabel；最终 $finalStatus；流媒体用时 ${elapsedLabel}秒）\n＊－－－－－－－－－－ $percent%")
                            })
                        }
                        streamJobs.forEach { (name, future) ->
                            try { future.get() } catch (e: Exception) {
                                synchronized(results) {
                                    val row = results.first { it.optString("node_id") == ids[name] }
                                    row.put("streaming_checks", JSONObject().put("error", JSONObject()
                                        .put("status", "error").put("confidence", "low")
                                        .put("detail", e.javaClass.simpleName)))
                                        .put("streaming_verdict", "failed")
                                        .put("streaming_gate", JSONObject().put("required_yes", 1).put("passed_count", 0).put("status", "failed"))
                                        .put("status", "failed").put("failure_stage", "streaming")
                                         
                                }
                            }
                        }
                    }
                } finally {
                    stopExecutor(streamPool)
                }
            } else onProgress("正在测速:无节点进入流媒体阶段\n＊－－－－－－－－－－ 100%")
            val ordered = synchronized(results) { results.sortedBy { namesById[it.optString("node_id")]?.let(names::indexOf) ?: Int.MAX_VALUE } }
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
                .put("workers", workers).put("min_speed_bps", PhoneNodeStatusClassifier.MIN_DOWNLOAD_SPEED_BPS)
                .put("service_timeout_seconds", 5).put("service_retry_attempts", 1).put("streaming_timeout_seconds", 8)
                .put("exit_ip_timeout_ms", 5000).put("exit_ip_retry_attempts", 3).put("exit_ip_retry_interval_ms", 1000)
                .put("confirmed_dead_requires_control_node", true)
                 .put("service_urls", JSONObject().put("youtube", "https://www.youtube.com/").put("telegram", "https://web.telegram.org/")
                    .put("google", "https://www.google.com/generate_204").put("chatgpt", "https://chatgpt.com/")
                    .put("github", "https://github.com/").put("wikipedia", "https://www.wikipedia.org/")
                    .put("discord", "https://discord.com/").put("reddit", "https://www.reddit.com/")
                    .put("x", "https://x.com/"))
                .put("download_url", "https://speed.cloudflare.com/__down?bytes=5242880").put("max_download_bytes", 5242880)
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

    /** Stop probe workers before tearing down the Mihomo instance they use. */
    private fun stopExecutor(executor: ExecutorService) {
        executor.shutdownNow()
        check(executor.awaitTermination(10, TimeUnit.SECONDS)) {
            "测速工作线程未能在 10 秒内退出；拒绝释放 Mihomo 运行环境"
        }
    }

    /**
     * Stop a Mihomo child process and wait for confirmed termination before another
     * core instance is launched or the task releases its resources.
     */
    private fun stopProcess(process: Process?) {
        if (process == null) return
        if (process.isAlive) {
            process.destroy()
            if (!process.waitFor(2, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                check(process.waitFor(3, TimeUnit.SECONDS) && !process.isAlive) {
                    "Mihomo 进程无法确认退出；拒绝继续启动下一阶段"
                }
            }
        }
        check(!process.isAlive) { "Mihomo 进程仍在运行" }
    }

    private fun JSONArray.toIntList(): List<Int> =
        (0 until length()).map { optInt(it, 0) }

    private fun makeConfig(candidate: String, names: List<String>, workers: Int, apiPort: Int, base: Int, secret: String): String {
        require(workers > 0 && names.isNotEmpty())
        // Work is claimed from one global AtomicInteger queue. Therefore every
        // worker selector must be able to switch to every manifest node;
        // modulo-partitioned selectors can reject nodes claimed by other workers.
        // Keep one independent selector per worker to avoid concurrent selector
        // changes racing through a shared group.
        val allProxyEntries = names.joinToString("\n") { "      - ${yamlSingleQuoted(it)}" }
        val groups = (0 until workers).joinToString("\n") { i ->
            "  - name: PHONE-%02d\n    type: select\n    proxies:\n%s".format(i, allProxyEntries)
        }
        val listeners = (0 until workers).joinToString("\n") { i ->
            "  - name: phone-%02d\n    type: mixed\n    listen: 127.0.0.1\n    port: %d\n    proxy: PHONE-%02d".format(i, base + i, i)
        }
        return candidate.trimEnd() + "\n" + "allow-lan: false\nmode: rule\nlog-level: error\nipv6: false\n" +
            "external-controller: 127.0.0.1:$apiPort\nsecret: \"$secret\"\nproxy-groups:\n$groups\nlisteners:\n$listeners\nrules:\n  - MATCH,DIRECT\n"
    }

    /** YAML single-quoted scalars do not interpret backslashes as escape sequences. */
    private fun yamlSingleQuoted(value: String): String {
        require(value.none { it.code < 0x20 || it.code == 0x7f }) { "节点名称包含 YAML 不允许的控制字符" }
        return "'" + value.replace("'", "''") + "'"
    }

    private fun waitApi(api: String, secret: String, process: Process) {
        var last: Exception? = null
        repeat(60) {
            check(process.isAlive) { "Mihomo 正式测速进程提前退出" }
            try { apiCall("$api/version", secret, "GET"); return }
            catch (e: Exception) { last = e; Thread.sleep(500) }
        }
        throw IllegalStateException("Mihomo 控制器启动超时", last)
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
        val aliases = mapOf("ss" to "shadowsocks", "hy2" to "hysteria2")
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
     * Uses Mihomo's native URLTest endpoint. A returned 4xx (except controller/auth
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

    private fun select(api: String, secret: String, group: String, name: String, expectedType: String): JSONObject {
        val encodedName = java.net.URLEncoder.encode(name, "UTF-8").replace("+", "%20")
        apiCall("$api/proxies/$group", secret, "PUT", JSONObject().put("name", name).toString().toByteArray())
        val selectedBytes = apiCall("$api/proxies/$group", secret, "GET")
        val selected = try {
            JSONObject(String(selectedBytes, Charsets.UTF_8))
        } catch (e: Exception) {
            throw ProbeInfrastructureException("Mihomo 选择器响应 JSON 无法完整解析", e)
        }
        check(selected.optString("now") == name) { "Mihomo 选择器未切换到节点：" + name }
        val available = selected.optJSONArray("all")
            ?: throw ProbeInfrastructureException("Mihomo 选择器没有返回运行时代理列表：$group")
        val availableNames = (0 until available.length()).map { available.optString(it) }
        check(name in availableNames) { "Mihomo 运行时选择器未包含目标节点：$name" }
        check(availableNames.none { it.equals("DIRECT", true) || it.equals("REJECT", true) }) {
            "Mihomo 测速选择器意外包含 DIRECT/REJECT 回退项：$group"
        }
        val nodeBytes = apiCall("$api/proxies/$encodedName", secret, "GET")
        val node = try { JSONObject(String(nodeBytes, Charsets.UTF_8)) }
            catch (e: Exception) { throw ProbeInfrastructureException("Mihomo 目标节点运行时对象无法解析：$name", e) }
        val runtimeType = node.optString("type").trim().lowercase()
        val expected = expectedType.trim().lowercase()
        val typeMatches = runtimeType == expected || (expected == "ss" && runtimeType == "shadowsocks")
        check(node.optString("name") == name && runtimeType.isNotBlank() && typeMatches) {
            "Mihomo 目标代理对象与候选配置类型不一致：$name expected=$expected actual=$runtimeType"
        }
        return JSONObject().put("status", "passed").put("selector", group)
            .put("selected_name", name).put("runtime_type", node.optString("type"))
    }

    private fun apiCall(url: String, secret: String, method: String, body: ByteArray? = null): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method; c.connectTimeout = 8000; c.readTimeout = 8000
            c.setRequestProperty("Authorization", "Bearer $secret")
            c.setRequestProperty("Connection", "keep-alive")
            if (body != null) { c.doOutput = true; c.setRequestProperty("Content-Type", "application/json"); c.outputStream.use { it.write(body) } }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            // /proxies/{selector} includes the complete "all" node list. With
            // thousands of candidates it is larger than 64 KiB; truncating it
            // creates invalid JSON and falsely marks every node as test_error.
            // Read the complete response up to a defensive 4 MiB ceiling.
            val bytes = stream?.use { bounded(it, MAX_API_RESPONSE_BYTES + 1) } ?: ByteArray(0)
            if (bytes.size > MAX_API_RESPONSE_BYTES) {
                throw ProbeInfrastructureException("Mihomo API 响应超过 4 MiB 上限，拒绝解析不完整数据")
            }
            check(code in 200..299) { "Mihomo API HTTP $code: " + String(bytes, Charsets.UTF_8).take(300) }
            return bytes
        } finally {
            // Response body is consumed; allow HttpURLConnection keep-alive pooling.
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

    /** Proves that an HTTP request through this node's listener returns a public egress IP. */
    private fun checkExitIp(proxy: Proxy): JSONObject {
        val started = System.nanoTime()
        var lastError: Exception? = null
        repeat(3) { attemptIndex ->
            var active: HttpURLConnection? = null
            try {
                // Always use the worker's Mihomo listener; there is deliberately no DIRECT fallback.
                val c = URL("https://www.cloudflare.com/cdn-cgi/trace").openConnection(proxy) as HttpURLConnection
                active = c
                c.connectTimeout = 5000
                c.readTimeout = 5000
                c.setRequestProperty("User-Agent", "AutoSubHub-Exit-Check/1.0")
                val code = c.responseCode
                check(code == 200) { "出口 IP 检查 HTTP $code" }
                val body = c.inputStream.use { String(bounded(it, 16 * 1024), Charsets.UTF_8) }
                val ip = Regex("(?m)^ip=([0-9a-fA-F:.]+)$").find(body)?.groupValues?.getOrNull(1)
                    ?: error("Cloudflare trace 响应中没有有效 ip 字段")
                check(isPublicExitIp(ip)) { "Cloudflare trace 返回的不是有效公网 IP：$ip" }
                return JSONObject().put("status", "passed").put("provider", "cloudflare-trace")
                    .put("exit_ip", ip).put("http_status", code)
                    .put("attempt_count", attemptIndex + 1)
                    .put("listener", "127.0.0.1 Mihomo mixed listener")
                    .put("elapsed_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
            } catch (e: Exception) {
                lastError = e
            } finally {
                active?.disconnect()
            }
            if (attemptIndex < 2) Thread.sleep(1000)
        }
        return JSONObject().put("status", "failed").put("attempt_count", 3)
            .put("error_type", lastError?.javaClass?.simpleName ?: "UnknownError")
            .put("error_message", lastError?.message.orEmpty().take(400))
            .put("elapsed_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
    }

    /** Reject private, loopback, link-local, multicast, reserved and documentation IP ranges. */
    private fun isPublicExitIp(value: String): Boolean {
        val address = try { InetAddress.getByName(value) } catch (_: Exception) { return false }
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress) return false
        val bytes = address.address.map { it.toInt() and 0xff }
        if (bytes.size == 4) {
            val a = bytes[0]; val b = bytes[1]; val c = bytes[2]
            if (a == 0 || a == 10 || a == 127 || a >= 224 ||
                (a == 100 && b in 64..127) ||
                (a == 169 && b == 254) ||
                (a == 172 && b in 16..31) ||
                (a == 192 && (b == 168 || b == 0 && c == 2)) ||
                (a == 198 && (b == 18 || b == 19 || b == 51 && c == 100)) ||
                (a == 203 && b == 0 && c == 113)) return false
        } else if (bytes.size == 16) {
            if ((bytes[0] and 0xfe) == 0xfc ||
                bytes[0] == 0x20 && bytes[1] == 0x01 && bytes[2] == 0x0d && bytes[3] == 0xb8) return false
        } else return false
        return true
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

    private fun download(proxy: Proxy, expectedBytes: Long = 5242880L): Pair<Long, Double> {
        val c = URL("https://speed.cloudflare.com/__down?bytes=$expectedBytes").openConnection(proxy) as HttpURLConnection
        c.connectTimeout = 5000; c.readTimeout = 5000
        c.setRequestProperty("User-Agent", "AutoSubHub-Android/0.1"); c.setRequestProperty("Accept-Encoding", "identity")
        val start = System.nanoTime()
        try {
            check(c.responseCode == 200) { "下载测速 HTTP " + c.responseCode }
            val length = c.getHeaderField("Content-Length")?.toLongOrNull()
            if (length != null) check(length >= expectedBytes)
            var bytes = 0L
            c.inputStream.use { input ->
                val buffer = ByteArray(65536)
                while (bytes < expectedBytes) {
                    val n = input.read(buffer, 0, minOf(buffer.size.toLong(), expectedBytes - bytes).toInt())
                    if (n < 0) break
                    bytes += n
                }
            }
            check(bytes == expectedBytes) { "下载不完整：$bytes/$expectedBytes" }
            return bytes to ((System.nanoTime() - start) / 1_000_000_000.0)
        } finally { c.disconnect() }
    }

    private fun reservePorts(count: Int, excluded: Int): Int {
        repeat(40) {
            val p = ServerSocket(0).use { it.localPort }
            if (p in 1024..(65535 - count) && excluded !in p..(p + count)) return p
        }
        error("无法分配本地测速端口")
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

    companion object {
        private const val MAX_API_RESPONSE_BYTES = 4 * 1024 * 1024
        private const val BATCH_SIZE = 1000
        private const val DEFAULT_TCP_WORKERS = 300
        private const val MAX_TCP_WORKERS = 300
        private val REDIRECTS = setOf(301, 302, 303, 307, 308)
    }
}
