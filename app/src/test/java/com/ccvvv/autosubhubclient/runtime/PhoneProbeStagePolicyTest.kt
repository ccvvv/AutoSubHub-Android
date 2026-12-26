package com.ccvvv.autosubhubclient.runtime

import org.junit.Assert.assertEquals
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
            .put("status", "measured").put("idle_latency_ms", 25)
            .put("download_capacity_bps", 1_000_000).put("upload_capacity_bps", 500_000)
            .put("download_rpm", 100).put("upload_rpm", 80)
            .put("download_capacity_accuracy", "Medium").put("upload_capacity_accuracy", "Low")
            .put("download_rpm_accuracy", "High").put("upload_rpm_accuracy", "Medium")
        assertEquals(PhoneProbeStagePolicy.Gate.PASSED, PhoneProbeStagePolicy.networkQualityGate(valid))
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED,
            PhoneProbeStagePolicy.networkQualityGate(org.json.JSONObject().put("status", "error")))
        valid.put("upload_capacity_bps", 0)
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED, PhoneProbeStagePolicy.networkQualityGate(valid))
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

    @Test fun downloadPrefilterConcurrencyIsFixedAtTen() {
        assertEquals(10, PhoneProbeStagePolicy.downloadPrefilterWorkers(536))
        assertEquals(7, PhoneProbeStagePolicy.downloadPrefilterWorkers(7))
        assertEquals(0, PhoneProbeStagePolicy.downloadPrefilterWorkers(0))
    }

    @Test fun streamingWorkersNeverExceedTwenty() {
        assertEquals(20, PhoneProbeStagePolicy.streamingWorkers(200, 80))
        assertEquals(7, PhoneProbeStagePolicy.streamingWorkers(7, 80))
        assertEquals(3, PhoneProbeStagePolicy.streamingWorkers(30, 3))
        assertEquals(0, PhoneProbeStagePolicy.streamingWorkers(30, 0))
    }
}
