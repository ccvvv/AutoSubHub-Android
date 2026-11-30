package com.ccvvv.autosubhubclient.backend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SubscriptionSourceRegistryCodecTest {
    @Test
    fun parsesExistingPublicRegistryIncludingDatePlaceholders() {
        val bytes = """
            {
              "schema_version": 1,
              "sources": [
                {"id":"source-001","name":"普通源","url":"https://example.com/sub.yaml","enabled":true},
                {"id":"source-002","name":"日期源","url":"https://example.com/{Y}/{mm}/{Ymd}.yaml","enabled":true}
              ]
            }
        """.trimIndent().toByteArray()
        val parsed = SubscriptionSourceRegistryCodec.parse(bytes)
        assertEquals(2, parsed.sources.size)
        assertEquals("source-003", SubscriptionSourceRegistryCodec.nextId(parsed.sources))
    }

    @Test
    fun rejectsCredentialsInUrl() {
        val source = SubscriptionSource("source-001", "私有源", "https://user:pass@example.com/sub.yaml")
        assertThrows(IllegalArgumentException::class.java) {
            SubscriptionSourceRegistryCodec.validateSource(source)
        }
    }

    @Test
    fun rejectsLikelySecretQueryParameters() {
        val source = SubscriptionSource("source-001", "Token源", "https://example.com/sub.yaml?token=secret")
        assertThrows(IllegalArgumentException::class.java) {
            SubscriptionSourceRegistryCodec.validateSource(source)
        }
    }

    @Test
    fun rejectsNonHttpsUrl() {
        val source = SubscriptionSource("source-001", "不安全源", "http://example.com/sub.yaml")
        assertThrows(IllegalArgumentException::class.java) {
            SubscriptionSourceRegistryCodec.validateSource(source)
        }
    }

    @Test
    fun rejectsDuplicateIdsAndUrls() {
        val bytes = """
            {
              "schema_version": 1,
              "sources": [
                {"id":"source-001","name":"源一","url":"https://example.com/a.yaml"},
                {"id":"source-001","name":"源二","url":"https://example.com/b.yaml"}
              ]
            }
        """.trimIndent().toByteArray()
        assertThrows(IllegalArgumentException::class.java) {
            SubscriptionSourceRegistryCodec.parse(bytes)
        }
    }
}
