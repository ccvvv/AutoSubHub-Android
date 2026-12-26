package com.ccvvv.autosubhubclient.runtime

import org.junit.Assert.*
import org.junit.Test

class NetworkQualityDownloadConfirmationTest {
    private fun subject() = NetworkQualityDownloadConfirmation(0L, 100_000.0, 2_000L, 3_000L, 500L)

    @Test fun firstSampleAtOneSecondConfirmsAtThreeSeconds() {
        val state = subject()
        assertFalse(state.onSample(4_700_000.0, 1_000L).confirmed)
        assertFalse(state.onSample(16_100_000.0, 2_000L).confirmed)
        val result = state.onSample(18_800_000.0, 3_000L)
        assertTrue(result.confirmed)
        assertEquals(1_000L, result.qualifyingSinceMs)
        assertEquals(3_000L, result.confirmedAtMs)
    }

    @Test fun belowThresholdResetsContinuousWindow() {
        val state = subject()
        state.onSample(1_000_000.0, 1_000L)
        state.onSample(50_000.0, 2_000L)
        state.onSample(1_000_000.0, 2_500L)
        assertFalse(state.onSample(1_000_000.0, 4_000L).confirmed)
        assertTrue(state.onSample(1_000_000.0, 4_500L).confirmed)
    }

    @Test fun initialNoDownloadDeadlineHasSchedulingGrace() {
        val state = subject()
        assertFalse(state.evaluateTimeout(3_000L).failed)
        assertFalse(state.evaluateTimeout(3_500L).failed)
        val result = state.evaluateTimeout(3_501L)
        assertTrue(result.failed)
        assertEquals("no_valid_download_sample", result.reason)
    }

    @Test fun delayedSampleCanStartConfirmationDuringGrace() {
        val state = subject()
        assertFalse(state.evaluateTimeout(3_400L).failed)
        state.onSample(11_250_000.0, 3_400L)
        assertFalse(state.evaluateTimeout(5_399L).failed)
        assertTrue(state.onSample(11_250_000.0, 5_400L).confirmed)
    }

    @Test fun firstSampleAtThreeSecondBoundaryGetsConfirmationWindow() {
        val state = subject()
        state.onSample(200_000.0, 3_000L)
        assertFalse(state.evaluateTimeout(3_000L).failed)
        assertFalse(state.evaluateTimeout(5_499L).failed)
        assertFalse(state.evaluateTimeout(5_500L).failed)
        assertEquals("download_confirmation_timeout", state.evaluateTimeout(5_501L).reason)
    }

    @Test fun sampleConfirmingAtDurationBoundaryWins() {
        val state = subject()
        state.onSample(200_000.0, 3_000L)
        assertTrue(state.onSample(200_000.0, 5_000L).confirmed)
        assertFalse(state.evaluateTimeout(5_500L).failed)
    }
}