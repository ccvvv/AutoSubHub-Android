package com.ccvvv.autosubhubclient.runtime

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkQualityPreflightStatusPolicyTest {
    @Test fun preflightFailureIsFailedAndNeverReportedAsZeroSpeed() {
        val result = JSONObject()
            .put("status", "preflight_failed")
            .put("dns_preflight_failure_stage", "SOCKS_CONNECT_RESPONSE_HEADER")
            .put("dns_preflight_error", "SocketTimeoutException: timed out")
            .put("dns_preflight_timings", JSONObject().put("total_preflight_ms", 900))
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED, PhoneProbeStagePolicy.networkQualityGate(result))
        val reason = PhoneProbeStagePolicy.networkQualityDecisionReason(result)
        assertTrue(reason.contains("未测量"))
        assertTrue(!reason.contains("0.00 Mbps"))
    }

    @Test fun nativeStartFailureAndIncompleteMeasurementAreRejected() {
        listOf("native_start_failed", "measurement_incomplete").forEach { status ->
            val result = JSONObject().put("status", status)
            assertEquals(PhoneProbeStagePolicy.Gate.FAILED, PhoneProbeStagePolicy.networkQualityGate(result))
            assertTrue(PhoneProbeStagePolicy.networkQualityDecisionReason(result).contains("未测量"))
        }
    }

    @Test fun dnsPreflightFailureIntegrationNeverStartsNativeAndKeepsFailureReceipt() {
        val failure = NetworkQualityDnsPreflightException(
            NetworkQualityDnsFailureStage.SOCKS_CONNECT_RESPONSE_HEADER,
            "SocketTimeoutException: SOCKS5 CONNECT response header timed out",
            NetworkQualityDnsPreflightTimings(
                socksConnectRequestWriteMs = 8,
                socksConnectResponseHeaderMs = 900,
                totalPreflightMs = 920
            )
        )
        var nativeStarts = 0
        val result = NetworkQualityPreflightExecution.execute(
            preflightResult = Result.failure(failure),
            timeoutMs = 4500,
            onPreflightFailure = { stage, reason, timings ->
                assertEquals("SOCKS_CONNECT_RESPONSE_HEADER", stage)
                assertTrue(reason.contains("SocketTimeoutException"))
                assertEquals(920L, timings.getLong("total_preflight_ms"))
            },
            startNative = {
                nativeStarts++
                JSONObject().put("status", "measured")
            }
        )
        assertEquals(0, nativeStarts)
        assertEquals("preflight_failed", result.getString("status"))
        assertEquals("SOCKS_CONNECT_RESPONSE_HEADER", result.getString("dns_preflight_failure_stage"))
        assertEquals(920L, result.getJSONObject("dns_preflight_timings").getLong("total_preflight_ms"))
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED, PhoneProbeStagePolicy.networkQualityGate(result))
        assertTrue(PhoneProbeStagePolicy.networkQualityDecisionReason(result).contains("未测量"))
    }

    @Test fun successfulDnsPreflightStartsNativeExactlyOnce() {
        var nativeStarts = 0
        val preflight = NetworkQualityDnsPreflightResult(
            addresses = listOf("203.0.113.10"),
            timings = NetworkQualityDnsPreflightTimings(totalPreflightMs = 250)
        )
        val result = NetworkQualityPreflightExecution.execute(
            preflightResult = Result.success(preflight),
            timeoutMs = 4500,
            startNative = {
                nativeStarts++
                JSONObject().put("status", "native_start_failed")
            }
        )
        assertEquals(1, nativeStarts)
        assertEquals("native_start_failed", result.getString("status"))
    }

    @Test fun measuredResultMustMeetFiveMbpsSteadyWindow() {
        val base = JSONObject()
            .put("status", "measured")
            .put("idle_latency_ms", 40)
            .put("download_capacity_mean_bps", 9_000_000L)
            .put("download_capacity_last_2s_bps", 4_999_999L)
            .put("download_last_2s_sample_count", 3)
            .put("download_last_2s_sample_span_ms", 2_000L)
            .put("download_last_2s_window_ms", 2_000L)
            .put("download_rpm", 0)
            .put("skip_upload", true)
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED, PhoneProbeStagePolicy.networkQualityGate(base))
        base.put("download_capacity_last_2s_bps", 5_000_000L)
        assertEquals(PhoneProbeStagePolicy.Gate.PASSED, PhoneProbeStagePolicy.networkQualityGate(base))
    }
    @Test fun measuredLabelWithoutCompleteTrailingWindowIsNormalizedToIncomplete() {
        val partial = JSONObject()
            .put("status", "measured")
            .put("idle_latency_ms", 20)
            .put("download_rpm", 0)
            .put("download_capacity_last_2s_bps", 7_000_000L)
            .put("download_last_2s_sample_count", 2)
            .put("download_last_2s_sample_span_ms", 1_000L)
            .put("download_last_2s_window_ms", 2_000L)
        assertEquals("measurement_incomplete", PhoneProbeStagePolicy.normalizedNetworkQualityStatus(partial))
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED, PhoneProbeStagePolicy.networkQualityGate(partial))
    }

}
