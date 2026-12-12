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

    @Test fun delayRetriesOnlyWhenFirstRoundHasNoPassingAddress() {
        assertTrue(PhoneProbeStagePolicy.shouldRetryDelay(0))
        assertFalse(PhoneProbeStagePolicy.shouldRetryDelay(1))
        assertFalse(PhoneProbeStagePolicy.shouldRetryDelay(5))
    }

    @Test fun mihomoDelayHttpErrorsDistinguishTimeoutFromOtherFailures() {
        assertEquals("node_timeout_or_unreachable",
            PhoneProbeStagePolicy.classifyDelayHttpStatus(504))
        assertEquals("node_timeout_or_unreachable",
            PhoneProbeStagePolicy.classifyDelayHttpStatus(408))
        assertEquals("delay_test_failed",
            PhoneProbeStagePolicy.classifyDelayHttpStatus(503))
        assertEquals("url_test_failed",
            PhoneProbeStagePolicy.classifyDelayHttpStatus(403))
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

    @Test fun downloadGateRequires500KbPerSecond() {
        assertEquals(PhoneProbeStagePolicy.Gate.PASSED,
            PhoneProbeStagePolicy.downloadGate("passed", 500000L, 500000L))
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED,
            PhoneProbeStagePolicy.downloadGate("passed", 499999L, 500000L))
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED,
            PhoneProbeStagePolicy.downloadGate("failed", 900000L, 500000L))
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
