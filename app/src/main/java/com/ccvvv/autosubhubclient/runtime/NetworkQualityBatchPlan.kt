package com.ccvvv.autosubhubclient.runtime

/** Shared batching rule used by the real probe scheduler and its boundary tests. */
internal object NetworkQualityBatchPlan {
    fun shouldBatch(candidateCount: Int, batchSize: Int): Boolean {
        require(candidateCount >= 0) { "candidateCount must not be negative" }
        require(batchSize > 0) { "batchSize must be positive" }
        return candidateCount > batchSize
    }

    fun <T> chunks(items: List<T>, batchSize: Int): List<List<T>> {
        require(batchSize > 0) { "batchSize must be positive" }
        return items.chunked(batchSize)
    }
}
