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
    fun threeApplicationsAndCompleteTransferPass() {
        val statuses = listOf("passed", "passed", "passed") + List(6) { "timeout" }
        assertEquals(
            "passed",
            PhoneNodeStatusClassifier.classify(
                delayTransportFailureCounts = listOf(5, 5),
                applicationStatuses = statuses,
                downloadStatus = "passed",
                controlNodeAvailable = false
            )
        )
    }
}
