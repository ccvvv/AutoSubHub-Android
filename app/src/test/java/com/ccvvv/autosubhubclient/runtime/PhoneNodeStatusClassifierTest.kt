package com.ccvvv.autosubhubclient.runtime

import org.junit.Assert.assertEquals
import org.junit.Test

class PhoneNodeStatusClassifierTest {
    private val allTransportFailures = List(9) { "connection_failed" }
    private val threeApplicationsPassed = listOf(
        "passed", "passed", "passed", "timeout", "timeout",
        "timeout", "timeout", "timeout", "timeout"
    )

    @Test
    fun confirmedDeadRequiresNineAppFailuresTransferFailureAndControl() {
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
                downloadSpeedBps = 700000,
                exitIpStatus = "passed"
            )
        )
    }

    @Test
    fun threeApplicationsAndSuccessfulTransferCanPass() {
        assertEquals(
            "passed",
            PhoneNodeStatusClassifier.classify(
                applicationStatuses = threeApplicationsPassed,
                downloadStatus = "passed",
                controlNodeAvailable = true,
                downloadSpeedBps = 500000,
                exitIpStatus = "passed"
            )
        )
    }

    @Test
    fun failedFullTransferIsRetryableEvenWhenApplicationsPass() {
        assertEquals(
            "temporarily_failed",
            PhoneNodeStatusClassifier.classify(
                applicationStatuses = threeApplicationsPassed,
                downloadStatus = "timeout",
                controlNodeAvailable = true
            )
        )
    }

    @Test
    fun completedTransferBelow500KbPerSecondIsRejected() {
        assertEquals(
            "temporarily_failed",
            PhoneNodeStatusClassifier.classify(
                applicationStatuses = threeApplicationsPassed,
                downloadStatus = "passed",
                controlNodeAvailable = true,
                downloadSpeedBps = 499999,
                exitIpStatus = "passed"
            )
        )
    }

    @Test
    fun completedTransferAt500KbPerSecondCanPass() {
        assertEquals(
            "passed",
            PhoneNodeStatusClassifier.classify(
                applicationStatuses = threeApplicationsPassed,
                downloadStatus = "passed",
                controlNodeAvailable = true,
                downloadSpeedBps = 500000,
                exitIpStatus = "passed"
            )
        )
    }

    @Test
    fun applicationAndDownloadSuccessWithoutExitIpCannotPass() {
        assertEquals(
            "insufficient_data",
            PhoneNodeStatusClassifier.classify(
                applicationStatuses = threeApplicationsPassed,
                downloadStatus = "passed",
                controlNodeAvailable = true,
                downloadSpeedBps = 600000
            )
        )
    }

    @Test
    fun successfulDownloadWithoutMeasuredSpeedIsInsufficientData() {
        assertEquals(
            "insufficient_data",
            PhoneNodeStatusClassifier.classify(
                applicationStatuses = threeApplicationsPassed,
                downloadStatus = "passed",
                controlNodeAvailable = false,
                exitIpStatus = "passed"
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
