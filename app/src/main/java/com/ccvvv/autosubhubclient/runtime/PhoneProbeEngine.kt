package com.ccvvv.autosubhubclient.runtime

import com.ccvvv.autosubhubclient.backend.CandidateSubscriptionBundle
import com.ccvvv.autosubhubclient.backend.NodeIdentity
import org.json.JSONArray
import org.json.JSONObject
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
        val total: Int, val passed: Int, val downloadPassed: Int, val downloadFailed: Int, val status: String)

    fun run(bundle: CandidateSubscriptionBundle, workers: Int, onProgress: (String) -> Unit = {}): Outcome {
        require(workers in 1..300)
        val candidateBytes = bundle.candidateFile.readBytes()
        val hash = sha256(candidateBytes)
        require(hash.equals(bundle.candidateSha256, true)) { "候选订阅 SHA-256 不匹配" }
        val manifest = JSONObject(bundle.manifestFile.readText())
        val nodeArray = manifest.getJSONArray("nodes")
        require(nodeArray.length() == bundle.candidateCount)
        val ids = NodeIdentity.validateManifest(manifest)
        val securityById = (0 until nodeArray.length()).associate { index ->
            val node = nodeArray.getJSONObject(index)
            val nodeId = node.getString("node_id")
            val security = node.optJSONObject("security") ?: JSONObject()
                .put("classification", "unknown")
                .put("config_only", true)
                .put("live_verified", false)
            nodeId to security
        }
        // NodeIdentity has already normalized and uniqueness-checked manifest names.
        // Reuse its ordered keys so YAML parsing, Mihomo selectors and receipt IDs share one key.
        val names = ids.keys.toList()
        require(names.isNotEmpty())
        // Bind the exact YAML proxy objects to the manifest identities before Mihomo starts.
        val proxyRecords = CandidateProxyValidator.parseAndMatch(String(candidateBytes, Charsets.UTF_8), names)
        val namesById = ids.entries.associate { (name, id) -> id to name }
        val task = "phone-" + UUID.randomUUID().toString()
        // A fresh engine run always starts at manifest index 0; expose this before workers begin.
        val dir = File(filesDir, "mihomo").apply { mkdirs() }
        val apiPort = ServerSocket(0).use { it.localPort }
        val basePort = reservePorts(workers, apiPort)
        val secret = UUID.randomUUID().toString().replace("-", "")
        val config = File(dir, "probe-$task.yaml")
        val log = File(dir, "probe-$task.log")
        config.writeText(makeConfig(String(candidateBytes, Charsets.UTF_8), names, workers, apiPort, basePort, secret))
        val tcpEndpoints = TcpPreflight.endpoints(proxyRecords)
        val pool = Executors.newFixedThreadPool(workers)
        // Mihomo delay checks use the configured node worker concurrency without a separate cap.
        val results = java.util.Collections.synchronizedList(mutableListOf<JSONObject>())
        var process: Process? = null
        try {
            core.startVersionCheck()
            val binary = core.executable
            val validateLog = File(dir, "probe-$task-validate.log")
            val validationProcess = ProcessBuilder("/system/bin/linker64", binary.absolutePath, "-d", dir.absolutePath, "-t", "-f", config.absolutePath)
                .directory(dir).redirectErrorStream(true).redirectOutput(validateLog).start()
            if (!validationProcess.waitFor(45, TimeUnit.SECONDS)) {
                stopProcess(validationProcess)
                throw IllegalStateException("Mihomo 配置校验超时；校验进程已停止")
            }
            val validationOutput = validateLog.readText()
            if (validationProcess.exitValue() != 0) {
                val lineNumber = Regex("""yaml: line (\d+):""").find(validationOutput)
                    ?.groupValues?.getOrNull(1)?.toIntOrNull()
                val configLines = config.readLines()
                val context = if (lineNumber != null && lineNumber in 1..configLines.size) {
                    val from = maxOf(1, lineNumber - 3)
                    val to = minOf(configLines.size, lineNumber + 3)
                    (from..to).joinToString("\n") { n ->
                        val marker = if (n == lineNumber) ">>" else "  "
                        val value = configLines[n - 1]
                        "$marker %d: %s".format(n, value.take(240))
                    }
                } else "无法从 Mihomo 输出中提取 YAML 行号"
                val codepoints = if (lineNumber != null && lineNumber in 1..configLines.size) {
                    configLines[lineNumber - 1].take(240).map { "U+%04X".format(it.code) }.joinToString(" ")
                } else ""
                throw IllegalStateException(
                    "Mihomo 配置校验失败：$validationOutput\n配置行上下文：\n$context\n目标行字符编码：$codepoints"
                )
            }
            process = ProcessBuilder("/system/bin/linker64", binary.absolutePath, "-d", dir.absolutePath, "-f", config.absolutePath)
                .directory(dir).redirectErrorStream(true).redirectOutput(log).start()
            val api = "http://127.0.0.1:$apiPort"
            waitApi(api, secret, process)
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
                rowsById[id] = row
                results.add(row)
            }

            fun runBatchStage(
                stageNames: List<String>,
                stageLabel: String,
                progressStart: Int,
                progressEnd: Int,
                stageTimingKey: String,
                action: (String, String, Proxy, JSONObject, JSONObject) -> Unit
            ) {
                if (stageNames.isEmpty()) {
                    onProgress("正在测速:$stageLabel 无待测节点\n＊－－－－－－－－－－ $progressEnd%")
                    return
                }
                val nextIndex = java.util.concurrent.atomic.AtomicInteger(0)
                val completed = java.util.concurrent.atomic.AtomicInteger(0)
                val activeWorkers = minOf(workers, stageNames.size)
                val futures = (0 until activeWorkers).map { worker ->
                    pool.submit(Callable {
                        val selector = "PHONE-%02d".format(worker)
                        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", basePort + worker))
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
                                val downloadSummary = if (stageLabel == "应用+下载") {
                                    val check = row.optJSONObject("download_check")
                                    if (check == null) " | 下载测速未执行"
                                    else {
                                        val speed = check.optLong("download_speed_bps", -1L)
                                        val speedLabel = if (speed >= 0L) String.format(java.util.Locale.US, "%.1f KB/s", speed / 1000.0) else "无有效速度"
                                        " | 下载 $speedLabel " + (if (check.optString("status") == "passed") "通过" else "失败")
                                    }
                                } else ""
                                onProgress("正在测速:$stageLabel / $name（用时 ${elapsedLabel}秒）$downloadSummary\n＊－－－－－－－－－－ $percent%")
                            }
                        }
                    })
                }
                futures.forEach { it.get() }
            }

            // Stage 1: finish TCP preflight for the complete manifest before any node
            // is selected in Mihomo or receives an HTTP/application/download probe.
            runBatchStage(names, "TCP", 0, 25, "tcp_stage") { name, _, _, row, stageTimes ->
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
            val tcpPassedNames = names.filter { rowsById.getValue(ids.getValue(it)).optString("status") == "tcp_passed" }

            // Stage 2: a hard barrier after TCP. Only TCP survivors enter Mihomo's
            // five-address delay checks; all configured node workers may run concurrently.
            runBatchStage(tcpPassedNames, "Mihomo延迟", 25, 50, "mihomo_stage") { name, selector, _, row, stageTimes ->
                var stageStart = System.nanoTime()
                val runtimeSelection = select(api, secret, selector, name, proxyRecords.getValue(name).type)
                row.put("runtime_selection", runtimeSelection)
                stageTimes.put("mihomo_select_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stageStart))

                // The receipt contract declares two rounds: retry the complete five-address
                // check once only when the first round has zero successful addresses.
                stageStart = System.nanoTime()
                val firstDelayResult = testDelay(api, secret, name)
                stageTimes.put("mihomo_delay_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stageStart))
                row.put("delay_test", firstDelayResult)

                var effectiveDelayResult = firstDelayResult
                var retryDelayResult: JSONObject? = null
                if (PhoneProbeStagePolicy.shouldRetryDelay(firstDelayResult.optInt("passed_count", 0))) {
                    Thread.sleep(350)
                    stageStart = System.nanoTime()
                    val retrySelection = select(api, secret, selector, name, proxyRecords.getValue(name).type)
                    row.put("runtime_selection_retry", retrySelection)
                    retryDelayResult = testDelay(api, secret, name)
                    stageTimes.put("mihomo_delay_retry_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stageStart))
                    row.put("delay_test_retry", retryDelayResult)
                    effectiveDelayResult = retryDelayResult
                } else {
                    row.put("delay_test_retry", JSONObject()
                        .put("status", "skipped")
                        .put("reason", "first delay round passed"))
                }

                val failureCounts = JSONArray().put(delayTransportFailureCount(firstDelayResult))
                if (retryDelayResult != null) failureCounts.put(delayTransportFailureCount(retryDelayResult))
                row.put("delay_transport_failure_counts", failureCounts)
                row.put("delay_test_attempt_count", if (retryDelayResult == null) 1 else 2)
                if (effectiveDelayResult.optString("status") == "passed") {
                    row.put("status", "delay_passed")
                } else {
                    row.put("status", "failed").put("failure_stage", "mihomo_delay")
                }
            }
            val delayPassedNames = tcpPassedNames.filter {
                rowsById.getValue(ids.getValue(it)).optString("status") == "delay_passed"
            }

            // Stage 3: a hard barrier after all delay checks. App reachability and
            // the 500 KB/s time-boxed download gate run only for delay-stage survivors.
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
            runBatchStage(delayPassedNames, "应用+下载", 50, 75, "application_download_stage") { name, selector, proxy, row, stageTimes ->
                var stageStart = System.nanoTime()
                val runtimeSelection = select(api, secret, selector, name, proxyRecords.getValue(name).type)
                row.put("runtime_selection", runtimeSelection)
                val apps = JSONObject()
                appTargets.forEach { (key, url) -> apps.put(key, checkApp(key, url, proxy)) }
                stageTimes.put("application_checks_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stageStart))
                val appPassed = appTargets.keys.filter { apps.optJSONObject(it)?.optString("status") == "passed" }
                val appGate = PhoneProbeStagePolicy.applicationGate(
                    appTargets.keys.map { apps.optJSONObject(it)?.optString("status") ?: "unknown" })
                row.put("application_checks", apps).put("application_gate",
                    JSONObject().put("required_passes", 3).put("total_sites", appTargets.size)
                        .put("passed_count", appPassed.size).put("passed_services", JSONArray(appPassed))
                        .put("status", if (appGate == PhoneProbeStagePolicy.Gate.PASSED) "passed" else "failed"))
                // This request traverses the same local Mihomo listener and selector as the app probes.
                val exitResult = checkExitIp(proxy)
                row.put("exit_ip_check", exitResult)
                if (appGate != PhoneProbeStagePolicy.Gate.PASSED) {
                    row.put("status", "failed").put("failure_stage", "application_checks")
                } else if (exitResult.optString("status") != "passed") {
                    row.put("status", "failed").put("failure_stage", "exit_ip")
                } else {
                    stageStart = System.nanoTime()
                    val maxDownloadBytes = 20L * 1024L * 1024L
                    row.put("download_probe_bytes", maxDownloadBytes)
                    val downloadResult = try {
                        var attempts = 1
                        var firstFailure: Exception? = null
                        val transfer = try {
                            downloadFast(proxy, maxDownloadBytes)
                        } catch (first: Exception) {
                            val firstStatus = classifyProbeException(first)
                            if (!PhoneProbeRetryPolicy.shouldRetry(firstStatus)) throw first
                            firstFailure = first
                            attempts = 2
                            Thread.sleep(350)
                            try { downloadFast(proxy, maxDownloadBytes) }
                            catch (second: Exception) { second.addSuppressed(first); throw second }
                        }
                        val speed = transfer.speedBps
                        row.put("downloaded_bytes", transfer.bytes)
                            .put("expected_download_bytes", maxDownloadBytes)
                            .put("elapsed_seconds", transfer.seconds)
                            .put("download_speed_bps", speed)
                            .put("download_speed_status", transfer.status)
                            .put("download_sample_stage", transfer.stage)
                        val result = JSONObject().put("status", transfer.status)
                            .put("downloaded_bytes", transfer.bytes)
                            .put("total_downloaded_bytes", transfer.totalBytes)
                            .put("expected_download_bytes", maxDownloadBytes)
                            .put("elapsed_seconds", transfer.seconds)
                            .put("download_speed_bps", speed)
                            .put("download_sample_stage", transfer.stage)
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
                    row.put("download_speed_status", if (downloadGate == PhoneProbeStagePolicy.Gate.PASSED) "passed" else "failed")
                    row.put("speed_gate", JSONObject()
                        .put("minimum_bps", PhoneNodeStatusClassifier.MIN_DOWNLOAD_SPEED_BPS)
                        .put("status", if (downloadGate == PhoneProbeStagePolicy.Gate.PASSED) "passed" else "failed"))
                    row.put("status", if (downloadGate == PhoneProbeStagePolicy.Gate.PASSED) "passed" else "failed")
                    if (downloadGate != PhoneProbeStagePolicy.Gate.PASSED) row.put("failure_stage", "download")
                }
            }
            stopProcess(process)
            process = null
            val basePassed = synchronized(results) { results.filter { it.optString("status") == "passed" } }
            val streamNames = basePassed.map { row -> namesById[row.optString("node_id")] ?: error("回执结果缺少有效 node_id") }
            if (streamNames.isNotEmpty()) {
                val streamWorkers = PhoneProbeStagePolicy.streamingWorkers(workers, streamNames.size)
                val streamApiPort = ServerSocket(0).use { it.localPort }
                val streamBasePort = reservePorts(streamWorkers, streamApiPort)
                val streamSecret = UUID.randomUUID().toString().replace("-", "")
                val streamConfig = File(dir, "probe-$task-stream.yaml")
                val streamLog = File(dir, "probe-$task-stream.log")
                streamConfig.writeText(makeConfig(String(candidateBytes, Charsets.UTF_8), streamNames, streamWorkers, streamApiPort, streamBasePort, streamSecret))
                val streamPool = Executors.newFixedThreadPool(streamWorkers)
                val streamProgress = java.util.concurrent.atomic.AtomicInteger(0)
                try {
                    process = ProcessBuilder("/system/bin/linker64", core.executable.absolutePath, "-d", dir.absolutePath, "-f", streamConfig.absolutePath)
                        .directory(dir).redirectErrorStream(true).redirectOutput(streamLog).start()
                    val streamApi = "http://127.0.0.1:$streamApiPort"
                    waitApi(streamApi, streamSecret, process!!)
                    streamNames.chunked(streamWorkers).forEach { batch ->
                        val streamJobs = batch.mapIndexed { worker, name ->
                            name to streamPool.submit(Callable {
                                val streamStarted = System.nanoTime()
                                val streamPercent = (75 + streamProgress.get() * 25 / streamNames.size).coerceIn(75, 99)
                                onProgress("正在测速:$name\n＊－－－－－－－－－－ $streamPercent%")
                                val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", streamBasePort + worker))
                                select(streamApi, streamSecret, "PHONE-%02d".format(worker), name, proxyRecords.getValue(name).type)
                                val targets = linkedMapOf(
                                    "netflix" to "https://www.netflix.com/title/80018499",
                                    "youtube_premium" to "https://www.youtube.com/premium",
                                    "disney_plus" to "https://www.disneyplus.com/",
                                    "bilibili" to "https://api.bilibili.com/x/web-interface/nav",
                                    "spotify" to "https://open.spotify.com/",
                                    "tiktok" to "https://www.tiktok.com/"
                                )
                                val streams = JSONObject()
                                targets.forEach { (key, url) -> streams.put(key, checkStreaming(key, url, proxy)) }
                                val yes = targets.keys.count { streams.optJSONObject(it)?.optString("status") == "yes" }
                                val streamingGate = PhoneProbeStagePolicy.streamingGate(yes)
                                val streamingElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - streamStarted)
                                synchronized(results) {
                                    val row = results.first { it.optString("node_id") == ids[name] }
                                    row.put("streaming_checks", streams).put("streaming_elapsed_ms", streamingElapsedMs)
                                        .put("streaming_verdict", if (streamingGate == PhoneProbeStagePolicy.Gate.PASSED) "passed" else "failed")
                                        .put("streaming_gate", JSONObject().put("required_yes", 1).put("passed_count", yes).put("status", if (streamingGate == PhoneProbeStagePolicy.Gate.PASSED) "passed" else "failed"))
                                         
                                    if (streamingGate != PhoneProbeStagePolicy.Gate.PASSED) {
                                        row.put("status", "failed")
                                            .put("failure_stage", "streaming")
                                            .put("streaming_note", "六大流媒体均未确认解锁，节点判定失败")
                                    }
                                }
                                val done = streamProgress.incrementAndGet()
                                val percent = (75 + done * 25 / streamNames.size).coerceIn(75, 100)
                                val elapsedLabel = String.format(java.util.Locale.US, "%.1f", streamingElapsedMs / 1000.0)
                                onProgress("正在测速:$name（流媒体用时 ${elapsedLabel}秒）\n＊－－－－－－－－－－ $percent%")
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
                    try {
                        stopExecutor(streamPool)
                    } finally {
                        try {
                            stopProcess(process)
                        } finally {
                            process = null
                            streamConfig.delete()
                        }
                    }
                }
            } else onProgress("正在测速:无节点进入流媒体阶段\n＊－－－－－－－－－－ 100%")
            val ordered = synchronized(results) { results.sortedBy { namesById[it.optString("node_id")]?.let(names::indexOf) ?: Int.MAX_VALUE } }
            val passedCount = ordered.count { it.optString("status") == "passed" }
            val downloadAttempted = ordered.count { it.has("download_check") }
            val downloadPassed = ordered.count { it.optJSONObject("download_check")?.optString("status") == "passed" }
            val downloadFailed = downloadAttempted - downloadPassed
            val now = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US)
                .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(java.util.Date())
            val receipt = JSONObject().put("schema_version", 2).put("status", if (ordered.size == names.size) "completed" else "partial")
                .put("task_id", task).put("created_at", now).put("completed_at", now)
                .put("candidate_sha256", hash).put("candidate_commit", bundle.candidateCommit)
                .put("candidate_commits", JSONArray().put(bundle.candidateCommit)).put("candidate_batch_count", 1)
                .put("queue_candidate_count", names.size).put("receipt_candidate_count", ordered.size)
                .put("candidate_source", "published-subscriptions candidate snapshot").put("device", "android")
                .put("workers", workers).put("min_speed_bps", PhoneNodeStatusClassifier.MIN_DOWNLOAD_SPEED_BPS)
                .put("service_timeout_seconds", 5).put("service_retry_attempts", 1).put("streaming_timeout_seconds", 8)
                .put("exit_ip_timeout_ms", 5000).put("exit_ip_retry_attempts", 3).put("exit_ip_retry_interval_ms", 1000)
                .put("delay_test_timeout_ms", 5000).put("delay_test_required_passes", 1).put("delay_test_retry_rounds", 2)
                .put("confirmed_dead_requires_control_node", true)
                .put("delay_test_urls", JSONObject().put("google", "https://www.gstatic.com/generate_204")
                    .put("cloudflare", "https://www.cloudflare.com/cdn-cgi/trace")
                    .put("microsoft", "https://www.msftconnecttest.com/connecttest.txt")
                    .put("apple", "http://captive.apple.com/hotspot-detect.html")
                    .put("github", "https://github.com/"))
                 .put("service_urls", JSONObject().put("youtube", "https://www.youtube.com/").put("telegram", "https://web.telegram.org/")
                    .put("google", "https://www.google.com/generate_204").put("chatgpt", "https://chatgpt.com/")
                    .put("github", "https://github.com/").put("wikipedia", "https://www.wikipedia.org/")
                    .put("discord", "https://discord.com/").put("reddit", "https://www.reddit.com/")
                    .put("x", "https://x.com/"))
                .put("download_url", "https://speed.cloudflare.com/__down?bytes=20971520").put("max_download_bytes", 20971520)
                .put("download_sampling", JSONObject().put("warmup_ms", 500).put("sample_interval_ms", 250).put("first_stage_max_ms", 5000)
                    .put("early_fail_after_ms", 2000).put("early_fail_below_bps", 400000)
                    .put("early_pass_at_or_above_bps", 600000)
                    .put("clear_fail_below_bps", 450000)
                    .put("clear_pass_at_or_above_bps", 550000).put("boundary_extra_ms", 1000)
                    .put("minimum_bps", PhoneNodeStatusClassifier.MIN_DOWNLOAD_SPEED_BPS)
                    .put("max_bytes", 20971520))
                .put("streaming_urls", JSONObject().put("netflix", "https://www.netflix.com/title/80018499")
                    .put("youtube_premium", "https://www.youtube.com/premium").put("disney_plus", "https://www.disneyplus.com/")
                    .put("bilibili", "https://api.bilibili.com/x/web-interface/nav").put("spotify", "https://open.spotify.com/").put("tiktok", "https://www.tiktok.com/"))
                 .put("summary", JSONObject().put("tested", ordered.size).put("total", names.size)
                    .put("passed", passedCount).put("failed", ordered.size - passedCount)
                    .put("download_passed", downloadPassed).put("download_failed", downloadFailed)
                    .put("download_not_run", ordered.size - downloadAttempted))
                .put("results", JSONArray(ordered))
            val taskDir = File(filesDir, "receipts/$task")
            check(taskDir.mkdirs()) { "无法创建回执目录" }
            val receiptFile = File(taskDir, "receipt.json")
            atomicWrite(receiptFile, (receipt.toString(2) + "\n").toByteArray(Charsets.UTF_8))
            atomicWrite(File(taskDir, "receipt.candidate.yaml"), candidateBytes)
            atomicWrite(File(taskDir, "receipt.manifest.json"), bundle.manifestFile.readBytes())
            onProgress("本地回执已生成：" + receiptFile.absolutePath)
            return Outcome(task, receiptFile, ordered.size, names.size, passedCount, downloadPassed, downloadFailed,
                if (ordered.size == names.size) "completed" else "partial")
        } finally {
            try {
                stopExecutor(pool)
            } finally {
                try {
                    stopProcess(process)
                } finally {
                    config.delete()
                }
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

    private class ProbeInfrastructureException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

    /**
     * Uses Mihomo's native URLTest endpoint. A returned 4xx (except controller/auth
     * errors) means this selected proxy failed the URL probe; transport/controller
     * failures abort the task so they are never recorded as a bad node.
     */
    private fun testDelay(api: String, secret: String, name: String): JSONObject {
        // Test five independent endpoints; one successful endpoint is sufficient.
        val testUrls = linkedMapOf(
            "google" to "https://www.gstatic.com/generate_204",
            "cloudflare" to "https://www.cloudflare.com/cdn-cgi/trace",
            "microsoft" to "https://www.msftconnecttest.com/connecttest.txt",
            "apple" to "http://captive.apple.com/hotspot-detect.html",
            "github" to "https://github.com/"
        )
        val timeoutMs = 5000
        val checks = JSONObject()
        var bestDelay: Int? = null
        testUrls.forEach { (key, testUrl) ->
            val checkStarted = System.nanoTime()
            val encodedName = java.net.URLEncoder.encode(name, "UTF-8").replace("+", "%20")
            val encodedUrl = java.net.URLEncoder.encode(testUrl, "UTF-8")
            val connection = try {
                (URL("$api/proxies/$encodedName/delay?url=$encodedUrl&timeout=$timeoutMs")
                    .openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 3000
                    readTimeout = timeoutMs + 3000
                    setRequestProperty("Authorization", "Bearer $secret")
                    setRequestProperty("Connection", "keep-alive")
                }
            } catch (e: Exception) {
                throw ProbeInfrastructureException("无法建立 Mihomo 延迟测试请求", e)
            }
            try {
                val code = try { connection.responseCode }
                catch (e: Exception) { throw ProbeInfrastructureException("Mihomo 延迟测试接口连接失败", e) }
                val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                val body = try { stream?.use { bounded(it, 8192) } ?: ByteArray(0) }
                catch (e: Exception) { throw ProbeInfrastructureException("读取 Mihomo 延迟测试响应失败", e) }
                val detail = String(body, Charsets.UTF_8).take(500)
                if (code in setOf(401, 403, 404, 429, 500, 501, 502) || code >= 505) {
                    throw ProbeInfrastructureException("Mihomo 延迟测试接口异常 HTTP $code: $detail")
                }
                if (code !in 200..299) {
                    checks.put(key, JSONObject().put("status", "failed")
                        .put("error", when (code) {
                            408, 504 -> "node_timeout_or_unreachable"
                            503 -> "delay_test_failed"
                            else -> "url_test_failed"
                        })
                        .put("http_status", code).put("timeout_ms", timeoutMs)
                        .put("test_url", testUrl).put("detail", detail)
                        .put("elapsed_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - checkStarted)))
                } else {
                    val delay = try { JSONObject(String(body, Charsets.UTF_8)).optInt("delay", 0) }
                    catch (e: Exception) { throw ProbeInfrastructureException("Mihomo 延迟测试响应不是有效 JSON", e) }
                    if (delay <= 0) {
                        checks.put(key, JSONObject().put("status", "failed").put("error", "invalid_delay")
                            .put("delay_ms", delay).put("timeout_ms", timeoutMs).put("test_url", testUrl)
                            .put("elapsed_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - checkStarted)))
                    } else {
                        checks.put(key, JSONObject().put("status", "passed").put("delay_ms", delay)
                            .put("timeout_ms", timeoutMs).put("test_url", testUrl)
                            .put("elapsed_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - checkStarted)))
                        if (bestDelay == null || delay < bestDelay!!) bestDelay = delay
                    }
                }
            } finally {
                connection.disconnect()
            }
        }
        val passedCount = checks.keys().asSequence().count { checks.optJSONObject(it)?.optString("status") == "passed" }
        val passed = passedCount >= 1
        return JSONObject().put("status", if (passed) "passed" else "failed")
            .put("required_passes", 1).put("passed_count", passedCount)
            .put("delay_ms", bestDelay ?: 0).put("timeout_ms", timeoutMs)
            .put("checks", checks).put("test_urls", JSONObject(testUrls))
            .put("error", if (passed) JSONObject.NULL else "all_test_urls_failed")
    }

    private fun delayTransportFailureCount(result: JSONObject): Int {
        val checks = result.optJSONObject("checks") ?: return 0
        return checks.keys().asSequence().count {
            checks.optJSONObject(it)?.optString("error") == "node_timeout_or_unreachable"
        }
    }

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

    private data class DownloadMeasurement(
        val bytes: Long, val totalBytes: Long, val seconds: Double, val speedBps: Long, val status: String, val stage: String
    )

    /** Time-boxed probe: reject obvious slow nodes after 2s; otherwise sample up to 5s, then 1s if borderline. */
    private fun downloadFast(proxy: Proxy, maxBytes: Long): DownloadMeasurement {
        val c = URL("https://speed.cloudflare.com/__down?bytes=$maxBytes").openConnection(proxy) as HttpURLConnection
        c.connectTimeout = 5000
        c.readTimeout = 500
        c.setRequestProperty("User-Agent", "AutoSubHub-Android/0.1")
        c.setRequestProperty("Accept-Encoding", "identity")
        try {
            check(c.responseCode == 200) { "下载测速 HTTP ${c.responseCode}" }
            val input = c.inputStream
            val buffer = ByteArray(16 * 1024)
            var totalBytes = 0L
            val warmupStart = System.nanoTime()
            while (TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - warmupStart) < 500 && totalBytes < maxBytes) {
                val n = try {
                    input.read(buffer, 0, minOf(buffer.size.toLong(), maxBytes - totalBytes).toInt())
                } catch (_: SocketTimeoutException) {
                    break
                }
                if (n < 0) break
                totalBytes += n
            }

            val warmupSeconds = (System.nanoTime() - warmupStart) / 1_000_000_000.0
            if (totalBytes >= maxBytes) {
                val warmupSpeed = if (warmupSeconds > 0.0) (totalBytes / warmupSeconds).toLong() else 0L
                val warmupStatus = if (warmupSpeed >= PhoneNodeStatusClassifier.MIN_DOWNLOAD_SPEED_BPS) "passed" else "failed"
                return DownloadMeasurement(totalBytes, totalBytes, warmupSeconds, warmupSpeed, warmupStatus, "warmup_reached_limit")
            }

            c.readTimeout = 1000
            val sampleStart = System.nanoTime()
            var sampleBytes = 0L
            var nextSampleAtMs = 250L
            var stage = "five_second_sample"
            var decision: String? = null
            var eof = false
            while (TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - sampleStart) < 5000 &&
                totalBytes < maxBytes && !eof) {
                val n = try {
                    input.read(buffer, 0, minOf(buffer.size.toLong(), maxBytes - totalBytes).toInt())
                } catch (_: SocketTimeoutException) {
                    eof = true
                    break
                }
                if (n < 0) {
                    eof = true
                    break
                }
                sampleBytes += n
                totalBytes += n
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - sampleStart)
                if (elapsedMs >= nextSampleAtMs) {
                    nextSampleAtMs += 250L
                    val currentSpeed = if (elapsedMs > 0L) (sampleBytes * 1000L / elapsedMs) else 0L
                    if (elapsedMs >= 2000L && currentSpeed < 400000L) {
                        decision = "failed"
                        stage = "early_slow_reject"
                        break
                    }
                    if (elapsedMs >= 2000L && currentSpeed >= 600000L) {
                        decision = "passed"
                        stage = "early_fast_pass"
                        break
                    }
                }
            }

            var elapsedSeconds = (System.nanoTime() - sampleStart) / 1_000_000_000.0
            var speedBps = if (elapsedSeconds > 0.0) (sampleBytes / elapsedSeconds).toLong() else 0L
            if (decision == null) {
                when {
                    speedBps < 450000L -> {
                        decision = "failed"
                        stage = "five_second_slow_reject"
                    }
                    speedBps >= 550000L -> {
                        decision = "passed"
                        stage = "five_second_fast_pass"
                    }
                    totalBytes >= maxBytes || eof -> {
                        decision = if (speedBps >= PhoneNodeStatusClassifier.MIN_DOWNLOAD_SPEED_BPS) "passed" else "failed"
                        stage = "sample_ended_at_limit"
                    }
                    else -> {
                        stage = "boundary_extra_sample"
                        val extraStart = System.nanoTime()
                        while (TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - extraStart) < 1000 &&
                            totalBytes < maxBytes && !eof) {
                            val n = try {
                                input.read(buffer, 0, minOf(buffer.size.toLong(), maxBytes - totalBytes).toInt())
                            } catch (_: SocketTimeoutException) {
                                eof = true
                                break
                            }
                            if (n < 0) {
                                eof = true
                                break
                            }
                            sampleBytes += n
                            totalBytes += n
                        }
                        elapsedSeconds = (System.nanoTime() - sampleStart) / 1_000_000_000.0
                        speedBps = if (elapsedSeconds > 0.0) (sampleBytes / elapsedSeconds).toLong() else 0L
                        decision = if (speedBps >= PhoneNodeStatusClassifier.MIN_DOWNLOAD_SPEED_BPS) "passed" else "failed"
                    }
                }
            }
            return DownloadMeasurement(sampleBytes, totalBytes, elapsedSeconds, speedBps, decision ?: "failed", stage)
        } finally {
            c.disconnect()
        }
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
        private val REDIRECTS = setOf(301, 302, 303, 307, 308)
    }
}
