package com.ccvvv.autosubhubclient.runtime

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Runs the official Android ARM64 sing-box CLI binary as an isolated child process.
 * Each worker owns one manager/process, avoiding libbox's process-global SetupOptions.
 */
data class NetworkQualityRuntimeConfig(
    val lowSpeedThresholdBps: Long = 10_000L,
    val lowSpeedDurationSeconds: Int = 10,
    val concurrency: Int = 1,
    val skipUpload: Boolean = true,
    val downloadStableSeconds: Int = 3,
    val downloadStableThreshold: Double = NetworkQualitySamplingPolicy.DEFAULT_DOWNLOAD_STABILITY_THRESHOLD_PCT,
    val downloadDiagnosticThresholdBps: Long = 5_000_000L,
    val startupTimeoutSeconds: Int = 30,
    val downloadSampleInactivityTimeoutSeconds: Int = 15
)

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
        require(runtimeConfig.lowSpeedThresholdBps > 0L && runtimeConfig.lowSpeedDurationSeconds > 0)
        require(runtimeConfig.downloadStableSeconds in 1..10)
        require(runtimeConfig.downloadStableThreshold > 0.0 && runtimeConfig.downloadStableThreshold <= 50.0)
        require(runtimeConfig.downloadDiagnosticThresholdBps > 0L)
        require(runtimeConfig.startupTimeoutSeconds in 1..300)
        require(runtimeConfig.downloadSampleInactivityTimeoutSeconds in 5..300)
        require(runtimeConfig.concurrency == 1) { "当前仅启用已验证的 serial 模式" }
        val binary = executable
        val actualVersion = version().lineSequence().firstOrNull { it.startsWith("sing-box version ") }?.removePrefix("sing-box version ")?.trim() ?: error("无法识别 sing-box 版本")
        val binaryDigest = sha256(binary)
        val qualityConfig = NetworkQualityConfigBuilder.forOutbound(configJson, outboundTag)
        val suffix = UUID.randomUUID().toString()
        val qualityConfigFile = File(baseDir, "network-quality-$suffix.json")
        val outputFile = File(baseDir, "network-quality-$suffix.log")
        var qualityProcess: Process? = null
        var readerThread: Thread? = null
        try {
            qualityConfigFile.writeText(qualityConfig.toString(2))
            onProgress("启动原生 Network Quality；outbound=$outboundTag；serial；仅下载=${runtimeConfig.skipUpload}；使用 sing-box 默认运行时设置")
            val started = ProcessBuilder(
                "/system/bin/linker64", executable.absolutePath, "-D", baseDir.absolutePath,
                "-c", qualityConfigFile.absolutePath, "tools", "--outbound", outboundTag,
                "networkquality", "--serial"
            ).directory(baseDir).redirectErrorStream(true).start()
            qualityProcess = started
            val processStartedAt = System.nanoTime()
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
            var downloadPhaseAt = 0L
            fun attachDownloadMetrics(result: JSONObject): JSONObject {
                val metrics = NetworkQualitySamplingPolicy.metrics(samples, sampleTimes, ignoreBeforeNanos = if (downloadPhaseAt > 0L) downloadPhaseAt + 3_000_000_000L else Long.MAX_VALUE)
                return result
                    .put("download_capacity_mean_bps", metrics.meanBps)
                    .put("download_capacity_mean", if (metrics.meanBps > 0L) formatProgressBitrate(metrics.meanBps) else "not_measured")
                    .put("download_capacity_peak_bps", metrics.peakBps)
                    .put("download_capacity_peak", if (metrics.peakBps > 0L) formatProgressBitrate(metrics.peakBps) else "not_measured")
                    .put("download_capacity_last_2s_bps", metrics.last2sAverageBps)
                    .put("download_capacity_last_2s", if (metrics.last2sAverageBps > 0L) formatProgressBitrate(metrics.last2sAverageBps) else "not_measured")
                    .put("download_capacity_last_3s_bps", metrics.last3sAverageBps)
                    .put("download_capacity_last_3s", if (metrics.last3sAverageBps > 0L) formatProgressBitrate(metrics.last3sAverageBps) else "not_measured")
                    .put("download_capacity_last_3s_sample_count", metrics.last3sSampleCount)
                    .put("download_capacity_last_3s_observation_ms", metrics.last3sObservationMs)
                    .put("download_capacity_last_3s_complete", metrics.last3sComplete)
                    .put("download_capacity_last_3s_window_ms", NetworkQualitySamplingPolicy.DEFAULT_STEADY_WINDOW_MS)
            }
            var lastAcceptedSampleAt = 0L
            var firstPositiveDownloadAt = 0L
            var idleLatencyMs = 0L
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
                val stability = NetworkQualitySamplingPolicy.stability(samples, sampleTimes, runtimeConfig.downloadStableSeconds, runtimeConfig.downloadStableThreshold, if (downloadPhaseAt > 0L) downloadPhaseAt + 3_000_000_000L else Long.MAX_VALUE)
                val canJudge = firstPositiveDownloadAt > 0L && stability.stable && NetworkQualitySamplingPolicy.metrics(samples, sampleTimes, ignoreBeforeNanos = if (downloadPhaseAt > 0L) downloadPhaseAt + 3_000_000_000L else Long.MAX_VALUE).last3sComplete && NetworkQualitySamplingPolicy.metrics(samples, sampleTimes, ignoreBeforeNanos = if (downloadPhaseAt > 0L) downloadPhaseAt + 3_000_000_000L else Long.MAX_VALUE).last3sAverageBps > 0L
                return attachDownloadMetrics(partial(if (canJudge) "measured" else "failed", reason, elapsedMs)
                    .put("status", if (canJudge) "measured" else "failed")
                    .put("early_stop", true).put("early_stop_reason", reason).put("skip_upload", true)
                    .put("download_measurement_complete", true)
                    .put("download_stability_valid", stability.stable)
                    .put("download_stability_threshold_pct", runtimeConfig.downloadStableThreshold)
                    .put("download_stability_variation_pct", stability.variationPct)
                    .put("download_stability_drop_from_peak_pct", stability.dropFromPeakPct)
                    .put("download_stability_range_pct", stability.rangePct)
                    .put("download_stability_min_observation_ms", runtimeConfig.downloadStableSeconds * 1000L)
                    .put("download_stability_sample_interval_ms", 1000)
                    .put("upload_test_status", "未执行（仅下载模式）")
                    .put("upload_capacity", "未执行（仅下载模式）").put("upload_capacity_accuracy", "Low")
                    .put("upload_rpm", 0).put("upload_rpm_accuracy", "Low")
                    .put("download_capacity_bps", average)
                    .put("download_capacity", if (average > 0L) formatProgressBitrate(average) else "not_measured")
                    .put("download_capacity_accuracy", if (samples.size >= 6) "High" else "Low")
                    .put("download_rpm", lastDownloadRpm.coerceAtLeast(0))
                    .put("download_rpm_accuracy", if (samples.size >= 6) "High" else "Low")
                    .put("download_stability_samples", samples.size)
                    .put("download_stability_observation_ms", stability.observationMs)
                    .put("download_stability_window_samples", stability.windowSamples)
                    .put("download_stability_tolerance_pct", runtimeConfig.downloadStableThreshold))
            }

            fun measuredDownloadResult(reason: String, stability: NetworkQualitySamplingPolicy.Stability): JSONObject {
                val metrics = NetworkQualitySamplingPolicy.metrics(samples, sampleTimes, ignoreBeforeNanos = if (downloadPhaseAt > 0L) downloadPhaseAt + 3_000_000_000L else Long.MAX_VALUE)
                val canJudge = firstPositiveDownloadAt > 0L && metrics.last3sComplete && metrics.last3sAverageBps > 0L
                return attachDownloadMetrics(JSONObject()
                    .put("status", if (canJudge) "measured" else "failed").put("early_stop", true)
                    .put("early_stop_reason", reason).put("idle_latency_ms", idleLatencyMs)
                    .put("download_measurement_complete", true).put("download_stability_valid", stability.stable)
                    .put("download_stability_variation_pct", stability.variationPct)
                    .put("download_stability_drop_from_peak_pct", stability.dropFromPeakPct)
                    .put("download_capacity_bps", metrics.meanBps)
                    .put("download_capacity", if (metrics.meanBps > 0L) formatProgressBitrate(metrics.meanBps) else "not_measured")
                    .put("download_capacity_accuracy", if (samples.size >= 6) "High" else "Low")
                    .put("download_rpm", lastDownloadRpm.coerceAtLeast(0)).put("download_rpm_accuracy", if (samples.size >= 6) "High" else "Low")
                    .put("upload_capacity_bps", 0).put("upload_capacity", "未执行（仅下载模式）")
                    .put("upload_capacity_accuracy", "Low").put("upload_rpm", 0).put("upload_rpm_accuracy", "Low")
                    .put("skip_upload", true).put("upload_test_status", "未执行（仅下载模式）")
                    .put("download_stability_samples", samples.size).put("download_stability_sample_interval_ms", 1000)
                    .put("download_stability_min_observation_ms", runtimeConfig.downloadStableSeconds * 1000L)
                    .put("download_stability_tolerance_pct", runtimeConfig.downloadStableThreshold)
                    .put("download_stability_observation_ms", stability.observationMs)
                    .put("download_stability_window_samples", stability.windowSamples)
                    .put("download_variation_pct", coefficientOfVariationPct(samples))
                    .put("download_variation_status", if (coefficientOfVariationPct(samples) > runtimeConfig.downloadStableThreshold) "high" else "normal")
                    .put("download_variation_threshold_pct", runtimeConfig.downloadStableThreshold)
                    .put("download_elapsed_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - downloadPhaseAt)))
            }

            while (started.isAlive || !readerFinished.get() || lines.isNotEmpty()) {
                val now = System.nanoTime()
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(now - processStartedAt)
                val line = lines.poll(100, TimeUnit.MILLISECONDS)
                if (line != null) {
                    onProgress("原生输出：${line.take(600)}")
                    val lower = line.lowercase()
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
                                onProgress("进入下载阶段；后续采样与测速时长由 sing-box 核心默认机制管理")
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
                        if (bps > 0.0 && firstPositiveDownloadAt == 0L) {
                            firstPositiveDownloadAt = at
                            onProgress("首次有效下载采样：由核心输出确认；当前速度=" +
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
                            val stability = NetworkQualitySamplingPolicy.stability(samples, sampleTimes, runtimeConfig.downloadStableSeconds, runtimeConfig.downloadStableThreshold, if (downloadPhaseAt > 0L) downloadPhaseAt + 3_000_000_000L else Long.MAX_VALUE)
                            if (runtimeConfig.skipUpload && stability.stable) {
                                onProgress("仅下载模式：最近连续 ${runtimeConfig.downloadStableSeconds}s 稳定；窗口采样 ${stability.windowSamples} 个、覆盖 ${stability.observationMs}ms；波动 ${String.format(java.util.Locale.US, "%.2f", stability.variationPct)}%；窗口范围 ${String.format(java.util.Locale.US, "%.2f", stability.rangePct)}%；末段较窗口峰值下降 ${String.format(java.util.Locale.US, "%.2f", stability.dropFromPeakPct)}%；主动结束下载，不执行上传")
                                earlyResult = measuredDownloadResult("download_throughput_stable", stability)
                                break
                            }
                        }
                    }
                }

                val current = System.nanoTime()
                val elapsed = TimeUnit.NANOSECONDS.toMillis(current - processStartedAt)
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
                if (downloadPhaseAt > 0L) {
                    val sampleAnchor = if (lastAcceptedSampleAt > 0L) lastAcceptedSampleAt else downloadPhaseAt
                    val sampleIdleMs = TimeUnit.NANOSECONDS.toMillis(current - sampleAnchor)
                    if (sampleIdleMs >= runtimeConfig.downloadSampleInactivityTimeoutSeconds * 1000L) {
                        val reason = if (lastAcceptedSampleAt == 0L) "no_valid_download_sample_timeout" else "download_sample_inactivity_timeout"
                        onProgress("下载采样超时：距最近有效采样 " + sampleIdleMs + "ms；阈值 " + runtimeConfig.downloadSampleInactivityTimeoutSeconds + "s；有效采样 " + samples.size + "；终止当前节点")
                        earlyResult = partial("failed", reason, elapsed)
                            .put("download_sample_inactivity_timeout_seconds", runtimeConfig.downloadSampleInactivityTimeoutSeconds)
                        break
                    }
                }
                if (downloadPhaseAt == 0L && elapsed >= runtimeConfig.startupTimeoutSeconds * 1000L) {
                    onProgress("启动阶段超时：已等待 " + elapsed + "ms；阈值 " + runtimeConfig.startupTimeoutSeconds + "s；终止当前节点")
                    earlyResult = partial("timeout_startup", "startup_timeout", elapsed)
                    earlyResult.put("startup_timeout_seconds", runtimeConfig.startupTimeoutSeconds)
                    break
                }
            }

            if (earlyResult != null) {
                if (started.isAlive) { started.destroyForcibly(); started.waitFor(300, TimeUnit.MILLISECONDS) }
                readerThread?.join(1000)
                earlyResult.put("engine", actualVersion + "-tools-networkquality")
                    .put("engine_binary_sha256", binaryDigest)
                    .put("test_mode", "native_serial_download_first")
                    .put("low_speed_threshold_bps", runtimeConfig.lowSpeedThresholdBps)
                    .put("low_speed_duration_seconds", runtimeConfig.lowSpeedDurationSeconds)
                    .put("skip_upload", runtimeConfig.skipUpload)
                    .put("download_stable_seconds", runtimeConfig.downloadStableSeconds)
                    .put("download_stable_threshold", runtimeConfig.downloadStableThreshold)
                    .put("download_diagnostic_threshold_bps", runtimeConfig.downloadDiagnosticThresholdBps)
                return earlyResult
            }

            if (!started.waitFor(1, TimeUnit.SECONDS)) {
                stopProcess(started)
                throw IllegalStateException("sing-box Network Quality 进程未正常结束")
            }
            readerThread?.join(1500)
            val output = synchronized(captured) { captured.joinToString("\n") }
            outputFile.writeText(output)
            check(started.exitValue() == 0) { "sing-box Network Quality 执行失败：" + output.takeLast(2500) }
            val parsedResult = NetworkQualityResultParser.parse(output, actualVersion, binaryDigest, runtimeConfig.skipUpload)
            val variationPct = coefficientOfVariationPct(samples)
            val variationStatus = if (samples.size < 2) "insufficient"
                else if (variationPct > runtimeConfig.downloadStableThreshold) "high" else "normal"
            val finalMetrics = NetworkQualitySamplingPolicy.metrics(samples, sampleTimes, ignoreBeforeNanos = if (downloadPhaseAt > 0L) downloadPhaseAt + 3_000_000_000L else Long.MAX_VALUE)
            return attachDownloadMetrics(parsedResult)
                .put("download_measurement_complete", if (runtimeConfig.skipUpload) finalMetrics.last3sComplete else true)
                .put("upload_test_status", if (runtimeConfig.skipUpload) "未执行（仅下载模式）" else "measured")
                .put("download_variation_pct", variationPct)
                .put("download_variation_status", variationStatus)
                .put("download_variation_threshold_pct", runtimeConfig.downloadStableThreshold)
                .put("test_mode", "native_serial_download_first")
                .put("low_speed_threshold_bps", runtimeConfig.lowSpeedThresholdBps)
                .put("low_speed_duration_seconds", runtimeConfig.lowSpeedDurationSeconds)
                .put("skip_upload", runtimeConfig.skipUpload)
                .put("download_stable_seconds", runtimeConfig.downloadStableSeconds)
                .put("download_stable_threshold", runtimeConfig.downloadStableThreshold)
                .put("download_diagnostic_threshold_bps", runtimeConfig.downloadDiagnosticThresholdBps)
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
}{sampleIdleMs}ms；阈值 ${'
                    onProgress("启动阶段超时：已等待 " + elapsed + "ms；阈值 " + runtimeConfig.startupTimeoutSeconds + "s；终止当前节点")
                    earlyResult = partial("timeout_startup", "startup_timeout", elapsed)
                    earlyResult.put("startup_timeout_seconds", runtimeConfig.startupTimeoutSeconds)
                    break
                }
            }

            if (earlyResult != null) {
                if (started.isAlive) { started.destroyForcibly(); started.waitFor(300, TimeUnit.MILLISECONDS) }
                readerThread?.join(1000)
                earlyResult.put("engine", actualVersion + "-tools-networkquality")
                    .put("engine_binary_sha256", binaryDigest)
                    .put("test_mode", "native_serial_download_first")
                    .put("low_speed_threshold_bps", runtimeConfig.lowSpeedThresholdBps)
                    .put("low_speed_duration_seconds", runtimeConfig.lowSpeedDurationSeconds)
                    .put("skip_upload", runtimeConfig.skipUpload)
                    .put("download_stable_seconds", runtimeConfig.downloadStableSeconds)
                    .put("download_stable_threshold", runtimeConfig.downloadStableThreshold)
                    .put("download_diagnostic_threshold_bps", runtimeConfig.downloadDiagnosticThresholdBps)
                return earlyResult
            }

            if (!started.waitFor(1, TimeUnit.SECONDS)) {
                stopProcess(started)
                throw IllegalStateException("sing-box Network Quality 进程未正常结束")
            }
            readerThread?.join(1500)
            val output = synchronized(captured) { captured.joinToString("\n") }
            outputFile.writeText(output)
            check(started.exitValue() == 0) { "sing-box Network Quality 执行失败：" + output.takeLast(2500) }
            val parsedResult = NetworkQualityResultParser.parse(output, actualVersion, binaryDigest, runtimeConfig.skipUpload)
            val variationPct = coefficientOfVariationPct(samples)
            val variationStatus = if (samples.size < 2) "insufficient"
                else if (variationPct > runtimeConfig.downloadStableThreshold) "high" else "normal"
            val finalMetrics = NetworkQualitySamplingPolicy.metrics(samples, sampleTimes, ignoreBeforeNanos = if (downloadPhaseAt > 0L) downloadPhaseAt + 3_000_000_000L else Long.MAX_VALUE)
            return attachDownloadMetrics(parsedResult)
                .put("download_measurement_complete", if (runtimeConfig.skipUpload) finalMetrics.last3sComplete else true)
                .put("upload_test_status", if (runtimeConfig.skipUpload) "未执行（仅下载模式）" else "measured")
                .put("download_variation_pct", variationPct)
                .put("download_variation_status", variationStatus)
                .put("download_variation_threshold_pct", runtimeConfig.downloadStableThreshold)
                .put("test_mode", "native_serial_download_first")
                .put("low_speed_threshold_bps", runtimeConfig.lowSpeedThresholdBps)
                .put("low_speed_duration_seconds", runtimeConfig.lowSpeedDurationSeconds)
                .put("skip_upload", runtimeConfig.skipUpload)
                .put("download_stable_seconds", runtimeConfig.downloadStableSeconds)
                .put("download_stable_threshold", runtimeConfig.downloadStableThreshold)
                .put("download_diagnostic_threshold_bps", runtimeConfig.downloadDiagnosticThresholdBps)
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
}{runtimeConfig.downloadSampleInactivityTimeoutSeconds}s；有效采样 ${'
                    onProgress("启动阶段超时：已等待 " + elapsed + "ms；阈值 " + runtimeConfig.startupTimeoutSeconds + "s；终止当前节点")
                    earlyResult = partial("timeout_startup", "startup_timeout", elapsed)
                    earlyResult.put("startup_timeout_seconds", runtimeConfig.startupTimeoutSeconds)
                    break
                }
            }

            if (earlyResult != null) {
                if (started.isAlive) { started.destroyForcibly(); started.waitFor(300, TimeUnit.MILLISECONDS) }
                readerThread?.join(1000)
                earlyResult.put("engine", actualVersion + "-tools-networkquality")
                    .put("engine_binary_sha256", binaryDigest)
                    .put("test_mode", "native_serial_download_first")
                    .put("low_speed_threshold_bps", runtimeConfig.lowSpeedThresholdBps)
                    .put("low_speed_duration_seconds", runtimeConfig.lowSpeedDurationSeconds)
                    .put("skip_upload", runtimeConfig.skipUpload)
                    .put("download_stable_seconds", runtimeConfig.downloadStableSeconds)
                    .put("download_stable_threshold", runtimeConfig.downloadStableThreshold)
                    .put("download_diagnostic_threshold_bps", runtimeConfig.downloadDiagnosticThresholdBps)
                return earlyResult
            }

            if (!started.waitFor(1, TimeUnit.SECONDS)) {
                stopProcess(started)
                throw IllegalStateException("sing-box Network Quality 进程未正常结束")
            }
            readerThread?.join(1500)
            val output = synchronized(captured) { captured.joinToString("\n") }
            outputFile.writeText(output)
            check(started.exitValue() == 0) { "sing-box Network Quality 执行失败：" + output.takeLast(2500) }
            val parsedResult = NetworkQualityResultParser.parse(output, actualVersion, binaryDigest, runtimeConfig.skipUpload)
            val variationPct = coefficientOfVariationPct(samples)
            val variationStatus = if (samples.size < 2) "insufficient"
                else if (variationPct > runtimeConfig.downloadStableThreshold) "high" else "normal"
            val finalMetrics = NetworkQualitySamplingPolicy.metrics(samples, sampleTimes, ignoreBeforeNanos = if (downloadPhaseAt > 0L) downloadPhaseAt + 3_000_000_000L else Long.MAX_VALUE)
            return attachDownloadMetrics(parsedResult)
                .put("download_measurement_complete", if (runtimeConfig.skipUpload) finalMetrics.last3sComplete else true)
                .put("upload_test_status", if (runtimeConfig.skipUpload) "未执行（仅下载模式）" else "measured")
                .put("download_variation_pct", variationPct)
                .put("download_variation_status", variationStatus)
                .put("download_variation_threshold_pct", runtimeConfig.downloadStableThreshold)
                .put("test_mode", "native_serial_download_first")
                .put("low_speed_threshold_bps", runtimeConfig.lowSpeedThresholdBps)
                .put("low_speed_duration_seconds", runtimeConfig.lowSpeedDurationSeconds)
                .put("skip_upload", runtimeConfig.skipUpload)
                .put("download_stable_seconds", runtimeConfig.downloadStableSeconds)
                .put("download_stable_threshold", runtimeConfig.downloadStableThreshold)
                .put("download_diagnostic_threshold_bps", runtimeConfig.downloadDiagnosticThresholdBps)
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
}{samples.size}；终止当前节点")
                        earlyResult = partial("failed", reason, elapsed)
                            .put("download_sample_inactivity_timeout_seconds", runtimeConfig.downloadSampleInactivityTimeoutSeconds)
                        break
                    }
                }
                if (downloadPhaseAt == 0L && elapsed >= runtimeConfig.startupTimeoutSeconds * 1000L) {
                    onProgress("启动阶段超时：已等待 " + elapsed + "ms；阈值 " + runtimeConfig.startupTimeoutSeconds + "s；终止当前节点")
                    earlyResult = partial("timeout_startup", "startup_timeout", elapsed)
                    earlyResult.put("startup_timeout_seconds", runtimeConfig.startupTimeoutSeconds)
                    break
                }
            }

            if (earlyResult != null) {
                if (started.isAlive) { started.destroyForcibly(); started.waitFor(300, TimeUnit.MILLISECONDS) }
                readerThread?.join(1000)
                earlyResult.put("engine", actualVersion + "-tools-networkquality")
                    .put("engine_binary_sha256", binaryDigest)
                    .put("test_mode", "native_serial_download_first")
                    .put("low_speed_threshold_bps", runtimeConfig.lowSpeedThresholdBps)
                    .put("low_speed_duration_seconds", runtimeConfig.lowSpeedDurationSeconds)
                    .put("skip_upload", runtimeConfig.skipUpload)
                    .put("download_stable_seconds", runtimeConfig.downloadStableSeconds)
                    .put("download_stable_threshold", runtimeConfig.downloadStableThreshold)
                    .put("download_diagnostic_threshold_bps", runtimeConfig.downloadDiagnosticThresholdBps)
                return earlyResult
            }

            if (!started.waitFor(1, TimeUnit.SECONDS)) {
                stopProcess(started)
                throw IllegalStateException("sing-box Network Quality 进程未正常结束")
            }
            readerThread?.join(1500)
            val output = synchronized(captured) { captured.joinToString("\n") }
            outputFile.writeText(output)
            check(started.exitValue() == 0) { "sing-box Network Quality 执行失败：" + output.takeLast(2500) }
            val parsedResult = NetworkQualityResultParser.parse(output, actualVersion, binaryDigest, runtimeConfig.skipUpload)
            val variationPct = coefficientOfVariationPct(samples)
            val variationStatus = if (samples.size < 2) "insufficient"
                else if (variationPct > runtimeConfig.downloadStableThreshold) "high" else "normal"
            val finalMetrics = NetworkQualitySamplingPolicy.metrics(samples, sampleTimes, ignoreBeforeNanos = if (downloadPhaseAt > 0L) downloadPhaseAt + 3_000_000_000L else Long.MAX_VALUE)
            return attachDownloadMetrics(parsedResult)
                .put("download_measurement_complete", if (runtimeConfig.skipUpload) finalMetrics.last3sComplete else true)
                .put("upload_test_status", if (runtimeConfig.skipUpload) "未执行（仅下载模式）" else "measured")
                .put("download_variation_pct", variationPct)
                .put("download_variation_status", variationStatus)
                .put("download_variation_threshold_pct", runtimeConfig.downloadStableThreshold)
                .put("test_mode", "native_serial_download_first")
                .put("low_speed_threshold_bps", runtimeConfig.lowSpeedThresholdBps)
                .put("low_speed_duration_seconds", runtimeConfig.lowSpeedDurationSeconds)
                .put("skip_upload", runtimeConfig.skipUpload)
                .put("download_stable_seconds", runtimeConfig.downloadStableSeconds)
                .put("download_stable_threshold", runtimeConfig.downloadStableThreshold)
                .put("download_diagnostic_threshold_bps", runtimeConfig.downloadDiagnosticThresholdBps)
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
