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

    @Test fun aCompleteTailWithVariationAboveFifteenPercentIsStillComplete() {
        val samples = listOf(12.0, 19.0, 20.0, 24.0).map { it * 1_000_000.0 }
        val times = (0L..3L).map { it * 1_000_000_000L }
        val stability = NetworkQualitySamplingPolicy.stability(samples, times, 3, 15.0)
        assertTrue(stability.stable)
        assertTrue(stability.variationPct > 15.0)
    }
    @Test fun aCompleteTailWithLargeDropIsStillComplete() {
        val samples = listOf(20.0, 20.1, 19.9, 16.0).map { it * 1_000_000.0 }
        val times = (0L..3L).map { it * 1_000_000_000L }
        val stability = NetworkQualitySamplingPolicy.stability(samples, times, 3, 15.0)
        assertTrue(stability.stable)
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

    @Test fun reportsWholeRunMeanPeakAndThreeSecondSteadyMean() {
        val samples = listOf(2, 4, 6, 8, 10, 12).map { it * 1_000_000.0 }
        val times = (0L..5L).map { it * 1_000_000_000L }
        val metrics = NetworkQualitySamplingPolicy.metrics(samples, times)

        assertEquals(7_000_000L, metrics.meanBps)
        assertEquals(12_000_000L, metrics.peakBps)
        assertEquals(9_000_000L, metrics.last3sAverageBps)
        assertEquals(4, metrics.last3sSampleCount)
        assertEquals(3000L, metrics.last3sObservationMs)
        assertTrue(metrics.last3sComplete)
        assertEquals(10_000_000L, metrics.last2sAverageBps)
    }

    @Test fun firstThreeSecondsAreExcludedBeforeBuildingSteadyWindow() {
        val samples = listOf(0.5, 0.8, 1.0, 10.0, 10.0, 10.0, 10.0).map { it * 1_000_000.0 }
        val times = (0L..6L).map { it * 1_000_000_000L }
        val metrics = NetworkQualitySamplingPolicy.metrics(
            samples, times, ignoreBeforeNanos = 3_000_000_000L
        )
        assertEquals(10_000_000L, metrics.last3sAverageBps)
        assertEquals(4, metrics.last3sSampleCount)
        assertEquals(3_000L, metrics.last3sObservationMs)
        assertTrue(metrics.last3sComplete)
    }

    @Test fun incompleteSteadyWindowDoesNotFallbackToWholeRunMean() {
        val samples = listOf(30.0, 30.0, 30.0, 30.0, 1.0, 1.0).map { it * 1_000_000.0 }
        val times = (0L..5L).map { it * 1_000_000_000L }
        val metrics = NetworkQualitySamplingPolicy.metrics(
            samples, times, ignoreBeforeNanos = 3_000_000_000L
        )
        assertEquals(20_333_333L, metrics.meanBps)
        assertEquals(0L, metrics.last3sAverageBps)
        assertFalse(metrics.last3sComplete)
    }

    @Test fun sampleBufferAllowsContinuedSamplingBeyondTenSamples() {
        assertTrue(NetworkQualitySamplingPolicy.MAX_SAMPLES > 10)
    }
}
