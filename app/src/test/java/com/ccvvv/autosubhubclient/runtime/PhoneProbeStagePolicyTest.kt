package com.ccvvv.autosubhubclient.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneProbeStagePolicyTest {
    @Test fun skippedTcpPreservesEveryPriorStageStatus() {
        listOf("tcp_passed", "singbox_passed", "application_passed", "streaming_passed", "passed", "failed")
            .forEach { prior ->
                assertEquals(prior, PhoneProbeStagePolicy.statusAfterSkippedTcp(prior, true))
            }
        assertEquals("tcp_passed", PhoneProbeStagePolicy.statusAfterSkippedTcp("pending", false))
    }

    @Test fun failedStageStopsThePipeline() {
        assertEquals(null, PhoneProbeStagePolicy.nextStage(
            PhoneProbeStagePolicy.Stage.TCP, PhoneProbeStagePolicy.Gate.FAILED))
        assertEquals(null, PhoneProbeStagePolicy.nextStage(
            PhoneProbeStagePolicy.Stage.SINGBOX_PROXY, PhoneProbeStagePolicy.Gate.FAILED))
    }

    @Test fun tcpNotApplicableSkipsTcpGateAndProceedsToApplicationChecks() {
        assertEquals(PhoneProbeStagePolicy.Stage.SINGBOX_PROXY,
            PhoneProbeStagePolicy.nextStage(PhoneProbeStagePolicy.Stage.TCP,
                PhoneProbeStagePolicy.Gate.NOT_APPLICABLE))
    }

    @Test fun eachStageRequiresThePreviousStageToPass() {
        assertEquals(
            listOf(
                PhoneProbeStagePolicy.Stage.SINGBOX_PROXY,
                PhoneProbeStagePolicy.Stage.APPLICATIONS,
                PhoneProbeStagePolicy.Stage.STREAMING,
                PhoneProbeStagePolicy.Stage.DOWNLOAD_PREFILTER,
                PhoneProbeStagePolicy.Stage.NETWORK_QUALITY,
                PhoneProbeStagePolicy.Stage.COMPLETE
            ),
            listOf(
                PhoneProbeStagePolicy.nextStage(PhoneProbeStagePolicy.Stage.TCP, PhoneProbeStagePolicy.Gate.PASSED),
                PhoneProbeStagePolicy.nextStage(PhoneProbeStagePolicy.Stage.SINGBOX_PROXY, PhoneProbeStagePolicy.Gate.PASSED),
                PhoneProbeStagePolicy.nextStage(PhoneProbeStagePolicy.Stage.APPLICATIONS, PhoneProbeStagePolicy.Gate.PASSED),
                PhoneProbeStagePolicy.nextStage(PhoneProbeStagePolicy.Stage.STREAMING, PhoneProbeStagePolicy.Gate.PASSED),
                PhoneProbeStagePolicy.nextStage(PhoneProbeStagePolicy.Stage.DOWNLOAD_PREFILTER, PhoneProbeStagePolicy.Gate.PASSED),
                PhoneProbeStagePolicy.nextStage(PhoneProbeStagePolicy.Stage.NETWORK_QUALITY, PhoneProbeStagePolicy.Gate.PASSED)
            )
        )
        assertEquals(null, PhoneProbeStagePolicy.nextStage(
            PhoneProbeStagePolicy.Stage.SINGBOX_PROXY, PhoneProbeStagePolicy.Gate.FAILED))
        assertEquals(null, PhoneProbeStagePolicy.nextStage(
            PhoneProbeStagePolicy.Stage.APPLICATIONS, PhoneProbeStagePolicy.Gate.FAILED))
        assertEquals(null, PhoneProbeStagePolicy.nextStage(
            PhoneProbeStagePolicy.Stage.STREAMING, PhoneProbeStagePolicy.Gate.FAILED))
        assertEquals(null, PhoneProbeStagePolicy.nextStage(
            PhoneProbeStagePolicy.Stage.DOWNLOAD_PREFILTER, PhoneProbeStagePolicy.Gate.FAILED))
    }

    @Test fun applicationGateRequiresAtLeastThreeOfNine() {
        assertEquals(PhoneProbeStagePolicy.Gate.PASSED,
            PhoneProbeStagePolicy.applicationGate(listOf(
                "passed", "passed", "passed", "timeout", "timeout",
                "timeout", "timeout", "timeout", "timeout")))
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED,
            PhoneProbeStagePolicy.applicationGate(listOf(
                "passed", "passed", "timeout", "timeout", "timeout",
                "timeout", "timeout", "timeout", "timeout")))
    }

    @Test fun applicationChecksStopImmediatelyAfterThirdSuccess() {
        assertEquals(false, PhoneProbeStagePolicy.shouldContinueApplicationChecks(3))
        assertEquals(true, PhoneProbeStagePolicy.shouldContinueApplicationChecks(2))
    }

    @Test fun streamingChecksStopImmediatelyAfterFirstConfirmedUnlock() {
        assertEquals(false, PhoneProbeStagePolicy.shouldContinueStreamingChecks(1))
        assertEquals(true, PhoneProbeStagePolicy.shouldContinueStreamingChecks(0))
    }

    @Test fun streamingRequiresAtLeastOneConfirmedUnlock() {
        assertEquals(PhoneProbeStagePolicy.Gate.PASSED, PhoneProbeStagePolicy.streamingGate(1))
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED, PhoneProbeStagePolicy.streamingGate(0))
    }

    @Test fun networkQualityStageIsTheFinalPipelineGate() {
        val valid = org.json.JSONObject()
            .put("status", "measured")
            .put("download_capacity_bps", 1_000_000)
            .put("download_core_result_received", true)
            .put("skip_upload", true)
        assertEquals(PhoneProbeStagePolicy.Gate.PASSED, PhoneProbeStagePolicy.networkQualityGate(valid))
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED,
            PhoneProbeStagePolicy.networkQualityGate(org.json.JSONObject().put("status", "error")))
        valid.put("download_capacity_bps", 0)
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED, PhoneProbeStagePolicy.networkQualityGate(valid))
    }

    @Test fun idleLatencyIsInformationalAndNativeCapacityIsSufficient() {
        val valid = org.json.JSONObject()
            .put("status", "measured")
            .put("download_capacity_bps", 8_000_000)
            .put("download_capacity_accuracy", "High")
            .put("download_rpm", 50)
            .put("skip_upload", true)
            .put("download_core_result_received", true)
        assertEquals(PhoneProbeStagePolicy.Gate.PASSED, PhoneProbeStagePolicy.networkQualityGate(valid))
    }

    @Test fun validVeryLowNativeCapacityPassesWithoutAnySpeedFloor() {
        val result = org.json.JSONObject()
            .put("status", "measured")
            .put("download_capacity_bps", 1_000)
            .put("download_capacity_accuracy", "Low")
            .put("download_rpm", 0)
            .put("skip_upload", true)
            .put("download_core_result_received", true)
        assertEquals(PhoneProbeStagePolicy.Gate.PASSED, PhoneProbeStagePolicy.networkQualityGate(result))
    }

    @Test fun downloadOnlyGateRequiresTheCoreResultEvent() {
        val result = org.json.JSONObject()
            .put("status", "measured")
            .put("download_capacity_bps", 8_000_000)
            .put("skip_upload", true)
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED, PhoneProbeStagePolicy.networkQualityGate(result))
        result.put("download_core_result_received", true)
        assertEquals(PhoneProbeStagePolicy.Gate.PASSED, PhoneProbeStagePolicy.networkQualityGate(result))
    }

    @Test fun zeroOrMissingNativeCapacityFails() {
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED,
            PhoneProbeStagePolicy.networkQualityGate(org.json.JSONObject()
                .put("status", "measured").put("download_capacity_bps", 0)))
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED,
            PhoneProbeStagePolicy.networkQualityGate(org.json.JSONObject()
                .put("status", "measured").put("skip_upload", true)
                .put("download_core_result_received", true)))
    }

    @Test fun decisionReasonReportsCoreCapacityAndAccuracyWithoutThreshold() {
        val result = org.json.JSONObject()
            .put("status", "measured")
            .put("download_capacity_bps", 18_400_000)
            .put("download_capacity_accuracy", "Medium")
            .put("download_rpm", 100)
        val reason = PhoneProbeStagePolicy.networkQualityDecisionReason(result)
        assertTrue(reason.contains("DownloadCapacity"))
        assertTrue(reason.contains("2.19 MB/s"))
        assertTrue(reason.contains("Accuracy=Medium"))
        assertTrue(reason.contains("不设置最终速度淘汰线"))
    }

    @Test fun finalNetworkQualityResultsAreRankedByNativeCapacity() {
        fun row(id: String, status: String, capacity: Long) =
            org.json.JSONObject()
                .put("node_id", id)
                .put("status", status)
                .put("network_quality_check", org.json.JSONObject()
                    .put("download_capacity_bps", capacity))

        val ranked = PhoneProbeStagePolicy.rankNetworkQualityResults(listOf(
            row("slow", "passed", 2_000_000),
            row("failed-fast", "failed", 90_000_000),
            row("fast", "passed", 20_000_000),
            row("middle", "passed", 8_000_000)
        ))
        assertEquals(listOf("fast", "middle", "slow", "failed-fast"),
            ranked.map { it.getString("node_id") })
    }

    @Test fun tcpTimeoutAndRefusalAreDefinitive() {
        assertEquals("failed_timeout", PhoneProbeStagePolicy.classifyTcpFailure(
            "IOException", "dial tcp 1.2.3.4:443: i/o timeout"))
        assertEquals("failed_timeout", PhoneProbeStagePolicy.classifyTcpFailure(
            "SocketTimeoutException", "connect timed out"))
        assertEquals("failed_connection_refused", PhoneProbeStagePolicy.classifyTcpFailure(
            "ConnectException", "Connection refused"))
        assertEquals("inconclusive_dns", PhoneProbeStagePolicy.classifyTcpFailure(
            "UnknownHostException", "no such host"))
    }

    @Test fun eachStageRequiresDownloadPrefilterBeforeNetworkQuality() {
        assertEquals(PhoneProbeStagePolicy.Stage.DOWNLOAD_PREFILTER,
            PhoneProbeStagePolicy.nextStage(PhoneProbeStagePolicy.Stage.STREAMING, PhoneProbeStagePolicy.Gate.PASSED))
        assertEquals(PhoneProbeStagePolicy.Stage.NETWORK_QUALITY,
            PhoneProbeStagePolicy.nextStage(PhoneProbeStagePolicy.Stage.DOWNLOAD_PREFILTER, PhoneProbeStagePolicy.Gate.PASSED))
        assertEquals(null, PhoneProbeStagePolicy.nextStage(
            PhoneProbeStagePolicy.Stage.DOWNLOAD_PREFILTER, PhoneProbeStagePolicy.Gate.FAILED))
    }

    @Test fun prefilterDistributionIncludesRejectedNodesAndExcludesOnlyZeroByteErrors() {
        val rows = listOf(
            org.json.JSONObject().put("status", "prefilter_failed").put("download_prefilter",
                org.json.JSONObject().put("status", "prefilter_failed").put("total_bytes", 10).put("avg_speed_mbps", 0.7)),
            org.json.JSONObject().put("status", "prefilter_failed").put("download_prefilter",
                org.json.JSONObject().put("status", "prefilter_failed").put("total_bytes", 20).put("avg_speed_mbps", 1.0)),
            org.json.JSONObject().put("status", "prefilter_failed").put("download_prefilter",
                org.json.JSONObject().put("status", "prefilter_failed").put("total_bytes", 30).put("avg_speed_mbps", 3.0)),
            org.json.JSONObject().put("status", "prefilter_passed").put("download_prefilter",
                org.json.JSONObject().put("status", "prefilter_passed").put("total_bytes", 40).put("avg_speed_mbps", 5.0)),
            org.json.JSONObject().put("status", "prefilter_passed").put("download_prefilter",
                org.json.JSONObject().put("status", "prefilter_passed").put("total_bytes", 50).put("avg_speed_mbps", 10.0)),
            org.json.JSONObject().put("status", "prefilter_error").put("download_prefilter",
                org.json.JSONObject().put("status", "prefilter_error").put("total_bytes", 0).put("avg_speed_mbps", 0.0))
        )
        val summary = PhoneProbeStagePolicy.downloadPrefilterSummary(rows)
        assertEquals(1, summary.belowOne)
        assertEquals(1, summary.oneToThree)
        assertEquals(1, summary.threeToFive)
        assertEquals(1, summary.fiveToTen)
        assertEquals(1, summary.tenOrMore)
        assertEquals(1, summary.noDataErrors)
        assertEquals(5, summary.classified)
        assertEquals(rows.size, summary.total)
        assertEquals(2, summary.passed)
        assertEquals(3, summary.lowSpeedRejected)
        assertEquals(1, summary.otherFailures)
        org.junit.Assert.assertTrue(summary.logLines("12:34:56").contains(
            "[12:34:56] 预筛速度区间分布：<1 Mbps: 1 | 1-3 Mbps: 1 | 3-5 Mbps: 1 | 5-10 Mbps: 1 | >=10 Mbps: 1"))
    }

    @Test fun downloadPrefilterThresholdIsOneMegabytePerSecond() {
        assertEquals(8.0, DownloadPrefilter.MIN_SPEED_MBPS, 0.0)
        assertEquals(1.0, DownloadPrefilter.MIN_SPEED_MB_PER_SEC, 0.0)
    }

    @Test fun networkQualityCandidatesAreSortedFastestFirstAndLimitedToFifty() {
        val rows = (0 until 60).map { index ->
            org.json.JSONObject()
                .put("node_id", "node-$index")
                .put("status", "prefilter_passed")
                .put("avg_speed_mbps_prefilter", index.toDouble() * 8.0)
        }
        val ranked = PhoneProbeStagePolicy.rankDownloadPrefilterCandidates(rows)
        assertEquals(50, ranked.size)
        assertEquals("node-59", ranked.first().getString("node_id"))
        assertEquals("node-10", ranked.last().getString("node_id"))
        assertTrue(ranked.zipWithNext().all { (left, right) ->
            left.getDouble("avg_speed_mbps_prefilter") >= right.getDouble("avg_speed_mbps_prefilter")
        })
    }

    @Test fun networkQualityRankingExcludesFailedPrefilterRowsAndKeepsStableTies() {
        val rows = listOf(
            org.json.JSONObject().put("node_id", "first").put("status", "prefilter_passed").put("avg_speed_mbps_prefilter", 8.0),
            org.json.JSONObject().put("node_id", "failed").put("status", "prefilter_failed").put("avg_speed_mbps_prefilter", 800.0),
            org.json.JSONObject().put("node_id", "second").put("status", "prefilter_passed").put("avg_speed_mbps_prefilter", 8.0),
            org.json.JSONObject().put("node_id", "third").put("status", "prefilter_passed").put("avg_speed_mbps_prefilter", 16.0)
        )
        val ranked = PhoneProbeStagePolicy.rankDownloadPrefilterCandidates(rows)
        assertEquals(listOf("third", "first", "second"), ranked.map { it.getString("node_id") })
    }

    @Test fun downloadPrefilterConcurrencyIsFixedAtTen() {
        assertEquals(4, PhoneProbeStagePolicy.downloadPrefilterWorkers(536))
        assertEquals(4, PhoneProbeStagePolicy.downloadPrefilterWorkers(7))
        assertEquals(0, PhoneProbeStagePolicy.downloadPrefilterWorkers(0))
    }

    @Test fun lightweightStagesSupportFortyWorkersWithoutChangingPrefilterConcurrency() {
        assertEquals(40, PhoneProbeStagePolicy.LIGHTWEIGHT_STAGE_WORKERS)
        assertEquals(40, PhoneProbeStagePolicy.streamingWorkers(200, 80))
        assertEquals(7, PhoneProbeStagePolicy.streamingWorkers(7, 80))
        assertEquals(3, PhoneProbeStagePolicy.streamingWorkers(40, 3))
        assertEquals(0, PhoneProbeStagePolicy.streamingWorkers(40, 0))
        assertEquals(4, PhoneProbeStagePolicy.downloadPrefilterWorkers(536))
    }
}
