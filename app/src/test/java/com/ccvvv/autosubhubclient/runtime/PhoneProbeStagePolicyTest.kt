package com.ccvvv.autosubhubclient.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneProbeStagePolicyTest {
    @Test fun failedStageStopsThePipeline() {
        assertEquals(null, PhoneProbeStagePolicy.nextStage(
            PhoneProbeStagePolicy.Stage.TCP, PhoneProbeStagePolicy.Gate.FAILED))
        assertEquals(null, PhoneProbeStagePolicy.nextStage(
            PhoneProbeStagePolicy.Stage.MIHOMO_DELAY, PhoneProbeStagePolicy.Gate.FAILED))
        assertEquals(null, PhoneProbeStagePolicy.nextStage(
            PhoneProbeStagePolicy.Stage.APPLICATIONS_AND_DOWNLOAD, PhoneProbeStagePolicy.Gate.FAILED))
    }

    @Test fun tcpNotApplicableStillRequiresMihomoToProveConnectivity() {
        assertEquals(PhoneProbeStagePolicy.Stage.MIHOMO_DELAY,
            PhoneProbeStagePolicy.nextStage(PhoneProbeStagePolicy.Stage.TCP,
                PhoneProbeStagePolicy.Gate.NOT_APPLICABLE))
    }

    @Test fun delayRequiresAtLeastOneAddress() {
        assertEquals(PhoneProbeStagePolicy.Gate.PASSED, PhoneProbeStagePolicy.delayGate(1))
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED, PhoneProbeStagePolicy.delayGate(0))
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

    @Test fun downloadSamplingRejectsClearlySlowNodesWithoutRecheck() {
        assertEquals(PhoneProbeStagePolicy.DownloadSamplingDecision.REJECT,
            PhoneProbeStagePolicy.downloadSamplingDecision(449999, 500000))
    }

    @Test fun downloadSamplingAcceptsClearlyFastNodesWithoutRecheck() {
        assertEquals(PhoneProbeStagePolicy.DownloadSamplingDecision.ACCEPT,
            PhoneProbeStagePolicy.downloadSamplingDecision(550001, 500000))
    }

    @Test fun downloadSamplingRechecksTheTenPercentBoundaryBand() {
        assertEquals(PhoneProbeStagePolicy.DownloadSamplingDecision.RECHECK,
            PhoneProbeStagePolicy.downloadSamplingDecision(450000, 500000))
        assertEquals(PhoneProbeStagePolicy.DownloadSamplingDecision.RECHECK,
            PhoneProbeStagePolicy.downloadSamplingDecision(550000, 500000))
    }

    @Test fun streamingRequiresAtLeastOneConfirmedUnlock() {
        assertEquals(PhoneProbeStagePolicy.Gate.PASSED, PhoneProbeStagePolicy.streamingGate(1))
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED, PhoneProbeStagePolicy.streamingGate(0))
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

    @Test fun streamingWorkersNeverExceedTwentyFour() {
        assertEquals(24, PhoneProbeStagePolicy.streamingWorkers(200, 80))
        assertEquals(7, PhoneProbeStagePolicy.streamingWorkers(7, 80))
        assertEquals(3, PhoneProbeStagePolicy.streamingWorkers(30, 3))
        assertEquals(0, PhoneProbeStagePolicy.streamingWorkers(30, 0))
    }
}
