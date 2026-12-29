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
    val concurrency: Int = 1,
    val skipUpload: Boolean = true,
    val dnsPreflightTimeoutMs: Int = 3000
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
        require(runtimeConfig.dnsPreflightTimeoutMs in 500..10000)
        require(runtimeConfig.concurrency == 1) { "当前仅启用已验证的 serial 模式" }
        require(runtimeConfig.skipUpload) { "当前 Network Quality 仅下载模式必须启用" }

        val binary = executable
        val actualVersion = version().lineSequence()
            .firstOrNull { it.startsWith("sing-box version ") }
            ?.removePrefix("sing-box version ")?.trim()
            ?: error("无法识别 sing-box 版本")
        val binaryDigest = sha256(binary)
        val qualityConfig = NetworkQualityConfigBuilder.forOutbound(configJson, outboundTag)
        val suffix = UUID.randomUUID().toString()
        val qualityConfigFile = File(baseDir, "network-quality-$suffix.json")
        val outputFile = File(baseDir, "network-quality-$suffix.log")
        var qualityProcess: Process? = null
        var readerThread: Thread? = null
        try {
            qualityConfigFile.writeText(qualityConfig.toString(2))
            onProgress("启动原生 Network Quality；outbound=$outboundTag；serial；仅下载；最终速度使用核心 DownloadCapacity")
            val started = ProcessBuilder(
                "/system/bin/linker64", executable.absolutePath, "-D", baseDir.absolutePath,
                "-c", qualityConfigFile.absolutePath, "tools", "--outbound", outboundTag,
                "networkquality", "--serial", "--max-runtime", "20"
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
            }, "network-quality-output-reader").apply { isDaemon = true; start() }

            val resultPattern = Regex(
                """AUTOSUBHUB_NQ_DOWNLOAD_RESULT\\s+DownloadCapacityBps:\\s*(\\d+)\\s+DownloadCapacityAccuracy:\\s*(Low|Medium|High)\\s+DownloadRPM:\\s*(\\d+)\\s+DownloadRPMAccuracy:\\s*(Low|Medium|High)""",
                RegexOption.IGNORE_CASE
            )
            val idlePattern = Regex("""Idle Latency:\\s*(\\d+)\\s*ms""", RegexOption.IGNORE_CASE)
            var idleLatencyMs = 0L
            var earlyResult: JSONObject? = null

            fun failedResult(reason: String, elapsedMs: Long): JSONObject =
                JSONObject()
                    .put("status", "failed")
                    .put("early_stop", true)
                    .put("early_stop_reason", reason)
                    .put("download_measurement_complete", false)
                    .put("download_core_result_received", false)
                    .put("download_capacity_bps", 0L)
                    .put("download_capacity", "not_measured")
                    .put("download_capacity_accuracy", "Low")
                    .put("download_rpm", 0)
                    .put("download_rpm_accuracy", "Low")
                    .put("idle_latency_ms", idleLatencyMs)
                    .put("skip_upload", true)
                    .put("upload_test_status", "未执行（仅下载模式）")
                    .put("upload_capacity_bps", 0L)
                    .put("upload_capacity", "未执行（仅下载模式）")
                    .put("upload_capacity_accuracy", "Low")
                    .put("upload_rpm", 0)
                    .put("upload_rpm_accuracy", "Low")
                    .put("process_elapsed_ms", elapsedMs)

            while (started.isAlive || !readerFinished.get() || lines.isNotEmpty()) {
                val line = lines.poll(100, TimeUnit.MILLISECONDS)
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - processStartedAt)
                if (line != null) {
                    onProgress("原生输出：${line.take(600)}")
                    idlePattern.find(line)?.groupValues?.get(1)?.toLongOrNull()?.let { idleLatencyMs = it }
                    if (Regex("""\\bFATAL\\b|\\bpanic:""", RegexOption.IGNORE_CASE).containsMatchIn(line)) {
                        throw IllegalStateException("sing-box Network Quality 原生错误：${line.take(2000)}")
                    }

                    val resultMatch = resultPattern.find(line)
                    if (resultMatch != null) {
                        val capacityBps = resultMatch.groupValues[1].toLongOrNull() ?: 0L
                        val capacityAccuracy = resultMatch.groupValues[2].replaceFirstChar { it.uppercase() }
                        val downloadRpm = resultMatch.groupValues[3].toIntOrNull() ?: 0
                        val rpmAccuracy = resultMatch.groupValues[4].replaceFirstChar { it.uppercase() }
                        if (capacityBps > 0L) {
                            earlyResult = JSONObject()
                                .put("status", "measured")
                                .put("early_stop", true)
                                .put("early_stop_reason", "native_download_capacity_result")
                                .put("download_measurement_complete", true)
                                .put("download_core_result_received", true)
                                .put("download_capacity_bps", capacityBps)
                                .put("download_capacity", formatProgressBitrate(capacityBps))
                                .put("download_capacity_accuracy", capacityAccuracy)
                                .put("download_rpm", downloadRpm)
                                .put("download_rpm_accuracy", rpmAccuracy)
                                .put("idle_latency_ms", idleLatencyMs)
                                .put("skip_upload", true)
                                .put("upload_test_status", "未执行（仅下载模式）")
                                .put("upload_capacity_bps", 0L)
                                .put("upload_capacity", "未执行（仅下载模式）")
                                .put("upload_capacity_accuracy", "Low")
                                .put("upload_rpm", 0)
                                .put("upload_rpm_accuracy", "Low")
                                .put("process_elapsed_ms", elapsedMs)
                            onProgress("已取得核心最终 DownloadCapacity：${formatProgressBitrate(capacityBps)}；Accuracy=$capacityAccuracy；RPM=$downloadRpm；立即结束，不执行上传")
                        } else {
                            earlyResult = failedResult("native_download_capacity_invalid", elapsedMs)
                        }
                        break
                    }

                    if (Regex("""\\bUpload\\s*:""", RegexOption.IGNORE_CASE).containsMatchIn(line)) {
                        onProgress("检测到上传阶段，但未收到核心最终 DownloadCapacity 事件；本节点判定失败")
                        earlyResult = failedResult("native_download_result_missing", elapsedMs)
                        break
                    }
                }

                if (elapsedMs >= 25_000L) {
                    onProgress("Network Quality 总超时：25 秒内未收到核心最终 DownloadCapacity")
                    earlyResult = failedResult("native_download_capacity_watchdog_timeout", elapsedMs)
                    break
                }
            }

            if (earlyResult == null) {
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - processStartedAt)
                earlyResult = failedResult("native_download_result_missing", elapsedMs)
            }

            if (started.isAlive) {
                started.destroyForcibly()
                started.waitFor(500, TimeUnit.MILLISECONDS)
            }
            readerThread?.join(1000)
            val output = synchronized(captured) { captured.joinToString("\\n") }
            outputFile.writeText(output)
            earlyResult!!
                .put("engine", actualVersion + "-tools-networkquality-autosubhub")
                .put("engine_binary_sha256", binaryDigest)
                .put("test_mode", "native_serial_core_download_capacity")
                .put("skip_upload", true)
                .put("dns_preflight_timeout_ms", runtimeConfig.dnsPreflightTimeoutMs)
                .put("max_runtime_seconds", 20)
                .put("native_output", output.takeLast(12000))
            return earlyResult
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
