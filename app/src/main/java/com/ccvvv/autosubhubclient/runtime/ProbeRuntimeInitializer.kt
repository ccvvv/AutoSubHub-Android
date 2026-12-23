package com.ccvvv.autosubhubclient.runtime

import android.os.Process as AndroidProcess
import java.io.File

/**
 * Repairs an interrupted phone-probe runtime before a new task is allowed to start.
 * Only processes whose command line points to this app's private sing-box binary and
 * a config.json inside the app's sing-box-probe session directory are eligible for termination.
 */
class ProbeRuntimeInitializer(private val filesDir: File) {
    data class Result(
        val terminatedProcesses: Int,
        val deletedFiles: Int,
        val deletedBytes: Long
    )

    fun initialize(): Result {
        val probeDir = File(filesDir, "singbox-probe")
        var terminated = 0
        var probeFiles = emptyList<File>()
        var legacyCoreEntries = emptyList<File>()
        if (probeDir.exists()) {
            require(probeDir.isDirectory && !java.nio.file.Files.isSymbolicLink(probeDir.toPath())) {
                "sing-box 运行目录不是安全的文件夹"
            }
            val binaryPath = File(filesDir, "sing-box/sing-box-android-arm64").canonicalPath
            val probePrefix = probeDir.canonicalPath + File.separator
            val targets = findOrphanProbeProcesses(binaryPath, probePrefix)

            targets.forEach { (pid, commandLine) ->
                // Re-check identity immediately before signaling to reduce PID-reuse risk.
                val current = readCommandLine(pid)
                if (current == null || current != commandLine) return@forEach
                val uid = readUid(pid)
                    ?: error("发现疑似 sing-box 残留进程 PID=$pid，但无法核验进程 UID；为安全起见停止初始化")
                if (uid != AndroidProcess.myUid()) return@forEach

                AndroidProcess.killProcess(pid)
                val deadline = System.nanoTime() + 3_000_000_000L
                while (System.nanoTime() < deadline && isSameProbeProcess(pid, binaryPath, probePrefix)) {
                    Thread.sleep(50)
                }
                check(!isSameProbeProcess(pid, binaryPath, probePrefix)) {
                    "无法确认 sing-box 残留进程已退出（PID=$pid）；临时文件未清理"
                }
                terminated++
            }

            val remaining = findOrphanProbeProcesses(binaryPath, probePrefix)
            check(remaining.isEmpty()) {
                "仍检测到 ${remaining.size} 个 sing-box 测速进程；为避免端口冲突，未删除临时文件"
            }

            // Only delete probe runtime files after all matching processes have exited.
            val entries = probeDir.listFiles() ?: error("无法读取 sing-box 临时目录")
            require(entries.none { java.nio.file.Files.isSymbolicLink(it.toPath()) }) {
                "sing-box 临时目录包含符号链接，拒绝清理"
            }
            probeFiles = entries.toList()
            probeFiles.forEach { entry ->
                if (entry.isDirectory) {
                    require(entry.walkTopDown().none { java.nio.file.Files.isSymbolicLink(it.toPath()) }) {
                        "sing-box 会话目录包含符号链接，拒绝递归清理：${entry.name}"
                    }
                }
            }
        }

        // Remove a child process and private core left by an older Mihomo-based app build.
        // Match only the exact old app-private executable and its probe-*.yaml config paths.
        val legacyDir = File(filesDir, "mihomo")
        if (legacyDir.exists()) {
            require(legacyDir.isDirectory && !java.nio.file.Files.isSymbolicLink(legacyDir.toPath())) {
                "旧版 Mihomo 目录不是安全的文件夹"
            }
            val legacyBinary = File(legacyDir, "mihomo").canonicalPath
            val legacyPrefix = legacyDir.canonicalPath + File.separator
            val legacyTargets = findOrphanLegacyProcesses(legacyBinary, legacyPrefix)
            legacyTargets.forEach { (pid, commandLine) ->
                val current = readCommandLine(pid)
                if (current == null || current != commandLine) return@forEach
                val uid = readUid(pid)
                    ?: error("发现旧版核心残留进程 PID=$pid，但无法核验进程 UID")
                if (uid != AndroidProcess.myUid()) return@forEach
                AndroidProcess.killProcess(pid)
                val deadline = System.nanoTime() + 3_000_000_000L
                while (System.nanoTime() < deadline && isSameLegacyProcess(pid, legacyBinary, legacyPrefix)) {
                    Thread.sleep(50)
                }
                check(!isSameLegacyProcess(pid, legacyBinary, legacyPrefix)) {
                    "无法确认旧版 Mihomo 进程已退出（PID=$pid）；旧核心目录未清理"
                }
                terminated++
            }
            val remainingLegacy = findOrphanLegacyProcesses(legacyBinary, legacyPrefix)
            check(remainingLegacy.isEmpty()) { "仍检测到旧版 Mihomo 测速进程；拒绝删除旧核心目录" }
            require(legacyDir.walkTopDown().none { java.nio.file.Files.isSymbolicLink(it.toPath()) }) {
                "旧版核心目录包含符号链接，拒绝递归清理"
            }
            legacyCoreEntries = legacyCoreEntries + legacyDir
        }

        // Remove the old bundled sing-box CLI copied into app-private storage by previous builds.
        // The libbox runtime no longer launches this executable; terminate any exact matching
        // leftover process before deleting the binary directory.
        val legacySingBoxDir = File(filesDir, "sing-box")
        if (legacySingBoxDir.exists()) {
            require(legacySingBoxDir.isDirectory && !java.nio.file.Files.isSymbolicLink(legacySingBoxDir.toPath())) {
                "旧版 sing-box CLI 目录不是安全的文件夹"
            }
            val legacyBinary = File(legacySingBoxDir, "sing-box-android-arm64").canonicalPath
            val probePrefix = File(filesDir, "singbox-probe").canonicalPath + File.separator
            val targets = findOrphanProbeProcesses(legacyBinary, probePrefix)
            targets.forEach { (pid, commandLine) ->
                val current = readCommandLine(pid)
                if (current == null || current != commandLine) return@forEach
                val uid = readUid(pid)
                    ?: error("发现旧版 sing-box CLI 残留进程 PID=$pid，但无法核验进程 UID")
                if (uid != AndroidProcess.myUid()) return@forEach
                AndroidProcess.killProcess(pid)
                val deadline = System.nanoTime() + 3_000_000_000L
                while (System.nanoTime() < deadline && isSameProbeProcess(pid, legacyBinary, probePrefix)) {
                    Thread.sleep(50)
                }
                check(!isSameProbeProcess(pid, legacyBinary, probePrefix)) {
                    "无法确认旧版 sing-box CLI 进程已退出（PID=$pid）；旧核心目录未清理"
                }
                terminated++
            }
            check(findOrphanProbeProcesses(legacyBinary, probePrefix).isEmpty()) {
                "仍检测到旧版 sing-box CLI 进程；拒绝删除旧核心目录"
            }
            require(legacySingBoxDir.walkTopDown().none { java.nio.file.Files.isSymbolicLink(it.toPath()) }) {
                "旧版 sing-box CLI 目录包含符号链接，拒绝递归清理"
            }
            legacyCoreEntries = legacyCoreEntries + legacySingBoxDir
        }

        // An explicit environment reset intentionally discards unfinished batch checkpoints,
        // while completed receipts and the candidate snapshot remain untouched.
        var batchFilesDeleted = 0
        var batchBytesDeleted = 0L
        listOf(File(filesDir, "probe-batch-work"), File(filesDir, "probe-batch-checkpoints")).forEach { root ->
            if (!root.exists()) return@forEach
            require(root.isDirectory && !java.nio.file.Files.isSymbolicLink(root.toPath())) {
                "分批测速临时目录不是安全的文件夹：${root.name}"
            }
            val files = root.walkTopDown().filter {
                it.isFile && !java.nio.file.Files.isSymbolicLink(it.toPath())
            }.toList()
            val size = files.sumOf { it.length() }
            check(root.deleteRecursively() && !root.exists()) {
                "无法清理分批测速临时目录：${root.name}"
            }
            batchFilesDeleted += files.size
            batchBytesDeleted += size
        }

        // Preserve every completed receipt and every non-temporary receipt artifact.
        val receiptRoot = File(filesDir, "receipts")
        val receiptTemps = if (!receiptRoot.exists()) {
            emptyList()
        } else {
            require(receiptRoot.isDirectory && !java.nio.file.Files.isSymbolicLink(receiptRoot.toPath())) {
                "本地回执路径不是安全的文件夹"
            }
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

        var deleted = batchFilesDeleted
        var bytes = batchBytesDeleted
        val failures = mutableListOf<String>()
        (probeFiles + legacyCoreEntries + receiptTemps).forEach { file ->
            val containedFiles = if (file.isDirectory) {
                file.walkTopDown().filter { it.isFile }.toList()
            } else {
                listOf(file)
            }
            val fileCount = containedFiles.size
            val size = containedFiles.sumOf { it.length() }
            if (deleteRuntimeEntry(file)) {
                deleted += fileCount
                bytes += size
            } else {
                failures += file.name
            }
        }
        check(failures.isEmpty()) { "无法删除测速临时文件：${failures.joinToString()}" }
        return Result(terminated, deleted, bytes)
    }

    /**
     * File.deleteRecursively() is not reliable for Unix-domain socket entries on every
     * Android filesystem. Files.deleteIfExists delegates to the filesystem provider and
     * also removes Unix-domain socket entries such as command.sock. Symlinks are refused.
     */
    private fun deleteRuntimeEntry(entry: File): Boolean = runCatching {
        val path = entry.absolutePath
        require(!java.nio.file.Files.isSymbolicLink(entry.toPath())) {
            "拒绝删除符号链接：${entry.name}"
        }
        if (entry.isDirectory) {
            val children = entry.listFiles() ?: error("无法读取临时目录：${entry.name}")
            children.forEach { child ->
                check(deleteRuntimeEntry(child)) { "无法删除临时目录内容：${child.name}" }
            }
            java.nio.file.Files.deleteIfExists(entry.toPath())
        } else {
            // deleteIfExists removes filesystem entries for Unix-domain sockets too.
            java.nio.file.Files.deleteIfExists(entry.toPath())
        }
        !entry.exists()
    }.getOrDefault(false)

    private fun findOrphanProbeProcesses(
        binaryPath: String,
        probePrefix: String
    ): List<Pair<Int, String>> {
        val procRoot = File("/proc")
        val entries = procRoot.listFiles()
            ?: error("无法读取 /proc，不能安全检查 sing-box 残留进程")
        return entries.mapNotNull { entry ->
            val pid = entry.name.toIntOrNull() ?: return@mapNotNull null
            val commandLine = readCommandLine(pid) ?: return@mapNotNull null
            val args = commandLine.split('\u0000').filter { it.isNotEmpty() }
            val hasBinary = args.any { it == binaryPath }
            val config = args.firstOrNull {
                it.startsWith(probePrefix) && it.endsWith(File.separator + "config.json")
            }
            if (!hasBinary || config == null || "run" !in args) return@mapNotNull null
            val uid = readUid(pid)
                ?: error("发现 sing-box 测速进程 PID=$pid，但无法读取 UID，停止初始化")
            if (uid == AndroidProcess.myUid()) pid to commandLine else null
        }
    }

    private fun findOrphanLegacyProcesses(
        binaryPath: String,
        probePrefix: String
    ): List<Pair<Int, String>> {
        val entries = File("/proc").listFiles()
            ?: error("无法读取 /proc，不能安全检查旧版 Mihomo 残留进程")
        return entries.mapNotNull { entry ->
            val pid = entry.name.toIntOrNull() ?: return@mapNotNull null
            val commandLine = readCommandLine(pid) ?: return@mapNotNull null
            val args = commandLine.split('\u0000').filter { it.isNotEmpty() }
            val hasBinary = args.any { it == binaryPath }
            val config = args.firstOrNull { it.startsWith(probePrefix) && it.endsWith(".yaml") }
            if (!hasBinary || config == null || "-f" !in args) return@mapNotNull null
            val uid = readUid(pid)
                ?: error("发现旧版 Mihomo 进程 PID=$pid，但无法读取 UID，停止初始化")
            if (uid == AndroidProcess.myUid()) pid to commandLine else null
        }
    }

    private fun isSameLegacyProcess(pid: Int, binaryPath: String, probePrefix: String): Boolean {
        val commandLine = readCommandLine(pid) ?: return false
        val args = commandLine.split('\u0000').filter { it.isNotEmpty() }
        return args.any { it == binaryPath } &&
            args.any { it.startsWith(probePrefix) && it.endsWith(".yaml") } && "-f" in args
    }

    private fun isSameProbeProcess(pid: Int, binaryPath: String, probePrefix: String): Boolean {
        val commandLine = readCommandLine(pid) ?: return false
        val args = commandLine.split('\u0000').filter { it.isNotEmpty() }
        return args.any { it == binaryPath } &&
            args.any { it.startsWith(probePrefix) && it.endsWith(File.separator + "config.json") } && "run" in args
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
