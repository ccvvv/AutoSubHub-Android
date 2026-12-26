package com.ccvvv.autosubhubclient.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class DownloadPrefilterTest {
    @Test fun onePointFiveMbpsOverThreeSecondsPasses() {
        var now = 0L
        val result = DownloadPrefilter.measure(
            fetch = { _, _ -> now += 3_000L; 560_000L },
            nowMs = { now }
        )
        assertEquals("prefilter_passed", result.status)
        assertEquals(1.493, result.avgSpeedMbps, 0.01)
    }

    @Test fun halfMbpsOverThreeSecondsFails() {
        var now = 0L
        val result = DownloadPrefilter.measure(
            fetch = { _, _ -> now += 3_000L; 190_000L },
            nowMs = { now }
        )
        assertEquals("prefilter_failed", result.status)
        assertEquals(0.507, result.avgSpeedMbps, 0.01)
    }

    @Test fun oneMiBAtTwoSecondsUsesActualAverageSpeed() {
        var now = 0L
        val result = DownloadPrefilter.measure(
            fetch = { _, remaining ->
                now += 2_000L
                remaining
            },
            nowMs = { now }
        )
        assertEquals("prefilter_passed", result.status)
        assertEquals(DownloadPrefilter.BYTE_LIMIT, result.totalBytes)
        assertEquals(2_000L, result.elapsedMs)
        assertEquals(4.194304, result.avgSpeedMbps, 0.001)
    }

    @Test fun twentyMbpsNodeReachesOneMiBInAboutFourHundredTwentyMilliseconds() {
        var now = 0L
        val result = DownloadPrefilter.measure(
            fetch = { _, remaining -> now += 420L; remaining },
            nowMs = { now }
        )
        assertEquals(DownloadPrefilter.BYTE_LIMIT, result.totalBytes)
        assertEquals(420L, result.elapsedMs)
        assertEquals("prefilter_passed", result.status)
        assertEquals(19.97, result.avgSpeedMbps, 0.1)
    }

    @Test fun connectionFailureWithZeroBytesIsError() {
        val result = DownloadPrefilter.measure(
            fetch = { _, _ -> throw java.net.ConnectException("refused") },
            nowMs = { 100L }
        )
        assertEquals("prefilter_error", result.status)
        assertEquals(0L, result.totalBytes)
    }

    @Test fun repeatedThirtyKilobyteResponsesAccumulateWithinOneWindow() {
        var now = 0L
        var calls = 0
        val result = DownloadPrefilter.measure(
            fetch = { remainingMs, _ ->
                if (remainingMs < 157L) {
                    now += remainingMs
                    0L
                } else {
                    calls++
                    now += 157L
                    if (calls == 19) 20_000L else 30_000L
                }
            },
            nowMs = { now }
        )
        assertEquals(19, calls)
        assertEquals(560_000L, result.totalBytes)
        assertEquals("prefilter_passed", result.status)
        assertTrue(result.avgSpeedMbps >= 1.0)
        assertTrue(result.elapsedMs <= 3_000L)
    }

    @Test fun tenConcurrentTenMbpsNodesMatchSerialBaselineWithinTenPercent() {
        fun runOne(): Double {
            val clock = AtomicLong(0L)
            return DownloadPrefilter.measure(
                fetch = { _, remaining ->
                    val bytes = minOf(65_536L, remaining)
                    clock.addAndGet(53L)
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
