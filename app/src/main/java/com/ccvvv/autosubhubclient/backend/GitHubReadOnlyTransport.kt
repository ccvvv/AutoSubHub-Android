package com.ccvvv.autosubhubclient.backend

import org.json.JSONArray
import com.ccvvv.autosubhubclient.backend.NodeIdentity
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Public-read GitHub transport for the first integration milestone.
 *
 * This class deliberately does not upload receipts or hold credentials. All methods are
 * synchronous and must be called from a background executor, never from the UI thread.
 */
class GitHubReadOnlyTransport(
    private val config: BackendConfig,
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 45_000,
    private val requestOverride: ((String, String) -> ByteArray)? = null
) {
    init {
        config.validate()
        require(connectTimeoutMs in 1..120_000)
        require(readTimeoutMs in 1..180_000)
    }

    data class LatestReceipt(
        val receiptId: String?,
        val candidateCommit: String?,
        val candidateSha256: String?,
        val status: String?,
        val receiptCommit: String?
    )




    /**
     * Downloads the current incremental phone queue and its manifest.
     * Resolve the latest commit that changed candidate/subscription.yaml, then pin
     * both file reads to that SHA so unrelated data-branch commits do not replay tests.
     */
    fun fetchCandidateSubscription(workspace: File): CandidateSubscriptionBundle {
        require(workspace.exists() || workspace.mkdirs()) { "Cannot create candidate workspace" }
        require(workspace.isDirectory) { "Candidate workspace is not a directory" }

        // Read both files from the moving data branch, then validate their relationship.
        // If the branch advances between the two raw reads, retry instead of caching a
        // mixed snapshot. No GitHub REST API commit-history request is needed.
        var lastMismatch: IllegalArgumentException? = null
        var candidateBytes: ByteArray? = null
        var manifestBytes: ByteArray? = null
        var manifest: JSONObject? = null
        var actualHash = ""
        for (attempt in 0 until CANDIDATE_SNAPSHOT_ATTEMPTS) {
            val yaml = request(rawBranchUrl("candidate/subscription.yaml"), GITHUB_RAW)
            val manifestData = request(rawBranchUrl("candidate/manifest.json"), GITHUB_RAW)
            try {
                require(yaml.isNotEmpty()) { "Candidate subscription file is empty" }
                val text = String(manifestData, Charsets.UTF_8)
                val parsed = JSONObject(text)
                val schemaToken = Regex("""\"schema_version\"\s*:\s*(\"[^\"]*\"|[-+]?[0-9]+(?:\.[0-9]+)?)""")
                    .find(text)?.groupValues?.getOrNull(1)
                val schemaVersion = schemaToken?.trim('"')?.toBigDecimalOrNull()
                    ?.let { runCatching { it.intValueExact() }.getOrNull() }
                require(schemaVersion == 1) { "Unsupported candidate manifest schema (token=$schemaToken)" }
                val hashToken = Regex("""\"candidate_sha256\"\s*:\s*\"([a-fA-F0-9]{64})\"""")
                    .find(text)?.groupValues?.getOrNull(1)
                val expectedHash = hashToken?.lowercase().orEmpty()
                val hash = sha256(yaml)
                require(expectedHash.matches(Regex("^[a-f0-9]{64}$")) && expectedHash == hash) {
                    "Candidate subscription and manifest changed during download or SHA256 does not match"
                }
                NodeIdentity.validateManifest(parsed)
                candidateBytes = yaml
                manifestBytes = manifestData
                manifest = parsed
                actualHash = hash
                lastMismatch = null
                break
            } catch (error: IllegalArgumentException) {
                lastMismatch = error
            }
        }
        if (candidateBytes == null || manifestBytes == null || manifest == null) {
            throw lastMismatch ?: IllegalStateException("Unable to obtain a consistent candidate snapshot")
        }

        val yamlBytes = candidateBytes!!
        val manifestData = manifestBytes!!
        val parsedManifest = manifest!!
        val nodeArray = parsedManifest.optJSONArray("nodes")
            ?: throw IllegalArgumentException("Candidate manifest is missing nodes")
        val candidateCount = nodeArray.length()
        if (candidateCount == 0) throw IllegalStateException("当前没有新增待测速节点")

        // Preserve the existing 40-hex candidate_commit contract. This is now a
        // deterministic content batch ID (SHA-1 of the exact YAML bytes), not a Git commit.
        // Keep exactly one authoritative local snapshot. Stage the complete files first,
        // then swap directories so a failed refresh never destroys the previous good snapshot.
        val candidateCommit = sha1(yamlBytes)
        val target = File(workspace, "current")
        val staging = File(workspace, ".current.tmp")
        val backup = File(workspace, ".current.bak")
        if (!target.exists() && backup.exists()) {
            try {
                java.nio.file.Files.move(backup.toPath(), target.toPath())
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                java.nio.file.Files.move(backup.toPath(), target.toPath())
            }
        }
        if (staging.exists()) require(staging.deleteRecursively()) {
            "Cannot remove interrupted candidate staging directory"
        }
        require(staging.mkdirs()) { "Cannot create candidate staging directory" }
        try {
            atomicWrite(File(staging, "subscription.yaml"), yamlBytes)
            atomicWrite(File(staging, "manifest.json"), manifestData)
            atomicWrite(File(staging, "candidate-commit.txt"), candidateCommit.toByteArray(Charsets.UTF_8))
            if (backup.exists()) require(backup.deleteRecursively()) {
                "Cannot remove previous candidate backup"
            }
            var previousMoved = false
            try {
                if (target.exists()) {
                    try {
                        java.nio.file.Files.move(target.toPath(), backup.toPath(),
                            java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                    } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                        java.nio.file.Files.move(target.toPath(), backup.toPath())
                    }
                    previousMoved = true
                }
                try {
                    java.nio.file.Files.move(staging.toPath(), target.toPath(),
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                    java.nio.file.Files.move(staging.toPath(), target.toPath())
                }
            } catch (error: Exception) {
                if (previousMoved && !target.exists() && backup.exists()) {
                    try {
                        java.nio.file.Files.move(backup.toPath(), target.toPath())
                    } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                        java.nio.file.Files.move(backup.toPath(), target.toPath())
                    }
                }
                throw error
            }
            if (backup.exists()) require(backup.deleteRecursively()) {
                "Cannot remove previous candidate backup"
            }
            // Remove legacy hash-named snapshots after the new current snapshot is safely installed.
            workspace.listFiles().orEmpty()
                .filter { it.isDirectory && it.name.matches(Regex("^candidate-[a-f0-9]{64}$")) }
                .forEach { oldSnapshot ->
                    require(oldSnapshot.deleteRecursively()) { "Cannot remove legacy candidate snapshot" }
                }
        } finally {
            if (staging.exists()) staging.deleteRecursively()
        }
        val candidateFile = File(target, "subscription.yaml")
        val manifestFile = File(target, "manifest.json")
        val commitFile = File(target, "candidate-commit.txt")
        return CandidateSubscriptionBundle(
            candidateCommit, candidateFile, manifestFile, actualHash,
            yamlBytes.size, candidateCount
        )
    }

    /**
     * Reconcile a saved local receipt against GitHub's authoritative pending file or
     * immutable processed/<sha>.json record. Local flags are never treated as proof.
     */
    /** Loads the single complete, hash-verified local candidate snapshot without network access. */
    fun loadLatestLocalCandidateSnapshot(workspace: File): CandidateSubscriptionBundle {
        val directory = File(workspace, "current")
        require(directory.isDirectory) { "未找到本地快照，请先下载待测池快照" }
        val yamlFile = File(directory, "subscription.yaml")
        val manifestFile = File(directory, "manifest.json")
        val commitFile = File(directory, "candidate-commit.txt")
        require(yamlFile.isFile && manifestFile.isFile && commitFile.isFile) {
            "本地快照不完整，请重新下载待测池快照"
        }
        val yaml = yamlFile.readBytes()
        require(yaml.isNotEmpty()) { "本地快照内容为空，请重新下载" }
        val manifestBytes = manifestFile.readBytes()
        val hash = sha256(yaml)
        val text = String(manifestBytes, Charsets.UTF_8)
        val parsed = runCatching { JSONObject(text) }.getOrElse {
            throw IllegalStateException("本地快照 manifest 无效，请重新下载", it)
        }
        val schemaToken = Regex("""\"schema_version\"\s*:\s*(\"[^\"]*\"|[-+]?[0-9]+(?:\.[0-9]+)?)""")
            .find(text)?.groupValues?.getOrNull(1)
        val schemaVersion = schemaToken?.trim('"')?.toBigDecimalOrNull()
            ?.let { runCatching { it.intValueExact() }.getOrNull() }
        require(schemaVersion == 1) { "本地快照 schema 不受支持，请重新下载" }
        val expectedHash = Regex("""\"candidate_sha256\"\s*:\s*\"([a-fA-F0-9]{64})\"""")
            .find(text)?.groupValues?.getOrNull(1)?.lowercase()
        require(expectedHash == hash) { "本地快照校验失败，请重新下载" }
        NodeIdentity.validateManifest(parsed)
        val count = parsed.optJSONArray("nodes")?.length() ?: 0
        require(count > 0) { "本地快照没有待测速节点，请重新下载" }
        val candidateCommit = sha1(yaml)
        require(commitFile.readText(Charsets.UTF_8).trim() == candidateCommit) {
            "本地快照批次标识不匹配，请重新下载"
        }
        return CandidateSubscriptionBundle(candidateCommit, yamlFile, manifestFile, hash, yaml.size, count)
    }

    /**
     * Checks only the immutable processed ledger using a streaming file digest.
     * This avoids loading a potentially large receipt.json into a ByteArray just to
     * determine whether the exact raw file has already been processed.
     */
    fun inspectProcessedReceipt(receiptFile: File): RemoteReceiptStatus {
        require(receiptFile.isFile) { "本地回执文件不存在" }
        require(receiptFile.length() > 0L) { "本地回执为空" }
        val digest = sha256FileStreaming(receiptFile)
        val (owner, repository) = config.ownerAndRepository
        val url = "https://raw.githubusercontent.com/$owner/$repository/${config.dataBranch}/receipts/processed/$digest.json"
        val processed = requestOptional(url, GITHUB_RAW)
        if (processed == null) {
            return RemoteReceiptStatus(
                "unverified", false, digest, null,
                "No immutable processed record exists for this exact receipt SHA-256"
            )
        }
        val record = JSONObject(String(processed, Charsets.UTF_8))
        val verified = record.optInt("schema_version") == 1 &&
            record.optString("status") == "processed" &&
            record.optString("receipt_sha256").equals(digest, true)
        return RemoteReceiptStatus(
            if (verified) "processed" else "unverified",
            verified,
            digest,
            record.optString("candidate_commit").takeIf { it.isNotBlank() },
            if (verified) "GitHub durable processed record matches exact local receipt SHA"
            else "Processed record does not match exact local receipt SHA"
        )
    }

    private fun sha256FileStreaming(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        java.io.BufferedInputStream(java.io.FileInputStream(file), 64 * 1024).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun inspectLocalReceipt(receiptFile: File): RemoteReceiptStatus {
        require(receiptFile.isFile) { "本地回执文件不存在" }
        val localBytes = receiptFile.readBytes()
        require(localBytes.isNotEmpty()) { "本地回执为空" }
        val local = JSONObject(String(localBytes, Charsets.UTF_8))
        val digest = sha256(localBytes)
        val (owner, repository) = config.ownerAndRepository
        val root = "https://raw.githubusercontent.com/$owner/$repository/${config.dataBranch}/receipts"
        val processed = requestOptional("$root/processed/$digest.json", GITHUB_RAW)
        val pending = requestOptional("https://raw.githubusercontent.com/$owner/$repository/$RECEIPT_BRANCH/receipts/latest.json", GITHUB_RAW)
        val current = ReceiptStatusVerifier.verify(localBytes, pending, processed)
        if (current.verified) return current

        // Do not fall back to the GitHub REST commits API: raw-file verification is
        // authoritative for current receipts. Legacy history without an immutable
        // processed/<sha>.json proof remains unverified and is safely retained locally.
        return current
    }

    private fun requestOptional(url: String, accept: String): ByteArray? = try {
        request(url, accept)
    } catch (error: IllegalStateException) {
        if (error.message?.startsWith("GitHub read failed (HTTP 404)") == true) null else throw error
    }

    /** Reads the current receipt via the Contents API, so slash-containing branch names remain safe. */
    fun readLatestReceipt(): LatestReceipt = try {
        readLatestReceiptRequired()
    } catch (error: IllegalStateException) {
        if (error.message?.startsWith("GitHub read failed (HTTP 404)") == true) {
            LatestReceipt(null, null, null, null, null)
        } else throw error
    }

    private fun readLatestReceiptRequired(): LatestReceipt {
        // Read the public data-branch file directly. This avoids branch, Contents and
        // commit-history REST calls, which are subject to the unauthenticated API quota.
        val (owner, repository) = config.ownerAndRepository
        val url = "https://raw.githubusercontent.com/$owner/$repository/${encodePathSegment(config.dataBranch)}/receipts/latest.json"
        val bytes = requestOptional(url, GITHUB_RAW)
            ?: return LatestReceipt(null, null, null, null, null)
        require(bytes.isNotEmpty()) { "GitHub returned an empty latest receipt file" }
        val receipt = JSONObject(String(bytes, Charsets.UTF_8))
        return LatestReceipt(
            receiptId = sha256(bytes),
            candidateCommit = receipt.optString("candidate_commit").takeIf { it.isNotBlank() },
            candidateSha256 = receipt.optString("candidate_sha256").takeIf { it.isNotBlank() },
            status = receipt.optString("status").takeIf { it.isNotBlank() },
            receiptCommit = null
        )
    }

    private fun encodePathSegment(value: String): String =
        java.net.URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")

    private fun rawBranchUrl(path: String): String {
        val (owner, repository) = config.ownerAndRepository
        val encodedBranch = java.net.URLEncoder.encode(config.dataBranch, Charsets.UTF_8.name())
            .replace("+", "%20")
        val encodedPath = path.split('/').joinToString("/") {
            java.net.URLEncoder.encode(it, Charsets.UTF_8.name()).replace("+", "%20")
        }
        return "https://raw.githubusercontent.com/$owner/$repository/$encodedBranch/$encodedPath"
    }

    private fun rawSnapshotUrl(path: String, commit: String): String {
        val (owner, repository) = config.ownerAndRepository
        val encodedPath = path.split('/').joinToString("/") {
            java.net.URLEncoder.encode(it, Charsets.UTF_8.name()).replace("+", "%20")
        }
        return "https://raw.githubusercontent.com/$owner/$repository/$commit/$encodedPath"
    }

    private fun request(url: String, accept: String): ByteArray {
        requestOverride?.let {
            val bytes = it(url, accept)
            require(bytes.size <= MAX_RESPONSE_BYTES) {
                "GitHub response exceeds the ${MAX_RESPONSE_BYTES}-byte safety limit"
            }
            return bytes
        }
        var lastError: IOException? = null
        for (attempt in 0 until REQUEST_ATTEMPTS) {
            val connection = URL(url).openConnection() as HttpURLConnection
            try {
                connection.requestMethod = "GET"
                connection.connectTimeout = connectTimeoutMs
                connection.readTimeout = readTimeoutMs
                connection.instanceFollowRedirects = true
                connection.setRequestProperty("Accept", accept)
                connection.setRequestProperty("User-Agent", "AutoSubHub-Android/0.1")
                connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                val status = connection.responseCode
                val contentLength = connection.contentLengthLong
                val contentEncoding = connection.contentEncoding.orEmpty()
                // Content-Length can describe the compressed body. Use it for an early
                // rejection only when the response is not gzip encoded; readBounded()
                // remains the authoritative post-decompression limit.
                if (contentLength > MAX_RESPONSE_BYTES &&
                    !contentEncoding.equals("gzip", ignoreCase = true)
                ) {
                    throw IllegalArgumentException(
                        "GitHub response Content-Length $contentLength exceeds the ${MAX_RESPONSE_BYTES}-byte safety limit"
                    )
                }
                val stream = if (status in 200..299) connection.inputStream else connection.errorStream
                val body = stream?.use { readBounded(it, MAX_RESPONSE_BYTES) } ?: ByteArray(0)
                if (status !in 200..299) {
                    val detail = String(body, Charsets.UTF_8).take(500)
                    val error = IllegalStateException("GitHub read failed (HTTP $status): $detail")
                    if ((status == 429 || status in 500..599) && attempt + 1 < REQUEST_ATTEMPTS) {
                        Thread.sleep(RETRY_DELAY_MS * (attempt + 1))
                        continue
                    }
                    throw error
                }
                return body
            } catch (error: IOException) {
                lastError = error
                if (attempt + 1 >= REQUEST_ATTEMPTS) throw error
                Thread.sleep(RETRY_DELAY_MS * (attempt + 1))
            } finally {
                connection.disconnect()
            }
        }
        throw lastError ?: IOException("GitHub request failed")
    }

    private fun readBounded(input: java.io.InputStream, maxBytes: Int): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            require(total <= maxBytes) { "GitHub response exceeds the $maxBytes-byte safety limit" }
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private fun atomicWrite(destination: File, bytes: ByteArray) {
        val temporary = File(destination.parentFile, destination.name + ".tmp")
        try {
            temporary.outputStream().use { stream ->
                stream.write(bytes)
                stream.flush()
            }
            java.nio.file.Files.move(
                temporary.toPath(),
                destination.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING
            )
        } finally {
            if (temporary.exists()) temporary.delete()
        }
    }

    private fun sha1(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-1").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun encodeQuery(value: String): String =
        java.net.URLEncoder.encode(value, Charsets.UTF_8.name())


    companion object {
        // Current published snapshot: ~4.8 MiB YAML + ~16.2 MiB manifest.
        // 64 MiB leaves substantial growth headroom while keeping every response bounded.
        private const val MAX_RESPONSE_BYTES = 64 * 1024 * 1024
        private const val REQUEST_ATTEMPTS = 3
        private const val CANDIDATE_SNAPSHOT_ATTEMPTS = 3
        private const val RETRY_DELAY_MS = 500L
        private const val GITHUB_JSON = "application/vnd.github+json"
        private const val GITHUB_RAW = "application/vnd.github.raw+json"
    }
}
