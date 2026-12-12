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
        get() {
            val target = File(app.filesDir, "sing-box/sing-box-android-arm64")
            if (!target.isFile || target.length() == 0L) {
                target.parentFile?.mkdirs()
                app.assets.open("sing-box-android-arm64").use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                }
            }
            check(target.setExecutable(true, true) || target.canExecute()) { "无法设置 sing-box 可执行权限" }
            return target
        }

    @Synchronized
    fun start(configJson: String, listenPort: Int) {
        check(process == null) { "sing-box 核心已经运行" }
        require(listenPort in 1024..65535) { "sing-box 监听端口无效" }
        val config = JSONObject(configJson)
        val inbounds = config.optJSONArray("inbounds") ?: error("sing-box 配置缺少 inbounds")
        require((0 until inbounds.length()).any {
            inbounds.getJSONObject(it).optInt("listen_port", -1) == listenPort
        }) { "sing-box 配置监听端口与测速端口不一致" }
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
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
            var last: Exception? = null
            while (System.nanoTime() < deadline) {
                check(started.isAlive) {
                    "sing-box 进程提前退出：${logFile.takeIf { it.isFile }?.readText()?.take(2500).orEmpty()}"
                }
                try {
                    Socket().use { socket ->
                        socket.connect(InetSocketAddress("127.0.0.1", listenPort), 300)
                    }
                    return
                } catch (error: Exception) {
                    last = error
                    Thread.sleep(100)
                }
            }
            throw IllegalStateException("sing-box mixed 入站监听启动超时", last)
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
