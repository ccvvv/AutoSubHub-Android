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

    @Test fun networkQualityVerdictRequiresAllExperienceMetricsForPremiumLabel() {
        val excellent = org.json.JSONObject()
            .put("status", "measured")
            .put("idle_latency_ms", 1200)
            .put("download_capacity_mean_bps", 42_000_000)
            .put("download_capacity_last_2s_bps", 40_000_000)
            .put("download_rpm", 0)
            .put("download_rpm_final", 50)
            .put("skip_upload", true)
            .put("download_variation_pct", 20.0)
        assertEquals("优质通过", PhoneProbeStagePolicy.networkQualityVerdict(excellent))
        assertEquals(PhoneProbeStagePolicy.Gate.PASSED, PhoneProbeStagePolicy.networkQualityGate(excellent))
    }

    @Test fun missingSteadyVariationCannotReceivePremiumLabel() {
        val result = org.json.JSONObject()
            .put("status", "measured")
            .put("idle_latency_ms", 100)
            .put("download_capacity_mean_bps", 50_000_000)
            .put("download_capacity_last_2s_bps", 50_000_000)
            .put("download_rpm_final", 50)
            .put("download_variation_pct", 0.0)
            .put("download_variation_status", "insufficient")
        assertEquals("通过（体验数据不足）", PhoneProbeStagePolicy.networkQualityVerdict(result))
    }

    @Test fun highVariationIsLabeledSeparatelyWhenSteadySpeedPasses() {
        val result = org.json.JSONObject()
            .put("status", "measured")
            .put("idle_latency_ms", 100)
            .put("download_capacity_mean_bps", 80_000_000)
            .put("download_capacity_last_2s_bps", 60_000_000)
            .put("download_rpm", 120)
            .put("download_rpm_final", 120)
            .put("skip_upload", true)
            .put("download_variation_pct", 20.01)
        assertEquals("通过（高波动）", PhoneProbeStagePolicy.networkQualityVerdict(result))
        assertEquals(PhoneProbeStagePolicy.Gate.PASSED, PhoneProbeStagePolicy.networkQualityGate(result))
    }

    @Test fun zeroFinalRpmOrLatencyAbove1200IsLabeledLowResponse() {
        val result = org.json.JSONObject()
            .put("status", "measured")
            .put("idle_latency_ms", 1258)
            .put("download_capacity_mean_bps", 50_000_000)
            .put("download_capacity_last_2s_bps", 54_800_000)
            .put("download_rpm", 120)
            .put("download_rpm_final", 0)
            .put("skip_upload", true)
            .put("download_variation_pct", 81.0)
        assertEquals("不通过（rpm_zero）", PhoneProbeStagePolicy.networkQualityVerdict(result))
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED, PhoneProbeStagePolicy.networkQualityGate(result))
        assertEquals("rpm_zero", PhoneProbeStagePolicy.networkQualityFailureReason(result))
    }

    @Test fun rpmBelowFiftyFailsEvenWhenSteadySpeedPasses() {
        val result = org.json.JSONObject()
            .put("status", "measured")
            .put("download_capacity_last_2s_bps", 60_000_000)
            .put("download_rpm", 49)
            .put("download_rpm_final", 49)
            .put("skip_upload", true)
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED, PhoneProbeStagePolicy.networkQualityGate(result))
        assertEquals("low_rpm", PhoneProbeStagePolicy.networkQualityFailureReason(result))
        assertEquals("不通过（low_rpm）", PhoneProbeStagePolicy.networkQualityVerdict(result))
    }

    @Test fun missingFinalSteadyRpmIsTreatedAsZeroNotLegacyStartupRpm() {
        val result = org.json.JSONObject()
            .put("status", "measured")
            .put("download_capacity_last_2s_bps", 60_000_000)
            .put("download_rpm", 300)
            .put("skip_upload", true)
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED, PhoneProbeStagePolicy.networkQualityGate(result))
        assertEquals("rpm_zero", PhoneProbeStagePolicy.networkQualityFailureReason(result))
    }

    @Test fun belowFortyMbpsIsNotPassedRegardlessOfExperienceMetrics() {
        val result = org.json.JSONObject()
            .put("status", "measured")
            .put("idle_latency_ms", 20)
            .put("download_capacity_mean_bps", 39_999_999)
            .put("download_capacity_last_2s_bps", 39_999_999)
            .put("download_rpm", 500)
            .put("download_variation_pct", 1.0)
        assertEquals("不通过（速度不足）", PhoneProbeStagePolicy.networkQualityVerdict(result))
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED, PhoneProbeStagePolicy.networkQualityGate(result))
    }

    @Test fun connectionAndTimeoutErrorsHaveDistinctFailureReasons() {
        assertEquals("dns_error", PhoneProbeStagePolicy.networkQualityFailureReason(
            org.json.JSONObject().put("status", "dns_error")))
        assertEquals("test_error", PhoneProbeStagePolicy.networkQualityFailureReason(
            org.json.JSONObject().put("status", "test_error")))
        assertEquals("timeout", PhoneProbeStagePolicy.networkQualityFailureReason(
            org.json.JSONObject().put("status", "incomplete").put("early_stop_reason", "max_runtime_exceeded")))
    }

    @Test fun networkQualityStageIsTheFinalPipelineGate() {
        val valid = org.json.JSONObject()
            .put("status", "measured").put("idle_latency_ms", 25)
            .put("download_capacity_bps", 50_000_000).put("download_capacity_mean_bps", 50_000_000).put("download_capacity_last_2s_bps", 50_000_000).put("upload_capacity_bps", 500_000)
            .put("download_rpm", 100).put("download_rpm_final", 100).put("upload_rpm", 80)
            .put("download_capacity_accuracy", "Medium").put("upload_capacity_accuracy", "Low")
            .put("download_rpm_accuracy", "High").put("upload_rpm_accuracy", "Medium")
        assertEquals(PhoneProbeStagePolicy.Gate.PASSED, PhoneProbeStagePolicy.networkQualityGate(valid))
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED,
            PhoneProbeStagePolicy.networkQualityGate(org.json.JSONObject().put("status", "error")))
        valid.put("upload_capacity_bps", 0)
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED, PhoneProbeStagePolicy.networkQualityGate(valid))
    }

    @Test fun highDownloadVariationIsReportedButDoesNotFailSpeedBasedGate() {
        val result = org.json.JSONObject()
            .put("status", "measured")
            .put("idle_latency_ms", 25)
            .put("download_capacity_bps", 50_000_000).put("download_capacity_mean_bps", 50_000_000).put("download_capacity_last_2s_bps", 50_000_000)
            .put("upload_capacity_bps", 500_000)
            .put("download_rpm", 100)
            .put("download_rpm_final", 100)
            .put("upload_rpm", 80)
            .put("download_capacity_accuracy", "Medium")
            .put("upload_capacity_accuracy", "Low")
            .put("download_rpm_accuracy", "High")
            .put("upload_rpm_accuracy", "Medium")
            .put("download_variation_pct", 22.0)
            .put("download_variation_status", "high")
            .put("download_variation_threshold_pct", 5.0)
        assertEquals(PhoneProbeStagePolicy.Gate.PASSED, PhoneProbeStagePolicy.networkQualityGate(result))
        org.junit.Assert.assertTrue(PhoneProbeStagePolicy.networkQualityDecisionReason(result).contains("高波动"))
    }

    @Test fun networkQualityDecisionReasonShowsMeanPeakAndLastTwoSecondSpeed() {
        val result = org.json.JSONObject()
            .put("status", "measured")
            .put("idle_latency_ms", 25)
            .put("download_capacity_bps", 18_000_000)
            .put("download_capacity_peak_bps", 19_700_000)
            .put("download_capacity_last_2s_bps", 19_500_000)
            .put("download_rpm", 100)
            .put("download_variation_pct", 2.0)
            .put("download_variation_status", "normal")
        val reason = PhoneProbeStagePolicy.networkQualityDecisionReason(result)
        org.junit.Assert.assertTrue(reason.contains("均值 2.25 MB/s（18.00 Mbps）"))
        assertTrue(reason.contains("稳态下载 19.50 Mbps"))
        org.junit.Assert.assertTrue(reason.contains("峰值 2.46 MB/s（19.70 Mbps）"))
        org.junit.Assert.assertTrue(reason.contains("最近2秒稳态均值 2.44 MB/s（19.50 Mbps）"))
    }

    @Test fun stableDownloadEarlyStopPassesWithoutUploadMetrics() {
        val result = org.json.JSONObject()
            .put("status", "measured")
            .put("early_stop", true)
            .put("early_stop_reason", "download_throughput_stable")
            .put("idle_latency_ms", 28)
            .put("download_capacity_bps", 50_000_000).put("download_capacity_mean_bps", 50_000_000).put("download_capacity_last_2s_bps", 50_000_000)
            .put("download_rpm", 120)
            .put("download_rpm_final", 120)
        assertEquals(PhoneProbeStagePolicy.Gate.PASSED, PhoneProbeStagePolicy.networkQualityGate(result))
    }

    @Test fun downloadOnlyModePassesWithoutUploadMetrics() {
        val result = org.json.JSONObject()
            .put("status", "measured")
            .put("early_stop", true)
            .put("early_stop_reason", "upload_phase_detected_download_only")
            .put("skip_upload", true)
            .put("idle_latency_ms", 35)
            .put("download_capacity_bps", 50_000_000).put("download_capacity_mean_bps", 50_000_000).put("download_capacity_last_2s_bps", 50_000_000)
            .put("download_rpm", 0)
            .put("download_rpm_final", 0)
            .put("upload_capacity", "未执行（仅下载模式）")
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED, PhoneProbeStagePolicy.networkQualityGate(result))
        assertEquals("rpm_zero", PhoneProbeStagePolicy.networkQualityFailureReason(result))
    }

    @Test fun steadyThroughputAtFortyMbpsPassesWhenWholeWindowMeanIsBelowForty() {
        val result = org.json.JSONObject()
            .put("status", "measured")
            .put("idle_latency_ms", 1258)
            .put("download_capacity_bps", 38_000_000)
            .put("download_capacity_mean_bps", 38_000_000)
            .put("download_capacity_last_2s_bps", 40_000_000)
            .put("download_rpm", 0)
            .put("download_rpm_final", 50)
            .put("skip_upload", true)
        assertEquals(PhoneProbeStagePolicy.Gate.PASSED, PhoneProbeStagePolicy.networkQualityGate(result))
        val reason = PhoneProbeStagePolicy.networkQualityDecisionReason(result)
        org.junit.Assert.assertTrue(reason.contains("稳态下载 40.00 Mbps"))
    }

    @Test fun wholeWindowMeanBelowFortyMbpsFailsEvenWithSteadyMetricBelowThreshold() {
        val result = org.json.JSONObject()
            .put("status", "measured")
            .put("idle_latency_ms", 800)
            .put("download_capacity_bps", 24_000_000)
            .put("download_capacity_mean_bps", 24_000_000)
            .put("download_capacity_last_2s_bps", 30_000_000)
            .put("download_rpm", 25)
            .put("download_rpm_final", 25)
            .put("skip_upload", true)
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED, PhoneProbeStagePolicy.networkQualityGate(result))
        assertTrue(PhoneProbeStagePolicy.networkQualityDecisionReason(result).contains("失败原因：low_speed"))
    }

    @Test fun steadyThroughputBetweenThreeAndFiveMbpsFailsWhenBelowThreshold() {
        val result = org.json.JSONObject()
            .put("status", "measured")
            .put("idle_latency_ms", 800)
            .put("download_capacity_bps", 35_000_000)
            .put("download_capacity_mean_bps", 35_000_000)
            .put("download_capacity_last_2s_bps", 39_000_000)
            .put("download_rpm", 25)
            .put("skip_upload", true)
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
            .put("download_capacity_last_2s_bps", 2_370_000)
        val reason = PhoneProbeStagePolicy.networkQualityDecisionReason(incomplete)
        org.junit.Assert.assertTrue(reason.contains("稳态下载 2.37 Mbps < 参考阈值 40.00 Mbps"))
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
                org.json.JSONObject().put("status", "prefilter_failed").put("total_bytes", 10).put("avg_speed_mbps", 16.0)),
            org.json.JSONObject().put("status", "prefilter_failed").put("download_prefilter",
                org.json.JSONObject().put("status", "prefilter_failed").put("total_bytes", 20).put("avg_speed_mbps", 32.0)),
            org.json.JSONObject().put("status", "prefilter_passed").put("download_prefilter",
                org.json.JSONObject().put("status", "prefilter_passed").put("total_bytes", 30).put("avg_speed_mbps", 40.0)),
            org.json.JSONObject().put("status", "prefilter_passed").put("download_prefilter",
                org.json.JSONObject().put("status", "prefilter_passed").put("total_bytes", 40).put("avg_speed_mbps", 80.0)),
            org.json.JSONObject().put("status", "prefilter_passed").put("download_prefilter",
                org.json.JSONObject().put("status", "prefilter_passed").put("total_bytes", 50).put("avg_speed_mbps", 160.0)),
            org.json.JSONObject().put("status", "prefilter_error").put("download_prefilter",
                org.json.JSONObject().put("status", "prefilter_error").put("total_bytes", 0).put("avg_speed_mbps", 0.0))
        )
        val summary = PhoneProbeStagePolicy.downloadPrefilterSummary(rows)
        assertEquals(1, summary.belowThree)
        assertEquals(1, summary.threeToFive)
        assertEquals(1, summary.fiveToTen)
        assertEquals(1, summary.tenToTwenty)
        assertEquals(1, summary.twentyOrMore)
        assertEquals(1, summary.noDataErrors)
        assertEquals(5, summary.classified)
        assertEquals(rows.size, summary.total)
        assertEquals(3, summary.passed)
        assertEquals(2, summary.lowSpeedRejected)
        assertEquals(1, summary.otherFailures)
        org.junit.Assert.assertTrue(summary.logLines("12:34:56").contains(
            "[12:34:56] 预筛速度区间分布（MB/s）：<3: 1 | 3-5: 1 | 5-10: 1 | 10-20: 1 | >=20: 1"))
    }

    @Test fun downloadPrefilterConcurrencyIsFixedAtFive() {
        assertEquals(5, PhoneProbeStagePolicy.downloadPrefilterWorkers(536))
        assertEquals(5, PhoneProbeStagePolicy.downloadPrefilterWorkers(7))
        assertEquals(0, PhoneProbeStagePolicy.downloadPrefilterWorkers(0))
    }

    @Test fun stageConcurrencyRemainsIsolated() {
        assertEquals(40, PhoneProbeStagePolicy.LIGHTWEIGHT_STAGE_WORKERS)
        assertEquals(5, PhoneProbeStagePolicy.DOWNLOAD_PREFILTER_WORKERS)
        assertEquals(1, PhoneProbeStagePolicy.NETWORK_QUALITY_WORKERS)
        assertEquals(5, PhoneProbeStagePolicy.downloadPrefilterWorkers(100))
    }

    @Test fun lightweightStagesUseFortyWorkersAndCanBeRolledBackCentrally() {
        assertEquals(40, PhoneProbeStagePolicy.LIGHTWEIGHT_STAGE_WORKERS)
        assertEquals(40, PhoneProbeStagePolicy.streamingWorkers(200, 80))
        assertEquals(7, PhoneProbeStagePolicy.streamingWorkers(7, 80))
        assertEquals(3, PhoneProbeStagePolicy.streamingWorkers(40, 3))
        assertEquals(0, PhoneProbeStagePolicy.streamingWorkers(40, 0))
    }

    @Test fun probeFailureClassificationSeparatesUnlockFailuresFromTransportPressure() {
        assertEquals("unlock_failed", PhoneProbeStagePolicy.classifyProbeFailure("service_restricted"))
        assertEquals("unlock_failed", PhoneProbeStagePolicy.classifyProbeFailure("http_rejected"))
        assertEquals("unlock_failed", PhoneProbeStagePolicy.classifyProbeFailure("failed", "IllegalStateException", "Sing-box 实际代理请求 HTTP 403"))
        assertEquals("connection_error", PhoneProbeStagePolicy.classifyProbeFailure("unknown", null, "UnknownHostException: no such host"))
        assertEquals("timeout", PhoneProbeStagePolicy.classifyProbeFailure("unknown", "SocketTimeoutException", "Read timed out"))
        assertEquals("connection_error", PhoneProbeStagePolicy.classifyProbeFailure("connection_failed", "SocketException", "Connection reset"))
        assertEquals("connection_limit", PhoneProbeStagePolicy.classifyProbeFailure("test_error", "IOException", "Too many open files"))
        assertEquals("test_error", PhoneProbeStagePolicy.classifyProbeFailure("test_error", "IllegalStateException", "unexpected"))
    }
}
