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
            .put("download_capacity_mean_bps", 6_000_000L)
            .put("download_capacity_last_2s_bps", 6_000_000L)
            .put("download_last_2s_sample_count", 3)
            .put("download_last_2s_sample_span_ms", 2_000L)
            .put("download_last_2s_window_ms", 2_000L).put("idle_latency_ms", 25)
            .put("download_capacity_bps", 6_000_000).put("upload_capacity_bps", 500_000)
            .put("download_rpm", 100).put("upload_rpm", 80)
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
            .put("download_capacity_mean_bps", 6_000_000L)
            .put("download_capacity_last_2s_bps", 6_000_000L)
            .put("download_last_2s_sample_count", 3)
            .put("download_last_2s_sample_span_ms", 2_000L)
            .put("download_last_2s_window_ms", 2_000L)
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
            .put("download_variation_threshold_pct", 5.0)
        assertEquals(PhoneProbeStagePolicy.Gate.PASSED, PhoneProbeStagePolicy.networkQualityGate(result))
        org.junit.Assert.assertTrue(PhoneProbeStagePolicy.networkQualityDecisionReason(result).contains("高波动"))
    }

    @Test fun networkQualityDecisionReasonShowsMeanPeakAndLastTwoSecondSpeed() {
        val result = org.json.JSONObject()
            .put("status", "measured")
            .put("download_capacity_mean_bps", 6_000_000L)
            .put("download_capacity_last_2s_bps", 6_000_000L)
            .put("download_last_2s_sample_count", 3)
            .put("download_last_2s_sample_span_ms", 2_000L)
            .put("download_last_2s_window_ms", 2_000L)
            .put("idle_latency_ms", 25)
            .put("download_capacity_bps", 18_000_000)
            .put("download_capacity_mean_bps", 18_000_000L)
            .put("download_capacity_peak_bps", 19_700_000)
            .put("download_capacity_last_2s_bps", 19_500_000)
            .put("download_rpm", 100)
            .put("download_variation_pct", 2.0)
            .put("download_variation_status", "normal")
        val reason = PhoneProbeStagePolicy.networkQualityDecisionReason(result)
        org.junit.Assert.assertTrue(reason.contains("均值 18.00 Mbps"))
        assertTrue(reason.contains("稳态下载 19.50 Mbps"))
        org.junit.Assert.assertTrue(reason.contains("峰值 19.70 Mbps"))
        org.junit.Assert.assertTrue(reason.contains("最近2秒稳态均值 19.50 Mbps"))
    }

    @Test fun stableDownloadEarlyStopPassesWithoutUploadMetrics() {
        val result = org.json.JSONObject()
            .put("status", "measured")
            .put("download_capacity_mean_bps", 6_000_000L)
            .put("download_capacity_last_2s_bps", 6_000_000L)
            .put("download_last_2s_sample_count", 3)
            .put("download_last_2s_sample_span_ms", 2_000L)
            .put("download_last_2s_window_ms", 2_000L)
            .put("early_stop", true)
            .put("early_stop_reason", "download_throughput_stable")
            .put("idle_latency_ms", 28)
            .put("download_capacity_bps", 12_000_000)
            .put("download_rpm", 120)
        assertEquals(PhoneProbeStagePolicy.Gate.PASSED, PhoneProbeStagePolicy.networkQualityGate(result))
    }

    @Test fun downloadOnlyModePassesWithoutUploadMetrics() {
        val result = org.json.JSONObject()
            .put("status", "measured")
            .put("download_capacity_mean_bps", 6_000_000L)
            .put("download_capacity_last_2s_bps", 6_000_000L)
            .put("download_last_2s_sample_count", 3)
            .put("download_last_2s_sample_span_ms", 2_000L)
            .put("download_last_2s_window_ms", 2_000L)
            .put("early_stop", true)
            .put("early_stop_reason", "upload_phase_detected_download_only")
            .put("skip_upload", true)
            .put("idle_latency_ms", 35)
            .put("download_capacity_bps", 5_000_000)
            .put("download_rpm", 0)
            .put("upload_capacity", "未执行（仅下载模式）")
        assertEquals(PhoneProbeStagePolicy.Gate.PASSED, PhoneProbeStagePolicy.networkQualityGate(result))
    }

    @Test fun steadyThroughputAtFiveMbpsPassesEvenWhenWholeWindowMeanIsBelowFive() {
        val result = org.json.JSONObject()
            .put("status", "measured")
            .put("download_capacity_mean_bps", 6_000_000L)
            .put("download_capacity_last_2s_bps", 6_000_000L)
            .put("download_last_2s_sample_count", 3)
            .put("download_last_2s_sample_span_ms", 2_000L)
            .put("download_last_2s_window_ms", 2_000L)
            .put("idle_latency_ms", 1258)
            .put("download_capacity_bps", 4_650_000)
            .put("download_capacity_mean_bps", 4_650_000)
            .put("download_capacity_last_2s_bps", 6_850_000)
            .put("download_rpm", 0)
            .put("skip_upload", true)
        assertEquals(PhoneProbeStagePolicy.Gate.PASSED, PhoneProbeStagePolicy.networkQualityGate(result))
        val reason = PhoneProbeStagePolicy.networkQualityDecisionReason(result)
        org.junit.Assert.assertTrue(reason.contains("稳态下载 6.85 Mbps"))
    }

    @Test fun wholeWindowMeanBelowThreeMbpsCannotPassTheFiveMbpsGate() {
        val result = org.json.JSONObject()
            .put("status", "measured")
            .put("download_capacity_mean_bps", 6_000_000L)
            .put("download_capacity_last_2s_bps", 6_000_000L)
            .put("download_last_2s_sample_count", 3)
            .put("download_last_2s_sample_span_ms", 2_000L)
            .put("download_last_2s_window_ms", 2_000L)
            .put("idle_latency_ms", 800)
            .put("download_capacity_bps", 2_400_000)
            .put("download_capacity_mean_bps", 2_400_000)
            .put("download_capacity_last_2s_bps", 2_700_000)
            .put("download_rpm", 25)
            .put("skip_upload", true)
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED, PhoneProbeStagePolicy.networkQualityGate(result))
    }

    @Test fun steadyThroughputBetweenThreeAndFiveMbpsFailsWhenBelowThreshold() {
        val result = org.json.JSONObject()
            .put("status", "measured")
            .put("download_capacity_mean_bps", 6_000_000L)
            .put("download_capacity_last_2s_bps", 6_000_000L)
            .put("download_last_2s_sample_count", 3)
            .put("download_last_2s_sample_span_ms", 2_000L)
            .put("download_last_2s_window_ms", 2_000L)
            .put("idle_latency_ms", 800)
            .put("download_capacity_bps", 4_200_000)
            .put("download_capacity_mean_bps", 4_200_000)
            .put("download_capacity_last_2s_bps", 4_600_000)
            .put("download_rpm", 25)
            .put("skip_upload", true)
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED, PhoneProbeStagePolicy.networkQualityGate(result))
    }

    @Test fun completeWindowAtDownloadDeadlineIsARegularMeasuredPass() {
        val result = org.json.JSONObject()
            .put("status", "measured")
            .put("download_capacity_mean_bps", 6_000_000L)
            .put("download_capacity_last_2s_bps", 6_000_000L)
            .put("download_last_2s_sample_count", 3)
            .put("download_last_2s_sample_span_ms", 2_000L)
            .put("download_last_2s_window_ms", 2_000L)
            .put("early_stop", true)
            .put("early_stop_reason", "download_window_complete_at_deadline")
            .put("skip_upload", true)
            .put("idle_latency_ms", 1924)
            .put("download_capacity_bps", 127_600_000)
            .put("download_capacity_mean_bps", 127_600_000)
            .put("download_capacity_last_2s_bps", 127_600_000)
            .put("download_rpm", 100)

        assertEquals(PhoneProbeStagePolicy.Gate.PASSED, PhoneProbeStagePolicy.networkQualityGate(result))
        assertEquals(false, result.has("passed_by_timeout_degrade"))
    }

    @Test fun startupAndIncompleteDownloadBudgetTimeoutsRemainFailures() {
        val startup = org.json.JSONObject()
            .put("status", "failed")
            .put("early_stop_reason", "startup_phase_timeout")
        val download = org.json.JSONObject()
            .put("status", "incomplete")
            .put("early_stop_reason", "download_runtime_exceeded")
            .put("download_capacity_last_2s_bps", 4_900_000)

        assertEquals(PhoneProbeStagePolicy.Gate.FAILED, PhoneProbeStagePolicy.networkQualityGate(startup))
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED, PhoneProbeStagePolicy.networkQualityGate(download))
        assertTrue(PhoneProbeStagePolicy.networkQualityDecisionReason(startup).contains("startup_phase_timeout"))
        assertTrue(PhoneProbeStagePolicy.networkQualityDecisionReason(download).contains("download_runtime_exceeded"))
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
        val reason = PhoneProbeStagePolicy.networkQualityDecisionReason(incomplete)
        org.junit.Assert.assertTrue(reason.contains("未产生可用于判定的完整测量数据"))
        org.junit.Assert.assertTrue(reason.contains("max_runtime_exceeded"))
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
                org.json.JSONObject().put("status", "prefilter_failed").put("total_bytes", 10).put("steady_speed_bytes_per_sec", 700_000)),
            org.json.JSONObject().put("status", "prefilter_failed").put("download_prefilter",
                org.json.JSONObject().put("status", "prefilter_failed").put("total_bytes", 20).put("steady_speed_bytes_per_sec", 1_500_000)),
            org.json.JSONObject().put("status", "prefilter_failed").put("download_prefilter",
                org.json.JSONObject().put("status", "prefilter_failed").put("total_bytes", 30).put("steady_speed_bytes_per_sec", 3_500_000)),
            org.json.JSONObject().put("status", "prefilter_passed").put("download_prefilter",
                org.json.JSONObject().put("status", "prefilter_passed").put("total_bytes", 40).put("steady_speed_bytes_per_sec", 7_000_000)),
            org.json.JSONObject().put("status", "prefilter_passed").put("download_prefilter",
                org.json.JSONObject().put("status", "prefilter_passed").put("total_bytes", 50).put("steady_speed_bytes_per_sec", 12_000_000)),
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
            "[12:34:56] 预筛稳态速度区间分布：<1 MB/s: 1 | 1-3 MB/s: 1 | 3-5 MB/s: 1 | 5-10 MB/s: 1 | >=10 MB/s: 1"))
    }

    @Test fun downloadPrefilterConcurrencyIsFixedAtFour() {
        assertEquals(4, PhoneProbeStagePolicy.downloadPrefilterWorkers(536))
        assertEquals(4, PhoneProbeStagePolicy.downloadPrefilterWorkers(7))
        assertEquals(3, PhoneProbeStagePolicy.downloadPrefilterWorkers(3))
        assertEquals(0, PhoneProbeStagePolicy.downloadPrefilterWorkers(0))
    }

    @Test fun prefilterDistributionUsesStableTailSpeedWhenAvailable() {
        val rows = listOf(
            org.json.JSONObject().put("status", "prefilter_failed").put("download_prefilter",
                org.json.JSONObject().put("status", "prefilter_failed")
                    .put("total_bytes", 50_000_000).put("avg_speed_mbps", 40.0)
                    .put("steady_speed_bytes_per_sec", 2_000_000)),
            org.json.JSONObject().put("status", "prefilter_passed").put("download_prefilter",
                org.json.JSONObject().put("status", "prefilter_passed")
                    .put("total_bytes", 50_000_000).put("avg_speed_mbps", 16.0)
                    .put("steady_speed_bytes_per_sec", 4_000_000))
        )
        val summary = PhoneProbeStagePolicy.downloadPrefilterSummary(rows)
        assertEquals(1, summary.oneToThree)
        assertEquals(1, summary.threeToFive)
        assertEquals(1, summary.passed)
        assertEquals(1, summary.lowSpeedRejected)
    }

    @Test fun streamingWorkersNeverExceedTwenty() {
        assertEquals(20, PhoneProbeStagePolicy.streamingWorkers(200, 80))
        assertEquals(7, PhoneProbeStagePolicy.streamingWorkers(7, 80))
        assertEquals(3, PhoneProbeStagePolicy.streamingWorkers(30, 3))
        assertEquals(0, PhoneProbeStagePolicy.streamingWorkers(30, 0))
    }
}
