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
    }

    @Test fun parsesExplicitlySkippedIdleLatencyWithoutInventingZeroMsMeasurement() {
        val skipped = output.replace("Idle Latency:            24 ms", "Idle Latency:            skipped")
        val result = parse(skipped)
        assertEquals(0L, result.getLong("idle_latency_ms"))
        assertTrue(result.getBoolean("idle_latency_skipped"))
        assertEquals(18_400_000L, result.getLong("download_capacity_bps"))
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

    @Test fun parsesTheDedicatedNativeDownloadCapacityEvent() {
        val result = NetworkQualityResultParser.parseNativeDownloadResult(
            "AUTOSUBHUB_NQ_DOWNLOAD_RESULT DownloadCapacityBps: 18400000 DownloadCapacityAccuracy: High DownloadRPM: 142 DownloadRPMAccuracy: Medium"
        ) ?: error("native result event was not parsed")
        assertEquals("measured", result.getString("status"))
        assertEquals(18_400_000L, result.getLong("download_capacity_bps"))
        assertEquals("High", result.getString("download_capacity_accuracy"))
        assertEquals(142, result.getInt("download_rpm"))
        assertEquals("Medium", result.getString("download_rpm_accuracy"))
        assertTrue(result.getBoolean("download_core_result_received"))
        assertTrue(result.getBoolean("download_measurement_complete"))
    }

    @Test fun rejectsZeroCapacityAndNonEventLines() {
        assertEquals(null, NetworkQualityResultParser.parseNativeDownloadResult(
            "AUTOSUBHUB_NQ_DOWNLOAD_RESULT DownloadCapacityBps: 0 DownloadCapacityAccuracy: Low DownloadRPM: 0 DownloadRPMAccuracy: Low"
        ))
        assertEquals(null, NetworkQualityResultParser.parseNativeDownloadResult("Download: 18.4 Mbps"))
    }
}
