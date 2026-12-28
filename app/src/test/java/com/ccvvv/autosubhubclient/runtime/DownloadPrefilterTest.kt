package com.ccvvv.autosubhubclient.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class DownloadPrefilterTest {
    @Test fun sustainedThreePointFiveMegabytesPerSecondPassesAfterStableWindow() {
        var now = 0L
        val result = DownloadPrefilter.measure(
            fetch = { _, _ -> now += 1_000L; DownloadPrefilter.ChunkResult(3_500_000L) },
            nowMs = { now }
        )
        assertEquals("prefilter_passed", result.status)
        assertEquals(17_500_000L, result.totalBytes)
        assertEquals(5_000L, result.elapsedMs)
        assertEquals(3_500_000.0, result.steadySpeedBytesPerSec, 0.01)
        assertTrue(result.windowExtended)
    }

    @Test fun slowStartupIsObservedForThreeSecondsAndLaterRampCanPass() {
        var now = 0L
        var sample = 0
        val result = DownloadPrefilter.measure(
            fetch = { _, _ ->
                sample++
                now += 1_000L
                DownloadPrefilter.ChunkResult(if (sample <= 3) 500_000L else 4_000_000L)
            },
            nowMs = { now }
        )
        assertEquals("prefilter_passed", result.status)
        assertEquals(5_000L, result.elapsedMs)
        assertEquals(500_000.0, result.initialSpeedBytesPerSec, 0.01)
        assertEquals(4_000_000.0, result.steadySpeedBytesPerSec, 0.01)
    }

    @Test fun fastInitialBurstCannotHideSlowStableTail() {
        var now = 0L
        var sample = 0
        val result = DownloadPrefilter.measure(
            fetch = { _, _ ->
                sample++
                now += 1_000L
                DownloadPrefilter.ChunkResult(if (sample <= 3) 8_000_000L else 2_500_000L)
            },
            nowMs = { now }
        )
        assertEquals("prefilter_failed", result.status)
        assertEquals(10_000L, result.elapsedMs)
        assertEquals(2_500_000.0, result.steadySpeedBytesPerSec, 0.01)
    }

    @Test fun interruptedResponseCannotPassEvenWhenTheLaterTailIsFast() {
        var now = 0L
        var sample = 0
        val result = DownloadPrefilter.measure(
            fetch = { _, _ ->
                sample++
                now += 1_000L
                if (sample == 4) DownloadPrefilter.ChunkResult(
                    4_000_000L, incomplete = true, error = "read interrupted", errorType = "IOException"
                ) else DownloadPrefilter.ChunkResult(4_000_000L)
            },
            nowMs = { now }
        )
        assertEquals("prefilter_failed", result.status)
        assertTrue(result.incomplete)
    }

    @Test fun twoPointFiveMegabytesPerSecondRunsFullTenSecondsAndFails() {
        var now = 0L
        val result = DownloadPrefilter.measure(
            fetch = { _, _ -> now += 1_000L; DownloadPrefilter.ChunkResult(2_500_000L) },
            nowMs = { now }
        )
        assertEquals("prefilter_failed", result.status)
        assertEquals(10_000L, result.elapsedMs)
        assertEquals(25_000_000L, result.totalBytes)
        assertEquals(2_500_000.0, result.steadySpeedBytesPerSec, 0.01)
    }

    @Test fun zeroPointFiveMegabytesPerSecondRunsFullTenSecondsAndFails() {
        var now = 0L
        val result = DownloadPrefilter.measure(
            fetch = { _, _ -> now += 1_000L; DownloadPrefilter.ChunkResult(500_000L) },
            nowMs = { now }
        )
        assertEquals("prefilter_failed", result.status)
        assertEquals(10_000L, result.elapsedMs)
        assertEquals(5_000_000L, result.totalBytes)
    }

    @Test fun warmupBytesAreExcludedAndFetchStartsAfterWarmup() {
        var now = 0L
        var warmed = false
        val result = DownloadPrefilter.measure(
            warmup = {
                warmed = true
                DownloadPrefilter.WarmupResult(bytes = DownloadPrefilter.WARMUP_BYTES, elapsedMs = 700L)
            },
            fetch = { _, _ ->
                assertTrue(warmed)
                now += 1_000L
                DownloadPrefilter.ChunkResult(4_000_000L)
            },
            nowMs = { now }
        )
        assertEquals("prefilter_passed", result.status)
        assertEquals(20_000_000L, result.totalBytes)
        assertEquals(DownloadPrefilter.WARMUP_BYTES, result.warmup.bytes)
    }

    @Test fun zeroByteConnectionFailureIsAnError() {
        val result = DownloadPrefilter.measure(
            fetch = { _, _ -> throw ConnectException("refused") },
            nowMs = { 100L }
        )
        assertEquals("prefilter_error", result.status)
        assertEquals(0L, result.totalBytes)
        assertEquals(2, result.requestCount)
    }

    @Test fun tenNodesAtTenConcurrencyProduceSameStableRateAsSerial() {
        fun runOne(): Double {
            val clock = AtomicLong(0L)
            return DownloadPrefilter.measure(
                fetch = { _, _ ->
                    clock.addAndGet(1_000L)
                    DownloadPrefilter.ChunkResult(4_000_000L)
                },
                nowMs = { clock.get() }
            ).also { assertEquals("prefilter_passed", it.status) }.steadySpeedBytesPerSec
        }

        val serial = (0 until 10).map { runOne() }
        val pool = Executors.newFixedThreadPool(10)
        try {
            val parallel = (0 until 10).map { pool.submit(Callable { runOne() }) }
                .map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(10, parallel.size)
            parallel.forEachIndexed { index, speed ->
                assertTrue(kotlin.math.abs(speed - serial[index]) / serial[index] < 0.10)
            }
        } finally {
            pool.shutdownNow()
        }
    }
}
