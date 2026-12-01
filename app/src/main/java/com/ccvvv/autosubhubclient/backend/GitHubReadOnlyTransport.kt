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
        val candidateCommit = sha1(yamlBytes)
        val target = File(workspace, "candidate-$actualHash")
        val candidateFile = File(target, "subscription.yaml")
        val manifestFile = File(target, "manifest.json")
        val commitFile = File(target, "candidate-commit.txt")
        val existingIsValid = target.isDirectory &&
            candidateFile.isFile && manifestFile.isFile && commitFile.isFile &&
            sha256(candidateFile.readBytes()) == actualHash &&
            manifestFile.readBytes().contentEquals(manifestData) &&
            commitFile.readText(Charsets.UTF_8).trim() == candidateCommit
        if (!existingIsValid) {
            if (target.exists()) require(target.deleteRecursively()) {
                "Cannot replace incomplete local candidate snapshot"
            }
            val staging = File(workspace, ".candidate-$actualHash.tmp")
            if (staging.exists()) require(staging.deleteRecursively()) {
                "Cannot remove interrupted candidate staging directory"
            }
            require(staging.mkdirs()) { "Cannot create candidate staging directory" }
            try {
                atomicWrite(File(staging, "subscription.yaml"), yamlBytes)
                atomicWrite(File(staging, "manifest.json"), manifestData)
                atomicWrite(File(staging, "candidate-commit.txt"), candidateCommit.toByteArray(Charsets.UTF_8))
                try {
                    java.nio.file.Files.move(
                        staging.toPath(), target.toPath(),
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE
                    )
                } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                    java.nio.file.Files.move(staging.toPath(), target.toPath())
                }
            } finally {
                if (staging.exists()) staging.deleteRecursively()
            }
        }
        return CandidateSubscriptionBundle(
            candidateCommit, candidateFile, manifestFile, actualHash,
            yamlBytes.size, candidateCount
        )
    }

    /**
     * Reconcile a saved local receipt against GitHub's authoritative pending file or
     * immutable processed/<sha>.json record. Local flags are never treated as proof.
     */
    /** Loads the newest complete, hash-verified candidate snapshot without network access. */
    fun loadLatestLocalCandidateSnapshot(workspace: File): CandidateSubscriptionBundle {
        require(workspace.isDirectory) { "请先点击“下载待测池快照”" }
        val candidates = workspace.listFiles()
            ?.filter { it.isDirectory && it.name.matches(Regex("^candidate-[a-f0-9]{64}$")) }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
        for (directory in candidates) {
            val yamlFile = File(directory, "subscription.yaml")
            val manifestFile = File(directory, "manifest.json")
            val commitFile = File(directory, "candidate-commit.txt")
            if (!yamlFile.isFile || !manifestFile.isFile || !commitFile.isFile) continue
            val yaml = yamlFile.readBytes()
            val manifestBytes = manifestFile.readBytes()
            val hash = sha256(yaml)
            if (directory.name != "candidate-$hash") continue
            val text = String(manifestBytes, Charsets.UTF_8)
            val parsed = runCatching { JSONObject(text) }.getOrNull() ?: continue
            val schemaToken = Regex("""\"schema_version\"\s*:\s*(\"[^\"]*\"|[-+]?[0-9]+(?:\.[0-9]+)?)""")
                .find(text)?.groupValues?.getOrNull(1)
            val schemaVersion = schemaToken?.trim('"')?.toBigDecimalOrNull()
                ?.let { runCatching { it.intValueExact() }.getOrNull() }
            if (schemaVersion != 1) continue
            val expectedHash = Regex("""\"candidate_sha256\"\s*:\s*\"([a-fA-F0-9]{64})\"""")
                .find(text)?.groupValues?.getOrNull(1)?.lowercase()
            if (expectedHash != hash) continue
            if (runCatching { NodeIdentity.validateManifest(parsed) }.isFailure) continue
            val count = parsed.optJSONArray("nodes")?.length() ?: continue
            if (count <= 0) continue
            val candidateCommit = sha1(yaml)
            if (commitFile.readText(Charsets.UTF_8).trim() != candidateCommit) continue
            return CandidateSubscriptionBundle(candidateCommit, yamlFile, manifestFile, hash, yaml.size, count)
        }
        throw IllegalStateException("没有可用的本地待测池快照，请先联网下载并校验快照")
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
        val pending = requestOptional("$root/latest.json", GITHUB_RAW)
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
        requestOverride?.let { return it(url, accept) }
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
        private const val MAX_RESPONSE_BYTES = 32 * 1024 * 1024
        private const val REQUEST_ATTEMPTS = 3
        private const val CANDIDATE_SNAPSHOT_ATTEMPTS = 3
        private const val RETRY_DELAY_MS = 500L
        private const val GITHUB_JSON = "application/vnd.github+json"
        private const val GITHUB_RAW = "application/vnd.github.raw+json"
    }
}
