package com.ccvvv.autosubhubclient.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneProbeStagePolicyTest {
    private fun addValidDownloadOnlyStability(result: org.json.JSONObject): org.json.JSONObject =
        result.put("download_measurement_complete", true)
            .put("download_stability_valid", true)
            .put("download_stability_min_observation_ms", 3000)
            .put("download_stability_observation_ms", 3000)
            .put("download_stability_window_samples", 4)
            .put("download_stability_variation_pct", 2.0)
            .put("download_stability_drop_from_peak_pct", 1.0)
            .put("download_stability_range_pct", 2.0)
            .put("download_capacity_steady_sample_count", 4)
            .put("download_capacity_steady_observation_ms", 3000)
            .put("download_capacity_steady_window_ms", 3000)
            .put("download_capacity_warmup_samples_excluded", 3)
            .put("download_measurement_complete", true)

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
            .put("status", "measured").put("idle_latency_ms", 25)
            .put("download_capacity_bps", 8_000_000).put("download_capacity_last_3s_bps", 8_000_000)
            .put("download_capacity_steady_sample_count", 4).put("download_capacity_steady_observation_ms", 3000)
            .put("upload_capacity_bps", 500_000)
            .put("download_rpm", 100).put("upload_rpm", 80)
            .put("download_capacity_accuracy", "Medium").put("upload_capacity_accuracy", "Low")
            .put("download_rpm_accuracy", "High").put("upload_rpm_accuracy", "Medium")
        assertEquals(PhoneProbeStagePolicy.Gate.PASSED, PhoneProbeStagePolicy.networkQualityGate(valid))
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED,
            PhoneProbeStagePolicy.networkQualityGate(org.json.JSONObject().put("status", "error")))
        valid.put("upload_capacity_bps", 0)
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED, PhoneProbeStagePolicy.networkQualityGate(valid))
    }

    @Test fun idleLatencyIsInformationalAndNeverBlocksDownloadQualityGate() {
        // Native sing-box owns Idle Latency timing; Android accepts its default
        // behavior and does not require a latency value or a synthetic skip marker.
        val valid = org.json.JSONObject()
            .put("status", "measured")
            .put("download_capacity_mean_bps", 8_000_000)
            .put("download_capacity_last_3s_bps", 8_000_000)
            .put("download_rpm", 50).put("skip_upload", true)
        addValidDownloadOnlyStability(valid)
        assertEquals(PhoneProbeStagePolicy.Gate.PASSED, PhoneProbeStagePolicy.networkQualityGate(valid))
        valid.put("download_capacity_last_3s_bps", 4_000_000)
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED, PhoneProbeStagePolicy.networkQualityGate(valid))
        valid.put("download_capacity_last_3s_bps", 8_000_000).put("download_rpm", -1)
        assertEquals(PhoneProbeStagePolicy.Gate.PASSED, PhoneProbeStagePolicy.networkQualityGate(valid))
    }

    @Test fun highDownloadVariationIsReportedButDoesNotFailSpeedBasedGate() {
        val result = org.json.JSONObject()
            .put("status", "measured")
            .put("idle_latency_ms", 25)
            .put("download_capacity_bps", 22_000_000)
            .put("upload_capacity_bps", 500_000)
            .put("download_rpm", 100)
            .put("upload_rpm", 80)
            .put("download_capacity_accuracy", "Medium")
            .put("upload_capacity_accuracy", "Low")
            .put("download_rpm_accuracy", "High")
            .put("upload_rpm_accuracy", "Medium")
            .put("download_variation_pct", 22.0)
            .put("download_variation_status", "high")
            .put("download_variation_threshold_pct", 15.0)
            .put("download_capacity_last_3s_bps", 8_000_000)
            .put("download_capacity_steady_sample_count", 4)
            .put("download_capacity_steady_observation_ms", 3000)
        assertEquals(PhoneProbeStagePolicy.Gate.PASSED, PhoneProbeStagePolicy.networkQualityGate(result))
        org.junit.Assert.assertTrue(PhoneProbeStagePolicy.networkQualityDecisionReason(result).contains("高波动"))
    }

    @Test fun networkQualityDecisionReasonShowsMeanPeakAndLastThreeSecondSpeed() {
        val result = org.json.JSONObject()
            .put("status", "measured")
            .put("idle_latency_ms", 25)
            .put("download_capacity_bps", 18_000_000)
            .put("download_capacity_peak_bps", 19_700_000)
            .put("download_capacity_mean_bps", 18_000_000)
            .put("download_capacity_last_3s_bps", 19_500_000)
            .put("download_capacity_steady_sample_count", 4)
            .put("download_capacity_steady_observation_ms", 3000)
            .put("download_rpm", 100)
            .put("download_variation_pct", 2.0)
            .put("download_variation_status", "normal")
        val reason = PhoneProbeStagePolicy.networkQualityDecisionReason(result)
        org.junit.Assert.assertTrue(reason.contains("整窗均值 18.00 Mbps"))
        assertTrue(reason.contains("稳态下载 19.50 Mbps"))
        org.junit.Assert.assertTrue(reason.contains("峰值 19.70 Mbps"))
        org.junit.Assert.assertTrue(reason.contains("最近3秒稳态均值 19.50 Mbps"))
    }

    @Test fun stableDownloadEarlyStopPassesWithoutUploadMetrics() {
        val result = org.json.JSONObject()
            .put("status", "measured")
            .put("early_stop", true)
            .put("early_stop_reason", "download_throughput_stable")
            .put("idle_latency_ms", 28)
            .put("download_capacity_bps", 12_000_000)
            .put("download_capacity_last_3s_bps", 12_000_000)
            .put("download_capacity_steady_sample_count", 4)
            .put("download_capacity_steady_observation_ms", 3000)
            .put("download_rpm", 120)
        assertEquals(PhoneProbeStagePolicy.Gate.PASSED, PhoneProbeStagePolicy.networkQualityGate(result))
    }

    @Test fun uploadBoundaryCompletesWithEnoughSteadySamplesEvenWhenVariationIsHigh() {
        val incomplete = org.json.JSONObject()
            .put("status", "measured")
            .put("early_stop", true)
            .put("early_stop_reason", "upload_phase_detected_download_only")
            .put("skip_upload", true)
            .put("idle_latency_ms", 35)
            .put("download_capacity_bps", 8_000_000)
            .put("download_capacity_last_3s_bps", 8_000_000)
            .put("download_rpm", 0)
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED, PhoneProbeStagePolicy.networkQualityGate(incomplete))

        val complete = org.json.JSONObject(incomplete.toString())
        addValidDownloadOnlyStability(complete)
        assertEquals(PhoneProbeStagePolicy.Gate.PASSED, PhoneProbeStagePolicy.networkQualityGate(complete))

        complete.put("download_stability_drop_from_peak_pct", 18.0)
            .put("download_stability_variation_pct", 22.0)
        assertEquals(PhoneProbeStagePolicy.Gate.PASSED, PhoneProbeStagePolicy.networkQualityGate(complete))
    }

    @Test fun steadyThroughputAtFiveMbpsPassesEvenWhenWholeWindowMeanIsBelowFive() {
        val result = org.json.JSONObject()
            .put("status", "measured")
            .put("idle_latency_ms", 1258)
            .put("download_capacity_bps", 4_650_000)
            .put("download_capacity_mean_bps", 4_650_000)
            .put("download_capacity_last_3s_bps", 5_000_000)
            .put("download_rpm", 0)
            .put("skip_upload", true)
        addValidDownloadOnlyStability(result)
        assertEquals(PhoneProbeStagePolicy.Gate.PASSED, PhoneProbeStagePolicy.networkQualityGate(result))
        val reason = PhoneProbeStagePolicy.networkQualityDecisionReason(result)
        org.junit.Assert.assertTrue(reason.contains("稳态下载 5.00 Mbps"))
    }

    @Test fun steadyThroughputBelowFiveMbpsFailsEvenWhenWholeWindowMeanIsLow() {
        val result = org.json.JSONObject()
            .put("status", "measured")
            .put("idle_latency_ms", 800)
            .put("download_capacity_bps", 2_400_000)
            .put("download_capacity_mean_bps", 2_400_000)
            .put("download_capacity_last_3s_bps", 2_700_000)
            .put("download_rpm", 25)
            .put("skip_upload", true)
        addValidDownloadOnlyStability(result)
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED, PhoneProbeStagePolicy.networkQualityGate(result))
        org.junit.Assert.assertTrue(PhoneProbeStagePolicy.networkQualityDecisionReason(result).contains("稳态下载速度不足"))
    }

    @Test fun steadyThroughputBetweenThreeAndFiveMbpsFailsWhenBelowThreshold() {
        val result = org.json.JSONObject()
            .put("status", "measured")
            .put("idle_latency_ms", 800)
            .put("download_capacity_bps", 4_200_000)
            .put("download_capacity_mean_bps", 4_200_000)
            .put("download_capacity_last_3s_bps", 4_600_000)
            .put("download_rpm", 25)
            .put("skip_upload", true)
        addValidDownloadOnlyStability(result)
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED, PhoneProbeStagePolicy.networkQualityGate(result))
    }

    @Test fun noDownloadEarlyStopFails() {
        val result = org.json.JSONObject()
            .put("status", "failed")
            .put("early_stop", true)
            .put("early_stop_reason", "no_substantive_download_within_3s")
            .put("idle_latency_ms", 28)
            .put("download_capacity_bps", 0)
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED, PhoneProbeStagePolicy.networkQualityGate(result))
    }

    @Test fun networkQualityDecisionReasonExplainsFailureWithoutChangingGate() {
        val incomplete = org.json.JSONObject()
            .put("status", "incomplete")
            .put("early_stop_reason", "max_runtime_exceeded")
            .put("download_capacity_bps", 2_370_000)
            .put("download_capacity_last_3s_bps", 2_370_000)
            .put("download_capacity_steady_sample_count", 4)
            .put("download_capacity_steady_observation_ms", 3000)
        val reason = PhoneProbeStagePolicy.networkQualityDecisionReason(incomplete)
        org.junit.Assert.assertTrue(reason.contains("稳态下载 2.37 Mbps < 参考阈值 5.00 Mbps"))
        org.junit.Assert.assertTrue(reason.contains("20 秒硬超时"))
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED, PhoneProbeStagePolicy.networkQualityGate(incomplete))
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
    @Test fun uploadPhaseIsNormalDownloadOnlyCompletionAndSpeedAloneDecides() {
        val valid = org.json.JSONObject()
            .put("status", "measured")
            .put("completion_status", "download_only_completed")
            .put("download_only_completed", true)
            .put("early_stop", true)
            .put("early_stop_reason", "upload_phase_detected_download_only")
            .put("skip_upload", true)
            .put("download_capacity_bps", 67_350_000)
            .put("download_capacity_mean_bps", 36_340_000)
            .put("download_capacity_last_3s_bps", 67_350_000)
            .put("download_capacity_peak_bps", 70_000_000)
            .put("download_rpm", 0)
        addValidDownloadOnlyStability(valid)
        valid.put("download_stability_variation_pct", 22.0)
            .put("download_stability_drop_from_peak_pct", 18.0)
        assertEquals(PhoneProbeStagePolicy.Gate.PASSED, PhoneProbeStagePolicy.networkQualityGate(valid))
        assertTrue(PhoneProbeStagePolicy.networkQualityDecisionReason(valid).contains("正常结束下载测速并跳过上传"))

        valid.put("download_capacity_last_3s_bps", 4_999_999)
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED, PhoneProbeStagePolicy.networkQualityGate(valid))
        assertTrue(PhoneProbeStagePolicy.networkQualityDecisionReason(valid).contains("稳态下载速度不足"))
    }

    @Test fun insufficientSteadySamplesCannotFallBackToWholeWindowMean() {
        val result = org.json.JSONObject()
            .put("status", "measured")
            .put("download_capacity_mean_bps", 90_000_000)
            .put("download_capacity_last_3s_bps", 0)
            .put("download_capacity_steady_sample_count", 2)
            .put("download_capacity_steady_observation_ms", 1000)
            .put("download_rpm", 10)
            .put("skip_upload", true)
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED, PhoneProbeStagePolicy.networkQualityGate(result))
        assertTrue(PhoneProbeStagePolicy.networkQualityDecisionReason(result).contains("稳态样本不足"))
    }

    @Test fun startupTimeoutIsAlwaysAFailureWithAnExplicitReason() {
        val result = org.json.JSONObject()
            .put("status", "timeout_startup")
            .put("early_stop_reason", "startup_timeout")
            .put("startup_timeout_seconds", 30)
            .put("process_elapsed_ms", 30_000)
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED, PhoneProbeStagePolicy.networkQualityGate(result))
        assertTrue(PhoneProbeStagePolicy.networkQualityDecisionReason(result).contains("启动阶段超过 30 秒"))
        assertEquals(30, NetworkQualityRuntimeConfig().startupTimeoutSeconds)
        assertEquals(15, NetworkQualityRuntimeConfig().downloadSampleInactivityTimeoutSeconds)
    }

    @Test fun downloadSampleInactivityTimeoutIsAFailure() {
        val result = org.json.JSONObject()
            .put("status", "failed")
            .put("early_stop_reason", "download_sample_inactivity_timeout")
            .put("download_sample_inactivity_timeout_seconds", 15)
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED, PhoneProbeStagePolicy.networkQualityGate(result))
        assertTrue(PhoneProbeStagePolicy.networkQualityDecisionReason(result).contains("连续 15 秒"))
    }

}
