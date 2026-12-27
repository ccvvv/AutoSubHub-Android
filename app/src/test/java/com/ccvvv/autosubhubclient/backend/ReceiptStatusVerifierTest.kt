package com.ccvvv.autosubhubclient.backend

import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class ReceiptStatusVerifierTest {
    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private val candidate = "a".repeat(40)

    private fun receipt(schemaVersion: Int = 2): ByteArray =
        """{"schema_version":$schemaVersion,"status":"completed","candidate_commit":"$candidate"}"""
            .toByteArray(Charsets.UTF_8)

    @Test
    fun legacySchemaV1ReceiptRemainsVerifiable() {
        val local = receipt(schemaVersion = 1)
        val status = ReceiptStatusVerifier.verify(local, local.copyOf(), null)
        assertEquals("uploaded_pending", status.status)
        assertTrue(status.verified)
    }

    @Test
    fun exactRemotePendingBytesAreVerifiedAsUploadedPending() {
        val local = receipt()
        val status = ReceiptStatusVerifier.verify(local, local.copyOf(), null)
        assertEquals("uploaded_pending", status.status)
        assertTrue(status.verified)
        assertEquals(sha256(local), status.receiptSha256)
    }

    @Test
    fun durableProcessedRecordMustMatchExactReceiptShaAndCandidate() {
        val local = receipt()
        val record = """{"schema_version":1,"status":"processed","receipt_sha256":"${sha256(local)}","candidate_commit":"$candidate"}"""
            .toByteArray()
        val status = ReceiptStatusVerifier.verify(local, null, record)
        assertEquals("processed", status.status)
        assertTrue(status.verified)
    }

    @Test
    fun mismatchedProcessedRecordIsNotAccepted() {
        val local = receipt()
        val record = """{"schema_version":1,"status":"processed","receipt_sha256":"${"b".repeat(64)}","candidate_commit":"$candidate"}"""
            .toByteArray()
        val status = ReceiptStatusVerifier.verify(local, null, record)
        assertEquals("unverified", status.status)
        assertFalse(status.verified)
    }

    @Test
    fun differentRemotePendingReceiptDoesNotVerifyLocalReceipt() {
        val status = ReceiptStatusVerifier.verify(receipt(), """{"status":"completed"}""".toByteArray(), null)
        assertEquals("unverified", status.status)
        assertFalse(status.verified)
    }
    @Test
    fun largeNestedReceiptFileIsVerifiedWithStreamingParser() {
        val file = java.io.File.createTempFile("large-receipt-", ".json")
        try {
            file.bufferedWriter(Charsets.UTF_8).use { out ->
                out.write("""{"schema_version":2,"status":"completed","candidate_commit":"$candidate","nodes":[""")
                val node = """{"id":"node","samples":[{"download":123,"meta":{"region":"us","tags":["a","b","c"]}}]}"""
                var first = true
                var written = 0L
                while (written < 20L * 1024L * 1024L) {
                    if (!first) out.write(",")
                    out.write(node)
                    written += node.length + 1
                    first = false
                }
                out.write("]}")
            }
            val started = System.nanoTime()
            val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
                .joinToString("") { "%02x".format(it) }
            val processed = """{"schema_version":1,"status":"processed","receipt_sha256":"$digest","candidate_commit":"$candidate"}"""
                .toByteArray(Charsets.UTF_8)
            val status = ReceiptStatusVerifier.verify(file, null, processed)
            val elapsedMs = (System.nanoTime() - started) / 1_000_000L

            assertTrue("fixture should be about 20 MB", file.length() >= 19L * 1024L * 1024L)
            assertEquals("processed", status.status)
            assertTrue(status.verified)
            assertTrue("streaming parse should finish within 15 seconds; was ${elapsedMs}ms", elapsedMs < 15_000L)
            assertEquals(candidate, status.candidateCommit)
        } finally {
            file.delete()
        }
    }

}
