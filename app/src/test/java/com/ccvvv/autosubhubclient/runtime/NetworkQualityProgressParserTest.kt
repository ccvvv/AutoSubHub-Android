package com.ccvvv.autosubhubclient.runtime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkQualityProgressParserTest {
    @Test fun zeroCapacityDoesNotCountAsDownloadStarted() {
        assertFalse(NetworkQualityProgressParser.hasStartedDownload("Download: 0 bps  RPM: 0"))
    }

    @Test fun positiveCapacityCountsAsDownloadStarted() {
        assertTrue(NetworkQualityProgressParser.hasStartedDownload("Download: 1.25 Mbps  RPM: 4"))
        assertTrue(NetworkQualityProgressParser.hasStartedDownload("Download: 800 Kbps RPM: 2 Upload: 0 bps RPM: 0"))
    }

    @Test fun unrelatedOrMalformedProgressDoesNotCount() {
        assertFalse(NetworkQualityProgressParser.hasStartedDownload("Measuring idle latency..."))
        assertFalse(NetworkQualityProgressParser.hasStartedDownload("Upload: 5 Mbps RPM: 1"))
        assertFalse(NetworkQualityProgressParser.hasStartedDownload("Download: unknown"))
    }
}
