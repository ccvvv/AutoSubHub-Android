package com.ccvvv.autosubhubclient.runtime

/** Detects a positive native Network Quality download-capacity progress sample. */
internal object NetworkQualityProgressParser {
    private val downloadPattern = Regex(
        """(?:^|\\s)Download:\\s*([0-9]+(?:\\.[0-9]+)?)\\s*(Gbps|Mbps|Kbps|bps)""",
        RegexOption.IGNORE_CASE
    )

    fun hasStartedDownload(progressLine: String): Boolean {
        val match = downloadPattern.find(progressLine) ?: return false
        val value = match.groupValues[1].toDoubleOrNull() ?: return false
        return value.isFinite() && value > 0.0
    }
}
