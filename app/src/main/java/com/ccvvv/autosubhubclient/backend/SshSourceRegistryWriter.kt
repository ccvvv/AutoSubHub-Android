package com.ccvvv.autosubhubclient.backend

import org.eclipse.jgit.api.Git
import org.eclipse.jgit.revwalk.RevWalk
import org.eclipse.jgit.treewalk.TreeWalk
import org.eclipse.jgit.transport.SshTransport
import org.eclipse.jgit.transport.sshd.SshdSessionFactoryBuilder
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/**
 * Writes only sources.json on the dedicated subscription-sources branch.
 * It uses the existing app-private deploy key, rejects stale snapshots, and
 * verifies the pushed commit and exact file bytes before reporting success.
 */
class SshSourceRegistryWriter(
    private val config: BackendConfig,
    private val filesDir: File
) {
    data class WriteResult(val commitSha: String, val registrySha256: String, val sourceCount: Int)

    fun write(expectedRemoteSha256: String, newBytes: ByteArray): WriteResult {
        config.validate()
        require(expectedRemoteSha256.matches(Regex("(?i)^[a-f0-9]{64}$"))) { "远端配置版本标识无效" }
        val parsed = SubscriptionSourceRegistryCodec.parse(newBytes)
        val (owner, repoName) = config.ownerAndRepository

        val sshDir = File(filesDir, "ssh").apply { check(isDirectory || mkdirs()) }
        val keyInfo = SshDeployKeyManager(filesDir).getOrCreate()
        val identity = File(sshDir, "id_rsa")
        if (!identity.isFile || !identity.readBytes().contentEquals(keyInfo.privateKeyFile.readBytes())) {
            identity.writeBytes(keyInfo.privateKeyFile.readBytes())
            identity.setReadable(false, false)
            identity.setWritable(false, false)
            check(identity.setReadable(true, true) && identity.setWritable(true, true)) {
                "无法设置 SSH 私钥权限"
            }
        }
        val knownHosts = File(sshDir, "known_hosts")
        val pins = listOf(
            "[ssh.github.com]:443 ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dh2l9GKJl",
            "[ssh.github.com]:443 ecdsa-sha2-nistp256 AAAAE2VjZHNhLXNoYTItMjU2AAAAIbmlzdHAyNTYAAABBBEmKSENjQEezOmxkZMy7opKgwFB9nkt5YRrYMjNuG5N87uRgg6CLrbo5wAdT/y6v0mKV0U2w0WZ2YB/++Tpockg=",
            "[ssh.github.com]:443 ssh-rsa AAAAB3NzaC1yc2EAAAADAQABAAABgQCj7ndNxQowgcQnjshcLrqPEiiphnt+VTTvDP6mHBL9j1aNUkY4Ue1gvwnGLVlOhGeYrnZaMgRK6+PKCUXaDbC7qtbW8gIkhL7aGCsOr/C56SJMy/BCZfxd1nWzAOxSDPgVsmerOBYfNqltV9/hWCqBywINIR+5dIg6JTJ72pcEpEjcYgXkE2YEFXV1JHnsKgbLWNlhScqb2UmyRkQyytRLtL+38TGxkxCflmO+5Z8CSSNY7GidjMIZ7Q4zMjA2n1nGrlTDkzwDCsw+wqFPGQA179cnfGWOWRVruj16z6XyvxvjJwbz0wQZ75XK5tKSb7FNyeIEs4TT4jk+S4dhPeAUC5y+bDYirYgM4GC7uEnztnZyaVWQ7B381AK4Qdrwt51ZqExKbQpTUNn+EjqoTwvqNj4kqx5QUCI0ThS/YkOxJCXmPUWZbhjpCg56i+2aB6CmK2JGhn57K5mj0MNdBXA4/WnwH6XoPWJzK5Nyu2zB3nAZp+S5hpQs+p1vN1/wsjk="
        )
        knownHosts.writeText(pins.joinToString("\n", postfix = "\n"), Charsets.US_ASCII)
        System.setProperty("user.home", filesDir.absolutePath)
        System.setProperty("user.dir", filesDir.absolutePath)
        org.apache.sshd.common.util.io.PathUtils.setUserHomeFolderResolver { filesDir.toPath() }

        val factory = SshdSessionFactoryBuilder()
            .setHomeDirectory(filesDir)
            .setSshDirectory(sshDir)
            .setDefaultKnownHostsFiles { listOf(knownHosts.toPath()) }
            .setPreferredAuthentications("publickey")
            .build(null)
        val remote = "ssh://git@ssh.github.com:443/$owner/$repoName.git"
        val workRoot = File(filesDir, "source-registry-work").apply { check(isDirectory || mkdirs()) }
        val work = File(workRoot, UUID.randomUUID().toString())
        var git: Git? = null
        var stage = "准备订阅源配置工作区"
        try {
            stage = "通过 SSH 读取订阅源专用分支"
            git = Git.cloneRepository().setURI(remote).setDirectory(work)
                .setBranch(FIXED_SOURCE_BRANCH).setDepth(1)
                .setTransportConfigCallback { transport ->
                    if (transport is SshTransport) transport.sshSessionFactory = factory
                }.call()

            val registryFile = File(work, SOURCE_REGISTRY_PATH)
            require(registryFile.isFile) { "远端订阅源分支缺少 $SOURCE_REGISTRY_PATH" }
            val currentBytes = registryFile.readBytes()
            val currentSha = SubscriptionSourceRegistryCodec.sha256(currentBytes)
            require(currentSha.equals(expectedRemoteSha256, true)) {
                "订阅源配置已被其他操作更新。为防止覆盖他人修改，本次操作已取消，请刷新后重试"
            }
            require(!currentBytes.contentEquals(newBytes)) { "订阅源配置没有变化" }

            stage = "写入订阅源配置并创建提交"
            registryFile.writeBytes(newBytes)
            git.add().addFilepattern(SOURCE_REGISTRY_PATH).call()
            val commit = git.commit()
                .setMessage("Manage subscription sources (${parsed.sources.size} entries)")
                .setAuthor("AutoSubHub Android", "ccvvv@users.noreply.github.com")
                .setCommitter("AutoSubHub Android", "ccvvv@users.noreply.github.com")
                .call()

            stage = "推送 subscription-sources 分支"
            val pushResults = git.push().setRemote("origin")
                .setRefSpecs(org.eclipse.jgit.transport.RefSpec(
                    "refs/heads/$FIXED_SOURCE_BRANCH:refs/heads/$FIXED_SOURCE_BRANCH"
                ))
                .setTransportConfigCallback { transport ->
                    if (transport is SshTransport) transport.sshSessionFactory = factory
                }.call()
            val updates = pushResults.flatMap { it.remoteUpdates }
            require(updates.isNotEmpty() && updates.all {
                it.status == org.eclipse.jgit.transport.RemoteRefUpdate.Status.OK ||
                    it.status == org.eclipse.jgit.transport.RemoteRefUpdate.Status.UP_TO_DATE
            }) { "GitHub 未确认订阅源配置推送成功" }

            stage = "重新读取远端并核验配置"
            git.fetch().setRemote("origin")
                .setTransportConfigCallback { transport ->
                    if (transport is SshTransport) transport.sshSessionFactory = factory
                }.call()
            val remoteHead = git.repository.resolve("refs/remotes/origin/$FIXED_SOURCE_BRANCH")
                ?: error("无法读取远端订阅源分支 HEAD")
            val verified = RevWalk(git.repository).use { walk ->
                val uploaded = walk.parseCommit(commit)
                val remote = walk.parseCommit(remoteHead)
                check(walk.isMergedInto(uploaded, remote)) { "远端分支尚未包含本次提交" }
                val tree = TreeWalk.forPath(git.repository, SOURCE_REGISTRY_PATH, uploaded.tree)
                    ?: error("提交中缺少订阅源配置文件")
                tree.use { git.repository.open(tree.getObjectId(0)).bytes.contentEquals(newBytes) }
            }
            check(verified) { "远端订阅源配置内容核验失败" }
            val sha = MessageDigest.getInstance("SHA-256").digest(newBytes)
                .joinToString("") { "%02x".format(it) }
            return WriteResult(commit.name, sha, parsed.sources.size)
        } catch (error: Exception) {
            throw IllegalStateException("订阅源保存失败阶段：$stage；${error.message ?: error.javaClass.simpleName}", error)
        } finally {
            git?.close()
            factory.close()
            work.deleteRecursively()
        }
    }
}
