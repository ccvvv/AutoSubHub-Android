package com.ccvvv.autosubhubclient.runtime

import org.junit.Assert.assertEquals
import org.junit.Test

class PhoneNodeStatusClassifierTest {
    private val allTransportFailures = List(9) { "connection_failed" }

    @Test
    fun confirmedDeadUsesApplicationAndTransferFailuresWithoutDelayEvidence() {
        assertEquals(
            "confirmed_dead",
            PhoneNodeStatusClassifier.classify(
                applicationStatuses = allTransportFailures,
                downloadStatus = "timeout",
                controlNodeAvailable = true
            )
        )
    }

    @Test
    fun noControlNodeMeansInsufficientDataRatherThanDeletion() {
        assertEquals(
            "insufficient_data",
            PhoneNodeStatusClassifier.classify(
                applicationStatuses = allTransportFailures,
                downloadStatus = "timeout",
                controlNodeAvailable = false
            )
        )
    }

    @Test
    fun httpRestrictionPreventsDeadClassification() {
        val statuses = allTransportFailures.toMutableList().apply { this[0] = "service_restricted" }
        assertEquals(
            "service_restricted",
            PhoneNodeStatusClassifier.classify(
                applicationStatuses = statuses,
                downloadStatus = "timeout",
                controlNodeAvailable = true
            )
        )
    }

    @Test
    fun twoApplicationsAndSuccessfulTransferAreServiceRestricted() {
        val statuses = listOf("passed", "passed") + List(7) { "connection_failed" }
        assertEquals(
            "service_restricted",
            PhoneNodeStatusClassifier.classify(
                applicationStatuses = statuses,
                downloadStatus = "passed",
                controlNodeAvailable = false,
                downloadSpeedBps = 700000
            )
        )
    }

    @Test
    fun threeApplicationsAndFastTransferCanPassWithoutDelayEvidence() {
        val statuses = List(3) { "passed" } + List(6) { "timeout" }
        assertEquals(
            "passed",
            PhoneNodeStatusClassifier.classify(
                applicationStatuses = statuses,
                downloadStatus = "passed",
                controlNodeAvailable = true,
                downloadSpeedBps = 500000,
                exitIpStatus = "passed"
            )
        )
    }

    @Test
    fun completedTransferBelowFiveHundredKilobytesPerSecondIsRejected() {
        val statuses = List(3) { "passed" } + List(6) { "timeout" }
        assertEquals(
            "temporarily_failed",
            PhoneNodeStatusClassifier.classify(
                applicationStatuses = statuses,
                downloadStatus = "passed",
                controlNodeAvailable = true,
                downloadSpeedBps = 499999,
                exitIpStatus = "passed"
            )
        )
    }

    @Test
    fun successfulTransferWithoutMeasuredSpeedIsInsufficientData() {
        val statuses = List(3) { "passed" } + List(6) { "timeout" }
        assertEquals(
            "insufficient_data",
            PhoneNodeStatusClassifier.classify(
                applicationStatuses = statuses,
                downloadStatus = "passed",
                controlNodeAvailable = true,
                exitIpStatus = "passed"
            )
        )
    }

    @Test
    fun applicationAndDownloadSuccessWithoutExitIpCannotPass() {
        val statuses = List(3) { "passed" } + List(6) { "timeout" }
        assertEquals(
            "insufficient_data",
            PhoneNodeStatusClassifier.classify(
                applicationStatuses = statuses,
                downloadStatus = "passed",
                controlNodeAvailable = true,
                downloadSpeedBps = 700000
            )
        )
    }

    @Test
    fun transientTransportFailuresAreRetryable() {
        listOf("timeout", "dns_failed", "tls_failed", "connection_failed", "incomplete")
            .forEach { assertEquals(true, PhoneProbeRetryPolicy.shouldRetry(it)) }
    }

    @Test
    fun targetRejectionsAndInternalErrorsAreNotRetried() {
        listOf("service_restricted", "http_rejected", "test_error", "invalid_delay")
            .forEach { assertEquals(false, PhoneProbeRetryPolicy.shouldRetry(it)) }
    }
}
