package com.ccvvv.autosubhubclient.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkQualityDnsPreflightFailureTest {
    @Test fun transportAndDnsFailuresHaveDistinctStages() {
        val stages = listOf(
            NetworkQualityDnsFailureStage.SOCKS_PROXY_CONNECT,
            NetworkQualityDnsFailureStage.SOCKS_NEGOTIATION,
            NetworkQualityDnsFailureStage.TARGET_TCP_CONNECT,
            NetworkQualityDnsFailureStage.SOCKS_CONNECT_REQUEST_WRITE,
            NetworkQualityDnsFailureStage.SOCKS_CONNECT_RESPONSE_HEADER,
            NetworkQualityDnsFailureStage.SOCKS_CONNECT_RESPONSE_ADDRESS,
            NetworkQualityDnsFailureStage.TLS_HANDSHAKE,
            NetworkQualityDnsFailureStage.HTTP_REQUEST,
            NetworkQualityDnsFailureStage.HTTP_READ,
            NetworkQualityDnsFailureStage.DNS_RESPONSE_PARSE,
            NetworkQualityDnsFailureStage.DNS_RESOLUTION
        )
        assertEquals(stages.size, stages.map { it.name }.toSet().size)
        assertTrue(stages.none { it.name == "DNS_ERROR" })
    }

    @Test fun failureMessageAndReceiptFieldsPreserveExactStageAndTimings() {
        val timings = NetworkQualityDnsPreflightTimings(
            socksConnectMs = 121,
            tcpConnectMs = 304,
            socksConnectRequestWriteMs = 22,
            socksConnectResponseHeaderMs = 41,
            socksConnectResponseAddressMs = 17,
            socksConnectResponseStatus = 0,
            tlsHandshakeMs = 0,
            httpRequestMs = 0,
            httpReadMs = 0,
            totalPreflightMs = 427
        )
        val failure = NetworkQualityDnsPreflightException(
            NetworkQualityDnsFailureStage.TARGET_TCP_CONNECT,
            "SOCKS CONNECT to DoH target timed out",
            timings
        )
        assertTrue(failure.message.orEmpty().contains("failure_stage=TARGET_TCP_CONNECT"))
        val json = failure.timings.toJson()
        assertEquals(121L, json.getLong("socks_connect_ms"))
        assertEquals(304L, json.getLong("tcp_connect_ms"))
        assertEquals(22L, json.getLong("socks_connect_request_write_ms"))
        assertEquals(41L, json.getLong("socks_connect_response_header_ms"))
        assertEquals(17L, json.getLong("socks_connect_response_address_ms"))
        assertEquals(0, json.getInt("socks_connect_response_status"))
        assertEquals(427L, json.getLong("total_preflight_ms"))
    }

    @Test fun realDnsFailuresAreNotReportedAsTransportTimeouts() {
        val failure = NetworkQualityDnsPreflightException(
            NetworkQualityDnsFailureStage.DNS_RESOLUTION,
            "NXDOMAIN",
            NetworkQualityDnsPreflightTimings(totalPreflightMs = 812)
        )
        assertTrue(failure.message.orEmpty().contains("failure_stage=DNS_RESOLUTION"))
        assertEquals(0L, failure.timings.tlsHandshakeMs)
    }
}
