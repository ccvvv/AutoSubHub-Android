package com.ccvvv.autosubhubclient.runtime

import kotlin.math.roundToLong

/** Rolling tail stability and summary calculations for serial Network Quality download samples. */
internal object NetworkQualitySamplingPolicy {
    const val MAX_SAMPLES = 120
    const val DEFAULT_DOWNLOAD_STABILITY_THRESHOLD_PCT = 15.0
    private const val RAMP_UP_MS = 3_000L
    private const val DEFAULT_STEADY_WINDOW_MS = 3_000L
    private const val MINIMUM_STEADY_SAMPLES = 4

    data class Metrics(
        val meanBps: Long,
        val peakBps: Long,
        val last3sAverageBps: Long,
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

    /** Stability is diagnostic only; callers may exclude the download ramp-up period. */
    fun stability(
        samplesBps: List<Double>,
        sampleTimesNanos: List<Long>,
        windowSeconds: Int = 3,
        thresholdPct: Double = DEFAULT_DOWNLOAD_STABILITY_THRESHOLD_PCT,
        ignoreBeforeNanos: Long = 0L
    ): Stability {
        require(samplesBps.size == sampleTimesNanos.size)
        require(windowSeconds > 0 && thresholdPct >= 0.0)
        val eligibleIndexes = samplesBps.indices.filter { sampleTimesNanos[it] >= ignoreBeforeNanos }
        val count = (windowSeconds + 1).coerceAtMost(eligibleIndexes.size)
        val indexes = eligibleIndexes.takeLast(count)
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
        val range = if (mean > 0.0 && window.isNotEmpty()) ((peak - (window.minOrNull() ?: peak)) / mean) * 100.0 else Double.POSITIVE_INFINITY
        val complete = count >= windowSeconds + 1 && spanMs >= windowSeconds * 1000L
        return Stability(count, spanMs, variation, drop, range, complete && variation <= thresholdPct && drop <= thresholdPct)
    }

    /** Mean of the latest complete 3-second window, excluding the first 3 seconds after Download starts. */
    fun metrics(
        samplesBps: List<Double>,
        sampleTimesNanos: List<Long>,
        downloadPhaseAtNanos: Long = sampleTimesNanos.firstOrNull() ?: 0L
    ): Metrics {
        require(samplesBps.size == sampleTimesNanos.size) {
            "Network Quality sample values and timestamps must have the same size"
        }
        if (samplesBps.isEmpty()) return Metrics(0L, 0L, 0L, 0, 0L, 0, emptyList(), emptyList())

        val mean = samplesBps.average().roundToLong().coerceAtLeast(0L)
        val peak = samplesBps.maxOrNull()!!.roundToLong().coerceAtLeast(0L)
        val rampUpEndNanos = downloadPhaseAtNanos + RAMP_UP_MS * 1_000_000L
        val cutoffNanos = sampleTimesNanos.last() - DEFAULT_STEADY_WINDOW_MS * 1_000_000L
        val warmupExcluded = sampleTimesNanos.count { it < rampUpEndNanos }
        val steadyIndexes = samplesBps.indices.filter { index ->
            sampleTimesNanos[index] >= rampUpEndNanos && sampleTimesNanos[index] >= cutoffNanos
        }
        val steadyTimes = steadyIndexes.map { sampleTimesNanos[it] }
        val observationMs = if (steadyTimes.size >= 2) {
            (steadyTimes.last() - steadyTimes.first()) / 1_000_000L
        } else 0L
        val complete = steadyIndexes.size >= MINIMUM_STEADY_SAMPLES && observationMs >= DEFAULT_STEADY_WINDOW_MS
        val steadyValues = if (complete) steadyIndexes.map { samplesBps[it] } else emptyList()
        val steadyMean = if (complete) steadyValues.average().roundToLong().coerceAtLeast(0L) else 0L
        val firstSampleAt = sampleTimesNanos.first()
        val steadyOffsets = if (complete) steadyIndexes.map {
            (sampleTimesNanos[it] - firstSampleAt) / 1_000_000L
        } else emptyList()
        return Metrics(
            mean, peak, steadyMean,
            steadyIndexes.size, observationMs, warmupExcluded,
            steadyValues, steadyOffsets
        )
    }
}
