package com.ccvvv.autosubhubclient.runtime

import kotlin.math.roundToLong

/** Throughput sample summaries for sing-box Network Quality output. */
internal object NetworkQualitySamplingPolicy {
    const val DEFAULT_DOWNLOAD_STABILITY_THRESHOLD_PCT = 15.0
    private const val DEFAULT_DIAGNOSTIC_WINDOW_SECONDS = 3

    data class Metrics(
        val meanBps: Long,
        val peakBps: Long,
        val last3SamplesAverageBps: Long,
        val steadySampleCount: Int,
        val steadyObservationMs: Long,
        val warmupSamplesExcluded: Int,
        val steadySamplesBps: List<Double>,
        val steadySampleOffsetsMs: List<Long>
    )

    data class Stability(
        val windowSamples: Int,
        val observationMs: Long,
        val variationPct: Double,
        val dropFromPeakPct: Double,
        val rangePct: Double,
        val stable: Boolean
    )

    /** Stability is diagnostic only and never participates in the pass/fail gate. */
    fun stability(
        samplesBps: List<Double>,
        sampleTimesNanos: List<Long>,
        windowSeconds: Int = DEFAULT_DIAGNOSTIC_WINDOW_SECONDS,
        thresholdPct: Double = DEFAULT_DOWNLOAD_STABILITY_THRESHOLD_PCT
    ): Stability {
        require(samplesBps.size == sampleTimesNanos.size)
        require(windowSeconds > 0 && thresholdPct >= 0.0)
        val count = (windowSeconds + 1).coerceAtMost(samplesBps.size)
        val indexes = ((samplesBps.size - count).coerceAtLeast(0) until samplesBps.size).toList()
        val window = indexes.map { samplesBps[it] }
        val spanMs = if (count >= 2) {
            (sampleTimesNanos[indexes.last()] - sampleTimesNanos[indexes.first()]) / 1_000_000L
        } else 0L
        val mean = window.average()
        val variation = if (window.isEmpty() || mean <= 0.0) Double.POSITIVE_INFINITY else {
            val variance = window.sumOf { (it - mean) * (it - mean) } / window.size
            kotlin.math.sqrt(variance) / mean * 100.0
        }
        val peak = window.maxOrNull() ?: 0.0
        val last = window.lastOrNull() ?: 0.0
        val drop = if (peak > 0.0) ((peak - last).coerceAtLeast(0.0) / peak) * 100.0 else Double.POSITIVE_INFINITY
        val range = if (mean > 0.0 && window.isNotEmpty()) {
            ((peak - (window.minOrNull() ?: peak)) / mean) * 100.0
        } else Double.POSITIVE_INFINITY
        val complete = count >= windowSeconds + 1 && spanMs >= windowSeconds * 1000L
        return Stability(count, spanMs, variation, drop, range, complete && variation <= thresholdPct && drop <= thresholdPct)
    }

    /** Arithmetic mean of the last three positive independent throughput outputs. */
    fun metrics(
        samplesBps: List<Double>,
        sampleTimesNanos: List<Long>
    ): Metrics {
        require(samplesBps.size == sampleTimesNanos.size) {
            "Network Quality sample values and timestamps must have the same size"
        }
        if (samplesBps.isEmpty()) return Metrics(0L, 0L, 0L, 0, 0L, 0, emptyList(), emptyList())

        val mean = samplesBps.average().roundToLong().coerceAtLeast(0L)
        val peak = samplesBps.maxOrNull()!!.roundToLong().coerceAtLeast(0L)
        val tailIndexes = ((samplesBps.size - 3).coerceAtLeast(0) until samplesBps.size).toList()
        val tailValues = tailIndexes.map { samplesBps[it] }
        val tailTimes = tailIndexes.map { sampleTimesNanos[it] }
        val observationMs = if (tailTimes.size >= 2) {
            (tailTimes.last() - tailTimes.first()).coerceAtLeast(0L) / 1_000_000L
        } else 0L
        val tailAverage = if (tailValues.size == 3) {
            tailValues.average().roundToLong().coerceAtLeast(0L)
        } else 0L
        val firstSampleAt = sampleTimesNanos.first()
        val offsets = tailIndexes.map {
            (sampleTimesNanos[it] - firstSampleAt).coerceAtLeast(0L) / 1_000_000L
        }
        return Metrics(mean, peak, tailAverage, tailValues.size, observationMs, 0, tailValues, offsets)
    }
}
