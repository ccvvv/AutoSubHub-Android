package com.ccvvv.autosubhubclient.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkQualitySamplingPolicyTest {
    @Test fun fullRunRampUpDoesNotInvalidateAStableThreeSecondTail() {
        val samplesMbps = listOf(2.6, 11.2, 15.5, 19.4, 19.5, 19.6, 19.4, 19.5)
        val samples = samplesMbps.map { it * 1_000_000.0 }
        val times = (0L until samples.size).map { it * 1_000_000_000L }
        val stability = NetworkQualitySamplingPolicy.stability(samples, times, 3, 15.0)
        assertTrue(stability.stable)
        assertEquals(4, stability.windowSamples)
        assertEquals(3000L, stability.observationMs)
    }

    @Test fun aStableTailCanPassAfterHighEarlierVariation() {
        val samplesMbps = listOf(4.0, 25.0, 8.0, 19.4, 19.5, 19.6, 19.4)
        val samples = samplesMbps.map { it * 1_000_000.0 }
        val times = (0L until samples.size).map { it * 1_000_000_000L }
        assertTrue(NetworkQualitySamplingPolicy.stability(samples, times, 3, 15.0).stable)
    }

    @Test fun aTailWithVariationAboveFifteenPercentDoesNotPassYet() {
        val samples = listOf(12.0, 19.0, 20.0, 24.0).map { it * 1_000_000.0 }
        val times = (0L..3L).map { it * 1_000_000_000L }
        val stability = NetworkQualitySamplingPolicy.stability(samples, times, 3, 15.0)
        assertFalse(stability.stable)
        assertTrue(stability.variationPct > 15.0)
    }
    @Test fun aTailWithMoreThanFifteenPercentDropDoesNotPass() {
        val samples = listOf(20.0, 20.1, 19.9, 16.0).map { it * 1_000_000.0 }
        val times = (0L..3L).map { it * 1_000_000_000L }
        val stability = NetworkQualitySamplingPolicy.stability(samples, times, 3, 15.0)
        assertFalse(stability.stable)
        assertTrue(stability.dropFromPeakPct > 15.0)
    }

    @Test fun fewerThanFourSamplesOrLessThanThreeSecondsCannotPass() {
        val samples = listOf(20.0, 20.0, 20.0).map { it * 1_000_000.0 }
        val times = listOf(0L, 1_000_000_000L, 2_000_000_000L)
        assertFalse(NetworkQualitySamplingPolicy.stability(samples, times, 3, 15.0).stable)
        val fourSamples = List(4) { 20_000_000.0 }
        val shortTimes = listOf(0L, 900_000_000L, 1_800_000_000L, 2_700_000_000L)
        assertFalse(NetworkQualitySamplingPolicy.stability(fourSamples, shortTimes, 3, 15.0).stable)
    }

    @Test fun reportsMeanPeakAndLastTwoSecondMean() {
        val samples = listOf(2, 4, 6, 8, 10, 12).map { it * 1_000_000.0 }
        val times = (0L..5L).map { it * 1_000_000_000L }
        val metrics = NetworkQualitySamplingPolicy.metrics(samples, times)

        assertEquals(7_000_000L, metrics.meanBps)
        assertEquals(12_000_000L, metrics.peakBps)
        assertEquals(10_000_000L, metrics.last2sAverageBps)
        assertEquals(3, metrics.steadySampleCount)
        assertEquals(2000L, metrics.steadyObservationMs)
        assertEquals(2, metrics.warmupSamplesExcluded)
    }

    @Test fun sampleLimitIsTen() {
        assertEquals(10, NetworkQualitySamplingPolicy.MAX_SAMPLES)
    }
    @Test fun steadyWindowExcludesTheFirstTwoWarmupSamples() {
        val samples = listOf(0.5, 1.0, 10.0, 12.0, 14.0, 16.0, 18.0).map { it * 1_000_000.0 }
        val times = (0L until samples.size).map { it * 1_000_000_000L }
        val metrics = NetworkQualitySamplingPolicy.metrics(samples, times)
        assertEquals(10_214_286L, metrics.meanBps)
        assertEquals(18_000_000L, metrics.peakBps)
        assertEquals(16_000_000L, metrics.last2sAverageBps)
        assertEquals(3, metrics.steadySampleCount)
        assertEquals(2000L, metrics.steadyObservationMs)
        assertEquals(listOf(14.0, 16.0, 18.0).map { it * 1_000_000.0 }, metrics.steadySamplesBps)
        assertEquals(listOf(4000L, 5000L, 6000L), metrics.steadySampleOffsetsMs)
    }

    @Test fun insufficientPostWarmupWindowDoesNotProduceSteadyMean() {
        val samples = listOf(1.0, 2.0, 10.0, 12.0).map { it * 1_000_000.0 }
        val times = (0L until samples.size).map { it * 1_000_000_000L }
        val metrics = NetworkQualitySamplingPolicy.metrics(samples, times)
        assertEquals(0L, metrics.last2sAverageBps)
        assertEquals(2, metrics.steadySampleCount)
        assertEquals(1000L, metrics.steadyObservationMs)
    }

}
