package com.ccvvv.autosubhubclient.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrefilterObservabilityTest {
    private fun event(status: String, error: String? = null, exceptionType: String? = null): org.json.JSONObject =
        PrefilterObservability.event(
            nodeId = "node-id-123",
            traceId = "trace-test",
            status = status,
            speedMbps = if (status == "prefilter_error") 0.0 else 20.0,
            totalBytes = if (status == "prefilter_error") 0L else 7_500_000L,
            elapsedMs = 3_000L,
            configElapsedMs = 100L,
            configAttempts = 1,
            configRetrySucceeded = 0,
            configRetryFailed = 0,
            downloadAttempts = 1,
            downloadRetrySucceeded = 0,
            downloadRetryFailed = 0,
            requestCount = 2,
            error = error,
            failureCategory = if (status == "prefilter_error") "download_failed" else null,
            exceptionType = exceptionType,
            stackTrace = if (exceptionType == null) null else "$exceptionType: test\n at redacted",
            retryable = if (status == "prefilter_error") true else null,
            startedAtEpochMs = 1_798_000_000_000L,
            thresholdMbps = 40.0,
            windowMs = 3_000L,
            concurrency = 5
        )

    @Test fun failedEventIsValidAndDoesNotCarryAnErrorCode() {
        val row = event("prefilter_failed")
        assertEquals("FAILED", row.getString("outcome"))
        assertTrue(row.getBoolean("result_valid"))
        assertTrue(row.isNull("error_code"))
        assertEquals(20.0, row.getDouble("actual"), 0.0)
        assertEquals("node-id-123", row.getString("node_id"))
    }

    @Test fun errorEventIsInvalidAndClassifiedWithoutBecomingSpeedFailure() {
        val row = event("prefilter_error", "SocketTimeoutException: read timed out", "java.net.SocketTimeoutException")
        assertEquals("ERROR", row.getString("outcome"))
        assertFalse(row.getBoolean("result_valid"))
        assertEquals("TIMEOUT", row.getString("error_code"))
        assertTrue(row.isNull("actual"))
        assertEquals("trace-test", row.getString("trace_id"))
    }

    @Test fun errorCodeClassificationUsesOnlyAllowedCodes() {
        val timeout = PrefilterObservability.classify("java.net.SocketTimeoutException", "read timed out", null, true)
        val connection = PrefilterObservability.classify("java.net.ConnectException", "connection refused", null, true)
        val dependency = PrefilterObservability.classify("DownloadPrefilter\$HttpStatusException", "HTTP 503", "config_failed", false)
        val parse = PrefilterObservability.classify("org.json.JSONException", "unexpected token", null, false)
        val unknown = PrefilterObservability.classify(null, "unrecognized failure", null, null)
        assertEquals("TIMEOUT", timeout.code)
        assertEquals("CONNECTION_FAILED", connection.code)
        assertEquals("DEPENDENCY_UNAVAILABLE", dependency.code)
        assertEquals("PARSE_ERROR", parse.code)
        assertEquals("UNKNOWN", unknown.code)
        assertTrue(setOf(
            "TIMEOUT", "CONNECTION_FAILED", "DEPENDENCY_UNAVAILABLE", "PARSE_ERROR",
            "SCRIPT_EXCEPTION", "ENV_ERROR", "DATA_MISSING", "RESULT_INVALID", "UNKNOWN"
        ).containsAll(listOf(timeout.code, connection.code, dependency.code, parse.code, unknown.code)))
    }

    @Test fun summaryKeepsErrorsOutOfSpeedFailureCount() {
        val summary = PrefilterObservability.summarize(listOf(
            event("prefilter_passed"),
            event("prefilter_failed"),
            event("prefilter_error", "SocketTimeoutException: timed out", "java.net.SocketTimeoutException"),
            event("prefilter_error", "mystery", null)
        ))
        assertEquals(4, summary.total)
        assertEquals(1, summary.passed)
        assertEquals(1, summary.failed)
        assertEquals(2, summary.errors)
        assertEquals(1, summary.errorCounts["TIMEOUT"])
        assertEquals(1, summary.errorCounts["UNKNOWN"])
        assertEquals(0, summary.toJson().getInt("speed_failure_count_from_errors"))
    }

    @Test fun markdownReportStatesErrorExclusionExplicitly() {
        val report = PrefilterObservability.reportMarkdown(listOf(
            event("prefilter_failed"),
            event("prefilter_error", "SocketTimeoutException: timed out", "java.net.SocketTimeoutException")
        ))
        assertTrue(report.contains("ERROR"))
        assertTrue(report.contains("ERROR 速度不达标计数固定为 0"))
    }
    @Test fun singleErrorAnalysisNeverCallsItSpeedFailure() {
        val result = PrefilterObservability.analyzeSingle(
            event("prefilter_error", "SocketTimeoutException: read timed out", "java.net.SocketTimeoutException")
        )
        assertEquals("ERROR", result.getString("outcome"))
        assertEquals("TIMEOUT", result.getString("error_code"))
        assertFalse(result.getBoolean("is_speed_failure"))
        assertTrue(result.getString("recommendation").contains("可重试"))
    }

    @Test fun singleFailedAnalysisRequiresValidActualAndThreshold() {
        val valid = PrefilterObservability.analyzeSingle(event("prefilter_failed"))
        assertTrue(valid.getBoolean("is_speed_failure"))
        assertEquals("HIGH", valid.getString("confidence"))
    }

    @Test fun sensitiveTextIsRedactedFromErrorMessageAndStack() {
        val row = event("prefilter_error", "token=abc123 192.0.2.1", "java.net.SocketTimeoutException")
        assertFalse(row.getString("error_message").contains("abc123"))
        assertFalse(row.getString("error_message").contains("192.0.2.1"))
    }

}
