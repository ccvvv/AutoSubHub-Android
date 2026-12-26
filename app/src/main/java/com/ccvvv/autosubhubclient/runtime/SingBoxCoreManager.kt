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
    fun networkQuality(configJson: String, outboundTag: String, maxRuntimeSeconds: Int = 30, onProgress: (String) -> Unit = {}): JSONObject {
        require(outboundTag.isNotBlank()) { "Network Quality outboundTag 不能为空" }
        require(maxRuntimeSeconds in 5..60) { "Network Quality 测试时长无效" }
        val qualityConfig = NetworkQualityConfigBuilder.forOutbound(configJson, outboundTag)

        val suffix = UUID.randomUUID().toString()
        val qualityConfigFile = File(baseDir, "network-quality-$suffix.json")
        val outputFile = File(baseDir, "network-quality-$suffix.log")
        var qualityProcess: Process? = null
        var readerThread: Thread? = null
        try {
            qualityConfigFile.writeText(qualityConfig.toString(2))
            onProgress("启动原生 sing-box Network Quality；outbound=$outboundTag；模式=serial")
            val started = ProcessBuilder(
                "/system/bin/linker64", executable.absolutePath,
                "-D", baseDir.absolutePath,
                "-c", qualityConfigFile.absolutePath,
                "tools", "--outbound", outboundTag,
                "networkquality", "--serial", "--max-runtime", maxRuntimeSeconds.toString()
            ).directory(baseDir).redirectErrorStream(true).start()
            qualityProcess = started

            // Read the process pipe continuously. A redirected regular file is not a
            // reliable live-progress source for CLI tools that refresh with carriage returns.
            val lines = java.util.concurrent.LinkedBlockingQueue<String>()
            val captured = java.util.Collections.synchronizedList(mutableListOf<String>())
            val readerFinished = java.util.concurrent.atomic.AtomicBoolean(false)
            readerThread = Thread({
                try {
                    started.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                        while (true) {
                            val line = reader.readLine() ?: break
                            val clean = line.replace(Regex("\\u001B\\[[;\\d]*[ -/]*[@-~]"), "").trim()
                            if (clean.isNotEmpty()) {
                                captured.add(clean)
                                lines.offer(clean)
                            }
                        }
                    }
                } catch (error: Exception) {
                    val detail = "原生输出读取异常：${error.javaClass.simpleName}: ${error.message.orEmpty()}"
                    captured.add(detail)
                    lines.offer(detail)
                } finally {
                    readerFinished.set(true)
                }
            }, "network-quality-output-reader").apply {
                isDaemon = true
                start()
            }

            val timeoutSeconds = maxRuntimeSeconds * 2L + 45L
            val startedAt = System.nanoTime()
            // Initialization and idle-latency measurement are not the download phase.
            // Start the 3-second no-download guard only after native output explicitly
            // enters the download phase (a download banner or a Download: bitrate line).
            var downloadPhaseAt = 0L
            var firstPositiveDownloadAt = 0L
            var idleLatencyMs = 0L
            var lastHeartbeatAt = startedAt
            val samples = ArrayList<Double>(6)
            val sampleTimes = ArrayList<Long>(6)
            var lastAcceptedSampleAt = 0L
            var earlyResult: JSONObject? = null
            val downloadPattern = Regex("""Download:\s*([0-9]+(?:\.[0-9]+)?)\s*(Gbps|Mbps|Kbps|bps)\s+RPM:\s*(\d+)""", RegexOption.IGNORE_CASE)
            val idlePattern = Regex("""Idle Latency:\s*(\d+)\s*ms""")

            while (started.isAlive || !readerFinished.get() || lines.isNotEmpty()) {
                val now = System.nanoTime()
                val line = lines.poll(100, TimeUnit.MILLISECONDS)
                if (line != null) {
                    onProgress("原生输出：${line.take(600)}")
                    idlePattern.find(line)?.groupValues?.get(1)?.toLongOrNull()?.let { idleLatencyMs = it }

                    // A native FATAL is a real test error (for example DNS/socket failure),
                    // not a 3-second no-download timeout. Preserve the diagnostic verbatim.
                    if (Regex("""\bFATAL\b|\bpanic:""", RegexOption.IGNORE_CASE).containsMatchIn(line)) {
                        onProgress("原生测试错误：${line.take(1200)}")
                        throw IllegalStateException("sing-box Network Quality 原生错误：${line.take(2000)}")
                    }

                    val lowerLine = line.lowercase()
                    val enteredDownloadPhase = (
                        lowerLine.contains("download") &&
                            (lowerLine.contains("measuring") || lowerLine.contains("starting") ||
                                lowerLine.contains("capacity") || lowerLine.contains("throughput"))
                        ) || downloadPattern.containsMatchIn(line)
                    if (enteredDownloadPhase && downloadPhaseAt == 0L) {
                        val phaseAt = System.nanoTime()
                        val initializationElapsedMs = TimeUnit.NANOSECONDS.toMillis(phaseAt - startedAt)
                        if (initializationElapsedMs >= 5000L) {
                            onProgress("判定失败：初始化超过 5 秒仍未进入下载阶段；终止当前节点")
                            earlyResult = JSONObject()
                                .put("status", "failed")
                                .put("early_stop", true)
                                .put("early_stop_reason", "init_timeout")
                                .put("initialization_elapsed_ms", initializationElapsedMs)
                                .put("idle_latency_ms", idleLatencyMs)
                                .put("download_capacity_bps", 0)
                                .put("download_elapsed_ms", 0)
                            break
                        }
                        downloadPhaseAt = phaseAt
                        onProgress("原生流程已进入下载阶段；启动 3 秒无实质下载监控")
                    }

                    // A zero bitrate marks the download phase but is not a valid sample.
                    val match = downloadPattern.find(line)
                    if (match != null) {
                        val bps = parseProgressBitrate(match.groupValues[1], match.groupValues[2])
                        val rpm = match.groupValues[3].toIntOrNull() ?: 0
                        val currentSampleAt = System.nanoTime()
                        val mbps = bps / 8.0 / 1024.0 / 1024.0
                        onProgress("下载观测：${String.format(java.util.Locale.US, "%.3f", mbps)} MB/s；RPM=$rpm")
                        if (bps > 0.0 && firstPositiveDownloadAt == 0L) {
                            firstPositiveDownloadAt = currentSampleAt
                            downloadPhaseAt = currentSampleAt
                            onProgress("已检测到实际下载数据；启动下载阶段有效性监控")
                        }
                        if (bps > 0.0 && (lastAcceptedSampleAt == 0L ||
                            TimeUnit.NANOSECONDS.toMillis(currentSampleAt - lastAcceptedSampleAt) >= 1000L)) {
                            lastAcceptedSampleAt = currentSampleAt
                            samples.add(bps)
                            sampleTimes.add(currentSampleAt)
                            if (samples.size > 6) {
                                samples.removeAt(0)
                                sampleTimes.removeAt(0)
                            }
                            val observationMs = if (sampleTimes.size >= 2)
                                TimeUnit.NANOSECONDS.toMillis(sampleTimes.last() - sampleTimes.first()) else 0L
                            val variation = coefficientOfVariationPct(samples)
                            onProgress("有效采样：${samples.size}/6；观测：${observationMs} ms；速度波动：${String.format(java.util.Locale.US, "%.2f", variation)}%；采样间隔≥1秒")
                            if (samples.size == 6 && observationMs >= 5000L && isStableDownload(samples)) {
                                val averageBps = samples.average().toLong().coerceAtLeast(1L)
                                val rangePct = (samples.maxOrNull()!! - samples.minOrNull()!!) / averageBps * 100.0
                                val firstHalf = samples.take(3).average()
                                val secondHalf = samples.takeLast(3).average()
                                val risePct = ((secondHalf - firstHalf) / firstHalf * 100.0).coerceAtLeast(0.0)
                                onProgress("判定通过：6 个有效采样覆盖 ${observationMs} ms；CV=${String.format(java.util.Locale.US, "%.2f", variation)}%；极差=${String.format(java.util.Locale.US, "%.2f", rangePct)}%；后半段增幅=${String.format(java.util.Locale.US, "%.2f", risePct)}%；停止当前节点")
                                earlyResult = JSONObject()
                                    .put("status", "measured")
                                    .put("early_stop", true)
                                    .put("early_stop_reason", "download_throughput_stable")
                                    .put("idle_latency_ms", idleLatencyMs)
                                    .put("download_capacity_bps", averageBps)
                                    .put("download_capacity", formatProgressBitrate(averageBps))
                                    .put("download_capacity_accuracy", "High")
                                    .put("download_rpm", rpm)
                                    .put("download_rpm_accuracy", "High")
                                    .put("upload_capacity_bps", 0)
                                    .put("upload_capacity", "not_tested")
                                    .put("upload_capacity_accuracy", "Low")
                                    .put("upload_rpm", 0)
                                    .put("upload_rpm_accuracy", "Low")
                                    .put("download_stability_samples", samples.size)
                                    .put("download_stability_sample_interval_ms", 1000)
                                    .put("download_stability_min_observation_ms", 5000)
                                    .put("download_stability_tolerance_pct", 5)
                                    .put("download_stability_max_range_pct", 10)
                                    .put("download_stability_max_rise_pct", 3)
                                    .put("download_stability_observation_ms", observationMs)
                                    .put("download_stability_range_pct", rangePct)
                                    .put("download_stability_rise_pct", risePct)
                                    .put("download_elapsed_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - downloadPhaseAt))
                                break
                            }
                        }
                    }
                }

                val current = System.nanoTime()
                if (downloadPhaseAt == 0L &&
                    TimeUnit.NANOSECONDS.toMillis(current - startedAt) >= 5000L) {
                    val initializationElapsedMs = TimeUnit.NANOSECONDS.toMillis(current - startedAt)
                    onProgress("判定失败：初始化超过 5 秒仍未进入下载阶段；终止当前节点")
                    earlyResult = JSONObject()
                        .put("status", "failed")
                        .put("early_stop", true)
                        .put("early_stop_reason", "init_timeout")
                        .put("initialization_elapsed_ms", initializationElapsedMs)
                        .put("idle_latency_ms", idleLatencyMs)
                        .put("download_capacity_bps", 0)
                        .put("download_elapsed_ms", 0)
                    break
                }
                if (downloadPhaseAt > 0L && firstPositiveDownloadAt == 0L &&
                    TimeUnit.NANOSECONDS.toMillis(current - downloadPhaseAt) >= 3000L) {
                    onProgress("判定失败：进入下载阶段后 3 秒仍没有实际下载数据；终止当前节点")
                    earlyResult = JSONObject()
                        .put("status", "failed")
                        .put("early_stop", true)
                        .put("early_stop_reason", "no_download_within_3s_after_download_phase")
                        .put("idle_latency_ms", idleLatencyMs)
                        .put("download_capacity_bps", 0)
                        .put("download_elapsed_ms", 3000)
                    break
                }
                if (TimeUnit.NANOSECONDS.toSeconds(current - startedAt) >= timeoutSeconds) {
                    stopProcess(started)
                    throw IllegalStateException("sing-box Network Quality 超时（超过 " + timeoutSeconds + " 秒）")
                }
                if (TimeUnit.NANOSECONDS.toMillis(current - lastHeartbeatAt) >= 1000L) {
                    val elapsedSeconds = TimeUnit.NANOSECONDS.toMillis(current - startedAt) / 1000.0
                    val phase = if (downloadPhaseAt > 0L) "下载阶段" else "等待原生阶段输出"
                    onProgress("运行心跳：${String.format(java.util.Locale.US, "%.1f", elapsedSeconds)} 秒；状态=$phase；有效采样 ${samples.size}/6；原生进程仍运行")
                    lastHeartbeatAt = current
                }
            }

            if (earlyResult != null) {
                stopProcess(started)
                readerThread?.join(1500)
                val binary = executable
                val actualVersion = version().lineSequence().firstOrNull { it.startsWith("sing-box version ") }
                    ?.removePrefix("sing-box version ")?.trim()
                    ?: error("无法从实际执行的 sing-box 二进制识别版本")
                earlyResult.put("engine", actualVersion + "-tools-networkquality")
                    .put("engine_binary_sha256", sha256(binary))
                    .put("test_mode", "native_serial_download_first")
                return earlyResult
            }

            if (!started.waitFor(1, TimeUnit.SECONDS)) {
                stopProcess(started)
                throw IllegalStateException("sing-box Network Quality 进程未正常结束")
            }
            readerThread?.join(1500)
            val output = synchronized(captured) { captured.joinToString("\n") }
            outputFile.writeText(output)
            check(started.exitValue() == 0) {
                "sing-box Network Quality 执行失败：" + output.takeLast(2500)
            }
            val binary = executable
            val actualVersion = version().lineSequence().firstOrNull { it.startsWith("sing-box version ") }
                ?.removePrefix("sing-box version ")?.trim()
                ?: error("无法从实际执行的 sing-box 二进制识别版本")
            val binaryDigest = sha256(binary)
            return NetworkQualityResultParser.parse(output, actualVersion, binaryDigest)
                .put("test_mode", "native_serial_download_first")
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

    private fun isStableDownload(samples: List<Double>): Boolean {
        if (samples.size < 6) return false
        val mean = samples.average()
        if (mean <= 0.0) return false
        val variance = samples.sumOf { (it - mean) * (it - mean) } / samples.size
        val coefficientOfVariation = kotlin.math.sqrt(variance) / mean
        val rangeRatio = (samples.maxOrNull()!! - samples.minOrNull()!!) / mean
        val firstHalfAverage = samples.take(3).average()
        val secondHalfAverage = samples.takeLast(3).average()
        val upwardTrend = secondHalfAverage > firstHalfAverage * 1.03
        return coefficientOfVariation <= 0.05 && rangeRatio <= 0.10 && !upwardTrend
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
