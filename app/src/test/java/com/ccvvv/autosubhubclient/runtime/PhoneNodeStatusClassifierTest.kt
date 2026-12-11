package com.ccvvv.autosubhubclient.runtime

import org.junit.Assert.assertEquals
import org.junit.Test

class PhoneNodeStatusClassifierTest {
    private val allTransportFailures = List(9) { "connection_failed" }

    @Test
    fun confirmedDeadRequiresTwoDelayRoundsNineAppFailuresTransferFailureAndControl() {
        assertEquals(
            "confirmed_dead",
            PhoneNodeStatusClassifier.classify(
                delayTransportFailureCounts = listOf(5, 5),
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
                delayTransportFailureCounts = listOf(5, 5),
                applicationStatuses = allTransportFailures,
                downloadStatus = "timeout",
                controlNodeAvailable = false
            )
        )
    }

    @Test
    fun oneDelayRoundCannotConfirmDeath() {
        assertEquals(
            "temporarily_failed",
            PhoneNodeStatusClassifier.classify(
                delayTransportFailureCounts = listOf(5),
                applicationStatuses = allTransportFailures,
                downloadStatus = "timeout",
                controlNodeAvailable = true
            )
        )
    }

    @Test
    fun httpRestrictionPreventsDeadClassification() {
        val statuses = allTransportFailures.toMutableList().apply { this[0] = "service_restricted" }
        assertEquals(
            "service_restricted",
            PhoneNodeStatusClassifier.classify(
                delayTransportFailureCounts = listOf(5, 5),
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
                delayTransportFailureCounts = listOf(0),
                applicationStatuses = statuses,
                downloadStatus = "passed",
                controlNodeAvailable = false
            )
        )
    }

    @Test
    fun fiveApplicationsButFailedFullTransferIsRetryable() {
        val statuses = List(5) { "passed" } + List(4) { "connection_failed" }
        assertEquals(
            "temporarily_failed",
            PhoneNodeStatusClassifier.classify(
                delayTransportFailureCounts = listOf(0),
                applicationStatuses = statuses,
                downloadStatus = "timeout",
                controlNodeAvailable = true
            )
        )
    }

    @Test
    fun completedTransferBelow500KbPerSecondIsRejected() {
        val statuses = List(5) { "passed" } + List(4) { "timeout" }
        assertEquals(
            "temporarily_failed",
            PhoneNodeStatusClassifier.classify(
                delayTransportFailureCounts = listOf(0),
                applicationStatuses = statuses,
                downloadStatus = "passed",
                controlNodeAvailable = true,
                downloadSpeedBps = 499999,
                exitIpStatus = "passed"
            )
        )
    }

    @Test
    fun completedTransferAtMinimumSpeedCanPass() {
        val statuses = List(5) { "passed" } + List(4) { "timeout" }
        assertEquals(
            "passed",
            PhoneNodeStatusClassifier.classify(
                delayTransportFailureCounts = listOf(0),
                applicationStatuses = statuses,
                downloadStatus = "passed",
                controlNodeAvailable = true,
                downloadSpeedBps = 500000,
                exitIpStatus = "passed"
            )
        )
    }

    @Test
    fun applicationAndDownloadSuccessWithoutExitIpCannotPass() {
        val statuses = List(5) { "passed" } + List(4) { "timeout" }
        assertEquals(
            "insufficient_data",
            PhoneNodeStatusClassifier.classify(
                delayTransportFailureCounts = listOf(0),
                applicationStatuses = statuses,
                downloadStatus = "passed",
                controlNodeAvailable = true,
                downloadSpeedBps = 300000
            )
        )
    }

    @Test
    fun fiveApplicationsAndTransferWithoutMeasuredSpeedAreInsufficientData() {
        val statuses = List(5) { "passed" } + List(4) { "timeout" }
        assertEquals(
            "insufficient_data",
            PhoneNodeStatusClassifier.classify(
                delayTransportFailureCounts = listOf(5, 5),
                applicationStatuses = statuses,
                downloadStatus = "passed",
                controlNodeAvailable = false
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
