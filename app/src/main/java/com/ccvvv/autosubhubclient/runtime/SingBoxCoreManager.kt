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
    fun networkQuality(configJson: String, outboundTag: String, maxRuntimeSeconds: Int = 10, downloadStartTimeoutSeconds: Int = 5, onOutput: (String) -> Unit = {}): JSONObject {
        require(outboundTag.isNotBlank()) { "Network Quality outboundTag 不能为空" }
        require(maxRuntimeSeconds in 5..60) { "Network Quality 测试时长无效" }
        require(downloadStartTimeoutSeconds in 1..30) { "Network Quality 下载启动超时无效" }
        val qualityConfig = NetworkQualityConfigBuilder.forOutbound(configJson, outboundTag)

        val suffix = UUID.randomUUID().toString()
        val qualityConfigFile = File(baseDir, "network-quality-$suffix.json")
        val outputFile = File(baseDir, "network-quality-$suffix.log")
        var qualityProcess: Process? = null
        try {
            qualityConfigFile.writeText(qualityConfig.toString(2))
            val started = ProcessBuilder(
                "/system/bin/linker64", executable.absolutePath,
                "-D", baseDir.absolutePath,
                "-c", qualityConfigFile.absolutePath,
                "tools", "--outbound", outboundTag,
                "networkquality", "--max-runtime", maxRuntimeSeconds.toString()
            ).directory(baseDir).redirectErrorStream(true).start()
            qualityProcess = started

            // sing-box updates progress with carriage returns, not newlines. Read
            // both delimiters so the first positive download-capacity sample is observable.
            val output = StringBuilder()
            val outputLock = Any()
            val downloadStarted = java.util.concurrent.atomic.AtomicBoolean(false)
            var readerFailure: Exception? = null
            val outputReader = Thread({
                try {
                    started.inputStream.use { input ->
                        val line = StringBuilder()
                        val buffer = ByteArray(1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            for (index in 0 until count) {
                                val ch = buffer[index].toInt().toChar()
                                if (ch == '\r' || ch == '\n') {
                                    val value = line.toString().trim()
                                    if (value.isNotBlank()) {
                                        synchronized(outputLock) { output.append(value).append('\n') }
                                        if (NetworkQualityProgressParser.hasStartedDownload(value)) downloadStarted.set(true)
                                        runCatching { onOutput(value) }
                                    }
                                    line.setLength(0)
                                } else line.append(ch)
                            }
                        }
                        val tail = line.toString().trim()
                        if (tail.isNotBlank()) {
                            synchronized(outputLock) { output.append(tail).append('\n') }
                            if (NetworkQualityProgressParser.hasStartedDownload(tail)) downloadStarted.set(true)
                            runCatching { onOutput(tail) }
                        }
                    }
                } catch (error: Exception) {
                    readerFailure = error
                }
            }, "network-quality-output-$suffix").apply {
                isDaemon = true
                start()
            }

            val processStartedAt = System.nanoTime()
            val processTimeoutSeconds = maxRuntimeSeconds * 2L + 45L
            var downloadStartTimedOut = false
            while (started.isAlive) {
                val elapsedSeconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - processStartedAt)
                if (!downloadStarted.get() && elapsedSeconds >= downloadStartTimeoutSeconds) {
                    downloadStartTimedOut = true
                    stopProcess(started)
                    break
                }
                if (elapsedSeconds >= processTimeoutSeconds) {
                    stopProcess(started)
                    break
                }
                started.waitFor(100, TimeUnit.MILLISECONDS)
            }
            if (downloadStartTimedOut) {
                runCatching { started.inputStream.close() }
                outputReader.join(2_000)
                throw IllegalStateException("Network Quality 启动后 " + downloadStartTimeoutSeconds + " 秒内未开始实际下载")
            }
            if (started.isAlive) {
                stopProcess(started)
                runCatching { started.inputStream.close() }
                outputReader.join(2_000)
                throw IllegalStateException("sing-box Network Quality 超时（超过 " + processTimeoutSeconds + " 秒）")
            }
            outputReader.join(5_000)
            check(!outputReader.isAlive) { "sing-box Network Quality 输出流未能及时关闭" }
            val outputText = synchronized(outputLock) { output.toString() }
            outputFile.writeText(outputText)
            readerFailure?.let { throw IllegalStateException("读取 sing-box Network Quality 实时输出失败", it) }
            check(started.exitValue() == 0) {
                "sing-box Network Quality 执行失败：" + outputText.takeLast(2500)
            }
            val binary = executable
            val actualVersion = version().lineSequence().firstOrNull { it.startsWith("sing-box version ") }
                ?.removePrefix("sing-box version ")?.trim()
                ?: error("无法从实际执行的 sing-box 二进制识别版本")
            val binaryDigest = sha256(binary)
            return NetworkQualityResultParser.parse(outputText, actualVersion, binaryDigest)
        } finally {
            qualityProcess?.let { if (it.isAlive) stopProcess(it) }
            qualityConfigFile.delete()
            outputFile.delete()
        }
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
