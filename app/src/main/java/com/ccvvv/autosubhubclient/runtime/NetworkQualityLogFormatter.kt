package com.ccvvv.autosubhubclient.runtime

import java.util.Locale

/** Human-readable audit records use MiB and MiB/s; core APIs still accept bits/second. */
internal object NetworkQualityLogFormatter {
    private const val BYTES_PER_MIB = 1024.0 * 1024.0

    private fun mibPerSecondFromBitsPerSecond(value: Long): String =
        String.format(Locale.US, "%.2f", value / 8.0 / BYTES_PER_MIB)

    private fun mib(value: Long): String =
        String.format(Locale.US, "%.2f", value / BYTES_PER_MIB)

    fun nodeResult(
        taskId: String,
        nodeId: String,
        nodeName: String,
        round: Int,
        downloadLimitBps: Long,
        uploadLimitBps: Long,
        downloadBps: Long,
        uploadBps: Long,
        downloadLimited: Boolean,
        uploadLimited: Boolean,
        downloadBytes: Long,
        uploadBytes: Long,
        downloadWaitMs: Long,
        uploadWaitMs: Long,
        downloadWaitCount: Long,
        uploadWaitCount: Long,
        downloadSamples: Long,
        uploadSamples: Long,
        downloadLimiterElapsedMs: Long,
        uploadLimiterElapsedMs: Long,
        elapsedMs: Long,
        decision: String,
        reason: String,
        coreVersion: String,
        coreSha256: String
    ): String = buildString {
        appendLine("[NQ][R$round][NODE]")
        appendLine("task_id=$taskId")
        appendLine("node_id=$nodeId")
        appendLine("node_name=$nodeName")
        appendLine("download_limit_mib_s=${mibPerSecondFromBitsPerSecond(downloadLimitBps)}")
        appendLine("upload_limit_mib_s=${mibPerSecondFromBitsPerSecond(uploadLimitBps)}")
        appendLine("actual_download_mib_s=${mibPerSecondFromBitsPerSecond(downloadBps)}")
        appendLine("actual_upload_mib_s=${mibPerSecondFromBitsPerSecond(uploadBps)}")
        appendLine("download_limited=$downloadLimited")
        appendLine("upload_limited=$uploadLimited")
        appendLine("download_mib=${mib(downloadBytes)}")
        appendLine("upload_mib=${mib(uploadBytes)}")
        appendLine("download_limiter_wait_ms=$downloadWaitMs")
        appendLine("upload_limiter_wait_ms=$uploadWaitMs")
        appendLine("download_limiter_wait_count=$downloadWaitCount")
        appendLine("upload_limiter_wait_count=$uploadWaitCount")
        appendLine("download_limiter_samples=$downloadSamples")
        appendLine("upload_limiter_samples=$uploadSamples")
        appendLine("download_limiter_elapsed_ms=$downloadLimiterElapsedMs")
        appendLine("upload_limiter_elapsed_ms=$uploadLimiterElapsedMs")
        appendLine("elapsed_ms=$elapsedMs")
        appendLine("decision=$decision")
        appendLine("decision_reason=$reason")
        appendLine("core_version=$coreVersion")
        append("core_sha256=$coreSha256")
    }

    fun roundSummary(
        taskId: String,
        round: Int,
        limitBps: Long,
        total: Int,
        completed: Int,
        promoted: Int,
        finished: Int,
        failed: Int,
        elapsedMs: Long
    ): String = buildString {
        appendLine("[NQ][R$round][SUMMARY]")
        appendLine("task_id=$taskId")
        appendLine("download_limit_mib_s=${mibPerSecondFromBitsPerSecond(limitBps)}")
        appendLine("total=$total")
        appendLine("completed=$completed")
        appendLine("promoted=$promoted")
        appendLine("finished=$finished")
        appendLine("failed=$failed")
        append("elapsed_ms=$elapsedMs")
    }

    fun globalBarrier(taskId: String, completedRound: Int, expected: Int, completed: Int): String =
        "[NQ][GLOBAL_BARRIER] task_id=$taskId completed_round=$completedRound expected=$expected completed=$completed result=" +
            if (expected == completed) "PASS" else "FAIL"

    fun roundStart(taskId: String, round: Int, workers: Int, downloadLimitBps: Long, uploadLimitBps: Long, nodeCount: Int): String =
        String.format(
            Locale.US,
            "[NQ][R%d][START] task_id=%s workers=%d download_limit_mib_s=%s upload_limit_mib_s=%s nodes=%d",
            round, taskId, workers, mibPerSecondFromBitsPerSecond(downloadLimitBps), mibPerSecondFromBitsPerSecond(uploadLimitBps), nodeCount
        )
}
