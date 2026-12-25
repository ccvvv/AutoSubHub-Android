package com.ccvvv.autosubhubclient.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkQualityResultParserTest {
    private fun parse(output: String) =
        NetworkQualityResultParser.parse(output, "1.14.11", "a".repeat(64))

    private val output = """
        ==== NETWORK QUALITY TEST ====
        ----------------------------------------
        Idle Latency:            24 ms
        Download Capacity:       18.4 Mbps           Accuracy: High
        Upload Capacity:         7.2 Mbps            Accuracy: Medium
        Download Responsiveness: 142 RPM              Accuracy: High
        Upload Responsiveness:   91 RPM               Accuracy: Low
    """.trimIndent()

    @Test fun parsesAllSfaMetricsAndAccuracy() {
        val result = parse(output)
        assertEquals("measured", result.getString("status"))
        assertEquals(24L, result.getLong("idle_latency_ms"))
        assertEquals(18_400_000L, result.getLong("download_capacity_bps"))
        assertEquals(7_200_000L, result.getLong("upload_capacity_bps"))
        assertEquals(142, result.getInt("download_rpm"))
        assertEquals(91, result.getInt("upload_rpm"))
        assertEquals("High", result.getString("download_capacity_accuracy"))
        assertEquals("Medium", result.getString("upload_capacity_accuracy"))
        assertEquals("Low", result.getString("upload_rpm_accuracy"))
        assertEquals("1.14.11-tools-networkquality", result.getString("engine"))
    }

    @Test fun rejectsMissingMetricsInsteadOfPassingAnIncompleteTest() {
        val error = runCatching {
            parse("Idle Latency: 24 ms")
        }.exceptionOrNull()
        assertTrue(error is IllegalStateException || error is IllegalArgumentException)
    }

    @Test fun acceptsLowAccuracyAsAValidMeasurementButKeepsItsConfidenceLabel() {
        val low = output.replace("Accuracy: High", "Accuracy: Low")
        val result = parse(low)
        assertEquals("Low", result.getString("download_capacity_accuracy"))
        assertEquals(PhoneProbeStagePolicy.Gate.PASSED,
            PhoneProbeStagePolicy.networkQualityGate(result))
    }
    @Test fun rejectsIncompleteNativeMeasurement() {
        val incomplete = org.json.JSONObject()
            .put("status", "incomplete")
            .put("node_id", "node-123")
            .put("failure_reason", "process timeout")
        assertEquals(PhoneProbeStagePolicy.Gate.FAILED,
            PhoneProbeStagePolicy.networkQualityGate(incomplete))
    }

}
