package com.ccvvv.autosubhubclient.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class DownloadPrefilterTest {
    @Test fun sixMbpsNodePassesAfterOneMiBEarlyStop() {
        var now = 0L
        val result = DownloadPrefilter.measure(
            fetch = { _, remaining -> now += 1_398L; remaining },
            nowMs = { now }
        )
        assertEquals("prefilter_passed", result.status)
        assertEquals(DownloadPrefilter.BYTE_LIMIT, result.totalBytes)
        assertEquals(1_398L, result.elapsedMs)
        assertEquals(5.99, result.avgSpeedMbps, 0.02)
    }

    @Test fun fivePointFiveMbpsNodePassesAfterOneMiBEarlyStop() {
        var now = 0L
        val result = DownloadPrefilter.measure(
            fetch = { _, remaining -> now += 1_525L; remaining },
            nowMs = { now }
        )
        assertEquals("prefilter_passed", result.status)
        assertEquals(5.50, result.avgSpeedMbps, 0.02)
    }

    @Test fun fiveMbpsBoundaryPassesAtOneMiBEarlyStop() {
        var now = 0L
        val result = DownloadPrefilter.measure(
            fetch = { _, remaining -> now += 1_677L; remaining },
            nowMs = { now }
        )
        assertEquals("prefilter_passed", result.status)
        assertTrue(result.avgSpeedMbps >= 5.0)
        assertTrue(result.avgSpeedMbps < 5.01)
    }

    @Test fun fourPointFiveMbpsNodeContinuesAfterOneMiBUntilThreeSeconds() {
        var now = 0L
        var calls = 0
        val result = DownloadPrefilter.measure(
            fetch = { remainingMs, _ ->
                calls++
                if (calls == 1) {
                    now += 1_864L
                    DownloadPrefilter.BYTE_LIMIT
                } else {
                    now += remainingMs
                    640_000L
                }
            },
            nowMs = { now }
        )
        assertEquals("prefilter_failed", result.status)
        assertEquals(3_000L, result.elapsedMs)
        assertTrue(result.totalBytes in 1_680_000L..1_700_000L)
        assertEquals(4.5, result.avgSpeedMbps, 0.05)
        assertEquals(2, calls)
    }

    @Test fun twoPointFiveMbpsNodeRunsFullThreeSecondWindowAndFails() {
        var now = 0L
        val result = DownloadPrefilter.measure(
            fetch = { _, _ -> now += 3_000L; 937_500L },
            nowMs = { now }
        )
        assertEquals("prefilter_failed", result.status)
        assertEquals(3_000L, result.elapsedMs)
        assertEquals(2.5, result.avgSpeedMbps, 0.01)
    }

    @Test fun halfMbpsNodeRunsFullThreeSecondWindowAndFails() {
        var now = 0L
        val result = DownloadPrefilter.measure(
            fetch = { _, _ -> now += 3_000L; 187_500L },
            nowMs = { now }
        )
        assertEquals("prefilter_failed", result.status)
        assertEquals(0.5, result.avgSpeedMbps, 0.01)
    }

    @Test fun connectionFailureWithZeroBytesIsError() {
        val result = DownloadPrefilter.measure(
            fetch = { _, _ -> throw java.net.ConnectException("refused") },
            nowMs = { 100L }
        )
        assertEquals("prefilter_error", result.status)
        assertEquals(0L, result.totalBytes)
    }

    @Test fun tenKnownTenMbpsNodesAtFiveConcurrencyMatchSerialWithinFifteenPercent() {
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
        val pool = Executors.newFixedThreadPool(5)
        try {
            val parallel = (0 until 10).map {
                pool.submit(Callable { runOne() })
            }.map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(10, parallel.size)
            parallel.forEachIndexed { index, speed ->
                assertTrue(kotlin.math.abs(speed - serial[index]) / serial[index] < 0.15)
            }
        } finally {
            pool.shutdownNow()
        }
    }
}
