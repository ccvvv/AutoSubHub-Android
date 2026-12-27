package com.ccvvv.autosubhubclient.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class DownloadPrefilterTest {
    @Test fun tenMbpsNodeStopsAtOneMillionBytesInAboutEightHundredMs() {
        var now = 0L
        val result = DownloadPrefilter.measure(
            fetch = { _, remaining -> now += 800L; remaining },
            nowMs = { now }
        )
        assertEquals("prefilter_passed", result.status)
        assertEquals(1_000_000L, result.totalBytes)
        assertEquals(800L, result.elapsedMs)
        assertEquals(10.0, result.avgSpeedMbps, 0.01)
    }

    @Test fun threePointFiveMbpsNodeStopsAtOneMillionBytesInAboutTwoPointThreeSeconds() {
        var now = 0L
        val result = DownloadPrefilter.measure(
            fetch = { _, remaining -> now += 2_286L; remaining },
            nowMs = { now }
        )
        assertEquals("prefilter_passed", result.status)
        assertEquals(1_000_000L, result.totalBytes)
        assertEquals(2_286L, result.elapsedMs)
        assertEquals(3.5, result.avgSpeedMbps, 0.01)
    }

    @Test fun byteToMbpsFormulaMatchesThreeMbpsReferenceCase() {
        val speedMbps = 1_125_000L * 8.0 / 3_000L / 1000.0
        assertEquals(3.0, speedMbps, 0.0001)
    }

    @Test fun threeMbpsBoundaryPassesAtOneMillionBytes() {
        var now = 0L
        val result = DownloadPrefilter.measure(
            fetch = { _, remaining -> now += 2_666L; remaining },
            nowMs = { now }
        )
        assertEquals("prefilter_passed", result.status)
        assertEquals(1_000_000L, result.totalBytes)
        assertTrue(result.avgSpeedMbps >= 3.0)
        assertTrue(result.avgSpeedMbps < 3.01)
    }

    @Test fun twoPointFiveMbpsNodeRunsFullThreeSecondWindowAndFails() {
        var now = 0L
        val result = DownloadPrefilter.measure(
            fetch = { _, _ -> now += 3_000L; 937_500L },
            nowMs = { now }
        )
        assertEquals("prefilter_failed", result.status)
        assertEquals(3_000L, result.elapsedMs)
        assertEquals(937_500L, result.totalBytes)
        assertEquals(2.5, result.avgSpeedMbps, 0.01)
    }

    @Test fun halfMbpsNodeRunsFullThreeSecondWindowAndFails() {
        var now = 0L
        val result = DownloadPrefilter.measure(
            fetch = { _, _ -> now += 3_000L; 187_500L },
            nowMs = { now }
        )
        assertEquals("prefilter_failed", result.status)
        assertEquals(3_000L, result.elapsedMs)
        assertEquals(187_500L, result.totalBytes)
        assertEquals(0.5, result.avgSpeedMbps, 0.01)
    }

    @Test fun belowThreeMbpsContinuesAfterOneMillionBytesUntilWindowEnds() {
        var now = 0L
        var calls = 0
        val result = DownloadPrefilter.measure(
            fetch = { remainingMs, _ ->
                calls++
                if (calls == 1) {
                    now += 2_760L
                    DownloadPrefilter.BYTE_LIMIT
                } else {
                    now += remainingMs
                    87_000L
                }
            },
            nowMs = { now }
        )
        assertEquals("prefilter_failed", result.status)
        assertEquals(3_000L, result.elapsedMs)
        assertEquals(1_087_000L, result.totalBytes)
        assertEquals(2.899, result.avgSpeedMbps, 0.01)
        assertEquals(2, calls)
    }

    @Test fun connectionFailureWithZeroBytesIsError() {
        val result = DownloadPrefilter.measure(
            fetch = { _, _ -> throw java.net.ConnectException("refused") },
            nowMs = { 100L }
        )
        assertEquals("prefilter_error", result.status)
        assertEquals(0L, result.totalBytes)
    }

    @Test fun tenKnownTenMbpsNodesAtTenConcurrencyMatchSerialWithinTenPercent() {
        fun runOne(): Double {
            val clock = AtomicLong(0L)
            return DownloadPrefilter.measure(
                fetch = { _, remaining ->
                    val bytes = minOf(65_536L, remaining)
                    clock.addAndGet(52L)
                    bytes
                },
                nowMs = { clock.get() }
            ).also { assertEquals("prefilter_passed", it.status) }.avgSpeedMbps
        }

        val serial = (0 until 10).map { runOne() }
        val pool = Executors.newFixedThreadPool(10)
        try {
            val parallel = (0 until 10).map {
                pool.submit(Callable { runOne() })
            }.map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(10, parallel.size)
            parallel.forEachIndexed { index, speed ->
                assertTrue(kotlin.math.abs(speed - serial[index]) / serial[index] < 0.10)
            }
        } finally {
            pool.shutdownNow()
        }
    }
}
