package com.ccvvv.autosubhubclient.backend

import android.os.Debug
import android.util.JsonReader
import android.util.JsonToken
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.transport.SshTransport
import org.eclipse.jgit.transport.sshd.SshdSessionFactory
import org.eclipse.jgit.transport.sshd.SshdSessionFactoryBuilder
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Uploads the three local receipt files to the authoritative data branch over SSH.
 * Phone-side business validation is intentionally delegated to the cloud workflow.
 * This class never starts or repeats a probe and never deletes local receipt files.
 */
class SshReceiptUploader(
    private val config: BackendConfig,
    private val filesDir: File,
    private val onProgress: (String) -> Unit = {}
) {
    private fun reportProgress(message: String) {
        val runtime = Runtime.getRuntime()
        val usedHeap = runtime.totalMemory() - runtime.freeMemory()
        val mb = 1024L * 1024L
        val snapshot = "$message | heap=${usedHeap / mb}MB/${runtime.maxMemory() / mb}MB" +
            " native=${Debug.getNativeHeapAllocatedSize() / mb}MB pss=${Debug.getPss() / 1024}MB"
        runCatching { onProgress(snapshot) }
    }
    enum class UploadDisposition { UPLOADED, ALREADY_EXISTS }

    data class UploadResult(
        val commit: String,
        val receiptId: String,
        val deletedLocalFiles: Int,
        val stageTimingsMs: Map<String, Long>,
        val totalMs: Long,
        val disposition: UploadDisposition
    )

    fun upload(receiptFile: File): UploadResult {
        val totalStartedAt = System.nanoTime()
        val stageTimings = linkedMapOf<String, Long>()
        var stageStartedAt = System.nanoTime()
        fun recordStage(name: String) {
            val now = System.nanoTime()
            stageTimings[name] = (now - stageStartedAt) / 1_000_000L
            stageStartedAt = now
        }
        reportProgress("UPLOAD_START receipt=${receiptFile.name} size=${receiptFile.length()}B")
        config.validate()
        require(receiptFile.isFile) { "本地回执文件不存在" }
        val taskDir = receiptFile.parentFile ?: error("回执目录无效")
        val candidateFile = File(taskDir, "receipt.candidate.yaml")
        val manifestFile = File(taskDir, "receipt.manifest.json")
        require(candidateFile.isFile && manifestFile.isFile) { "回执缺少候选订阅或 manifest 快照" }

        // Keep payloads on disk: never materialize the receipt snapshots as ByteArrays.
        // Full schema/hash/node validation remains in finalize_phone_receipt.py.
        val receiptId = readReceiptTaskId(receiptFile)
            ?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()

        val (owner, repoName) = config.ownerAndRepository
        val sshDir = File(filesDir, "ssh").apply { check(isDirectory || mkdirs()) }
        val keyInfo = SshDeployKeyManager(filesDir).getOrCreate()
        val identity = File(sshDir, "id_rsa")
        if (!identity.isFile || !filesHaveSameContent(identity, keyInfo.privateKeyFile)) {
            copyFileStreaming(keyInfo.privateKeyFile, identity)
            identity.setReadable(false, false)
            identity.setWritable(false, false)
            check(identity.setReadable(true, true) && identity.setWritable(true, true)) {
                "无法设置 SSH 私钥权限"
            }
        }
        val knownHosts = File(sshDir, "known_hosts")
        // These are GitHub's published host public keys (ED25519, ECDSA, RSA).
        // The non-default port must be represented as [host]:port in known_hosts.
        val pins = listOf(
            "[ssh.github.com]:443 ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dh2l9GKJl",
            "[ssh.github.com]:443 ecdsa-sha2-nistp256 AAAAE2VjZHNhLXNoYTItMjU2AAAAIbmlzdHAyNTYAAABBBEmKSENjQEezOmxkZMy7opKgwFB9nkt5YRrYMjNuG5N87uRgg6CLrbo5wAdT/y6v0mKV0U2w0WZ2YB/++Tpockg=",
            "[ssh.github.com]:443 ssh-rsa AAAAB3NzaC1yc2EAAAADAQABAAABgQCj7ndNxQowgcQnjshcLrqPEiiphnt+VTTvDP6mHBL9j1aNUkY4Ue1gvwnGLVlOhGeYrnZaMgRK6+PKCUXaDbC7qtbW8gIkhL7aGCsOr/C56SJMy/BCZfxd1nWzAOxSDPgVsmerOBYfNqltV9/hWCqBywINIR+5dIg6JTJ72pcEpEjcYgXkE2YEFXV1JHnsKgbLWNlhScqb2UmyRkQyytRLtL+38TGxkxCflmO+5Z8CSSNY7GidjMIZ7Q4zMjA2n1nGrlTDkzwDCsw+wqFPGQA179cnfGWOWRVruj16z6XyvxvjJwbz0wQZ75XK5tKSb7FNyeIEs4TT4jk+S4dhPeAUC5y+bDYirYgM4GC7uEnztnZyaVWQ7B381AK4Qdrwt51ZqExKbQpTUNn+EjqoTwvqNj4kqx5QUCI0ThS/YkOxJCXmPUWZbhjpCg56i+2aB6CmK2JGhn57K5mj0MNdBXA4/WnwH6XoPWJzK5Nyu2zB3nAZp+S5hpQs+p1vN1/wsjk="
        )
        knownHosts.writeText(pins.joinToString("\n", postfix = "\n"), Charsets.US_ASCII)
        recordStage("SSH 密钥与主机校验准备")

        // Android has no conventional JVM user.home; configure MINA before initialization.
        val sshHome = filesDir.toPath()
        System.setProperty("user.home", filesDir.absolutePath)
        System.setProperty("user.dir", filesDir.absolutePath)
        org.apache.sshd.common.util.io.PathUtils.setUserHomeFolderResolver { sshHome }

        val factory = SshdSessionFactoryBuilder()
            .setHomeDirectory(filesDir)
            .setSshDirectory(sshDir)
            // Explicitly bind JGit to the exact app-private known_hosts file written above.
            .setDefaultKnownHostsFiles { listOf(knownHosts.toPath()) }
            .setPreferredAuthentications("publickey")
            .build(null)
        val remote = "ssh://git@ssh.github.com:443/$owner/$repoName.git"
        // A single app-private working copy survives uploads and app restarts.
        val work = File(filesDir, "probe-receipts-work")
        var git: Git? = null
        var bundleFile: File? = null
        var stage = "准备 Git 工作目录"
        try {
            reportProgress("阶段开始：创建磁盘流式 ZIP")
            bundleFile = File.createTempFile("receipt-bundle-", ".zip", taskDir)
            createReceiptBundle(bundleFile!!, receiptFile, candidateFile, manifestFile)
            require(bundleFile!!.length() in 1..MAX_BUNDLE_BYTES) { "ZIP 回执包超过云端 50 MB 接收限制" }
            recordStage("流式压缩三份回执文件")
            reportProgress("阶段完成：ZIP 已创建 size=${bundleFile!!.length()}B")
            val callback = org.eclipse.jgit.api.TransportConfigCallback { transport ->
                if (transport is SshTransport) transport.sshSessionFactory = factory
            }
            if (!work.exists()) {
                stage = "首次 SSH 克隆 probe-receipts 分支"
                git = Git.cloneRepository().setURI(remote).setDirectory(work)
                    .setBranch("refs/heads/$RECEIPT_BRANCH").setDepth(1)
                    .setTransportConfigCallback(callback).call()
                recordStage("首次 SSH 浅克隆")
            } else {
                stage = "检查本地回执工作目录"
                git = Git.open(work)
                require(git.repository.branch == RECEIPT_BRANCH) { "本地回执分支异常，已停止上传" }
                require(git.status().call().isClean) { "本地回执工作目录有未提交修改，已停止上传" }
                stage = "同步远端回执分支"
                reportProgress("阶段开始：SSH fetch/unshallow")
                // Do not rely on a possibly missing or stale remote.fetch configuration.
                // Explicitly update only the authoritative receipt branch tracking ref.
                git.fetch()
                    .setRemote("origin")
                    .setRefSpecs(
                        org.eclipse.jgit.transport.RefSpec(
                            "+refs/heads/$RECEIPT_BRANCH:refs/remotes/origin/$RECEIPT_BRANCH"
                        )
                    )
                    // The working copy was originally cloned with depth=1. Fetch the
                    // complete reachable history before ancestry checks; otherwise a
                    // normal remote advance can look like unrelated history.
                    .setUnshallow(true)
                    .setTransportConfigCallback(callback)
                    .call()
                val remoteHead = git.repository.resolve("refs/remotes/origin/$RECEIPT_BRANCH")
                    ?: error("远端回执分支不存在")
                val localHead = git.repository.resolve(Constants.HEAD)
                    ?: error("本地回执分支没有提交")
                val (remoteIsAncestor, localIsAncestor) =
                    org.eclipse.jgit.revwalk.RevWalk(git.repository).use { walk ->
                        val remoteCommit = walk.parseCommit(remoteHead)
                        val localCommit = walk.parseCommit(localHead)
                        walk.isMergedInto(remoteCommit, localCommit) to
                            walk.isMergedInto(localCommit, remoteCommit)
                    }
                when {
                    remoteIsAncestor -> {
                        // Local HEAD is equal to or ahead of the remote. Keep the
                        // phone-side commit intact; it may still be waiting to push.
                    }
                    localIsAncestor -> {
                        // Remote is a genuine descendant (for example, cloud cleanup
                        // after processing). Fast-forward only; never rewrite remote.
                        git.reset().setMode(org.eclipse.jgit.api.ResetCommand.ResetType.HARD)
                            .setRef(remoteHead.name).call()
                    }
                    else -> error("手机与云端回执分支存在真实分歧，已保留手机本地提交并停止上传")
                }
                recordStage("解除浅克隆并安全同步回执分支")
                reportProgress("阶段完成：远端分支同步")
            }
            val repository = git.repository
            val receiptPath = File(work, "receipts/latest.json")
            val candidatePath = File(work, "receipts/candidate.yaml")
            val manifestPath = File(work, "receipts/manifest.json")
            val bundlePath = File(work, "receipts/bundle.zip")
            val remoteExisting = bundlePath.exists() || listOf(receiptPath, candidatePath, manifestPath).any { it.exists() }
            // ZIP entry timestamps can differ between retries even when all receipt bytes are identical.
            // Compare the three payload entries, not the ZIP container bytes.
            val sameBundle = bundlePath.isFile && zipBundleHasSameContent(
                bundlePath, receiptFile, candidateFile, manifestFile
            )
            val sameLegacy = receiptPath.isFile && candidatePath.isFile && manifestPath.isFile &&
                filesHaveSameContent(receiptPath, receiptFile) &&
                filesHaveSameContent(candidatePath, candidateFile) &&
                filesHaveSameContent(manifestPath, manifestFile)
            val same = sameBundle || sameLegacy
            val remoteHead = repository.resolve("refs/remotes/origin/$RECEIPT_BRANCH")
            val localHead = repository.resolve(Constants.HEAD)
            require(localHead == remoteHead || same) {
                "本地存在尚未推送的回执，请先重试该回执"
            }
            if (same && localHead == remoteHead) {
                val existingCommit = remoteHead?.name ?: error("无法读取远端回执提交")
                val totalMs = (System.nanoTime() - totalStartedAt) / 1_000_000L
                return UploadResult(
                    existingCommit, receiptId, 0, stageTimings.toMap(), totalMs,
                    UploadDisposition.ALREADY_EXISTS
                )
            }
            if (remoteExisting && !same) {
                require(bundlePath.isFile || (receiptPath.isFile && candidatePath.isFile && manifestPath.isFile)) {
                    "回执分支存在不完整文件，请先检查"
                }
                val statusReceipt = if (bundlePath.isFile) extractBundleReceiptForStatus(bundlePath, taskDir) else null
                try {
                    val previousReceipt = statusReceipt ?: receiptPath
                    val status = GitHubReadOnlyTransport(config).inspectLocalReceipt(previousReceipt)
                    require(status.status == "processed" && status.verified) {
                        "上一份回执尚未确认云端处理，暂不覆盖"
                    }
                } finally {
                    statusReceipt?.delete()
                }
            }
            if (!same) {
                reportProgress("阶段开始：复制 ZIP 到 Git 工作目录")
                copyFileStreaming(bundleFile!!, bundlePath)
                stage = "写入并暂存 ZIP 回执包"
                git.add().addFilepattern("receipts/bundle.zip").call()
                stage = "创建本地回执提交"
                git.commit().setMessage("Upload Android phone probe receipt $receiptId")
                    .setAuthor("AutoSubHub Android", "ccvvv@users.noreply.github.com")
                    .setCommitter("AutoSubHub Android", "ccvvv@users.noreply.github.com").call()
                recordStage("本地写入与提交")
                reportProgress("阶段完成：本地 Git commit=${git.repository.resolve(Constants.HEAD)?.name}")
            }
            var acceptedCommitSha: String? = null
                stage = "SSH 推送 probe-receipts 分支"
                reportProgress("阶段开始：JGit SSH push；开始生成并发送 Git Pack")
                var lastProgressAt = System.nanoTime()
                val pushMonitor = object : org.eclipse.jgit.lib.ProgressMonitor {
                    private var taskTitle = "Git push"
                    private var completed = 0
                    override fun start(totalTasks: Int) {
                        reportProgress("Git push monitor start tasks=$totalTasks")
                    }
                    override fun beginTask(title: String, totalWork: Int) {
                        taskTitle = title
                        completed = 0
                        reportProgress("Git push task begin: $title total=$totalWork")
                    }
                    override fun update(completedWork: Int) {
                        completed += completedWork
                        val now = System.nanoTime()
                        if (now - lastProgressAt >= 5_000_000_000L) {
                            reportProgress("Git push task progress: $taskTitle $completed")
                            lastProgressAt = now
                        }
                    }
                    override fun endTask() {
                        reportProgress("Git push task end: $taskTitle completed=$completed")
                    }
                    override fun isCancelled(): Boolean = false
                    override fun showDuration(enabled: Boolean) {
                        reportProgress("Git push duration reporting enabled=$enabled")
                    }
                }
                val pushResults = git.push().setRemote("origin")
                    .setRefSpecs(org.eclipse.jgit.transport.RefSpec("refs/heads/$RECEIPT_BRANCH:refs/heads/$RECEIPT_BRANCH"))
                    .setProgressMonitor(pushMonitor)
                    .setTransportConfigCallback { transport ->
                        if (transport is SshTransport) transport.sshSessionFactory = factory
                    }.call()
                reportProgress("阶段完成：JGit push 已返回，正在核验 GitHub ref 更新")
                stage = "解析 GitHub 推送确认结果"
                val updates = pushResults.flatMap { it.remoteUpdates }
                val expectedCommit = git.repository.resolve(Constants.HEAD)?.name
                    ?: error("无法读取待推送提交")
                require(updates.isNotEmpty() && updates.all {
                    (it.status == org.eclipse.jgit.transport.RemoteRefUpdate.Status.OK ||
                        it.status == org.eclipse.jgit.transport.RemoteRefUpdate.Status.UP_TO_DATE) &&
                        it.newObjectId?.name == expectedCommit
                }) { "GitHub 未确认远端分支已接受本次回执提交" }
                acceptedCommitSha = expectedCommit
                recordStage("SSH 推送")
                reportProgress("阶段完成：GitHub 接受提交 $expectedCommit")
            // Push acceptance is the upload confirmation. Cloud validation and
            // processing are tracked separately by the existing processed ledger.
            val commitSha = acceptedCommitSha ?: error("无法确认上传提交")
            // Upload confirmation is not cloud processing confirmation. Keep all local
            // receipt bytes until a later refresh verifies the immutable processed record.
            val totalMs = (System.nanoTime() - totalStartedAt) / 1_000_000L
            return UploadResult(
                commitSha, receiptId, 0, stageTimings.toMap(), totalMs,
                UploadDisposition.UPLOADED
            )
        } catch (error: Exception) {
            reportProgress("上传异常：阶段=$stage 类型=${error.javaClass.simpleName} 信息=${error.message.orEmpty()}")
            // Preserve the full causal chain in the user-visible log. JGit often wraps
            // the actionable SSH/refspec error in TransportException.
            val causeDetails = generateSequence(error as Throwable?) { it.cause }
                .take(6)
                .joinToString(" <- ") {
                    "${it.javaClass.simpleName}: ${it.message.orEmpty()}"
                }
            throw IllegalStateException(
                "SSH 上传失败阶段：$stage；异常链：$causeDetails",
                error
            )
        } finally {
            git?.close()
            factory.close()
            bundleFile?.delete()
            // Keep the working copy and any unpushed commit for retry.
        }
    }

}


/**
 * Read only the task_id field without loading the complete JSON receipt into memory.
 * Unknown fields are skipped by the streaming parser.
 */
private fun readReceiptTaskId(file: File): String? {
    FileInputStream(file).use { input ->
        InputStreamReader(input, Charsets.UTF_8).use { reader ->
            JsonReader(reader).use { json ->
                if (json.peek() != JsonToken.BEGIN_OBJECT) return null
                json.beginObject()
                while (json.hasNext()) {
                    when (json.nextName()) {
                        "task_id" -> {
                            return when (json.peek()) {
                                JsonToken.STRING, JsonToken.NUMBER -> json.nextString()
                                JsonToken.NULL -> { json.nextNull(); null }
                                else -> { json.skipValue(); null }
                            }
                        }
                        else -> json.skipValue()
                    }
                }
                json.endObject()
            }
        }
    }
    return null
}

/** Stream-copy using a 64 KiB buffer and replace the destination only after a complete copy. */
private fun copyFileStreaming(source: File, destination: File) {
    require(source.isFile) { "源文件不存在：${source.name}" }
    val parent = destination.parentFile ?: error("目标目录无效")
    check(parent.isDirectory || parent.mkdirs()) { "无法创建目标目录" }
    val temporary = File(parent, "${destination.name}.uploading-${UUID.randomUUID()}")
    try {
        BufferedInputStream(FileInputStream(source), STREAM_BUFFER_SIZE).use { input ->
            FileOutputStream(temporary).use { rawOutput ->
                BufferedOutputStream(rawOutput, STREAM_BUFFER_SIZE).use { output ->
                    val buffer = ByteArray(STREAM_BUFFER_SIZE)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                    output.flush()
                    rawOutput.fd.sync()
                }
            }
        }
        try {
            Files.move(
                temporary.toPath(), destination.toPath(),
                StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temporary.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        check(destination.length() == source.length()) { "回执文件复制长度校验失败：${source.name}" }
        check(filesHaveSameContent(destination, source)) { "回执文件复制校验失败：${source.name}" }
    } finally {
        if (temporary.exists()) temporary.delete()
    }
}

/** Compare file length and streaming SHA-256; memory use is bounded by the fixed buffer. */
private fun filesHaveSameContent(first: File, second: File): Boolean {
    if (!first.isFile || !second.isFile || first.length() != second.length()) return false
    return sha256File(first).contentEquals(sha256File(second))
}

/** Compare the logical receipt payload in a ZIP without extracting it or buffering it in memory. */
private fun zipBundleHasSameContent(
    bundle: File,
    receipt: File,
    candidate: File,
    manifest: File
): Boolean {
    if (!bundle.isFile) return false
    val expected = linkedMapOf(
        "receipt.json" to receipt,
        "candidate.yaml" to candidate,
        "manifest.json" to manifest
    )
    return try {
        ZipFile(bundle).use { zip ->
            val entries = zip.entries().asSequence().toList()
            if (entries.size != expected.size || entries.any { it.isDirectory || it.name !in expected }) {
                return@use false
            }
            expected.all { (name, source) ->
                val entry = zip.getEntry(name) ?: return@all false
                if (!source.isFile || entry.size != source.length()) return@all false
                val digest = MessageDigest.getInstance("SHA-256")
                zip.getInputStream(entry).use { input ->
                    BufferedInputStream(input, STREAM_BUFFER_SIZE).use { buffered ->
                        val buffer = ByteArray(STREAM_BUFFER_SIZE)
                        while (true) {
                            val count = buffered.read(buffer)
                            if (count < 0) break
                            digest.update(buffer, 0, count)
                        }
                    }
                }
                digest.digest().contentEquals(sha256File(source))
            }
        }
    } catch (_: Exception) {
        false
    }
}

private fun sha256File(file: File): ByteArray {
    val digest = MessageDigest.getInstance("SHA-256")
    BufferedInputStream(FileInputStream(file), STREAM_BUFFER_SIZE).use { input ->
        val buffer = ByteArray(STREAM_BUFFER_SIZE)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest()
}

/** Build a ZIP on disk using bounded streaming; no receipt file is loaded into memory. */
private fun createReceiptBundle(destination: File, receipt: File, candidate: File, manifest: File) {
    ZipOutputStream(BufferedOutputStream(FileOutputStream(destination), STREAM_BUFFER_SIZE)).use { zip ->
        zip.setLevel(Deflater.BEST_SPEED)
        listOf("receipt.json" to receipt, "candidate.yaml" to candidate, "manifest.json" to manifest).forEach { (entryName, source) ->
            require(source.isFile) { "回执文件不存在：${source.name}" }
            zip.putNextEntry(ZipEntry(entryName))
            BufferedInputStream(FileInputStream(source), STREAM_BUFFER_SIZE).use { input ->
                val buffer = ByteArray(STREAM_BUFFER_SIZE)
                while (true) { val count = input.read(buffer); if (count < 0) break; zip.write(buffer, 0, count) }
            }
            zip.closeEntry()
        }
        zip.finish()
    }
}

/** Extract only the prior receipt JSON to verify cloud processing before replacing a pending bundle. */
private fun extractBundleReceiptForStatus(bundle: File, directory: File): File {
    val temporary = File.createTempFile("previous-receipt-", ".json", directory)
    try {
        ZipFile(bundle).use { zip ->
            val entries = zip.entries().asSequence().toList()
            val expected = setOf("receipt.json", "candidate.yaml", "manifest.json")
            require(entries.size == 3 && entries.map { it.name }.toSet() == expected) { "远端 ZIP 回执包结构异常" }
            val entry = zip.getEntry("receipt.json") ?: error("ZIP 回执缺少 receipt.json")
            require(!entry.isDirectory && entry.size in 1..MAX_RECEIPT_ENTRY_BYTES) { "ZIP 回执文件大小异常" }
            zip.getInputStream(entry).use { input ->
                FileOutputStream(temporary).use { output ->
                    val buffer = ByteArray(STREAM_BUFFER_SIZE)
                    var total = 0L
                    while (true) {
                        val count = input.read(buffer); if (count < 0) break
                        total += count
                        require(total <= MAX_RECEIPT_ENTRY_BYTES) { "ZIP 回执文件超过安全大小限制" }
                        output.write(buffer, 0, count)
                    }
                }
            }
        }
        return temporary
    } catch (error: Exception) { temporary.delete(); throw error }
}

private const val MAX_RECEIPT_ENTRY_BYTES = 100L * 1024L * 1024L
private const val MAX_BUNDLE_BYTES = 50L * 1024L * 1024L
private const val STREAM_BUFFER_SIZE = 64 * 1024
