package com.ccvvv.autosubhubclient.backend

import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Test

class NodeIdentityTest {
    private val fingerprint = "b5d71b09b494ebb876ce6bc9d7ec0552ffad6a0e1b2a097fb55a48367d9fcec7"

    @Test
    fun fingerprintMatchesBackendCanonicalJsonIdentityAndIgnoresDisplayName() {
        val proxy = linkedMapOf<String, Any?>(
            "name" to "source-node",
            "type" to "ss",
            "server" to "one.example",
            "port" to 443,
            "cipher" to "aes-128-gcm",
            "password" to "test-password"
        )
        assertEquals(
            "0dc21c1324ce317b90eb3f0c3b229016c9b65b7771fb57b845da634dbf141c63",
            NodeIdentity.fingerprint(proxy)
        )
        proxy["name"] = "renamed-node"
        assertEquals(
            "0dc21c1324ce317b90eb3f0c3b229016c9b65b7771fb57b845da634dbf141c63",
            NodeIdentity.fingerprint(proxy)
        )
    }

    @Test
    fun matchesBackendForNestedUnicodeBooleanNullAndArrayValues() {
        val proxy = linkedMapOf<String, Any?>(
            "name" to "节点🌐",
            "type" to "vless",
            "server" to "例子.example",
            "port" to 8443,
            "uuid" to "abc-123",
            "tls" to linkedMapOf(
                "enabled" to true,
                "server_name" to "xn--fsqu00a.example",
                "alpn" to listOf("h2", "http/1.1"),
                "reality" to null
            ),
            "udp" to false,
            "extra" to listOf(1, 2, 3)
        )
        assertEquals(
            "a1d680c748b16d61f8ccfb43db48c1720858aa609103f1aca2e105c6eb40fc30",
            NodeIdentity.fingerprint(proxy)
        )
    }

    @Test
    fun matchesPythonFloatFormattingIncludingExponentAndNegativeZero() {
        val scientific = linkedMapOf<String, Any?>(
            "name" to "float-small", "type" to "vmess", "server" to "float.example",
            "port" to 443, "ratio" to 1e-7, "limit" to 1e16
        )
        assertEquals(
            "b98c26ce97df0a6db978e6537b4319da277a350c80e5a5a98158ab9b09d4414b",
            NodeIdentity.fingerprint(scientific)
        )
        val fixed = linkedMapOf<String, Any?>(
            "name" to "float-plain", "type" to "vmess", "server" to "float.example",
            "port" to 443, "ratio" to 1e-4, "negative_zero" to -0.0
        )
        assertEquals(
            "84fd1f330bb7da93f5de4bc9dc8429595a6a7e0b899e7eed4c988037d436c8e2",
            NodeIdentity.fingerprint(fixed)
        )
    }

    @Test
    fun acceptsCanonicalFullSha256FromManifestWithoutParsingYaml() {
        val manifest = JSONObject()
            .put("unique_candidates", 1)
            .put("nodes", JSONArray().put(
                JSONObject().put("name", "display-name")
                    .put("node_id", fingerprint).put("fingerprint", fingerprint)
            ))
        assertEquals(mapOf("display-name" to fingerprint),
            NodeIdentity.validateManifest(manifest))
    }

    @Test
    fun preservesEmojiAndTrailingSpaceExactlyAsMihomoProxyName() {
        val exactName = "🐉ConfigV2RayNG "
        val manifest = JSONObject().put("nodes", JSONArray().put(
            JSONObject().put("name", exactName).put("node_id", fingerprint)
        ))
        assertEquals(mapOf(exactName to fingerprint),
            NodeIdentity.validateManifest(manifest))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsLegacyTwentyCharacterNodeId() {
        val manifest = JSONObject().put("nodes", JSONArray().put(
            JSONObject().put("name", "display-name").put("node_id", fingerprint.take(20))
        ))
        NodeIdentity.validateManifest(manifest)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsFingerprintFieldThatDiffersFromNodeId() {
        val manifest = JSONObject().put("nodes", JSONArray().put(
            JSONObject().put("name", "display-name")
                .put("node_id", fingerprint)
                .put("fingerprint", "a".repeat(64))
        ))
        NodeIdentity.validateManifest(manifest)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsDuplicateNodeNamesOrIds() {
        val nodes = JSONArray()
            .put(JSONObject().put("name", "same").put("node_id", fingerprint))
            .put(JSONObject().put("name", "same").put("node_id", "a".repeat(64)))
        NodeIdentity.validateManifest(JSONObject().put("nodes", nodes))
    }

    @Test
    fun matchesPythonEscapingAndUnicodeCodePointKeyOrdering() {
        val proxy = linkedMapOf<String, Any?>(
            "name" to "ignored",
            "type" to "ss",
            "server" to "slash/quote\"backslash\\\\line\\nend\\tcontrol\\u0001",
            "port" to 443,
            "unicode" to "😀",
            "extra" to linkedMapOf(
                "\\uE000" to "private",
                "\\uD800\\uDC00" to "supplementary"
            )
        )
        assertEquals(
            "e65768d3924493e24edb028c40d24555ec833eadb32b7a53d8188febfd87a639",
            NodeIdentity.fingerprint(proxy)
        )
    }

}
