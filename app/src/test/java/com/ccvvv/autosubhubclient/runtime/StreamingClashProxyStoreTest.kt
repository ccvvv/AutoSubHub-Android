package com.ccvvv.autosubhubclient.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import java.io.File

class StreamingClashProxyStoreTest {
    @Test
    fun preservesYamlScalarTypesAndQuotedStrings() {
        withTempDir { dir ->
            val source = File(dir, "candidate.yaml")
            source.writeText(
                """
                mixed-port: 7890
                allow-lan: true
                proxies:
                  - name: node-a
                    type: ss
                    server: example.com
                    port: 443
                    tls: true
                    udp: false
                    servername: "443"
                """.trimIndent()
            )
            val store = StreamingClashProxyStore.parse(source, File(dir, "work"))
            try {
                val parsed = Yaml(SafeConstructor(LoaderOptions()))
                    .load<Map<*, *>>(String(store.dumpBatchYaml(store.orderedNames), Charsets.UTF_8))
                val proxy = (parsed["proxies"] as List<*>).single() as Map<*, *>
                assertEquals(443, proxy["port"])
                assertEquals(true, proxy["tls"])
                assertEquals(false, proxy["udp"])
                assertEquals("443", proxy["servername"])
                assertEquals(7890, parsed["mixed-port"])
                assertEquals(true, parsed["allow-lan"])
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun fallsBackToSafeConstructorForAliasesAndMergeKeys() {
        withTempDir { dir ->
            val source = File(dir, "candidate.yaml")
            source.writeText(
                """
                defaults: &defaults
                  port: 443
                  tls: true
                proxies:
                  - <<: *defaults
                    name: node-a
                    type: ss
                    server: example.com
                """.trimIndent()
            )
            val store = StreamingClashProxyStore.parse(source, File(dir, "work"))
            try {
                assertEquals(listOf("node-a"), store.orderedNames)
                val parsed = Yaml(SafeConstructor(LoaderOptions()))
                    .load<Map<*, *>>(String(store.dumpBatchYaml(store.orderedNames), Charsets.UTF_8))
                val proxy = (parsed["proxies"] as List<*>).single() as Map<*, *>
                assertEquals(443, proxy["port"])
                assertEquals(true, proxy["tls"])
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun streamsThirtyFiveThousandProxyRecordsInOriginalOrder() {
        withTempDir { dir ->
            val source = File(dir, "candidate.yaml")
            source.bufferedWriter().use { writer ->
                writer.appendLine("proxies:")
                repeat(35_000) { index ->
                    writer.appendLine("  - name: node-$index")
                    writer.appendLine("    type: ss")
                    writer.appendLine("    server: example.com")
                    writer.appendLine("    port: 443")
                    writer.appendLine("    tls: true")
                }
            }
            val store = StreamingClashProxyStore.parse(source, File(dir, "work"))
            try {
                assertEquals(35_000, store.orderedNames.size)
                assertEquals("node-0", store.orderedNames.first())
                assertEquals("node-34999", store.orderedNames.last())
                val selected = Yaml(SafeConstructor(LoaderOptions()))
                    .load<Map<*, *>>(String(store.dumpBatchYaml(listOf("node-0", "node-34999")), Charsets.UTF_8))
                val proxies = selected["proxies"] as List<*>
                assertEquals(2, proxies.size)
                assertTrue((proxies.first() as Map<*, *>)["port"] is Int)
            } finally {
                store.close()
            }
        }
    }

    private fun withTempDir(block: (File) -> Unit) {
        val dir = java.nio.file.Files.createTempDirectory("streaming-proxy-store-test-").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }
}
