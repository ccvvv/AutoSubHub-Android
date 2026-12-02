package com.ccvvv.autosubhubclient.runtime

import android.os.Process as AndroidProcess
import java.io.File

/**
 * Repairs an interrupted phone-probe runtime before a new task is allowed to start.
 * Only processes whose command line points to this app's private Mihomo binary and
 * a probe-*.yaml config are eligible for termination.
 */
class ProbeRuntimeInitializer(private val filesDir: File) {
    data class Result(
        val terminatedProcesses: Int,
        val deletedFiles: Int,
        val deletedBytes: Long
    )

    fun initialize(): Result {
        val probeDir = File(filesDir, "mihomo")
        if (!probeDir.exists()) return Result(0, 0, 0L)
        require(probeDir.isDirectory) { "Mihomo 运行目录不是文件夹" }

        val binaryPath = File(probeDir, "mihomo").canonicalPath
        val probePrefix = probeDir.canonicalPath + File.separator + "probe-"
        val targets = findOrphanProbeProcesses(binaryPath, probePrefix)
        var terminated = 0

        targets.forEach { (pid, commandLine) ->
            // Re-check identity immediately before signaling to reduce PID-reuse risk.
            val current = readCommandLine(pid)
            if (current == null || current != commandLine) return@forEach
            val uid = readUid(pid)
                ?: error("发现疑似 Mihomo 残留进程 PID=$pid，但无法核验进程 UID；为安全起见停止初始化")
            if (uid != AndroidProcess.myUid()) return@forEach

            AndroidProcess.killProcess(pid)
            val deadline = System.nanoTime() + 3_000_000_000L
            while (System.nanoTime() < deadline && isSameProbeProcess(pid, binaryPath, probePrefix)) {
                Thread.sleep(50)
            }
            check(!isSameProbeProcess(pid, binaryPath, probePrefix)) {
                "无法确认 Mihomo 残留进程已退出（PID=$pid）；临时文件未清理"
            }
            terminated++
        }

        val remaining = findOrphanProbeProcesses(binaryPath, probePrefix)
        check(remaining.isEmpty()) {
            "仍检测到 ${remaining.size} 个 Mihomo 测速进程；为避免端口冲突，未删除临时文件"
        }

        // Only delete probe runtime files after all matching processes have exited.
        val files = probeDir.listFiles()
            ?.filter {
                it.isFile && !java.nio.file.Files.isSymbolicLink(it.toPath()) &&
                    it.name.startsWith("probe-")
            }
            ?: error("无法读取 Mihomo 临时文件目录")

        // atomicWrite() may leave only these staging fragments after force-stop.
        // Preserve every completed receipt and every non-temporary receipt artifact.
        val receiptRoot = File(filesDir, "receipts")
        val receiptTemps = if (!receiptRoot.exists()) {
            emptyList()
        } else {
            require(receiptRoot.isDirectory) { "本地回执路径不是文件夹" }
            val taskDirs = receiptRoot.listFiles()
                ?: error("无法读取本地回执目录")
            taskDirs.filter { it.isDirectory && !java.nio.file.Files.isSymbolicLink(it.toPath()) }
                .flatMap { taskDir ->
                    val children = taskDir.listFiles()
                        ?: error("无法读取回执任务目录：${taskDir.name}")
                    children.filter {
                        it.isFile && !java.nio.file.Files.isSymbolicLink(it.toPath()) &&
                            it.name in RECEIPT_TEMP_FILES
                    }
                }
        }

        var deleted = 0
        var bytes = 0L
        val failures = mutableListOf<String>()
        (files + receiptTemps).forEach { file ->
            val size = file.length()
            if (file.delete() && !file.exists()) {
                deleted++
                bytes += size
            } else {
                failures += file.name
            }
        }
        check(failures.isEmpty()) { "无法删除测速临时文件：${failures.joinToString()}" }
        return Result(terminated, deleted, bytes)
    }

    private fun findOrphanProbeProcesses(
        binaryPath: String,
        probePrefix: String
    ): List<Pair<Int, String>> {
        val procRoot = File("/proc")
        val entries = procRoot.listFiles()
            ?: error("无法读取 /proc，不能安全检查 Mihomo 残留进程")
        return entries.mapNotNull { entry ->
            val pid = entry.name.toIntOrNull() ?: return@mapNotNull null
            val commandLine = readCommandLine(pid) ?: return@mapNotNull null
            val args = commandLine.split('\u0000').filter { it.isNotEmpty() }
            val hasBinary = args.any { it == binaryPath }
            val config = args.firstOrNull {
                it.startsWith(probePrefix) && it.endsWith(".yaml")
            }
            if (!hasBinary || config == null) return@mapNotNull null
            val uid = readUid(pid)
                ?: error("发现 Mihomo 测速进程 PID=$pid，但无法读取 UID，停止初始化")
            if (uid == AndroidProcess.myUid()) pid to commandLine else null
        }
    }

    private fun isSameProbeProcess(pid: Int, binaryPath: String, probePrefix: String): Boolean {
        val commandLine = readCommandLine(pid) ?: return false
        val args = commandLine.split('\u0000').filter { it.isNotEmpty() }
        return args.any { it == binaryPath } &&
            args.any { it.startsWith(probePrefix) && it.endsWith(".yaml") }
    }

    private fun readCommandLine(pid: Int): String? = runCatching {
        File("/proc/$pid/cmdline").readBytes().toString(Charsets.UTF_8).trimEnd('\u0000')
    }.getOrNull()?.takeIf { it.isNotBlank() }

    private fun readUid(pid: Int): Int? = runCatching {
        val status = File("/proc/$pid/status").readText()
        Regex("(?m)^Uid:\\s+(\\d+)").find(status)
            ?.groupValues?.getOrNull(1)?.toIntOrNull()
    }.getOrNull()
    companion object {
        private val RECEIPT_TEMP_FILES = setOf(
            "receipt.json.tmp",
            "receipt.candidate.yaml.tmp",
            "receipt.manifest.json.tmp"
        )
    }
}
