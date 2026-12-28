package com.ccvvv.autosubhubclient.runtime

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.TimeUnit

private const val NATIVE_DOWNLOAD_RUNTIME_GRACE_SECONDS = 5

/**
 * Runs the official Android ARM64 sing-box CLI binary as an isolated child process.
 * Each worker owns one manager/process, avoiding libbox's process-global SetupOptions.
 */
data class NetworkQualityRuntimeConfig(
    /** Absolute process wall-clock cap, including startup and download. */
    val maxRuntimeSeconds: Int = 60,
    /** Maximum time from process start until the download phase begins. */
    val idleLatencyTimeoutSeconds: Int = 30,
    /** Download-phase cap, independent of startup latency. */
    val downloadMaxRuntimeSeconds: Int = 30,
    val noDownloadSeconds: Int = 3,
    val lowSpeedThresholdBps: Long = 10_000L,
    val lowSpeedDurationSeconds: Int = 10,
    val concurrency: Int = 1,
    val skipUpload: Boolean = true,
    val downloadStableSeconds: Int = 2,
    val downloadStableThreshold: Double = 5.0,
    val dnsPreflightTimeoutMs: Int = 3000,
    val downloadMinimumValidSpeedBps: Long = 100_000L,
    val downloadMinimumValidDurationSeconds: Int = 2,
    val downloadDiagnosticThresholdBps: Long = 5_000_000L
)

internal class NetworkQualityExecutionException(
    val nativeProcessStarted: Boolean,
    cause: Exception
) : java.io.IOException(cause.message ?: "Network Quality execution failed", cause)

class SingBoxCoreManager(
    context: Context,
    sessionId: String = UUID.randomUUID().toString()
) {
    private val app = context.applicationContext
    private val safeSessionId = sessionId.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80)
        .also { require(it.isNotBlank()) { "sing-box session ID 不能为空" } }
    private val baseDir = File(File(app.filesDir, "singbox-probe"), safeSessionId).apply { mkdirs() }
    private val configFile = File(baseDir, "config.json")
    private val logFile = File(baseDir, "sing-box.log")
    private var process: Process? = null

    val executable: File
        get() = ensureExecutable()

    /**
     * Android keeps filesDir across APK updates. Refresh the private executable whenever
     * its SHA-256 differs from the binary packaged in the newly installed APK.
     * Stage and validate the replacement before atomically swapping it into place.
     */
    private fun ensureExecutable(): File {
        val target = File(app.filesDir, "sing-box/sing-box-android-arm64")
        synchronized(executableLock) {
            val targetPath = target.absolutePath
            if (verifiedExecutablePath == targetPath && target.isFile && target.canExecute()) {
                return target
            }

            target.parentFile?.mkdirs()
            val packagedDigest = app.assets.open("sing-box-android-arm64").use { input ->
                sha256(input)
            }
            if (!target.isFile || target.length() == 0L || sha256(target) != packagedDigest) {
                val staged = File(target.parentFile, "sing-box-android-arm64.tmp-${UUID.randomUUID()}")
                try {
                    app.assets.open("sing-box-android-arm64").use { input ->
                        staged.outputStream().buffered().use { output -> input.copyTo(output) }
                    }
                    check(staged.isFile && staged.length() > 0L && sha256(staged) == packagedDigest) {
                        "APK 内置 sing-box 核心复制或 SHA-256 校验失败"
                    }
                    check(staged.setExecutable(true, true) || staged.canExecute()) {
                        "无法设置新 sing-box 核心可执行权限"
                    }
                    try {
                        java.nio.file.Files.move(
                            staged.toPath(), target.toPath(),
                            java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING
                        )
                    } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                        java.nio.file.Files.move(
                            staged.toPath(), target.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING
                        )
                    }
                } finally {
                    staged.delete()
                }
            }
            check(target.isFile && target.length() > 0L && sha256(target) == packagedDigest) {
                "sing-box 核心更新后校验失败"
            }
            check(target.setExecutable(true, true) || target.canExecute()) {
                "无法设置 sing-box 可执行权限"
            }
            verifiedExecutablePath = targetPath
            return target
        }
    }

    private fun sha256(file: File): String =
        file.inputStream().buffered().use { sha256(it) }

    private fun sha256(input: java.io.InputStream): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        private val executableLock = Any()
        @Volatile private var verifiedExecutablePath: String? = null
    }

    @Synchronized
    fun start(configJson: String, listenPort: Int) {
        startInternal(configJson, listOf(listenPort), null)
    }

    @Synchronized
    fun startBatch(configJson: String, listenPorts: List<Int>, apiPort: Int) {
        require(listenPorts.isNotEmpty()) { "sing-box mixed 入站端口列表为空" }
        require(apiPort in 1024..65535) { "sing-box API 端口无效" }
        startInternal(configJson, listenPorts, apiPort)
    }

    private fun startInternal(configJson: String, listenPorts: List<Int>, apiPort: Int?) {
        check(process == null) { "sing-box 核心已经运行" }
        require(listenPorts.all { it in 1024..65535 } && listenPorts.size == listenPorts.toSet().size) {
            "sing-box 监听端口无效或重复"
        }
        val config = JSONObject(configJson)
        val inbounds = config.optJSONArray("inbounds") ?: error("sing-box 配置缺少 inbounds")
        val configuredPorts = (0 until inbounds.length()).map {
            inbounds.getJSONObject(it).optInt("listen_port", -1)
        }.toSet()
        require(listenPorts.all { it in configuredPorts }) { "sing-box 配置缺少指定的 mixed 入站端口" }
        configFile.writeText(config.toString(2))

        val binary = executable
        val checkLog = File(baseDir, "check.log")
        val checkProcess = ProcessBuilder(
            "/system/bin/linker64", binary.absolutePath,
            "-D", baseDir.absolutePath, "check", "-c", configFile.absolutePath
        ).directory(baseDir).redirectErrorStream(true).redirectOutput(checkLog).start()
        if (!checkProcess.waitFor(20, TimeUnit.SECONDS)) {
            stopProcess(checkProcess)
            throw IllegalStateException("sing-box 配置校验超时")
        }
        if (checkProcess.exitValue() != 0) {
            throw IllegalStateException("sing-box 配置校验失败：${checkLog.readText().take(2500)}")
        }

        val started = ProcessBuilder(
            "/system/bin/linker64", binary.absolutePath,
            "-D", baseDir.absolutePath, "run", "-c", configFile.absolutePath
        ).directory(baseDir).redirectErrorStream(true).redirectOutput(logFile).start()
        process = started
        try {
            val portsToWait = listenPorts + listOfNotNull(apiPort)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            var last: Exception? = null
            while (System.nanoTime() < deadline) {
                check(started.isAlive) {
                    "sing-box 进程提前退出：${logFile.takeIf { it.isFile }?.readText()?.take(2500).orEmpty()}"
                }
                var allReady = true
                for (port in portsToWait) {
                    try {
                        Socket().use { socket ->
                            socket.connect(InetSocketAddress("::1", port), 300)
                        }
                    } catch (error: Exception) {
                        allReady = false
                        last = error
                        break
                    }
                }
                if (allReady) return
                Thread.sleep(100)
            }
            throw IllegalStateException("sing-box mixed/API 监听启动超时", last)
        } catch (error: Exception) {
            stop()
            throw error
        }
    }

    @Synchronized
    fun stop() {
        val running = process ?: return
        process = null
        stopProcess(running)
    }

    fun version(): String {
        val output = File(baseDir, "version.log")
        val binary = executable
        val versionProcess = ProcessBuilder(
            "/system/bin/linker64", binary.absolutePath, "version"
        ).directory(baseDir).redirectErrorStream(true).redirectOutput(output).start()
        if (!versionProcess.waitFor(10, TimeUnit.SECONDS)) {
            stopProcess(versionProcess)
            throw IllegalStateException("sing-box version 命令超时")
        }
        val text = output.takeIf { it.isFile }?.readText()?.trim().orEmpty()
        check(versionProcess.exitValue() == 0 && text.isNotBlank()) {
            "sing-box 核心验证失败：${text.take(1500)}"
        }
        return text
    }


    /**
     * Runs the official sing-box Network Quality command against one exact outbound.
     * The temporary config has no inbound listeners or Clash API, so it cannot
     * collide with the live batch process. The selected outbound is passed explicitly.
     */
    fun networkQuality(
        configJson: String,
        outboundTag: String,
        runtimeConfig: NetworkQualityRuntimeConfig = NetworkQualityRuntimeConfig(),
        onProgress: (String) -> Unit = {}
    ): JSONObject {
        require(outboundTag.isNotBlank()) { "Network Quality outboundTag 不能为空" }
        require(runtimeConfig.maxRuntimeSeconds in 30..120)
        require(runtimeConfig.idleLatencyTimeoutSeconds in 1..60)
        require(runtimeConfig.downloadMaxRuntimeSeconds in 5..60)
        require(runtimeConfig.idleLatencyTimeoutSeconds + runtimeConfig.downloadMaxRuntimeSeconds <= runtimeConfig.maxRuntimeSeconds) {
            "Network Quality 启动与下载预算不能超过总硬超时"
        }
        require(runtimeConfig.noDownloadSeconds in 1..10) { "下载无数据超时配置无效" }
        require(runtimeConfig.lowSpeedThresholdBps > 0L && runtimeConfig.lowSpeedDurationSeconds > 0)
        require(runtimeConfig.downloadStableSeconds in 1..10)
        require(runtimeConfig.downloadStableThreshold > 0.0 && runtimeConfig.downloadStableThreshold <= 50.0)
        require(runtimeConfig.dnsPreflightTimeoutMs in 500..10000)
        require(runtimeConfig.downloadMinimumValidSpeedBps > 0L)
        require(runtimeConfig.downloadMinimumValidDurationSeconds in 1..10)
        require(runtimeConfig.downloadDiagnosticThresholdBps > 0L)
        require(runtimeConfig.concurrency == 1) { "当前仅启用已验证的 serial 模式" }
        val binary = executable
        val actualVersion = version().lineSequence().firstOrNull { it.startsWith("sing-box version ") }?.removePrefix("sing-box version ")?.trim() ?: error("无法识别 sing-box 版本")
        val binaryDigest = sha256(binary)
        // sing-box 1.14.11 splits --max-runtime evenly between download and upload
        // in serial mode. Reserve five seconds of native-side headroom; the app
        // still enforces the stricter per-download and absolute wall-clock caps.
        val nativeMaxRuntimeSeconds =
            (runtimeConfig.downloadMaxRuntimeSeconds + NATIVE_DOWNLOAD_RUNTIME_GRACE_SECONDS) * 2
        val qualityConfig = NetworkQualityConfigBuilder.forOutbound(configJson, outboundTag)
        val suffix = UUID.randomUUID().toString()
        val qualityConfigFile = File(baseDir, "network-quality-$suffix.json")
        val outputFile = File(baseDir, "network-quality-$suffix.log")
        var qualityProcess: Process? = null
        var readerThread: Thread? = null
        try {
            qualityConfigFile.writeText(qualityConfig.toString(2))
            onProgress("启动原生 Network Quality；outbound=$outboundTag；serial；仅下载=${runtimeConfig.skipUpload}；启动预算=${runtimeConfig.idleLatencyTimeoutSeconds}s；下载预算=${runtimeConfig.downloadMaxRuntimeSeconds}s；总硬超时=${runtimeConfig.maxRuntimeSeconds}s；原生预算=${nativeMaxRuntimeSeconds}s")
            val started = ProcessBuilder(
                "/system/bin/linker64", executable.absolutePath, "-D", baseDir.absolutePath,
                "-c", qualityConfigFile.absolutePath, "tools", "--outbound", outboundTag,
                "networkquality", "--serial", "--max-runtime", nativeMaxRuntimeSeconds.toString()
            ).directory(baseDir).redirectErrorStream(true).start()
            qualityProcess = started
            val processStartedAt = System.nanoTime()
            onProgress("Network Quality 60s 总硬超时计时起点=原生进程启动后；覆盖进程初始化、原生 fetch config、Idle Latency、下载阶段；不包含节点选择、DNS 预检、配置准备和结果解析")
            val lines = java.util.concurrent.LinkedBlockingQueue<String>()
            val captured = java.util.Collections.synchronizedList(mutableListOf<String>())
            val readerFinished = java.util.concurrent.atomic.AtomicBoolean(false)
            readerThread = Thread({
                try {
                    started.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                        while (true) {
                            val raw = reader.readLine() ?: break
                            val clean = raw.replace(Regex("\\u001B\\[[;\\d]*[ -/]*[@-~]"), "").trim()
                            if (clean.isNotEmpty()) { captured.add(clean); lines.offer(clean) }
                        }
                    }
                } catch (error: Exception) {
                    val detail = "原生输出读取异常：${error.javaClass.simpleName}: ${error.message.orEmpty()}"
                    captured.add(detail); lines.offer(detail)
                } finally { readerFinished.set(true) }
            }, "network-quality-output-reader").apply { isDaemon = true; start() }

            val downloadPattern = Regex("""Download:\s*([0-9]+(?:\.[0-9]+)?)\s*(Gbps|Mbps|Kbps|bps)\s+RPM:\s*(\d+)""", RegexOption.IGNORE_CASE)
            val idlePattern = Regex("""Idle Latency:\s*(\d+)\s*ms""", RegexOption.IGNORE_CASE)
            val samples = ArrayList<Double>(NetworkQualitySamplingPolicy.MAX_SAMPLES)
            val sampleTimes = ArrayList<Long>(NetworkQualitySamplingPolicy.MAX_SAMPLES)
            fun attachDownloadMetrics(result: JSONObject): JSONObject {
                val metrics = NetworkQualitySamplingPolicy.metrics(samples, sampleTimes)
                val finalSteadyWindow = NetworkQualitySamplingPolicy.lastWindowMetrics(samples, sampleTimes)
                return result
                    .put("download_steady_window_sample_count", finalSteadyWindow.sampleCount)
                    .put("download_steady_window_observation_ms", finalSteadyWindow.spanMs)
                    .put("download_steady_window_minimum_ms", finalSteadyWindow.windowMs)
                    // Retain legacy receipt keys for compatibility; values describe the minimum-duration suffix.
                    .put("download_last_2s_sample_count", finalSteadyWindow.sampleCount)
                    .put("download_last_2s_sample_span_ms", finalSteadyWindow.spanMs)
                    .put("download_last_2s_window_ms", finalSteadyWindow.windowMs)
                    .put("download_capacity_mean_bps", metrics.meanBps)
                    .put("download_capacity_mean", if (metrics.meanBps > 0L) formatProgressBitrate(metrics.meanBps) else "not_measured")
                    .put("download_capacity_peak_bps", metrics.peakBps)
                    .put("download_capacity_peak", if (metrics.peakBps > 0L) formatProgressBitrate(metrics.peakBps) else "not_measured")
                    .put("download_capacity_last_2s_bps", metrics.last2sAverageBps)
                    .put("download_capacity_last_2s", if (metrics.last2sAverageBps > 0L) formatProgressBitrate(metrics.last2sAverageBps) else "not_measured")
            }
            var lastAcceptedSampleAt = 0L
            var downloadPhaseAt = 0L
            var firstPositiveDownloadAt = 0L
            var downloadConfirmation: NetworkQualityDownloadConfirmation? = null
            var idleLatencyMs = 0L
            var idleMeasuringSeen = false
            var phase = "启动阶段"
            var lastHeartbeatAt = processStartedAt
            var lowSpeedSince = 0L
            var lastDownloadRpm = -1
            var earlyResult: JSONObject? = null

            fun partial(status: String, reason: String, elapsedMs: Long): JSONObject {
                val average = if (samples.isEmpty()) 0L else samples.average().toLong().coerceAtLeast(0L)
                val variationPct = coefficientOfVariationPct(samples)
                val variationStatus = if (samples.size < 2) "insufficient"
                    else if (variationPct > runtimeConfig.downloadStableThreshold) "high" else "normal"
                return attachDownloadMetrics(JSONObject()
                    .put("status", status).put("early_stop", true).put("early_stop_reason", reason)
                    .put("incomplete", status == "incomplete").put("idle_latency_ms", idleLatencyMs)
                    .put("download_capacity_bps", average)
                    .put("download_capacity", if (average > 0L) formatProgressBitrate(average) else "not_measured")
                    .put("download_capacity_accuracy", "Low").put("download_rpm", lastDownloadRpm)
                    .put("download_rpm_accuracy", "Low").put("upload_capacity_bps", 0)
                    .put("upload_capacity", if (runtimeConfig.skipUpload) "未执行（仅下载模式）" else "not_tested")
                    .put("upload_capacity_accuracy", "Low")
                    .put("upload_rpm", 0).put("upload_rpm_accuracy", "Low")
                    .put("skip_upload", runtimeConfig.skipUpload)
                    .put("upload_test_status", if (runtimeConfig.skipUpload) "未执行（仅下载模式）" else "not_tested")
                    .put("download_stability_samples", samples.size)
                    .put("download_variation_pct", variationPct)
                    .put("download_variation_status", variationStatus)
                    .put("download_variation_threshold_pct", runtimeConfig.downloadStableThreshold)
                    .put("download_samples_bps", org.json.JSONArray(samples))
                    .put("process_elapsed_ms", elapsedMs)
                    .put("native_output", synchronized(captured) { captured.joinToString("\n").takeLast(12000) }))
            }

            fun downloadOnlyResult(reason: String, elapsedMs: Long): JSONObject {
                val average = if (samples.isEmpty()) 0L else samples.average().toLong().coerceAtLeast(0L)
                val canJudge = idleLatencyMs > 0L && average > 0L && lastDownloadRpm >= 0
                return attachDownloadMetrics(partial(if (canJudge) "measured" else "failed", reason, elapsedMs)
                    .put("status", if (canJudge) "measured" else "failed")
                    .put("early_stop", true)
                    .put("early_stop_reason", reason)
                    .put("skip_upload", true)
                    .put("upload_test_status", "未执行（仅下载模式）")
                    .put("upload_capacity", "未执行（仅下载模式）")
                    .put("upload_capacity_accuracy", "Low")
                    .put("upload_rpm", 0)
                    .put("upload_rpm_accuracy", "Low")
                    .put("download_capacity_bps", average)
                    .put("download_capacity", if (average > 0L) formatProgressBitrate(average) else "not_measured")
                    .put("download_capacity_accuracy", if (samples.size >= 6) "High" else "Low")
                    .put("download_rpm", lastDownloadRpm.coerceAtLeast(0))
                    .put("download_rpm_accuracy", if (samples.size >= 6) "High" else "Low"))
            }

            fun measuredDownloadResult(
                reason: String,
                stablePct: Double,
                stableWindowSpan: Long,
                stableWindowCount: Int,
                rangePct: Double
            ): JSONObject {
                val metrics = NetworkQualitySamplingPolicy.metrics(samples, sampleTimes)
                val finalSteadyWindow = NetworkQualitySamplingPolicy.lastWindowMetrics(samples, sampleTimes)
                return attachDownloadMetrics(JSONObject()
                    .put("status", "measured").put("early_stop", true)
                    .put("early_stop_reason", reason).put("idle_latency_ms", idleLatencyMs)
                    .put("download_capacity_bps", metrics.meanBps)
                    .put("download_capacity", if (metrics.meanBps > 0L) formatProgressBitrate(metrics.meanBps) else "not_measured")
                    .put("download_capacity_accuracy", if (samples.size >= 6) "High" else "Low")
                    .put("download_rpm", lastDownloadRpm.coerceAtLeast(0))
                    .put("download_rpm_accuracy", if (samples.size >= 6) "High" else "Low")
                    .put("upload_capacity_bps", 0).put("upload_capacity", "未执行（仅下载模式）")
                    .put("upload_capacity_accuracy", "Low").put("upload_rpm", 0)
                    .put("upload_rpm_accuracy", "Low").put("skip_upload", true)
                    .put("upload_test_status", "未执行（仅下载模式）")
                    .put("download_stability_samples", samples.size)
                    .put("download_stability_sample_interval_ms", 1000)
                    .put("download_stability_min_observation_ms", runtimeConfig.downloadStableSeconds * 1000)
                    .put("download_stability_tolerance_pct", runtimeConfig.downloadStableThreshold)
                    .put("download_stability_observation_ms", stableWindowSpan)
                    .put("download_stability_window_samples", stableWindowCount)
                    .put("download_steady_window_sample_count", finalSteadyWindow.sampleCount)
                    .put("download_steady_window_observation_ms", finalSteadyWindow.spanMs)
                    .put("download_steady_window_minimum_ms", finalSteadyWindow.windowMs)
                    .put("download_last_2s_sample_count", finalSteadyWindow.sampleCount)
                    .put("download_last_2s_sample_span_ms", finalSteadyWindow.spanMs)
                    .put("download_last_2s_window_ms", finalSteadyWindow.windowMs)
                    .put("download_stability_range_pct", rangePct)
                    .put("download_variation_pct", coefficientOfVariationPct(samples))
                    .put("download_variation_status", if (coefficientOfVariationPct(samples) > runtimeConfig.downloadStableThreshold) "high" else "normal")
                    .put("download_variation_threshold_pct", runtimeConfig.downloadStableThreshold)
                    .put("download_elapsed_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - downloadPhaseAt)))
            }

            while (started.isAlive || !readerFinished.get() || lines.isNotEmpty()) {
                val line = lines.poll(100, TimeUnit.MILLISECONDS)
                if (line != null) {
                    onProgress("原生输出：${line.take(600)}")
                    val lower = line.lowercase()
                    if (lower.contains("measuring idle latency")) idleMeasuringSeen = true
                    idlePattern.find(line)?.groupValues?.get(1)?.toLongOrNull()?.let { idleLatencyMs = it }
                    if (Regex("""\bFATAL\b|\bpanic:""", RegexOption.IGNORE_CASE).containsMatchIn(line)) {
                        throw IllegalStateException("sing-box Network Quality 原生错误：${line.take(2000)}")
                    }

                    val uploadStarted = Regex("""\bUpload\s*:""", RegexOption.IGNORE_CASE).containsMatchIn(line)
                    if (uploadStarted) {
                        phase = "上传阶段"
                        onProgress("原生阶段切换：上传阶段")
                        if (runtimeConfig.skipUpload) {
                            val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - processStartedAt)
                            onProgress("仅下载模式：检测到 Upload:，立即终止原生进程，上传测速不执行")
                            earlyResult = downloadOnlyResult("upload_phase_detected_download_only", elapsed)
                            break
                        }
                    } else {
                        val enteringDownload = (lower.contains("download") &&
                            (lower.contains("measuring") || lower.contains("starting") || lower.contains("capacity") || lower.contains("throughput"))) ||
                            downloadPattern.containsMatchIn(line)
                        if (enteringDownload) {
                            phase = "下载阶段"
                            if (downloadPhaseAt == 0L) {
                                downloadPhaseAt = System.nanoTime()
                                onProgress("Network Quality downloadPhaseAt=${TimeUnit.NANOSECONDS.toMillis(downloadPhaseAt)}ms（相对单调时钟 epoch）；相对进程启动=${TimeUnit.NANOSECONDS.toMillis(downloadPhaseAt - processStartedAt)}ms")
                                downloadConfirmation = NetworkQualityDownloadConfirmation(
                                    phaseStartedAtMs = TimeUnit.NANOSECONDS.toMillis(downloadPhaseAt),
                                    minimumSpeedBps = runtimeConfig.downloadMinimumValidSpeedBps.toDouble(),
                                    minimumDurationMs = runtimeConfig.downloadMinimumValidDurationSeconds * 1000L,
                                    noDownloadTimeoutMs = runtimeConfig.noDownloadSeconds * 1000L
                                )
                                onProgress("进入下载阶段；" + runtimeConfig.noDownloadSeconds + "s 内等待首次有效下载采样；首次采样后单独确认连续 " + runtimeConfig.downloadMinimumValidDurationSeconds + "s")
                            }
                        }
                    }

                    if (runtimeConfig.skipUpload && line.contains("----------------------------------------")) {
                        val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - processStartedAt)
                        onProgress("仅下载模式：检测到原生汇总分隔线，立即终止进程")
                        earlyResult = downloadOnlyResult("native_summary_separator_download_only", elapsed)
                        break
                    }

                    val match = downloadPattern.find(line)
                    if (match != null) {
                        val bps = parseProgressBitrate(match.groupValues[1], match.groupValues[2])
                        val rpm = match.groupValues[3].toIntOrNull() ?: 0
                        val at = System.nanoTime()
                        lastDownloadRpm = rpm
                        onProgress("下载观测：${String.format(java.util.Locale.US, "%.3f", bps / 8.0 / 1024.0 / 1024.0)} MB/s；RPM=$rpm")
                        val confirmation = downloadConfirmation?.onSample(
                            speedBps = bps,
                            atMs = TimeUnit.NANOSECONDS.toMillis(at)
                        )
                        if (confirmation?.confirmed == true && firstPositiveDownloadAt == 0L) {
                            firstPositiveDownloadAt = at
                            val sinceMs = confirmation.qualifyingSinceMs ?: TimeUnit.NANOSECONDS.toMillis(at)
                            onProgress("有效下载数据确认：outbound=" + outboundTag +
                                "；首次达标=" + sinceMs + "ms；确认=" + confirmation.confirmedAtMs + "ms；持续=" +
                                (TimeUnit.NANOSECONDS.toMillis(at) - sinceMs) + "ms；当前速度=" +
                                String.format(java.util.Locale.US, "%.3f", bps / 1_000_000.0) + " Mbps")
                        }
                        if (firstPositiveDownloadAt > 0L) {
                            if (bps < runtimeConfig.lowSpeedThresholdBps.toDouble()) {
                                if (lowSpeedSince == 0L) lowSpeedSince = at
                            } else lowSpeedSince = 0L
                        }
                        if (bps > 0.0 && (lastAcceptedSampleAt == 0L ||
                            TimeUnit.NANOSECONDS.toMillis(at - lastAcceptedSampleAt) >= 1000L)) {
                            lastAcceptedSampleAt = at
                            samples.add(bps); sampleTimes.add(at)
                            if (samples.size > NetworkQualitySamplingPolicy.MAX_SAMPLES) { samples.removeAt(0); sampleTimes.removeAt(0) }
                            val span = if (sampleTimes.size >= 2) TimeUnit.NANOSECONDS.toMillis(sampleTimes.last() - sampleTimes.first()) else 0L
                            onProgress("有效采样：${samples.size}/${NetworkQualitySamplingPolicy.MAX_SAMPLES}；观测：${span}ms；波动：${String.format(java.util.Locale.US, "%.2f", coefficientOfVariationPct(samples))}%")
                            val sampleMean = samples.average()
                            val stableWindowCount = (runtimeConfig.downloadStableSeconds + 1).coerceAtMost(samples.size)
                            val stableWindow = samples.takeLast(stableWindowCount)
                            val stableWindowSpan = if (stableWindowCount >= 2) {
                                TimeUnit.NANOSECONDS.toMillis(sampleTimes.last() - sampleTimes[sampleTimes.size - stableWindowCount])
                            } else 0L
                            val stablePct = coefficientOfVariationPct(stableWindow)
                            val stableNow = stableWindowCount >= runtimeConfig.downloadStableSeconds + 1 &&
                                stableWindowSpan >= runtimeConfig.downloadStableSeconds * 1000L &&
                                stablePct <= runtimeConfig.downloadStableThreshold
                            val rangePct = if (sampleMean > 0.0) (stableWindow.maxOrNull()!! - stableWindow.minOrNull()!!) / sampleMean * 100.0 else 0.0
                            val stillRising = NetworkQualitySamplingPolicy.isStillRising(samples)
                            val finalSteadyWindow = NetworkQualitySamplingPolicy.lastWindowMetrics(samples, sampleTimes)
                            if (runtimeConfig.skipUpload && samples.size == 6 && stableNow && finalSteadyWindow.isComplete) {
                                if (stillRising) {
                                    val recent3 = samples.takeLast(3).average()
                                    val previous3 = samples.takeLast(6).take(3).average()
                                    onProgress("趋势检测：6/10 暂不提前结束；前3样本均值=${String.format(java.util.Locale.US, "%.2f", previous3 / 1_000_000.0)} Mbps；最近3样本均值=${String.format(java.util.Locale.US, "%.2f", recent3 / 1_000_000.0)} Mbps；上升超过10%，继续采样")
                                } else {
                                    onProgress("仅下载模式：6/10 采样已稳定；最近连续 ${runtimeConfig.downloadStableSeconds}s 波动 ${String.format(java.util.Locale.US, "%.2f", stablePct)}% ≤ ${runtimeConfig.downloadStableThreshold}%；趋势未上升超过10%，主动提前结束")
                                    earlyResult = measuredDownloadResult(
                                        "download_throughput_stable", stablePct, stableWindowSpan, stableWindowCount, rangePct
                                    )
                                    break
                                }
                            }
                            if (runtimeConfig.skipUpload && samples.size >= NetworkQualitySamplingPolicy.MAX_SAMPLES) {
                                val finalWindow = NetworkQualitySamplingPolicy.lastWindowMetrics(samples, sampleTimes)
                                if (idleLatencyMs > 0L && lastDownloadRpm >= 0 && finalWindow.isComplete) {
                                    onProgress("仅下载模式：达到 10/10 采样上限；最近2秒完整窗口=${finalWindow.sampleCount}个样本/${finalWindow.spanMs}ms")
                                    earlyResult = measuredDownloadResult(
                                        "download_max_samples_reached", stablePct, stableWindowSpan, stableWindowCount, rangePct
                                    )
                                } else {
                                    onProgress("仅下载模式：达到 10/10 采样上限，但最近2秒窗口不完整或 Idle Latency/RPM 无效；按未完成处理")
                                    earlyResult = partial("incomplete", "download_max_samples_without_complete_steady_window",
                                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - processStartedAt))
                                }
                                break
                            }
                        }
                    }
                }

                val current = System.nanoTime()
                val elapsed = TimeUnit.NANOSECONDS.toMillis(current - processStartedAt)
                if (lines.isEmpty()) {
                    val downloadElapsed = if (downloadPhaseAt > 0L) {
                        TimeUnit.NANOSECONDS.toMillis(current - downloadPhaseAt)
                    } else 0L
                    when {
                        downloadPhaseAt == 0L &&
                            elapsed >= runtimeConfig.idleLatencyTimeoutSeconds * 1000L -> {
                            val reason = if (idleMeasuringSeen) "startup_phase_timeout"
                                else "idle_latency_output_timeout_high_latency_skip"
                            onProgress("启动阶段超时：${runtimeConfig.idleLatencyTimeoutSeconds}s 内未进入下载阶段；终止当前节点")
                            earlyResult = partial("failed", reason, elapsed)
                            break
                        }
                        downloadPhaseAt > 0L &&
                            downloadElapsed >= runtimeConfig.downloadMaxRuntimeSeconds * 1000L -> {
                            val window = NetworkQualitySamplingPolicy.lastWindowMetrics(samples, sampleTimes)
                            if (idleLatencyMs > 0L && lastDownloadRpm >= 0L && window.isComplete) {
                                val windowSamples = samples.takeLast(window.sampleCount)
                                val stablePct = coefficientOfVariationPct(windowSamples)
                                val sampleMean = windowSamples.average()
                                val rangePct = if (sampleMean > 0.0) {
                                    (windowSamples.maxOrNull()!! - windowSamples.minOrNull()!!) / sampleMean * 100.0
                                } else 0.0
                                onProgress("下载阶段达到${runtimeConfig.downloadMaxRuntimeSeconds}s预算；最近至少2秒完整观测窗口${window.sampleCount}个采样、稳态${String.format(java.util.Locale.US, "%.2f", window.meanBps / 1_000_000.0)} Mbps，作为正常测量结果")
                                earlyResult = measuredDownloadResult(
                                    "download_window_complete_at_deadline",
                                    stablePct,
                                    window.spanMs,
                                    window.sampleCount,
                                    rangePct
                                )
                            } else {
                                onProgress("下载阶段达到${runtimeConfig.downloadMaxRuntimeSeconds}s预算，但最近2秒完整窗口或5 Mbps稳态条件未满足；判定失败")
                                earlyResult = partial("incomplete", "download_runtime_exceeded", elapsed)
                            }
                            break
                        }
                        elapsed >= runtimeConfig.maxRuntimeSeconds * 1000L -> {
                            onProgress("Network Quality 总硬超时：${elapsed}ms；强制终止原生进程")
                            earlyResult = partial("incomplete", "max_runtime_exceeded", elapsed)
                            break
                        }
                    }
                }
                val confirmationTimeout = if (lines.isEmpty()) downloadConfirmation?.evaluateTimeout(TimeUnit.NANOSECONDS.toMillis(current)) else null
                if (confirmationTimeout?.failed == true) {
                    val reason = confirmationTimeout.reason ?: "download_confirmation_timeout"
                    onProgress(if (reason == "no_valid_download_sample") {
                        "判定失败：下载阶段后 " + runtimeConfig.noDownloadSeconds + "s 内没有出现 ≥" +
                            runtimeConfig.downloadMinimumValidSpeedBps / 1000.0 + " Kbps 的有效采样"
                    } else {
                        "判定失败：已出现有效下载采样，但未能连续达到 " +
                            runtimeConfig.downloadMinimumValidDurationSeconds + "s；确认截止时间含 500ms 调度余量"
                    })
                    earlyResult = partial("failed", reason, elapsed)
                    break
                }
                if (lowSpeedSince > 0L &&
                    TimeUnit.NANOSECONDS.toMillis(current - lowSpeedSince) >= runtimeConfig.lowSpeedDurationSeconds * 1000L) {
                    onProgress("低速强制终止规则触发：下载速度持续低于 ${runtimeConfig.lowSpeedThresholdBps / 1000.0} Kbps 超过 ${runtimeConfig.lowSpeedDurationSeconds}s")
                    earlyResult = partial("failed", "download_below_minimum_speed_timeout", elapsed)
                    break
                }
                if (TimeUnit.NANOSECONDS.toMillis(current - lastHeartbeatAt) >= 1000L) {
                    onProgress("运行心跳：${String.format(java.util.Locale.US, "%.1f", elapsed / 1000.0)} 秒；状态=$phase；有效采样 ${samples.size}/${NetworkQualitySamplingPolicy.MAX_SAMPLES}")
                    lastHeartbeatAt = current
                }
            }

            if (earlyResult != null) {
                val applicationTerminatedAt = System.nanoTime()
                if (started.isAlive) { started.destroyForcibly(); started.waitFor(300, TimeUnit.MILLISECONDS) }
                if (started.isAlive) stopProcess(started)
                check(!started.isAlive) { "Network Quality 原生进程终止后仍存活" }
                val nativeExitedAt = System.nanoTime()
                onProgress("Network Quality 终止时序：应用层终止=${TimeUnit.NANOSECONDS.toMillis(applicationTerminatedAt - processStartedAt)}ms；原生实际退出=${if (nativeExitedAt > 0L) TimeUnit.NANOSECONDS.toMillis(nativeExitedAt - processStartedAt) else -1L}ms；退出相对偏移=${if (nativeExitedAt > 0L) TimeUnit.NANOSECONDS.toMillis(nativeExitedAt - applicationTerminatedAt) else -1L}ms")
                readerThread?.join(1000)
                earlyResult.put("engine", actualVersion + "-tools-networkquality")
                    .put("engine_binary_sha256", binaryDigest)
                    .put("test_mode", "native_serial_download_first")
                    .put("max_runtime_seconds", runtimeConfig.maxRuntimeSeconds)
                    .put("idle_latency_timeout_seconds", runtimeConfig.idleLatencyTimeoutSeconds)
                    .put("startup_timeout_seconds", runtimeConfig.idleLatencyTimeoutSeconds)
                    .put("download_max_runtime_seconds", runtimeConfig.downloadMaxRuntimeSeconds)
                    .put("native_max_runtime_seconds", nativeMaxRuntimeSeconds)
                    .put("low_speed_threshold_bps", runtimeConfig.lowSpeedThresholdBps)
                    .put("low_speed_duration_seconds", runtimeConfig.lowSpeedDurationSeconds)
                    .put("skip_upload", runtimeConfig.skipUpload)
                    .put("download_stable_seconds", runtimeConfig.downloadStableSeconds)
                    .put("download_stable_threshold", runtimeConfig.downloadStableThreshold)
                    .put("dns_preflight_timeout_ms", runtimeConfig.dnsPreflightTimeoutMs)
                    .put("no_download_seconds", runtimeConfig.noDownloadSeconds)
                    .put("download_minimum_valid_speed_bps", runtimeConfig.downloadMinimumValidSpeedBps)
                    .put("download_minimum_valid_duration_seconds", runtimeConfig.downloadMinimumValidDurationSeconds)
                    .put("download_diagnostic_threshold_bps", runtimeConfig.downloadDiagnosticThresholdBps)
                    .put("process_started_elapsed_origin", "ProcessBuilder.start_completed")
                    .put("process_started_at_nano_time", processStartedAt)
                    .put("download_phase_at_nano_time", downloadPhaseAt)
                    .put("application_terminated_at_nano_time", applicationTerminatedAt)
                    .put("native_process_exited_at_nano_time", if (nativeExitedAt > 0L) nativeExitedAt else JSONObject.NULL)
                    .put("application_termination_elapsed_ms", TimeUnit.NANOSECONDS.toMillis(applicationTerminatedAt - processStartedAt))
                    .put("native_exit_elapsed_ms", if (nativeExitedAt > 0L) TimeUnit.NANOSECONDS.toMillis(nativeExitedAt - processStartedAt) else -1L)
                    .put("native_exit_after_application_termination_ms", if (nativeExitedAt > 0L) TimeUnit.NANOSECONDS.toMillis(nativeExitedAt - applicationTerminatedAt) else -1L)
                    .put("hard_timeout_scope", "process initialization + native fetch config + Idle Latency + download; excludes selector, DNS preflight, config preparation, result parsing")
                return earlyResult
            }

            if (!started.waitFor(1, TimeUnit.SECONDS)) {
                stopProcess(started)
                throw IllegalStateException("sing-box Network Quality 进程未正常结束")
            }
            val nativeExitedAt = System.nanoTime()
            onProgress("Network Quality 原生进程实际退出=${TimeUnit.NANOSECONDS.toMillis(nativeExitedAt - processStartedAt)}ms；downloadPhaseAt相对进程启动=${if (downloadPhaseAt > 0L) TimeUnit.NANOSECONDS.toMillis(downloadPhaseAt - processStartedAt) else -1L}ms")
            readerThread?.join(1500)
            val output = synchronized(captured) { captured.joinToString("\n") }
            outputFile.writeText(output)
            check(started.exitValue() == 0) { "sing-box Network Quality 执行失败：" + output.takeLast(2500) }
            val parsedResult = NetworkQualityResultParser.parse(output, actualVersion, binaryDigest)
            val variationPct = coefficientOfVariationPct(samples)
            val variationStatus = if (samples.size < 2) "insufficient"
                else if (variationPct > runtimeConfig.downloadStableThreshold) "high" else "normal"
            return attachDownloadMetrics(parsedResult)
                .put("download_variation_pct", variationPct)
                .put("download_variation_status", variationStatus)
                .put("download_variation_threshold_pct", runtimeConfig.downloadStableThreshold)
                .put("test_mode", "native_serial_download_first")
                .put("max_runtime_seconds", runtimeConfig.maxRuntimeSeconds)
                .put("idle_latency_timeout_seconds", runtimeConfig.idleLatencyTimeoutSeconds)
                    .put("startup_timeout_seconds", runtimeConfig.idleLatencyTimeoutSeconds)
                .put("download_max_runtime_seconds", runtimeConfig.downloadMaxRuntimeSeconds)
                .put("native_max_runtime_seconds", nativeMaxRuntimeSeconds)
                .put("low_speed_threshold_bps", runtimeConfig.lowSpeedThresholdBps)
                .put("low_speed_duration_seconds", runtimeConfig.lowSpeedDurationSeconds)
                .put("skip_upload", runtimeConfig.skipUpload)
                .put("download_stable_seconds", runtimeConfig.downloadStableSeconds)
                .put("download_stable_threshold", runtimeConfig.downloadStableThreshold)
                .put("dns_preflight_timeout_ms", runtimeConfig.dnsPreflightTimeoutMs)
                .put("no_download_seconds", runtimeConfig.noDownloadSeconds)
                .put("download_minimum_valid_speed_bps", runtimeConfig.downloadMinimumValidSpeedBps)
                .put("download_minimum_valid_duration_seconds", runtimeConfig.downloadMinimumValidDurationSeconds)
                .put("download_diagnostic_threshold_bps", runtimeConfig.downloadDiagnosticThresholdBps)
                .put("process_started_at_nano_time", processStartedAt)
                .put("download_phase_at_nano_time", downloadPhaseAt)
                .put("native_process_exited_at_nano_time", nativeExitedAt)
                .put("native_exit_elapsed_ms", TimeUnit.NANOSECONDS.toMillis(nativeExitedAt - processStartedAt))
                .put("hard_timeout_scope", "process initialization + native fetch config + Idle Latency + download; excludes selector, DNS preflight, config preparation, result parsing")
        } catch (error: Exception) {
            throw NetworkQualityExecutionException(qualityProcess != null, error)
        } finally {
            qualityProcess?.let { if (it.isAlive) stopProcess(it) }
            readerThread?.join(500)
            qualityConfigFile.delete()
            outputFile.delete()
        }
    }

    private fun parseProgressBitrate(value: String, unit: String): Double {
        val multiplier = when (unit.lowercase()) {
            "gbps" -> 1_000_000_000.0
            "mbps" -> 1_000_000.0
            "kbps" -> 1_000.0
            "bps" -> 1.0
            else -> 1.0
        }
        return (value.toDoubleOrNull() ?: 0.0) * multiplier
    }

    private fun coefficientOfVariationPct(samples: List<Double>): Double {
        if (samples.isEmpty()) return 0.0
        val mean = samples.average()
        if (mean <= 0.0) return 0.0
        val variance = samples.sumOf { (it - mean) * (it - mean) } / samples.size
        return kotlin.math.sqrt(variance) / mean * 100.0
    }

    private fun isStableDownload(samples: List<Double>, maxVariationPct: Double = 5.0): Boolean {
        if (samples.size < 6) return false
        val mean = samples.average()
        if (mean <= 0.0) return false
        val variance = samples.sumOf { (it - mean) * (it - mean) } / samples.size
        val coefficientOfVariation = kotlin.math.sqrt(variance) / mean
        val rangeRatio = (samples.maxOrNull()!! - samples.minOrNull()!!) / mean
        val firstHalfAverage = samples.take(3).average()
        val secondHalfAverage = samples.takeLast(3).average()
        val upwardTrend = secondHalfAverage > firstHalfAverage * 1.03
        return coefficientOfVariation <= maxVariationPct / 100.0 && rangeRatio <= 0.10 && !upwardTrend
    }

    private fun formatProgressBitrate(bps: Long): String = when {
        bps >= 1_000_000_000L -> "%.2f Gbps".format(bps / 1_000_000_000.0)
        bps >= 1_000_000L -> "%.2f Mbps".format(bps / 1_000_000.0)
        bps >= 1_000L -> "%.2f Kbps".format(bps / 1_000.0)
        else -> "$bps bps"
    }

    @Synchronized
    fun isRunning(): Boolean = process?.isAlive == true

    private fun stopProcess(target: Process) {
        if (target.isAlive) {
            target.destroy()
            if (!target.waitFor(2, TimeUnit.SECONDS)) {
                target.destroyForcibly()
                check(target.waitFor(3, TimeUnit.SECONDS) && !target.isAlive) {
                    "sing-box 进程无法确认退出"
                }
            }
        }
        check(!target.isAlive) { "sing-box 进程仍在运行" }
    }
}
