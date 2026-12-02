package com.ccvvv.autosubhubclient.backend

import java.nio.file.Files
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GitHubReadOnlyTransportTest {
    private val config = BackendConfig(
        repositoryUrl = "https://github.com/owner/repository",
        dataBranch = "published-subscriptions"
    )

    private fun digest(algorithm: String, bytes: ByteArray): String =
        MessageDigest.getInstance(algorithm).digest(bytes).joinToString("") { "%02x".format(it) }

    private fun manifest(bytes: ByteArray, count: Int = 2): ByteArray {
        val nodes = if (count == 0) "" else """{"node_id":"1ea8b3d1ce6c1299ccd2d95a4282694ce3e2884ef3d2fc167be362b4ff0c87b1","name":"node-one"},{"node_id":"fff91314ac74730865b22309da25737bc3d607f5f00174e60b85c8b800846049","name":"node-two"}"""
        return """{"schema_version":1,"candidate_sha256":"${digest("SHA-256", bytes)}","unique_candidates":$count,"nodes":[$nodes]}""".toByteArray()
    }

    @Test
    fun downloadsRawBranchFilesWithoutCallingGitHubRest() {
        val workspace = Files.createTempDirectory("candidate-raw-test").toFile()
        try {
            val requests = mutableListOf<String>()
            val manifestBytes = manifest(YAML)
            val transport = GitHubReadOnlyTransport(config, requestOverride = { url, _ ->
                requests += url
                assertTrue(url.startsWith("https://raw.githubusercontent.com/owner/repository/published-subscriptions/"))
                if (url.contains("manifest.json")) manifestBytes else YAML
            })
            val bundle = transport.fetchCandidateSubscription(workspace)
            assertEquals(digest("SHA-1", YAML), bundle.candidateCommit)
            assertEquals(digest("SHA-256", YAML), bundle.candidateSha256)
            assertEquals(2, bundle.candidateCount)
            assertEquals(2, requests.size)
            assertTrue(requests.none { it.contains("api.github.com") || it.contains("/commits?") })
        } finally {
            workspace.deleteRecursively()
        }
    }

    @Test
    fun rejectsMismatchedManifestWithoutWritingCache() {
        val workspace = Files.createTempDirectory("candidate-bad-hash").toFile()
        try {
            val wrong = """{"schema_version":1,"candidate_sha256":"${"c".repeat(64)}","nodes":[{"node_id":"1ea8b3d1ce6c1299ccd2d95a4282694ce3e2884ef3d2fc167be362b4ff0c87b1","name":"node-one"}]}""".toByteArray()
            val transport = GitHubReadOnlyTransport(config, requestOverride = { url, _ ->
                if (url.contains("manifest.json")) wrong else YAML
            })
            val error = runCatching { transport.fetchCandidateSubscription(workspace) }.exceptionOrNull()
            assertTrue(error is IllegalArgumentException)
            assertTrue(workspace.listFiles().orEmpty().isEmpty())
        } finally {
            workspace.deleteRecursively()
        }
    }

    @Test
    fun retriesInconsistentRawReadsAndAcceptsLaterConsistentPair() {
        val workspace = Files.createTempDirectory("candidate-retry").toFile()
        try {
            var yamlReads = 0
            val validManifest = manifest(YAML)
            val transport = GitHubReadOnlyTransport(config, requestOverride = { url, _ ->
                if (url.contains("manifest.json")) {
                    if (yamlReads == 1) manifest("different".toByteArray()) else validManifest
                } else {
                    yamlReads++
                    YAML
                }
            })
            val bundle = transport.fetchCandidateSubscription(workspace)
            assertEquals(digest("SHA-1", YAML), bundle.candidateCommit)
            assertEquals(2, yamlReads)
        } finally {
            workspace.deleteRecursively()
        }
    }

    @Test
    fun reportsWhenIncrementalQueueIsEmpty() {
        val workspace = Files.createTempDirectory("candidate-empty").toFile()
        try {
            val emptyYaml = "proxies: []\n".toByteArray()
            val emptyManifest = manifest(emptyYaml, 0)
            val transport = GitHubReadOnlyTransport(config, requestOverride = { url, _ ->
                if (url.contains("manifest.json")) emptyManifest else emptyYaml
            })
            val error = runCatching { transport.fetchCandidateSubscription(workspace) }.exceptionOrNull()
            assertTrue(error is IllegalStateException)
            assertEquals("当前没有新增待测速节点", error?.message)
            assertTrue(workspace.listFiles().orEmpty().isEmpty())
        } finally {
            workspace.deleteRecursively()
        }
    }

    @Test
    fun loadsVerifiedLocalSnapshotWithoutNetwork() {
        val workspace = Files.createTempDirectory("candidate-offline").toFile()
        try {
            val manifestBytes = manifest(YAML)
            val downloader = GitHubReadOnlyTransport(config, requestOverride = { url, _ ->
                if (url.contains("manifest.json")) manifestBytes else YAML
            })
            val downloaded = downloader.fetchCandidateSubscription(workspace)
            val offline = GitHubReadOnlyTransport(config, requestOverride = { _, _ ->
                throw AssertionError("Local snapshot loading must not make network requests")
            }).loadLatestLocalCandidateSnapshot(workspace)
            assertEquals(downloaded.candidateCommit, offline.candidateCommit)
            assertEquals(downloaded.candidateSha256, offline.candidateSha256)
            assertEquals(downloaded.candidateCount, offline.candidateCount)
        } finally {
            workspace.deleteRecursively()
        }
    }

    companion object {
        private val YAML = """proxies:
- name: node-one
  type: socks5
  server: 127.0.0.1
  port: 1080
- cipher: aes-256-gcm
  name: node-two
  type: ss
  server: 127.0.0.2
  port: 8388
""".toByteArray()
    }
}
