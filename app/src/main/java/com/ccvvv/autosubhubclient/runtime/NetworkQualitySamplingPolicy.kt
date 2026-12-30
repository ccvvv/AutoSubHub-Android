package com.ccvvv.autosubhubclient.runtime

import kotlin.math.roundToLong

/** Rolling tail stability and summary calculations for serial Network Quality download samples. */
internal object NetworkQualitySamplingPolicy {
    const val MAX_SAMPLES = 10
    const val DEFAULT_DOWNLOAD_STABILITY_THRESHOLD_PCT = 15.0
    private const val DEFAULT_STEADY_WINDOW_MS = 2_000L

    data class Metrics(
        val meanBps: Long,
        val peakBps: Long,
        val last2sAverageBps: Long,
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

    /** Evaluate only the rolling tail window; earlier ramp-up is diagnostic, not a rejection. */
    fun stability(samplesBps: List<Double>, sampleTimesNanos: List<Long>, windowSeconds: Int = 3, thresholdPct: Double = DEFAULT_DOWNLOAD_STABILITY_THRESHOLD_PCT): Stability {
        require(samplesBps.size == sampleTimesNanos.size)
        require(windowSeconds > 0 && thresholdPct >= 0.0)
        val count = (windowSeconds + 1).coerceAtMost(samplesBps.size)
        val window = samplesBps.takeLast(count)
        val spanMs = if (count >= 2) (sampleTimesNanos.last() - sampleTimesNanos[sampleTimesNanos.size - count]) / 1_000_000L else 0L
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
    /** The last-two-second mean uses samples whose timestamps fall in that window. */
    fun metrics(
        samplesBps: List<Double>,
        sampleTimesNanos: List<Long>,
        steadyWindowMs: Long = DEFAULT_STEADY_WINDOW_MS,
        warmupSamplesToSkip: Int = 2,
        minimumSteadySamples: Int = 3
    ): Metrics {
        require(samplesBps.size == sampleTimesNanos.size) {
            "Network Quality sample values and timestamps must have the same size"
        }
        require(steadyWindowMs > 0L && warmupSamplesToSkip >= 0 && minimumSteadySamples >= 2)
        if (samplesBps.isEmpty()) return Metrics(0L, 0L, 0L, 0, 0L, warmupSamplesToSkip, emptyList(), emptyList())

        val mean = samplesBps.average().roundToLong().coerceAtLeast(0L)
        val peak = samplesBps.maxOrNull()!!.roundToLong().coerceAtLeast(0L)
        val cutoffNanos = sampleTimesNanos.last() - steadyWindowMs * 1_000_000L
        val steadyIndexes = samplesBps.indices.filter { index ->
            index >= warmupSamplesToSkip && sampleTimesNanos[index] >= cutoffNanos
        }
        val steadyTimes = steadyIndexes.map { sampleTimesNanos[it] }
        val observationMs = if (steadyTimes.size >= 2) {
            (steadyTimes.last() - steadyTimes.first()) / 1_000_000L
        } else 0L
        val complete = steadyIndexes.size >= minimumSteadySamples && observationMs >= steadyWindowMs
        val steadyValues = if (complete) steadyIndexes.map { samplesBps[it] } else emptyList()
        val steadyMean = if (complete) steadyValues.average().roundToLong().coerceAtLeast(0L) else 0L
        val firstSampleAt = sampleTimesNanos.first()
        val steadyOffsets = if (complete) steadyIndexes.map {
            (sampleTimesNanos[it] - firstSampleAt) / 1_000_000L
        } else emptyList()
        return Metrics(
            mean, peak, steadyMean,
            steadyIndexes.size, observationMs, warmupSamplesToSkip,
            steadyValues, steadyOffsets
        )
    }
}
