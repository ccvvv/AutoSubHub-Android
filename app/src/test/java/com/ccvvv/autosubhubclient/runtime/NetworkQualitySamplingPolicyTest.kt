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

    @Test fun finalRpmUsesOnlyLastTwoSecondsAndIgnoresStartupSamples() {
        val observations = listOf(
            NetworkQualitySamplingPolicy.RpmObservation(1_000_000_000L, 400),
            NetworkQualitySamplingPolicy.RpmObservation(8_000_000_000L, 75),
            NetworkQualitySamplingPolicy.RpmObservation(9_500_000_000L, 42)
        )
        assertEquals(42, NetworkQualitySamplingPolicy.lastRpmInWindow(observations, 10_000_000_000L))
        assertEquals(0, NetworkQualitySamplingPolicy.lastRpmInWindow(observations, 12_000_000_000L))
    }

    @Test fun zeroIsAValidFinalRpmObservationAndMissingIsZero() {
        val observations = listOf(
            NetworkQualitySamplingPolicy.RpmObservation(9_000_000_000L, 80),
            NetworkQualitySamplingPolicy.RpmObservation(10_000_000_000L, 0)
        )
        assertEquals(0, NetworkQualitySamplingPolicy.lastRpmInWindow(observations, 10_000_000_000L))
        assertEquals(0, NetworkQualitySamplingPolicy.lastRpmInWindow(emptyList(), 10_000_000_000L))
    }

    @Test fun sampleLimitIsTen() {
        assertEquals(10, NetworkQualitySamplingPolicy.MAX_SAMPLES)
    }
}
