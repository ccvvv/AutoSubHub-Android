package com.ccvvv.autosubhubclient.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkQualitySamplingPolicyTest {
    @Test fun risingRampDoesNotQualifyForSixSampleEarlyStop() {
        val samplesMbps = listOf(2.6, 11.2, 15.5, 17.6, 18.6, 19.1)
        val samplesBps = samplesMbps.map { it * 1_000_000.0 }
        assertTrue(NetworkQualitySamplingPolicy.isStillRising(samplesBps))
    }

    @Test fun stablePlateauDoesNotCountAsAnUpwardTrend() {
        val samplesMbps = listOf(19.4, 19.5, 19.6, 19.4, 19.6, 19.5)
        val samplesBps = samplesMbps.map { it * 1_000_000.0 }
        assertFalse(NetworkQualitySamplingPolicy.isStillRising(samplesBps))
    }

    @Test fun fewerThanSixSamplesCannotProduceTrendDecision() {
        assertFalse(NetworkQualitySamplingPolicy.isStillRising(
            listOf(1_000_000.0, 2_000_000.0, 3_000_000.0, 4_000_000.0, 5_000_000.0)
        ))
    }

    @Test fun reportsMeanPeakAndLastTwoSecondMean() {
        val samples = listOf(2, 4, 6, 8, 10, 12).map { it * 1_000_000.0 }
        val times = (0L..5L).map { it * 1_000_000_000L }
        val metrics = NetworkQualitySamplingPolicy.metrics(samples, times)

        assertEquals(7_000_000L, metrics.meanBps)
        assertEquals(12_000_000L, metrics.peakBps)
        assertEquals(10_000_000L, metrics.last2sAverageBps)
    }

    @Test fun completeTwoSecondWindowNeedsThreeSamplesAcrossFullSpan() {
        val samples = listOf(127.0, 128.0, 127.6).map { it * 1_000_000.0 }
        val times = listOf(0L, 1_000L, 2_000L).map { it * 1_000_000L }
        val window = NetworkQualitySamplingPolicy.lastWindowMetrics(samples, times)

        assertEquals(127_533_333L, window.meanBps)
        assertEquals(3, window.sampleCount)
        assertEquals(2_000L, window.spanMs)
        assertTrue(window.isComplete)
    }

    @Test fun slightlyDelayedNativeSamplesCanCompleteMinimumTwoSecondObservation() {
        val samples = listOf(127.0, 128.0, 127.6).map { it * 1_000_000.0 }
        // Native output can arrive slightly later than the nominal one-second cadence.
        val times = listOf(0L, 1_100L, 2_200L).map { it * 1_000_000L }
        val window = NetworkQualitySamplingPolicy.lastWindowMetrics(samples, times)

        assertEquals(3, window.sampleCount)
        assertEquals(2_200L, window.spanMs)
        assertTrue(window.isComplete)
    }

    @Test fun steadyWindowUsesNewestSuffixAndDoesNotRequireExactTwoSecondBoundary() {
        val samples = (1..10).map { it * 1_000_000.0 }
        val times = (0L..9L).map { it * 1_100_000_000L }
        val window = NetworkQualitySamplingPolicy.lastWindowMetrics(samples, times)

        assertEquals(3, window.sampleCount)
        assertEquals(2_200L, window.spanMs)
        assertEquals(9_000_000L, window.meanBps)
        assertTrue(window.isComplete)
    }

    @Test fun twoSamplesCannotCompleteSteadyWindowEvenWhenTwoSecondsApart() {
        val samples = listOf(127.0, 128.0).map { it * 1_000_000.0 }
        val times = listOf(0L, 2_000L).map { it * 1_000_000L }
        val window = NetworkQualitySamplingPolicy.lastWindowMetrics(samples, times)

        assertEquals(2, window.sampleCount)
        assertFalse(window.isComplete)
    }

    @Test fun threeSamplesInsideShorterThanTwoSecondsCannotCompleteSteadyWindow() {
        val samples = listOf(127.0, 128.0, 127.6).map { it * 1_000_000.0 }
        val times = listOf(0L, 500L, 1_000L).map { it * 1_000_000L }
        val window = NetworkQualitySamplingPolicy.lastWindowMetrics(samples, times)

        assertEquals(3, window.sampleCount)
        assertEquals(1_000L, window.spanMs)
        assertFalse(window.isComplete)
    }

    @Test fun sampleLimitIsTen() {
        assertEquals(10, NetworkQualitySamplingPolicy.MAX_SAMPLES)
    }
}
