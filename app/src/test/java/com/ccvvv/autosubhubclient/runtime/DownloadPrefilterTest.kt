package com.ccvvv.autosubhubclient.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class DownloadPrefilterTest {
    @Test fun threeMegabytesPerSecondBoundaryPassesAtFifteenMegabytesInFiveSeconds() {
        var now = 0L
        val result = DownloadPrefilter.measure(
            fetch = { _, _ -> now += 5_000L; 15_000_000L },
            nowMs = { now }
        )
        assertEquals("prefilter_passed", result.status)
        assertEquals(15_000_000L, result.totalBytes)
        assertEquals(5_000L, result.elapsedMs)
        assertEquals(24.0, result.avgSpeedMbps, 0.01)
    }

    @Test fun tenMegabytesPerSecondNodeStopsAtTwentyFiveMegabytesInAboutTwoPointFiveSeconds() {
        var now = 0L
        val result = DownloadPrefilter.measure(
            fetch = { _, remaining -> now += 2_500L; remaining },
            nowMs = { now }
        )
        assertEquals("prefilter_passed", result.status)
        assertEquals(25_000_000L, result.totalBytes)
        assertEquals(2_500L, result.elapsedMs)
        assertEquals(80.0, result.avgSpeedMbps, 0.01)
    }

    @Test fun byteToMegabitsFormulaConfirmsThreeMegabytesPerSecondEqualsTwentyFourMegabitsPerSecond() {
        val speedMbps = 15_000_000L * 8.0 / 5_000L / 1000.0
        assertEquals(24.0, speedMbps, 0.0001)
        assertEquals(3.0, speedMbps / 8.0, 0.0001)
    }

    @Test fun fourMegabytesPerSecondNodePassesAtThirtyTwoMegabitsPerSecond() {
        var now = 0L
        val result = DownloadPrefilter.measure(
            fetch = { _, _ -> now += 5_000L; 20_000_000L },
            nowMs = { now }
        )
        assertEquals("prefilter_passed", result.status)
        assertEquals(5_000L, result.elapsedMs)
        assertEquals(20_000_000L, result.totalBytes)
        assertEquals(32.0, result.avgSpeedMbps, 0.01)
    }

    @Test fun belowThreeMegabytesPerSecondContinuesSeriallyUntilFiveSecondWindowEnds() {
        var now = 0L
        var calls = 0
        val result = DownloadPrefilter.measure(
            fetch = { remainingMs, remainingBytes ->
                calls++
                if (calls == 1) {
                    now += 4_000L
                    minOf(10_000_000L, remainingBytes)
                } else {
                    now += remainingMs
                    minOf(2_500_000L, remainingBytes)
                }
            },
            nowMs = { now }
        )
        assertEquals("prefilter_failed", result.status)
        assertEquals(5_000L, result.elapsedMs)
        assertEquals(12_500_000L, result.totalBytes)
        assertEquals(20.0, result.avgSpeedMbps, 0.01)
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

    @Test fun concurrentMeasurementsRemainIndependent() {
        fun runOne(): Double {
            val clock = AtomicLong(0L)
            return DownloadPrefilter.measure(
                fetch = { _, remaining ->
                    val bytes = minOf(1_000_000L, remaining)
                    clock.addAndGet(100L)
                    bytes
                },
                nowMs = { clock.get() }
            ).also { assertEquals("prefilter_passed", it.status) }.avgSpeedMbps
        }

        val serial = (0 until 4).map { runOne() }
        val pool = Executors.newFixedThreadPool(4)
        try {
            val parallel = (0 until 4).map {
                pool.submit(Callable { runOne() })
            }.map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(4, parallel.size)
            parallel.forEachIndexed { index, speed ->
                assertTrue(kotlin.math.abs(speed - serial[index]) / serial[index] < 0.10)
            }
        } finally {
            pool.shutdownNow()
        }
    }
}
