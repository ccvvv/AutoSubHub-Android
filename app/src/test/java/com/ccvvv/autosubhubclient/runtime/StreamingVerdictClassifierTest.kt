package com.ccvvv.autosubhubclient.runtime

import org.junit.Assert.assertEquals
import org.junit.Test

class StreamingVerdictClassifierTest {
    private fun body(value: String) = value.toByteArray(Charsets.UTF_8)

    @Test fun genericHttp200DoesNotPassStreamingGate() {
        listOf("netflix", "youtube_premium", "disney_plus", "spotify", "tiktok").forEach { service ->
            assertEquals(service, "partial",
                StreamingVerdictClassifier.classify(service, 200, body("<html>Welcome</html>")).optString("status"))
        }
    }

    @Test fun redirectDoesNotCountAsUnlock() {
        assertEquals("partial",
            StreamingVerdictClassifier.classify("disney_plus", 302, byteArrayOf()).optString("status"))
    }

    @Test fun explicitRegionBlockIsNo() {
        assertEquals("no",
            StreamingVerdictClassifier.classify("spotify", 200,
                body("This content is not available in your country")).optString("status"))
        assertEquals("no",
            StreamingVerdictClassifier.classify("disney_plus", 200,
                body("您所在的地区无法观看")).optString("status"))
    }

    @Test fun forbiddenResponseIsNotAutomaticallyRegionalBlock() {
        assertEquals("unknown",
            StreamingVerdictClassifier.classify("netflix", 403,
                body("<html>Request blocked by security policy</html>")).optString("status"))
    }

    @Test fun legalRestrictionResponseIsNo() {
        assertEquals("no",
            StreamingVerdictClassifier.classify("disney_plus", 451, byteArrayOf()).optString("status"))
    }

    @Test fun onlySpecificNetflixTitleEvidenceCanPass() {
        assertEquals("yes",
            StreamingVerdictClassifier.classify("netflix", 200,
                body("<html>title id 80018499</html>")).optString("status"))
        assertEquals("partial",
            StreamingVerdictClassifier.classify("netflix", 200,
                body("<html>generic homepage</html>")).optString("status"))
    }

    @Test fun bilibiliApiReachabilityIsNotPlaybackProof() {
        assertEquals("partial",
            StreamingVerdictClassifier.classify("bilibili", 200,
                body("{\\"code\\":0}")).optString("status"))
    }

    @Test fun rateLimitRemainsUnknown() {
        assertEquals("unknown",
            StreamingVerdictClassifier.classify("tiktok", 429, byteArrayOf()).optString("status"))
    }
}
