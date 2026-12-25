package com.ccvvv.autosubhubclient.runtime

import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkQualityLogFormatterTest {
    @Test fun nodeRecordContainsAuditableLimiterAndDecisionFields() {
        val record = NetworkQualityLogFormatter.nodeResult(
            taskId = "task-1",
            nodeId = "node-1",
            nodeName = "Test Node",
            round = 1,
            downloadLimitBps = 5_000_000L,
            uploadLimitBps = 0L,
            downloadBps = 4_900_000L,
            uploadBps = 2_000_000L,
            downloadLimited = true,
            uploadLimited = false,
            downloadBytes = 18_000_000L,
            uploadBytes = 7_000_000L,
            downloadWaitMs = 820L,
            uploadWaitMs = 0L,
            downloadWaitCount = 12L,
            uploadWaitCount = 0L,
            downloadSamples = 24L,
            uploadSamples = 0L,
            downloadLimiterElapsedMs = 30_000L,
            uploadLimiterElapsedMs = 0L,
            elapsedMs = 30_000L,
            decision = "promoted",
            reason = "download_limit_reached",
            coreVersion = "1.14.11-custom",
            coreSha256 = "a".repeat(64)
        )
        assertTrue(record.contains("download_limited=true"))
        assertTrue(record.contains("upload_limited=false"))
        assertTrue(record.contains("download_limiter_wait_ms=820"))
        assertTrue(record.contains("decision_reason=download_limit_reached"))
        assertTrue(record.contains("core_sha256="))
    }

    @Test fun globalBarrierMarksIncompleteRoundAsFailure() {
        val record = NetworkQualityLogFormatter.globalBarrier("task-1", 1, 5000, 4999)
        assertTrue(record.contains("result=FAIL"))
    }
}
