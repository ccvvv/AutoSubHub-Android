package com.ccvvv.autosubhubclient.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadPrefilterTest {
    private fun runAtRate(mbps: Double): DownloadPrefilter.Result {
        var now = 0L
        return DownloadPrefilter.measure(
            fetch = { remainingMs, remainingBytes ->
                val maxBytes = (mbps * 1_000_000.0 / 8.0 * remainingMs / 1000.0).toLong()
                val bytes = minOf(remainingBytes, maxBytes)
                val elapsed = if (bytes >= remainingBytes) {
                    kotlin.math.ceil(remainingBytes * 8.0 / mbps / 1_000.0).toLong()
                } else remainingMs
                now += elapsed.coerceAtLeast(1L)
                bytes
            },
            nowMs = { now }
        )
    }

    @Test fun fortyMbpsNodeStopsAfterFiveMillionBytesAndOneSecond() {
        val result = runAtRate(40.0)
        assertEquals("prefilter_passed", result.status)
        assertEquals(5_000_000L, result.totalBytes)
        assertTrue(result.elapsedMs >= 1_000L)
        assertTrue(result.elapsedMs <= 1_010L)
        assertEquals(40.0, result.avgSpeedMbps, 0.5)
    }

    @Test fun thirtyEightMbpsNodeRunsFullThreeSecondsAndFails() {
        val result = runAtRate(38.0)
        assertEquals("prefilter_failed", result.status)
        assertEquals(3_000L, result.elapsedMs)
        assertEquals(38.0, result.avgSpeedMbps, 0.5)
    }

    @Test fun eightyMbpsNodeStopsAfterMinimumOneSecondAndPasses() {
        val result = runAtRate(80.0)
        assertEquals("prefilter_passed", result.status)
        assertTrue(result.totalBytes >= 10_000_000L)
        assertTrue(result.elapsedMs >= 1_000L)
        assertTrue(result.elapsedMs <= 1_010L)
        assertEquals(80.0, result.avgSpeedMbps, 0.5)
    }

    @Test fun twentyMbpsNodeRunsFullThreeSecondsAndFails() {
        val result = runAtRate(20.0)
        assertEquals("prefilter_failed", result.status)
        assertEquals(3_000L, result.elapsedMs)
        assertEquals(20.0, result.avgSpeedMbps, 0.5)
    }

    @Test fun zeroBytesIsPrefilterError() {
        val result = DownloadPrefilter.measure(
            fetch = { _, _ -> throw java.net.ConnectException("refused") },
            nowMs = { 100L }
        )
        assertEquals("prefilter_error", result.status)
        assertEquals(0L, result.totalBytes)
    }

    @Test fun speedFormulaUsesBitsPerSecondAndMilliseconds() {
        val speedMbps = 5_000_000L * 8.0 / 1_000L / 1000.0
        assertEquals(40.0, speedMbps, 0.0001)
    }
}
