package com.ccvvv.autosubhubclient.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkQualityBatchPlanTest {
    @Test fun batchThresholdIsStrictlyGreaterThanOneThousand() {
        assertFalse(NetworkQualityBatchPlan.shouldBatch(0, 1000))
        assertFalse(NetworkQualityBatchPlan.shouldBatch(1, 1000))
        assertFalse(NetworkQualityBatchPlan.shouldBatch(1000, 1000))
        assertTrue(NetworkQualityBatchPlan.shouldBatch(1001, 1000))
    }

    @Test fun batchesScaleBeyondFiveThousandWithoutChangingTheRule() {
        assertEquals(listOf(1000, 1), NetworkQualityBatchPlan.chunks((1..1001).toList(), 1000).map { it.size })
        assertEquals(listOf(1000, 1000, 500), NetworkQualityBatchPlan.chunks((1..2500).toList(), 1000).map { it.size })
        assertEquals(listOf(1000, 1000, 1000, 1000, 1000), NetworkQualityBatchPlan.chunks((1..5000).toList(), 1000).map { it.size })
        assertEquals(List(10) { 1000 }, NetworkQualityBatchPlan.chunks((1..10000).toList(), 1000).map { it.size })
    }
}
