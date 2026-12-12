package com.ccvvv.autosubhubclient.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SingBoxBatchExperimentTest {
    private fun input(id: String) = SingBoxBatchExperiment.NodeInput(
        id, mapOf("name" to "node-$id", "type" to "ss")
    )

    @Test
    fun keepsOriginalNodeIdsAndCapsBatchAtOneHundred() {
        val seen = mutableListOf<String>()
        val probe = SingBoxNodeProbe { proxy ->
            seen += proxy["name"].toString()
            SingBoxSingleNodeProbe.Result(true, "ss", 2080, 204, null)
        }
        val nodes = (1..125).map { input("raw-id-$it") }
        val outcome = SingBoxBatchExperiment(probe).run(nodes)
        assertEquals(125, outcome.requested)
        assertEquals(100, outcome.tested)
        assertEquals(100, outcome.passed)
        assertEquals("raw-id-1", outcome.receipt.getJSONArray("results")
            .getJSONObject(0).getString("node_id"))
        assertEquals("raw-id-100", outcome.receipt.getJSONArray("results")
            .getJSONObject(99).getString("node_id"))
        assertEquals(100, seen.size)
        assertTrue(outcome.receipt.getBoolean("truncated"))
    }

    @Test
    fun recordsFailureStageWithoutLosingNodeIdentity() {
        val probe = SingBoxNodeProbe {
            SingBoxSingleNodeProbe.Result(false, "vless", 2080, null,
                "invalid config", "config_conversion")
        }
        val outcome = SingBoxBatchExperiment(probe).run(listOf(input("node-original-7")))
        val row = outcome.receipt.getJSONArray("results").getJSONObject(0)
        assertEquals("node-original-7", row.getString("node_id"))
        assertEquals("config_conversion", row.getString("failure_stage"))
        assertEquals("failed", row.getString("status"))
        assertEquals(0, outcome.passed)
    }

    @Test
    fun rejectsDuplicateNodeIdsBeforeRunning() {
        var calls = 0
        val probe = SingBoxNodeProbe {
            calls++
            SingBoxSingleNodeProbe.Result(true, "ss", 2080, 204, null)
        }
        val error = runCatching {
            SingBoxBatchExperiment(probe).run(listOf(input("duplicate"), input("duplicate")))
        }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
        assertEquals(0, calls)
    }

    @Test
    fun marksSmallBatchAsNotTruncated() {
        val probe = SingBoxNodeProbe {
            SingBoxSingleNodeProbe.Result(false, "ss", 2080, 403, "HTTP 403", "proxy_http")
        }
        val outcome = SingBoxBatchExperiment(probe).run(listOf(input("one")))
        assertFalse(outcome.receipt.getBoolean("truncated"))
        assertEquals(1, outcome.receipt.getInt("tested_count"))
    }
}
