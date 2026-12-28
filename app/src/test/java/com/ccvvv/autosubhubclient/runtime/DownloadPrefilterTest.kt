package com.ccvvv.autosubhubclient.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CancellationException

class DownloadPrefilterTest {
    @get:Rule val testLog = object : TestWatcher() {
        override fun starting(description: Description) {
            println("PREFILTER TEST START: ${description.methodName}")
        }
        override fun succeeded(description: Description) {
            println("PREFILTER TEST PASSED: ${description.methodName}")
        }
        override fun failed(e: Throwable, description: Description) {
            println("PREFILTER TEST FAILED: ${description.methodName}: $e")
            e.printStackTrace()
        }
        override fun skipped(e: org.junit.AssumptionViolatedException, description: Description) {
            println("PREFILTER TEST SKIPPED: ${description.methodName}: $e")
        }
        override fun finished(description: Description) {
            println("PREFILTER TEST END: ${description.methodName}")
        }
    }

    @Test fun socketClosedAfterACompletedChunkKeepsPartialWindowBytes() {
        var now = 0L
        var calls = 0
        val result = DownloadPrefilter.measure(
            fetch = { _, bytes ->
                calls++
                if (calls == 1) { now += 1_500L; bytes }
                else throw SocketException("Socket closed")
            },
            nowMs = { now }
        )
        logResult("second chunk closed; calls=$calls", result)
        assertEquals(2, calls)
        assertEquals("prefilter_failed", result.status)
        assertEquals(null, result.failureCategory)
        assertEquals(2, result.downloadStats.attempts)
        assertEquals(0, result.downloadStats.retryFailed)
        assertEquals(5_000_000L, result.totalBytes)
        assertTrue(result.error!!.contains("Socket closed"))
    }

    private fun legacyReferenceMeasure(fetch: (Long, Long) -> Long, nowMs: () -> Long): DownloadPrefilter.Result {
        val started = nowMs(); val deadline = started + DownloadPrefilter.WINDOW_MS
        var total = 0L; var requestCount = 0; var error: String? = null
        while (true) {
            val remainingMs = (deadline - nowMs()).coerceAtLeast(0L); if (remainingMs <= 0L) break
            val received = try { fetch(remainingMs, DownloadPrefilter.BYTE_LIMIT) }
            catch (failure: Exception) { error = failure.javaClass.simpleName + ": " + failure.message.orEmpty().take(400); 0L }
            requestCount++; if (received <= 0L) break; total += received
            val elapsedSoFar = (nowMs() - started).coerceAtLeast(1L)
            val speedSoFar = total * 8.0 / elapsedSoFar / 1000.0
            if (total >= DownloadPrefilter.BYTE_LIMIT && elapsedSoFar >= DownloadPrefilter.MIN_EARLY_STOP_ELAPSED_MS && speedSoFar >= DownloadPrefilter.MIN_SPEED_MBPS) break
        }
        val elapsed = (nowMs() - started).coerceAtLeast(1L); val speed = total * 8.0 / elapsed / 1000.0
        val status = when { total == 0L -> "prefilter_error"; speed >= DownloadPrefilter.MIN_SPEED_MBPS -> "prefilter_passed"; else -> "prefilter_failed" }
        return DownloadPrefilter.Result(status, total, elapsed, speed, requestCount, error)
    }

    @Test fun currentMeasureMatchesPreMergeReferenceAtSpeedBoundaries() {
        for (rate in listOf(20.0, 38.0, 40.0, 80.0)) {
            fun execute(legacy: Boolean): DownloadPrefilter.Result {
                var now = 0L
                val fetch: (Long, Long) -> Long = { remainingMs, remainingBytes ->
                    val maxBytes = (rate * 1_000_000.0 / 8.0 * remainingMs / 1000.0).toLong()
                    val bytes = minOf(remainingBytes, maxBytes)
                    val elapsed = if (bytes >= remainingBytes) kotlin.math.ceil(remainingBytes * 8.0 / rate / 1_000.0).toLong() else remainingMs
                    now += elapsed.coerceAtLeast(1L); bytes
                }
                return if (legacy) legacyReferenceMeasure(fetch) { now } else DownloadPrefilter.measure(fetch, { now })
            }
            val expected = execute(true); val actual = execute(false)
            assertEquals("status at $rate Mbps", expected.status, actual.status)
            assertEquals("bytes at $rate Mbps", expected.totalBytes, actual.totalBytes)
            assertEquals("elapsed at $rate Mbps", expected.elapsedMs, actual.elapsedMs)
            assertEquals("requests at $rate Mbps", expected.requestCount, actual.requestCount)
            assertEquals("speed at $rate Mbps", expected.avgSpeedMbps, actual.avgSpeedMbps, 0.0001)
        }
    }
    @Test fun currentMeasureMatchesPreMergeReferenceWhenAChunkFailsAfterPartialProgress() {
        fun execute(legacy: Boolean): DownloadPrefilter.Result {
            var now = 0L; var calls = 0
            val fetch: (Long, Long) -> Long = { _, bytes ->
                calls++
                if (calls == 1) { now += 1_500L; bytes } else throw SocketException("Socket closed")
            }
            return if (legacy) legacyReferenceMeasure(fetch) { now } else DownloadPrefilter.measure(fetch, { now })
        }
        val expected = execute(true); val actual = execute(false)
        assertEquals(expected.status, actual.status)
        assertEquals(expected.totalBytes, actual.totalBytes)
        assertEquals(expected.elapsedMs, actual.elapsedMs)
        assertEquals(expected.requestCount, actual.requestCount)
        assertEquals(expected.error, actual.error)
    }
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
            nowMs = { now },
            sleep = { now += it }
        )
    }

    private fun logResult(caseName: String, result: DownloadPrefilter.Result) {
        println(
            "PREFILTER_CASE=$caseName status=${result.status} " +
                "bytes=${result.totalBytes} elapsedMs=${result.elapsedMs} " +
                "speedMbps=${result.avgSpeedMbps} failureCategory=${result.failureCategory ?: "none"} " +
                "configAttempts=${result.configStats.attempts} " +
                "configRetrySucceeded=${result.configStats.retrySucceeded} " +
                "configRetryFailed=${result.configStats.retryFailed} " +
                "downloadAttempts=${result.downloadStats.attempts} " +
                "downloadRetrySucceeded=${result.downloadStats.retrySucceeded} " +
                "downloadRetryFailed=${result.downloadStats.retryFailed} " +
                "requestCount=${result.requestCount} error=${result.error ?: "none"}"
        )
    }

    @Test fun scheduledWindowDisconnectIsNotMistakenForRemoteSocketFailure() {
        assertTrue(DownloadPrefilter.isWindowDeadlineDisconnect(
            deadlineDisconnectTriggered = true,
            nowMs = 2_999L,
            deadlineMs = 3_000L
        ))
        assertFalse(DownloadPrefilter.isWindowDeadlineDisconnect(
            deadlineDisconnectTriggered = false,
            nowMs = 2_999L,
            deadlineMs = 3_000L
        ))
        assertTrue(DownloadPrefilter.isWindowDeadlineDisconnect(
            deadlineDisconnectTriggered = false,
            nowMs = 3_000L,
            deadlineMs = 3_000L
        ))
    }

    @Test fun configTimeoutsAreIndependentAndNotCappedByThreeSecondWindow() {
        assertTrue(DownloadPrefilter.CONFIG_CONNECT_TIMEOUT_MS > DownloadPrefilter.WINDOW_MS)
        assertTrue(DownloadPrefilter.CONFIG_READ_TIMEOUT_MS > DownloadPrefilter.WINDOW_MS)
        assertEquals(5_000L, DownloadPrefilter.CONFIG_CONNECT_TIMEOUT_MS)
        assertEquals(8_000L, DownloadPrefilter.CONFIG_READ_TIMEOUT_MS)
    }

    @Test fun configTransientFailureRetriesOnceAndRecordsSuccess() {
        var calls = 0
        val (value, stats) = DownloadPrefilter.withOneRetry(
            operation = {
                calls++
                if (calls == 1) throw SocketTimeoutException("connect timed out")
                "config-url"
            },
            sleep = {}
        )
        println("PREFILTER_CONFIG_RETRY attempts=${stats.attempts} retrySucceeded=${stats.retrySucceeded} retryFailed=${stats.retryFailed}")
        assertEquals("config-url", value)
        assertEquals(2, calls)
        assertEquals(2, stats.attempts)
        assertEquals(1, stats.retrySucceeded)
        assertEquals(0, stats.retryFailed)
    }

    @Test fun configRetryFailureIsReportedAfterExactlyOneRetry() {
        var calls = 0
        try {
            DownloadPrefilter.withOneRetry(
                operation = { calls++; throw SocketException("Socket closed") },
                sleep = {}
            )
            throw AssertionError("expected retry failure")
        } catch (failure: DownloadPrefilter.RetryExhaustedException) {
            assertEquals(2, calls)
            println("PREFILTER_CONFIG_RETRY_FAILURE attempts=${failure.stats.attempts} retryFailed=${failure.stats.retryFailed} cause=${failure.lastFailure}")
            assertEquals(1, failure.stats.retryFailed)
        }
    }

    @Test fun temporaryDnsErrorsAreRetryableButPermanentHostMissesAreNot() {
        assertTrue(DownloadPrefilter.isRetryable(
            java.net.UnknownHostException("Temporary failure in name resolution")
        ))
        assertTrue(DownloadPrefilter.isRetryable(
            java.net.UnknownHostException("DNS server returned SERVFAIL; try again")
        ))
        assertFalse(DownloadPrefilter.isRetryable(
            java.net.UnknownHostException("invalid hostname")
        ))
        assertTrue(DownloadPrefilter.isRetryable(
            SocketException("Network is unreachable")
        ))
    }

    @Test fun configDoesNotRetryFourHundredOrCancellation() {
        assertFalse(DownloadPrefilter.isRetryable(DownloadPrefilter.HttpStatusException(404)))
        assertFalse(DownloadPrefilter.isRetryable(CancellationException("cancelled")))
        assertFalse(DownloadPrefilter.isRetryable(IllegalStateException("invalid config")))
        assertFalse(DownloadPrefilter.isRetryable(javax.net.ssl.SSLHandshakeException("certificate verify failed")))
        assertTrue(DownloadPrefilter.isRetryable(javax.net.ssl.SSLHandshakeException("connection closed")))
        assertTrue(DownloadPrefilter.isRetryable(DownloadPrefilter.HttpStatusException(503)))
    }

    @Test fun downloadSocketClosedWithoutAnyBytesIsAnErrorAndIsNotRetried() {
        var calls = 0
        val result = DownloadPrefilter.measure(
            fetch = { _, _ -> calls++; throw SocketException("Socket closed") },
            nowMs = { 100L }
        )
        logResult("socket_closed_without_bytes", result)
        assertEquals("prefilter_error", result.status)
        assertEquals("download_failed", result.failureCategory)
        assertEquals(1, calls)
        assertEquals(1, result.downloadStats.attempts)
        assertEquals(0, result.downloadStats.retryFailed)
    }

    @Test fun multipleChunksShareOneContinuousThreeSecondWindow() {
        var now = 0L
        var calls = 0
        val suppliedWindows = mutableListOf<Long>()
        val result = DownloadPrefilter.measure(
            fetch = { remainingMs, remainingBytes ->
                calls++
                suppliedWindows += remainingMs
                if (calls == 1) { now += 1_200L; remainingBytes }
                else throw SocketException("Socket closed after next chunk")
            },
            nowMs = { now }
        )
        assertEquals(2, calls)
        assertEquals(listOf(3_000L, 1_800L), suppliedWindows)
        assertEquals(5_000_000L, result.totalBytes)
        assertEquals(1_200L, result.elapsedMs)
        assertEquals(33.333, result.avgSpeedMbps, 0.01)
        assertEquals("prefilter_failed", result.status)
        assertEquals(2, result.downloadStats.attempts)
        assertEquals(0, result.downloadStats.retrySucceeded)
        assertEquals(0, result.downloadStats.retryFailed)
    }

    @Test fun completedLowSpeedWindowIsNotRetried() {
        var now = 0L
        var calls = 0
        val result = DownloadPrefilter.measure(
            fetch = { remainingMs, remainingBytes ->
                calls++
                val bytes = minOf(remainingBytes, (20_000_000.0 / 8.0 * remainingMs / 1_000.0).toLong())
                val elapsed = kotlin.math.ceil(bytes * 8.0 / 20_000_000.0 * 1_000.0).toLong()
                now += elapsed.coerceAtLeast(1L)
                bytes
            },
            nowMs = { now },
            sleep = { now += it }
        )
        logResult("completed_low_speed_not_retried", result)
        assertEquals("prefilter_failed", result.status)
        assertEquals(1, result.downloadStats.attempts)
        assertEquals(0, result.downloadStats.retrySucceeded)
        assertEquals(0, result.downloadStats.retryFailed)
        assertTrue(calls >= 2)
    }

    @Test fun socketClosedBeforeAnyBytesIsAnErrorNotALowSpeedRejection() {
        var calls = 0
        val result = DownloadPrefilter.measure(
            fetch = { _, _ -> calls++; throw SocketException("Socket closed") },
            nowMs = { 100L }
        )
        logResult("socket_closed_is_error", result)
        assertEquals("prefilter_error", result.status)
        assertEquals("download_failed", result.failureCategory)
        assertEquals(1, calls)
        assertEquals(1, result.downloadStats.attempts)
        assertEquals(0, result.downloadStats.retryFailed)
    }

    @Test fun fortyMbpsNodePassesAtFiveMegabytesAndOneSecond() {
        val result = runAtRate(40.0)
        logResult("40 Mbps boundary", result)
        logResult("forty_mbps_threshold_pass", result)
        assertEquals("prefilter_passed", result.status)
        assertEquals(5_000_000L, result.totalBytes)
        assertTrue(result.elapsedMs >= 1_000L)
        assertTrue(result.elapsedMs <= 1_010L)
        assertEquals(40.0, result.avgSpeedMbps, 0.5)
    }

    @Test fun thirtyEightMbpsNodeRunsFullWindowAndFailsBySpeed() {
        val result = runAtRate(38.0)
        logResult("38 Mbps low speed", result)
        logResult("thirty_eight_mbps_threshold_fail", result)
        assertEquals("prefilter_failed", result.status)
        assertEquals(3_000L, result.elapsedMs)
        assertEquals(14_246_500L, result.totalBytes)
        assertEquals(38.0, result.avgSpeedMbps, 0.5)
        assertEquals(null, result.failureCategory)
    }

    @Test fun eightyMbpsNodeContinuesChunksToHonorOneSecondMinimum() {
        val result = runAtRate(80.0)
        logResult("eighty_mbps_multi_chunk", result)
        assertEquals("prefilter_passed", result.status)
        assertEquals(10_000_000L, result.totalBytes)
        assertTrue(result.elapsedMs >= 1_000L)
        assertEquals(80.0, result.avgSpeedMbps, 0.5)
    }

    @Test fun twentyMbpsNodeRunsFullWindowAndFailsFiveMegabytePerSecondThreshold() {
        val result = runAtRate(20.0)
        logResult("twenty_mbps_threshold_fail", result)
        assertEquals("prefilter_failed", result.status)
        assertEquals(3_000L, result.elapsedMs)
        assertEquals(7_500_000L, result.totalBytes)
        assertEquals(20.0, result.avgSpeedMbps, 0.5)
    }

    @Test fun thresholdAndConcurrencyRemainUnchanged() {
        assertEquals(40.0, DownloadPrefilter.MIN_SPEED_MBPS, 0.0)
        assertEquals(5_000_000L, DownloadPrefilter.BYTE_LIMIT)
        assertEquals(5, PhoneProbeStagePolicy.DOWNLOAD_PREFILTER_WORKERS)
        assertEquals(5, PhoneProbeStagePolicy.downloadPrefilterWorkers(536))
    }

    @Test fun prefilterErrorsAreCountedSeparatelyFromLowSpeed() {
        val rows = listOf(
            org.json.JSONObject().put("download_prefilter",
                org.json.JSONObject().put("status", "prefilter_failed").put("total_bytes", 10).put("avg_speed_mbps", 20.0)),
            org.json.JSONObject().put("download_prefilter",
                org.json.JSONObject().put("status", "prefilter_error").put("failure_category", "config_failed")
                    .put("total_bytes", 0).put("avg_speed_mbps", 0.0).put("config_retry_succeeded", 1)),
            org.json.JSONObject().put("download_prefilter",
                org.json.JSONObject().put("status", "prefilter_error").put("failure_category", "download_failed")
                    .put("total_bytes", 0).put("avg_speed_mbps", 0.0).put("download_retry_failed", 1))
        )
        val summary = PhoneProbeStagePolicy.downloadPrefilterSummary(rows)
        assertEquals(1, summary.lowSpeedRejected)
        assertEquals(1, summary.configFailures)
        assertEquals(1, summary.downloadFailures)
        assertEquals(1, summary.configRetrySucceeded)
        assertEquals(1, summary.downloadRetryFailed)
        assertEquals(3, summary.total)
    }
}
