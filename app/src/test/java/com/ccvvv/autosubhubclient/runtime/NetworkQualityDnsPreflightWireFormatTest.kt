package com.ccvvv.autosubhubclient.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkQualityDnsPreflightWireFormatTest {
    private fun u16(value: Int) = byteArrayOf((value ushr 8).toByte(), value.toByte())

    private fun qname(name: String): ByteArray = buildList<Byte> {
        name.split('.').forEach { label ->
            val bytes = label.toByteArray(Charsets.US_ASCII)
            add(bytes.size.toByte())
            bytes.forEach(::add)
        }
        add(0)
    }.toByteArray()

    private fun response(id: Int, rcode: Int = 0, type: Int = 1, rdata: ByteArray = byteArrayOf(203.toByte(), 0, 113, 7)): ByteArray {
        val question = qname("example.test") + byteArrayOf(0, 1, 0, 1)
        val answer = byteArrayOf(0xc0.toByte(), 0x0c, (type ushr 8).toByte(), type.toByte(), 0, 1,
            0, 0, 0, 60) + u16(rdata.size) + rdata
        return u16(id) + u16(0x8180 or rcode) + u16(1) + u16(if (rcode == 0) 1 else 0) +
            u16(0) + u16(0) + question + if (rcode == 0) answer else byteArrayOf()
    }

    @Test fun queryUsesDnsMessageQuestionAndRecursionDesired() {
        val query = NetworkQualityDnsPreflight.buildWireDnsQuery("example.test", 0x1234)
        assertEquals(0x12, query.packet[0].toInt() and 255)
        assertEquals(0x34, query.packet[1].toInt() and 255)
        assertEquals(1, query.packet[2].toInt() and 1)
        assertEquals(1, query.packet[5].toInt() and 255)
        assertEquals(1, query.packet.last().toInt() and 255)
        assertEquals(0, query.packet[query.packet.size - 2].toInt() and 255)
    }

    @Test fun parsesARecordAndRejectsMismatchedTransactionId() {
        val parsed = NetworkQualityDnsPreflight.parseWireDnsAnswer(response(0x1234), 0x1234)
        assertEquals(listOf("203.0.113.7"), parsed.addresses)
        assertTrue(runCatching {
            NetworkQualityDnsPreflight.parseWireDnsAnswer(response(0x1234), 0x4321)
        }.exceptionOrNull() is NetworkQualityDnsPreflight.DnsAnswerException)
        assertTrue(runCatching {
            NetworkQualityDnsPreflight.parseWireDnsAnswer(response(0x1234), 0x1234, "other.test")
        }.exceptionOrNull() is NetworkQualityDnsPreflight.DnsAnswerException)
    }

    @Test fun nxdomainRemainsDnsResolutionFailureNotTransportFailure() {
        val answer = NetworkQualityDnsPreflight.parseWireDnsAnswer(response(0x1234, rcode = 3), 0x1234)
        assertEquals(3, answer.status)
        val error = runCatching {
            NetworkQualityDnsPreflight.resolveWireDnsChain("example.test") { answer }
        }.exceptionOrNull() as NetworkQualityDnsPreflight.DnsAnswerException
        assertEquals(3, error.dnsStatus)
    }

    @Test fun resolvesCnameFollowUpUsingWireAnswers() {
        val cnameData = qname("edge.example.test")
        val resolved = NetworkQualityDnsPreflight.resolveWireDnsChain("example.test") { name ->
            if (name == "example.test") {
                NetworkQualityDnsPreflight.parseWireDnsAnswer(response(0x1234, type = 5, rdata = cnameData), 0x1234)
            } else {
                NetworkQualityDnsPreflight.parseWireDnsAnswer(response(0x1234), 0x1234)
            }
        }
        assertEquals(listOf("203.0.113.7"), resolved)
    }
}
