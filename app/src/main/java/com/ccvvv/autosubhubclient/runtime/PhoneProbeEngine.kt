package com.ccvvv.autosubhubclient.runtime

import com.ccvvv.autosubhubclient.backend.CandidateSubscriptionBundle
import com.ccvvv.autosubhubclient.backend.NodeIdentity
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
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

/** Native phone probe: nine application checks, independent streaming checks, and transfer validation. */
class PhoneProbeEngine(private val core: MihomoCoreManager, private val filesDir: File) {
    data class Outcome(val taskId: String, val receiptFile: File, val tested: Int,
        val total: Int, val passed: Int, val high: Int, val normal: Int, val status: String)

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
        val names = ArrayList<String>()
        for (i in 0 until nodeArray.length()) names.add(nodeArray.getJSONObject(i).getString("name"))
        require(names.isNotEmpty() && names.toSet().size == names.size)
        val originalIndexByName = names.withIndex().associate { it.value to it.index }
        val namesById = ids.entries.associate { (name, id) -> id to name }
        val task = "phone-" + UUID.randomUUID().toString()
        // One global progress scale: TCP + base checks + streaming (one unit per candidate per stage).
        val totalProgressUnits = names.size * 3
        val progressStartedAt = System.nanoTime()
        fun reportProgress(current: String, completedUnits: Int) {
            val completed = completedUnits.coerceIn(0, totalProgressUnits)
            val percent = if (totalProgressUnits <= 0) 100 else (completed * 100 / totalProgressUnits).coerceIn(0, 100)
            val remainingUnits = totalProgressUnits - completed
            val elapsedSeconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - progressStartedAt)
            val eta = if (completed >= 3 && elapsedSeconds > 0 && remainingUnits > 0) {
                val seconds = (elapsedSeconds.toDouble() * remainingUnits / completed).toLong().coerceAtLeast(1)
                val minutes = seconds / 60
                val restSeconds = seconds % 60
                if (minutes > 0) "约 ${minutes}分${restSeconds}秒" else "约 ${restSeconds}秒"
            } else if (remainingUnits == 0) "即将完成" else "计算中"
            onProgress("正在测速:$current\n＊－－－－－－－－－－ $percent%\n预计剩余:$eta")
        }
        reportProgress(names.first(), 0)
        val dir = File(filesDir, "mihomo").apply { mkdirs() }
        val apiPort = ServerSocket(0).use { it.localPort }
        val basePort = reservePorts(workers, apiPort)
        val secret = UUID.randomUUID().toString().replace("-", "")
        val config = File(dir, "probe-$task.yaml")
        val log = File(dir, "probe-$task.log")
        config.writeText(makeConfig(String(candidateBytes, Charsets.UTF_8), names, workers, apiPort, basePort, secret))
        val pool = Executors.newFixedThreadPool(workers)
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

            // Stage 1: direct TCP preflight. UDP-only and unknown protocols are
            // deliberately passed through to the full Mihomo-based checks.
            val tcpTargets = try {
                TcpPreflight.parseTargets(String(candidateBytes, Charsets.UTF_8))
            } catch (e: Exception) {
                reportProgress(names.first(), 0)
                emptyMap()
            }
            val tcpResults = java.util.concurrent.ConcurrentHashMap<String, JSONObject>()
            val tcpNextIndex = java.util.concurrent.atomic.AtomicInteger(0)
            val tcpCompleted = java.util.concurrent.atomic.AtomicInteger(0)
            reportProgress(names.first(), 0)
            val tcpWorkers = minOf(workers, names.size)
            val tcpFutures = (0 until tcpWorkers).map {
                pool.submit(Callable {
                    while (true) {
                        val index = tcpNextIndex.getAndIncrement()
                        if (index >= names.size) break
                        val name = names[index]
                        val target = tcpTargets[name]
                        val tcpResult = if (target == null) {
                            TcpPreflight.skipped("UDP 专用或无法安全识别 TCP 端点")
                        } else TcpPreflight.test(target)
                        tcpResults[name] = tcpResult.toJson()
                        if (tcpResult.status == "failed") {
                            val failedRow = JSONObject()
                                .put("node_id", ids.getValue(name))
                                .put("security", securityById[ids.getValue(name)] ?: JSONObject())
                                .put("status", "confirmed_dead")
                                .put("failure_stage", "tcp_preflight")
                                .put("failure_reason", "tcp_unreachable_after_three_attempts")
                                .put("tcp_preflight", tcpResult.toJson())
                                .put("stage_timings_ms", JSONObject().put("tcp_preflight_ms", tcpResult.totalElapsedMs))
                            synchronized(results) { results.add(failedRow) }
                        }
                        val completed = tcpCompleted.incrementAndGet()
                        reportProgress(name, completed)
                    }
                })
            }
            tcpFutures.forEach { it.get() }
            val stage2Names = names.filter { tcpResults[it]?.optString("status") != "failed" }
            val tcpFailedCount = names.size - stage2Names.size
            if (stage2Names.isNotEmpty()) reportProgress(stage2Names.first(), names.size + tcpFailedCount)

            // Stage 2: five-site/application and transfer checks.
            val nextNodeIndex = java.util.concurrent.atomic.AtomicInteger(0)
            val stage2Completed = java.util.concurrent.atomic.AtomicInteger(0)
            val activeWorkers = minOf(workers, stage2Names.size)
            // Dynamic work distribution: idle workers claim the next eligible node.
            val futures = (0 until activeWorkers).map { worker ->
                pool.submit(Callable {
                    val selector = "PHONE-%02d".format(worker)
                    val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", basePort + worker))
                    while (true) {
                        val stage2Index = nextNodeIndex.getAndIncrement()
                        if (stage2Index >= stage2Names.size) break
                        val name = stage2Names[stage2Index]
                        val nodeIndex = originalIndexByName.getValue(name)
                        if (stage2Index == 0) {
                            reportProgress(name, names.size + tcpFailedCount + stage2Completed.get())
                        }
                        val row = JSONObject().put("node_id", ids[name])
                            .put("tcp_preflight", tcpResults[name] ?: TcpPreflight.skipped("初筛结果缺失，安全放行").toJson())
                            .put("security", securityById[ids.getValue(name)] ?: JSONObject()
                                .put("classification", "unknown")
                                .put("config_only", true)
                                .put("live_verified", false))
                            .put("status", "insufficient_data").put("download_speed_bps", 0)
                        var stage = "mihomo_select"
                        val stageTimes = JSONObject()
                        try {
                            var stageStart = System.nanoTime()
                            select(api, secret, selector, name)
                            stageTimes.put("mihomo_select_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stageStart))

                            stage = "delay_test"
                            stageStart = System.nanoTime()
                            val delayResult = testDelay(api, secret, name)
                            stageTimes.put("delay_test_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stageStart))
                            row.put("delay_test", delayResult)

                            var retryDelayResult: JSONObject? = null
                            if (delayResult.optString("status") != "passed") {
                                stage = "delay_test_retry"
                                Thread.sleep(350)
                                select(api, secret, selector, name)
                                stageStart = System.nanoTime()
                                retryDelayResult = testDelay(api, secret, name)
                                stageTimes.put("delay_test_retry_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stageStart))
                                row.put("delay_test_retry", retryDelayResult)
                            } else {
                                row.put("delay_test_retry", JSONObject().put("status", "skipped")
                                    .put("reason", "first delay round passed"))
                            }

                            stage = "application_checks"
                            stageStart = System.nanoTime()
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
                            val apps = JSONObject()
                            appTargets.forEach { (key, url) -> apps.put(key, checkApp(key, url, proxy)) }
                            stageTimes.put("application_checks_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stageStart))
                            val appPassed = appTargets.keys.filter { apps.optJSONObject(it)?.optString("status") == "passed" }
                            row.put("application_checks", apps).put("application_gate",
                                JSONObject().put("required_passes", 3).put("passed_count", appPassed.size)
                                    .put("passed_services", JSONArray(appPassed))
                                    .put("status", if (appPassed.size >= 3) "passed" else "insufficient"))

                            stage = "download"
                            stageStart = System.nanoTime()
                            val transferBytes = if (appPassed.size >= 3) 5242880L else 262144L
                            row.put("download_probe_bytes", transferBytes)
                            val downloadResult = try {
                                var downloadAttempts = 1
                                var firstDownloadFailure: Exception? = null
                                val transfer = try {
                                    download(proxy, transferBytes)
                                } catch (first: Exception) {
                                    val firstStatus = classifyProbeException(first)
                                    if (!PhoneProbeRetryPolicy.shouldRetry(firstStatus)) throw first
                                    firstDownloadFailure = first
                                    downloadAttempts = 2
                                    Thread.sleep(350)
                                    try {
                                        download(proxy, transferBytes)
                                    } catch (second: Exception) {
                                        second.addSuppressed(first)
                                        throw second
                                    }
                                }
                                val (bytes, seconds) = transfer
                                val speed = if (seconds > 0.0) (bytes / seconds).toLong() else 0L
                                val category = if (speed >= 500000) "high" else if (speed >= 200000) "normal" else "rejected"
                                row.put("downloaded_bytes", bytes).put("expected_download_bytes", transferBytes)
                                    .put("elapsed_seconds", seconds).put("download_speed_bps", speed)
                                    .put("speed_category", category)
                                row.put("speed_gate", JSONObject()
                                    .put("minimum_bps", PhoneNodeStatusClassifier.MIN_DOWNLOAD_SPEED_BPS)
                                    .put("status", if (speed >= PhoneNodeStatusClassifier.MIN_DOWNLOAD_SPEED_BPS)
                                        "passed" else "rejected"))
                                val success = JSONObject().put("status", "passed").put("downloaded_bytes", bytes)
                                    .put("expected_download_bytes", transferBytes).put("elapsed_seconds", seconds)
                                    .put("download_speed_bps", speed).put("speed_category", category)
                                    .put("attempt_count", downloadAttempts)
                                firstDownloadFailure?.let { first ->
                                    success.put("retry_reason", classifyProbeException(first))
                                        .put("first_attempt_error", first.javaClass.simpleName)
                                        .put("first_attempt_message", first.message.orEmpty().take(300))
                                }
                                success
                            } catch (e: Exception) {
                                JSONObject().put("status", classifyProbeException(e))
                                    .put("error_type", e.javaClass.simpleName)
                                    .put("error_message", e.message.orEmpty().take(500))
                            }
                            stageTimes.put("download_total_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stageStart))
                            row.put("download_check", downloadResult)

                            val delayFailureCounts = JSONArray()
                                .put(delayTransportFailureCount(delayResult))
                            if (retryDelayResult != null) {
                                delayFailureCounts.put(delayTransportFailureCount(retryDelayResult))
                            }
                            row.put("delay_transport_failure_counts", delayFailureCounts)
                            val appStatuses = appTargets.keys.map { apps.optJSONObject(it)?.optString("status") ?: "unknown" }
                            val status = PhoneNodeStatusClassifier.classify(
                                delayFailureCounts.toIntList(),
                                appStatuses,
                                downloadResult.optString("status", "test_error"),
                                controlNodeAvailable = false,
                                downloadSpeedBps = if (downloadResult.has("download_speed_bps"))
                                    downloadResult.optLong("download_speed_bps") else null
                            )
                            row.put("status", status)
                        } catch (e: ProbeInfrastructureException) {
                            throw e
                        } catch (e: Exception) {
                            row.put("status", "test_error")
                                .put("error", e.javaClass.simpleName)
                                .put("error_message", e.message.orEmpty().take(500))
                                .put("download_check", JSONObject().put("status", "test_error"))
                                .put("failure_stage", stage)
                        }
                        row.put("stage_timings_ms", stageTimes)
                        Log.i("AutoSubHubProbe", "node=" + name + " stage=" + stage + " timings=" + stageTimes + " result=" + row.optString("status"))
                        synchronized(results) {
                            results.add(row)
                            val completed = stage2Completed.incrementAndGet()
                            val claimed = nextNodeIndex.get().coerceIn(0, stage2Names.size)
                            val running = (claimed - completed).coerceAtLeast(0)
                            val pending = (stage2Names.size - claimed).coerceAtLeast(0)
                            reportProgress(name, names.size + tcpFailedCount + completed)
                        }
                    }
                })
            }
            futures.forEach { it.get() }
            val controlNodeAvailable = synchronized(results) {
                results.any { it.optString("status") == "passed" }
            }
            synchronized(results) {
                results.forEach { row ->
                    val delayCounts = row.optJSONArray("delay_transport_failure_counts")
                    val apps = row.optJSONObject("application_checks")
                    val downloadCheck = row.optJSONObject("download_check")
                    if (delayCounts != null && apps != null && downloadCheck != null) {
                        val appNames = listOf("youtube", "telegram", "google", "chatgpt", "github",
                            "wikipedia", "discord", "reddit", "x")
                        val appStatuses = appNames.map { apps.optJSONObject(it)?.optString("status") ?: "unknown" }
                        row.put("status", PhoneNodeStatusClassifier.classify(
                            delayCounts.toIntList(),
                            appStatuses,
                            downloadCheck.optString("status", "test_error"),
                            controlNodeAvailable,
                            downloadSpeedBps = if (downloadCheck.has("download_speed_bps"))
                                downloadCheck.optLong("download_speed_bps") else null
                        )).put("control_node_available", controlNodeAvailable)
                    }
                }
            }
            stopProcess(process)
            process = null
            val basePassed = synchronized(results) { results.filter { it.optString("status") == "passed" } }
            val streamNames = basePassed.map { row -> namesById[row.optString("node_id")] ?: error("回执结果缺少有效 node_id") }
            if (streamNames.isNotEmpty()) {
                reportProgress(streamNames.first(), names.size * 2 + (names.size - streamNames.size))
                val streamWorkers = minOf(24, maxOf(1, workers), streamNames.size)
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
                                val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", streamBasePort + worker))
                                select(streamApi, streamSecret, "PHONE-%02d".format(worker), name)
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
                                synchronized(results) {
                                    val row = results.first { it.optString("node_id") == ids[name] }
                                    row.put("streaming_checks", streams).put("streaming_verdict", if (yes > 0) "passed" else "failed")
                                        .put("streaming_gate", JSONObject().put("required_yes", 1).put("passed_count", yes).put("status", if (yes > 0) "passed" else "failed"))
                                         
                                    if (yes == 0) row.put("streaming_note", "流媒体不可用不改变基础节点状态")
                                }
                                reportProgress(name, names.size * 2 + (names.size - streamNames.size) + streamProgress.incrementAndGet())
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
            } else reportProgress("没有可进行流媒体测试的节点", totalProgressUnits)
            val ordered = synchronized(results) { results.sortedBy { namesById[it.optString("node_id")]?.let(names::indexOf) ?: Int.MAX_VALUE } }
            val passedCount = ordered.count { it.optString("status") == "passed" }
            val high = ordered.count { it.optString("status") == "passed" && it.optString("speed_category") == "high" }
            val normal = ordered.count { it.optString("status") == "passed" && it.optString("speed_category") == "normal" }
            val now = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US)
                .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(java.util.Date())
            val receipt = JSONObject().put("schema_version", 2).put("status", if (ordered.size == names.size) "completed" else "partial")
                .put("task_id", task).put("created_at", now).put("completed_at", now)
                .put("candidate_sha256", hash).put("candidate_commit", bundle.candidateCommit)
                .put("candidate_commits", JSONArray().put(bundle.candidateCommit)).put("candidate_batch_count", 1)
                .put("queue_candidate_count", names.size).put("receipt_candidate_count", ordered.size)
                .put("candidate_source", "published-subscriptions candidate snapshot").put("device", "android")
                .put("workers", workers).put("min_speed_bps", 200000).put("high_speed_bps", 500000)
                .put("service_timeout_seconds", 5).put("service_retry_attempts", 1).put("streaming_timeout_seconds", 8)
                .put("tcp_preflight_enabled", true).put("tcp_preflight_attempts", 3)
                .put("tcp_preflight_retries", 2).put("tcp_preflight_connect_timeout_ms", TcpPreflight.CONNECT_TIMEOUT_MS)
                .put("tcp_preflight_retry_delay_ms", TcpPreflight.RETRY_DELAY_MS)
                .put("delay_test_timeout_ms", 5000).put("delay_test_required_passes", 1).put("delay_test_retry_rounds", 2)
                .put("confirmed_dead_requires_control_node", true)
                .put("tcp_preflight_confirmed_dead_requires_control_node", false)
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
                .put("download_url", "https://speed.cloudflare.com/__down?bytes=5242880").put("max_download_bytes", 5242880)
                .put("streaming_urls", JSONObject().put("netflix", "https://www.netflix.com/title/80018499")
                    .put("youtube_premium", "https://www.youtube.com/premium").put("disney_plus", "https://www.disneyplus.com/")
                    .put("bilibili", "https://api.bilibili.com/x/web-interface/nav").put("spotify", "https://open.spotify.com/").put("tiktok", "https://www.tiktok.com/"))
                 .put("summary", JSONObject().put("tested", ordered.size).put("total", names.size)
                    .put("passed", passedCount).put("failed", ordered.size - passedCount).put("high", high).put("normal", normal))
                .put("results", JSONArray(ordered))
            val taskDir = File(filesDir, "receipts/$task")
            check(taskDir.mkdirs()) { "无法创建回执目录" }
            val receiptFile = File(taskDir, "receipt.json")
            atomicWrite(receiptFile, (receipt.toString(2) + "\n").toByteArray(Charsets.UTF_8))
            atomicWrite(File(taskDir, "receipt.candidate.yaml"), candidateBytes)
            atomicWrite(File(taskDir, "receipt.manifest.json"), bundle.manifestFile.readBytes())
            reportProgress("测速完成", totalProgressUnits)
            return Outcome(task, receiptFile, ordered.size, names.size, passedCount, high, normal,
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
        // Test five independent, lightweight connectivity endpoints. One successful
        // URLTest is sufficient; retain every result for receipt diagnostics.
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
                if (code in setOf(400, 401, 403, 404, 429, 500, 501, 502) || code >= 505) {
                    throw ProbeInfrastructureException("Mihomo 延迟测试接口异常 HTTP $code: $detail")
                }
                if (code !in 200..299) {
                    checks.put(key, JSONObject().put("status", "failed")
                        .put("error", if (code == 408 || code == 503 || code == 504) "node_timeout_or_unreachable" else "url_test_failed")
                        .put("http_status", code).put("timeout_ms", timeoutMs)
                        .put("test_url", testUrl).put("detail", detail))
                } else {
                    val delay = try { JSONObject(String(body, Charsets.UTF_8)).optInt("delay", 0) }
                    catch (e: Exception) { throw ProbeInfrastructureException("Mihomo 延迟测试响应不是有效 JSON", e) }
                    if (delay <= 0) {
                        checks.put(key, JSONObject().put("status", "failed").put("error", "invalid_delay")
                            .put("delay_ms", delay).put("timeout_ms", timeoutMs).put("test_url", testUrl))
                    } else {
                        checks.put(key, JSONObject().put("status", "passed").put("delay_ms", delay)
                            .put("timeout_ms", timeoutMs).put("test_url", testUrl))
                        if (bestDelay == null || delay < bestDelay!!) bestDelay = delay
                    }
                }
            } finally {
                connection.disconnect()
            }
        }
        val passed = bestDelay != null
        return JSONObject().put("status", if (passed) "passed" else "failed")
            .put("required_passes", 1).put("passed_count", if (passed) checks.keys().asSequence().count { checks.optJSONObject(it)?.optString("status") == "passed" } else 0)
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

    private fun select(api: String, secret: String, group: String, name: String) {
        apiCall("$api/proxies/$group", secret, "PUT", JSONObject().put("name", name).toString().toByteArray())
        val selectedBytes = apiCall("$api/proxies/$group", secret, "GET")
        val selected = try {
            JSONObject(String(selectedBytes, Charsets.UTF_8))
        } catch (e: Exception) {
            // A malformed/truncated controller response is a task-level failure,
            // never evidence that the currently selected proxy is bad.
            throw ProbeInfrastructureException("Mihomo 选择器响应 JSON 无法完整解析", e)
        }
        check(selected.optString("now") == name) { "Mihomo 选择器未切换到节点：" + name }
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

    private fun checkStreaming(name: String, target: String, proxy: Proxy): JSONObject {
        var active: HttpURLConnection? = null
        return try {
            val c = URL(target).openConnection(proxy) as HttpURLConnection
            active = c
            c.instanceFollowRedirects = name != "disney_plus"; c.connectTimeout = 8000; c.readTimeout = 8000
            c.setRequestProperty("User-Agent", "AutoSubHub-Streaming-Check/1.0")
            if (name == "bilibili") c.setRequestProperty("Referer", "https://www.bilibili.com/")
            val code = c.responseCode
            val limit = when (name) { "youtube_premium", "disney_plus" -> 200000; "bilibili" -> 65536; else -> 0 }
            val body = if (limit > 0) {
                val stream = if (code in 200..399) c.inputStream else c.errorStream
                stream?.use { bounded(it, limit) } ?: ByteArray(0)
            } else ByteArray(0)
            c.disconnect()
            active = null
            classify(name, code, body)
        } catch (e: Exception) {
            active?.disconnect()
            JSONObject().put("status", "error").put("confidence", "low")
                .put("detail", e.javaClass.simpleName)
        }
    }

    private fun classify(name: String, code: Int, body: ByteArray): JSONObject {
        val text = String(body, Charsets.UTF_8).lowercase()
        var status = "error"; var confidence = "low"; var detail = "HTTP $code"
        when (name) {
            "netflix" -> if (code == 200 || code in REDIRECTS) { status = "yes"; confidence = "medium"; detail = "页面可访问，不代表所有内容可播放" } else if (code == 403) { status = "no"; confidence = "high" }
            "youtube_premium" -> if (code == 200 && text.contains("premium")) { status = "yes"; confidence = "medium"; detail = "Premium 页面包含标记" } else if (code == 200) { status = "partial"; detail = "页面可访问但未发现 Premium 标记" } else if (code == 403) { status = "no"; confidence = "medium" }
            "disney_plus" -> if (code in REDIRECTS) { status = "yes"; confidence = "low"; detail = "服务重定向，地区判断置信度较低" } else if (code == 200 && text.contains("disney")) { status = "yes"; confidence = "medium" } else if (code == 200) { status = "partial" } else if (code == 403) { status = "no"; confidence = "medium" }
            "bilibili" -> if (code == 403) { status = "no"; confidence = "medium" } else if (code == 200) {
                val apiCode = try { JSONObject(text).optInt("code", Int.MIN_VALUE) } catch (_: Exception) { Int.MIN_VALUE }
                if (apiCode == 0) { status = "yes"; confidence = "medium"; detail = "Bilibili API code=0" } else { status = "partial"; detail = "API 非零或无法解析" }
            }
            "spotify", "tiktok" -> if (code == 200) { status = "yes"; confidence = "medium"; detail = "页面可访问，不代表实际播放" } else if (code == 403) { status = "no"; confidence = "medium" }
        }
        return JSONObject().put("status", status).put("confidence", confidence).put("detail", detail).put("http_status", code)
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
