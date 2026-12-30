package com.ccvvv.autosubhubclient.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkQualitySamplingPolicyTest {
    @Test fun stableThreeSecondTailIsRecognizedForDiagnostics() {
        val samples = listOf(2.6, 11.2, 15.5, 19.4, 19.5, 19.6, 19.4, 19.5).map { it * 1_000_000.0 }
        val times = (0L until samples.size).map { it * 1_000_000_000L }
        val stability = NetworkQualitySamplingPolicy.stability(samples, times, 3, 15.0)
        assertTrue(stability.stable)
        assertEquals(4, stability.windowSamples)
        assertEquals(3000L, stability.observationMs)
    }

    @Test fun stabilityIgnoresSamplesFromTheFirstThreeSeconds() {
        val samples = listOf(1.0, 30.0, 2.0, 19.4, 19.5, 19.6, 19.4).map { it * 1_000_000.0 }
        val times = (0L until samples.size).map { it * 1_000_000_000L }
        val stability = NetworkQualitySamplingPolicy.stability(
            samples, times, 3, 15.0, ignoreBeforeNanos = 3_000_000_000L
        )
        assertTrue(stability.stable)
        assertEquals(4, stability.windowSamples)
    }

    @Test fun variationAboveFifteenPercentIsOnlyDiagnostic() {
        val samples = listOf(12.0, 19.0, 20.0, 24.0).map { it * 1_000_000.0 }
        val times = (0L..3L).map { it * 1_000_000_000L }
        val stability = NetworkQualitySamplingPolicy.stability(samples, times, 3, 15.0)
        assertFalse(stability.stable)
        assertTrue(stability.variationPct > 15.0)
    }

    @Test fun reportsMeanPeakAndLastThreeSecondMean() {
        val samples = (2..14 step 2).map { it * 1_000_000.0 }
        val times = (0L..6L).map { it * 1_000_000_000L }
        val metrics = NetworkQualitySamplingPolicy.metrics(samples, times, downloadPhaseAtNanos = 0L)

        assertEquals(8_000_000L, metrics.meanBps)
        assertEquals(14_000_000L, metrics.peakBps)
        assertEquals(11_000_000L, metrics.last3sAverageBps)
        assertEquals(4, metrics.steadySampleCount)
        assertEquals(3000L, metrics.steadyObservationMs)
        assertEquals(3, metrics.warmupSamplesExcluded)
    }

    @Test fun steadyWindowExcludesTheFirstThreeSecondsByElapsedTime() {
        val samples = listOf(0.5, 1.0, 2.0, 10.0, 12.0, 14.0, 16.0, 18.0).map { it * 1_000_000.0 }
        val times = (0L until samples.size).map { it * 1_000_000_000L }
        val metrics = NetworkQualitySamplingPolicy.metrics(samples, times, downloadPhaseAtNanos = 0L)

        assertEquals(10_000_000L, metrics.meanBps)
        assertEquals(18_000_000L, metrics.peakBps)
        assertEquals(15_000_000L, metrics.last3sAverageBps)
        assertEquals(4, metrics.steadySampleCount)
        assertEquals(3000L, metrics.steadyObservationMs)
        assertEquals(3, metrics.warmupSamplesExcluded)
        assertEquals(listOf(12.0, 14.0, 16.0, 18.0).map { it * 1_000_000.0 }, metrics.steadySamplesBps)
        assertEquals(listOf(4000L, 5000L, 6000L, 7000L), metrics.steadySampleOffsetsMs)
    }

    @Test fun incompletePostRampWindowNeverProducesASteadyMean() {
        val samples = listOf(1.0, 2.0, 3.0, 10.0, 12.0).map { it * 1_000_000.0 }
        val times = (0L until samples.size).map { it * 1_000_000_000L }
        val metrics = NetworkQualitySamplingPolicy.metrics(samples, times, downloadPhaseAtNanos = 0L)
        assertEquals(0L, metrics.last3sAverageBps)
        assertEquals(2, metrics.steadySampleCount)
        assertEquals(1000L, metrics.steadyObservationMs)
    }

    @Test fun sampleBufferRetainsOneHundredTwentyRecentSamples() {
        assertEquals(120, NetworkQualitySamplingPolicy.MAX_SAMPLES)
    }
}
