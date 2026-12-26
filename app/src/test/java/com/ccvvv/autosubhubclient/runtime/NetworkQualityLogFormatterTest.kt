package com.ccvvv.autosubhubclient.runtime

import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkQualityLogFormatterTest {
    @Test fun nodeRecordDisplaysAllBandwidthValuesInDecimalMegabytes() {
        val record = NetworkQualityLogFormatter.nodeResult(
            taskId = "task-1",
            nodeId = "node-1",
            nodeName = "Test Node",
            round = 1,
            downloadLimitBps = 40_000_000L,
            uploadLimitBps = 8_000_000L,
            downloadBps = 40_000_000L,
            uploadBps = 16_000_000L,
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
        assertTrue(record.contains("download_limit_mb_s=5.00"))
        assertTrue(record.contains("upload_limit_mb_s=1.00"))
        assertTrue(record.contains("actual_download_mb_s=5.00"))
        assertTrue(record.contains("actual_upload_mb_s=2.00"))
        assertTrue(record.contains("download_mb=18.00"))
        assertTrue(record.contains("upload_mb=7.00"))
        assertTrue(record.contains("download_limited=true"))
        assertTrue(record.contains("upload_limited=false"))
        assertTrue(record.contains("download_limiter_wait_ms=820"))
        assertTrue(record.contains("decision_reason=download_limit_reached"))
        assertTrue(record.contains("core_sha256="))
        assertTrue(!record.contains("_bps="))
    }

    @Test fun summaryAndStartUseMegabytesPerSecond() {
        val summary = NetworkQualityLogFormatter.roundSummary("task-1", 1, 40_000_000L, 6, 6, 2, 4, 0, 1000)
        val start = NetworkQualityLogFormatter.roundStart("task-1", 1, 6, 41_943_040L, 8_000_000L, 6)
        assertTrue(summary.contains("download_limit_mib_s=5.00"))
        assertTrue(start.contains("download_limit_mib_s=5.00"))
        assertTrue(start.contains("upload_limit_mib_s=1.00"))
    }

    @Test fun globalBarrierMarksIncompleteRoundAsFailure() {
        val record = NetworkQualityLogFormatter.globalBarrier("task-1", 1, 5000, 4999)
        assertTrue(record.contains("result=FAIL"))
    }
}
