package com.ccvvv.autosubhubclient.backend

import android.util.JsonReader
import android.util.JsonToken
import java.io.ByteArrayInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.security.MessageDigest

data class RemoteReceiptStatus(
    val status: String,
    val verified: Boolean,
    val receiptSha256: String,
    val candidateCommit: String?,
    val detail: String
)

/**
 * Verifies receipt metadata without materializing the potentially very large receipt JSON tree.
 * Large node/sample/manifest fields are skipped by JsonReader with bounded memory.
 */
object ReceiptStatusVerifier {
    fun verify(
        localReceiptBytes: ByteArray,
        remotePendingBytes: ByteArray?,
        remoteProcessedBytes: ByteArray?
    ): RemoteReceiptStatus {
        require(localReceiptBytes.isNotEmpty()) { "Local receipt is empty" }
        return verify(
            ByteArrayInputStream(localReceiptBytes),
            localReceiptBytes.size.toLong(),
            remotePendingBytes,
            remoteProcessedBytes,
            sha256(localReceiptBytes)
        )
    }

    fun verify(
        localReceiptFile: File,
        remotePendingBytes: ByteArray?,
        remoteProcessedBytes: ByteArray?
    ): RemoteReceiptStatus {
        require(localReceiptFile.isFile && localReceiptFile.length() > 0L) { "Local receipt is empty" }
        val digest = sha256(localReceiptFile)
        return FileInputStream(localReceiptFile).use { input ->
            verify(input, localReceiptFile.length(), remotePendingBytes, remoteProcessedBytes, digest)
        }
    }

    private fun verify(
        localInput: InputStream,
        localLength: Long,
        remotePendingBytes: ByteArray?,
        remoteProcessedBytes: ByteArray?,
        digest: String
    ): RemoteReceiptStatus {
        val local = localInput.use { readReceiptMetadata(it) }
        require(local.schemaVersion in setOf(1, 2) && local.status == "completed") {
            "Local receipt is not a completed schema-v1/v2 receipt"
        }
        val candidate = local.candidateCommit?.takeIf { it.isNotBlank() }

        if (remoteProcessedBytes != null) {
            val record = readProcessedMetadata(remoteProcessedBytes)
            val matches = record.schemaVersion == 1 &&
                record.status == "processed" &&
                record.receiptSha256.equals(digest, true) &&
                record.candidateCommit == candidate
            if (!matches) {
                return RemoteReceiptStatus(
                    "unverified", false, digest, candidate,
                    "Remote processed record does not match local receipt SHA/candidate commit"
                )
            }
            return RemoteReceiptStatus(
                "processed", true, digest, candidate,
                "GitHub durable processed record matches exact local receipt SHA"
            )
        }

        // A byte-for-byte SHA-256 match proves the pending receipt is the same JSON.
        // Do not parse the remote 20 MB body a second time just to re-read candidate_commit.
        if (remotePendingBytes != null && sha256(remotePendingBytes) == digest) {
            return RemoteReceiptStatus(
                "uploaded_pending", true, digest, candidate,
                "GitHub latest receipt matches exact local receipt bytes"
            )
        }

        return RemoteReceiptStatus(
            "unverified", false, digest, candidate,
            "No matching pending receipt or durable processed record exists on GitHub"
        )
    }

    private data class ReceiptMetadata(
        val schemaVersion: Int,
        val status: String?,
        val candidateCommit: String?
    )

    private data class ProcessedMetadata(
        val schemaVersion: Int,
        val status: String?,
        val receiptSha256: String?,
        val candidateCommit: String?
    )

    private fun readReceiptMetadata(input: InputStream): ReceiptMetadata =
        InputStreamReader(BufferedInputStream(input, 64 * 1024), Charsets.UTF_8).use { reader ->
            JsonReader(reader).use { json ->
                json.beginObject()
                var schemaVersion = -1
                var status: String? = null
                var candidateCommit: String? = null
                while (json.hasNext()) {
                    when (json.nextName()) {
                        "schema_version" -> schemaVersion = readIntValue(json)
                        "status" -> status = readStringValue(json)
                        "candidate_commit" -> candidateCommit = readStringValue(json)
                        else -> json.skipValue()
                    }
                }
                json.endObject()
                require(json.peek() == JsonToken.END_DOCUMENT) { "Unexpected content after local receipt JSON" }
                ReceiptMetadata(schemaVersion, status, candidateCommit)
            }
        }

    private fun readProcessedMetadata(bytes: ByteArray): ProcessedMetadata =
        InputStreamReader(ByteArrayInputStream(bytes), Charsets.UTF_8).use { reader ->
            JsonReader(reader).use { json ->
                json.beginObject()
                var schemaVersion = -1
                var status: String? = null
                var receiptSha256: String? = null
                var candidateCommit: String? = null
                while (json.hasNext()) {
                    when (json.nextName()) {
                        "schema_version" -> schemaVersion = readIntValue(json)
                        "status" -> status = readStringValue(json)
                        "receipt_sha256" -> receiptSha256 = readStringValue(json)
                        "candidate_commit" -> candidateCommit = readStringValue(json)
                        else -> json.skipValue()
                    }
                }
                json.endObject()
                ProcessedMetadata(schemaVersion, status, receiptSha256, candidateCommit)
            }
        }

    private fun readIntValue(json: JsonReader): Int = when (json.peek()) {
        JsonToken.NUMBER, JsonToken.STRING -> json.nextString().toIntOrNull() ?: -1
        JsonToken.NULL -> { json.nextNull(); -1 }
        else -> { json.skipValue(); -1 }
    }

    private fun readStringValue(json: JsonReader): String? = when (json.peek()) {
        JsonToken.STRING, JsonToken.NUMBER -> json.nextString()
        JsonToken.NULL -> { json.nextNull(); null }
        else -> { json.skipValue(); null }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        BufferedInputStream(FileInputStream(file), 64 * 1024).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
