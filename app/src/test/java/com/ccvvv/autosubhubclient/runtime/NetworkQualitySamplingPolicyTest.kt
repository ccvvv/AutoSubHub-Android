package com.ccvvv.autosubhubclient.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkQualitySamplingPolicyTest {
    @Test fun averageUsesExactlyTheLastThreeValidOutputsIncludingStartupSamples() {
        val samples = listOf(2.0, 4.0, 6.0, 8.0, 10.0).map { it * 1_000_000.0 }
        val times = listOf(0L, 100L, 250L, 700L, 900L).map { it * 1_000_000L }
        val metrics = NetworkQualitySamplingPolicy.metrics(samples, times, downloadPhaseAtNanos = 0L)
        assertEquals(6_000_000L, metrics.meanBps)
        assertEquals(10_000_000L, metrics.peakBps)
        assertEquals(8_000_000L, metrics.last3SamplesAverageBps)
        assertEquals(3, metrics.steadySampleCount)
        assertEquals(650L, metrics.steadyObservationMs)
        assertEquals(0, metrics.warmupSamplesExcluded)
        assertEquals(listOf(6.0, 8.0, 10.0).map { it * 1_000_000.0 }, metrics.steadySamplesBps)
    }

    @Test fun doesNotCalculateVerdictWithFewerThanThreeValidOutputs() {
        val samples = listOf(8.0, 10.0).map { it * 1_000_000.0 }
        val times = listOf(0L, 100_000_000L)
        val metrics = NetworkQualitySamplingPolicy.metrics(samples, times)
        assertEquals(0L, metrics.last3SamplesAverageBps)
        assertEquals(2, metrics.steadySampleCount)
    }

    @Test fun keepsTheLastThreeEvenWhenTheDownloadRunsForManySamples() {
        val samples = (1..200).map { it * 1_000_000.0 }
        val times = (0L until samples.size).map { it * 50_000_000L }
        val metrics = NetworkQualitySamplingPolicy.metrics(samples, times)
        assertEquals(199_000_000L, metrics.last3SamplesAverageBps)
        assertEquals(listOf(198.0, 199.0, 200.0).map { it * 1_000_000.0 }, metrics.steadySamplesBps)
        assertEquals(200, samples.size)
    }

    @Test fun variationIsDiagnosticAndDoesNotAlterLastThreeSampleMean() {
        val samples = listOf(20.0, 5.0, 19.0, 4.0, 18.0).map { it * 1_000_000.0 }
        val times = (0L until samples.size).map { it * 100_000_000L }
        val metrics = NetworkQualitySamplingPolicy.metrics(samples, times)
        val stability = NetworkQualitySamplingPolicy.stability(samples, times, 3, 15.0)
        assertEquals(13_666_667L, metrics.last3SamplesAverageBps)
        assertFalse(stability.stable)
        assertTrue(stability.variationPct > 15.0)
    }
}
