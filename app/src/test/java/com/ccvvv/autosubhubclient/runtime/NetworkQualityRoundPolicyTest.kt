package com.ccvvv.autosubhubclient.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkQualityRoundPolicyTest {
    @Test fun roundSpecsUseSixThreeOneWorkersAndExpectedLimits() {
        assertEquals(6, NetworkQualityRoundPolicy.spec(1).workers)
        assertEquals(5_000_000L, NetworkQualityRoundPolicy.spec(1).downloadLimitBps)
        assertEquals(3, NetworkQualityRoundPolicy.spec(2).workers)
        assertEquals(10_000_000L, NetworkQualityRoundPolicy.spec(2).downloadLimitBps)
        assertEquals(1_024L, NetworkQualityRoundPolicy.spec(1).uploadLimitBps)
        assertEquals(1_024L, NetworkQualityRoundPolicy.spec(2).uploadLimitBps)
        assertEquals(1_024L, NetworkQualityRoundPolicy.spec(3).uploadLimitBps)
        assertEquals(1, NetworkQualityRoundPolicy.spec(3).workers)
        assertEquals(0L, NetworkQualityRoundPolicy.spec(3).downloadLimitBps)
        assertEquals(0L, NetworkQualityRoundPolicy.spec(3).uploadLimitBps)
    }

    @Test fun eitherDirectionReachingTheLimitPromotes() {
        assertTrue(NetworkQualityRoundPolicy.decide(1, "measured", true, false).promote)
        assertTrue(NetworkQualityRoundPolicy.decide(1, "measured", false, true).promote)
        assertTrue(NetworkQualityRoundPolicy.decide(2, "measured", true, true).promote)
    }

    @Test fun uploadSaturationNeverPromotes() {
        val decision = NetworkQualityRoundPolicy.decide(1, "measured", false, true)
        assertFalse(decision.promote)
        assertTrue(decision.finished)
        assertEquals("download_below_limit", decision.reason)
    }

    @Test fun onlyWhenDownloadDoesNotReachTheLimitDoesTheNodeFinishEarly() {
        val decision = NetworkQualityRoundPolicy.decide(1, "measured", false, false)
        assertFalse(decision.promote)
        assertTrue(decision.finished)
        assertEquals("download_below_limit", decision.reason)
    }

    @Test fun failedMeasurementNeverPromotes() {
        val decision = NetworkQualityRoundPolicy.decide(1, "failed", true, true)
        assertFalse(decision.promote)
        assertTrue(decision.finished)
        assertEquals("measurement_failed", decision.reason)
    }

    @Test fun finalRoundNeverPromotesAgain() {
        val decision = NetworkQualityRoundPolicy.decide(3, "measured", true, true)
        assertFalse(decision.promote)
        assertTrue(decision.finished)
        assertEquals(null, NetworkQualityRoundPolicy.nextRound(3))
    }
}
