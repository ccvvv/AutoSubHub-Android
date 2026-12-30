package com.ccvvv.autosubhubclient.runtime

import kotlin.math.roundToLong

/** Rolling tail stability and summary calculations for serial Network Quality download samples. */
internal object NetworkQualitySamplingPolicy {
    const val MAX_SAMPLES = 120
    const val DEFAULT_DOWNLOAD_STABILITY_THRESHOLD_PCT = 15.0
    const val DEFAULT_STEADY_WINDOW_MS = 3_000L
    const val MIN_STEADY_SAMPLES = 4

    data class Metrics(
        val meanBps: Long,
        val peakBps: Long,
        val last3sAverageBps: Long,
        val last3sSampleCount: Int,
        val last3sObservationMs: Long,
        val last3sComplete: Boolean,
        val last2sAverageBps: Long = 0L
    )

    data class Stability(
        val windowSamples: Int,
        val observationMs: Long,
        val variationPct: Double,
        val dropFromPeakPct: Double,
        val rangePct: Double,
        /** True means a complete three-second sample window exists; variation is diagnostic only. */
        val stable: Boolean
    )

    /** Evaluate the last three seconds. A complete window needs >=4 samples spanning >=3000ms. */
    fun stability(samplesBps: List<Double>, sampleTimesNanos: List<Long>, windowSeconds: Int = 3, thresholdPct: Double = DEFAULT_DOWNLOAD_STABILITY_THRESHOLD_PCT, ignoreBeforeNanos: Long = 0L): Stability {
        require(samplesBps.size == sampleTimesNanos.size)
        require(windowSeconds > 0 && thresholdPct >= 0.0)
        if (samplesBps.isEmpty()) return Stability(0, 0, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, false)
        val eligible = sampleTimesNanos.indices.filter { sampleTimesNanos[it] >= ignoreBeforeNanos }
        if (eligible.isEmpty()) return Stability(0, 0, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, false)
        val cutoff = sampleTimesNanos[eligible.last()] - windowSeconds * 1_000_000_000L
        val indices = eligible.filter { sampleTimesNanos[it] >= cutoff }
        val window = indices.map { samplesBps[it] }
        val spanMs = if (indices.size >= 2) (sampleTimesNanos[indices.last()] - sampleTimesNanos[indices.first()]) / 1_000_000L else 0L
        val mean = window.average()
        val variation = if (window.isEmpty() || mean <= 0.0) Double.POSITIVE_INFINITY else {
            val variance = window.sumOf { (it - mean) * (it - mean) } / window.size
            kotlin.math.sqrt(variance) / mean * 100.0
        }
        val peak = window.maxOrNull() ?: 0.0
        val last = window.lastOrNull() ?: 0.0
        val drop = if (peak > 0.0) ((peak - last).coerceAtLeast(0.0) / peak) * 100.0 else Double.POSITIVE_INFINITY
        val range = if (mean > 0.0 && window.isNotEmpty()) ((peak - (window.minOrNull() ?: peak)) / mean) * 100.0 else Double.POSITIVE_INFINITY
        val complete = indices.size >= MIN_STEADY_SAMPLES && spanMs >= windowSeconds * 1000L
        return Stability(indices.size, spanMs, variation, drop, range, complete)
    }

    /** Whole-run mean/peak are diagnostic; only a complete timestamp-covered 3s mean is gate-eligible. */
    fun metrics(
        samplesBps: List<Double>,
        sampleTimesNanos: List<Long>,
        steadyWindowMs: Long = DEFAULT_STEADY_WINDOW_MS,
        ignoreBeforeNanos: Long = 0L
    ): Metrics {
        require(samplesBps.size == sampleTimesNanos.size) {
            "Network Quality sample values and timestamps must have the same size"
        }
        require(steadyWindowMs > 0L)
        if (samplesBps.isEmpty()) return Metrics(0L, 0L, 0L, 0, 0L, false, 0L)

        val mean = samplesBps.average().roundToLong().coerceAtLeast(0L)
        val peak = samplesBps.maxOrNull()!!.roundToLong().coerceAtLeast(0L)
        val eligible = sampleTimesNanos.indices.filter { sampleTimesNanos[it] >= ignoreBeforeNanos }
        val cutoffNanos = eligible.lastOrNull()?.let { sampleTimesNanos[it] - steadyWindowMs * 1_000_000L } ?: Long.MAX_VALUE
        val steadySamples = eligible.filter { sampleTimesNanos[it] >= cutoffNanos }
        val steadyValues = steadySamples.map { samplesBps[it] }
        val observationMs = if (steadySamples.size >= 2) {
            (sampleTimesNanos[steadySamples.last()] - sampleTimesNanos[steadySamples.first()]) / 1_000_000L
        } else 0L
        val complete = steadySamples.size >= MIN_STEADY_SAMPLES && observationMs >= steadyWindowMs
        val steadyMean = if (complete) steadyValues.average().roundToLong().coerceAtLeast(0L) else 0L
        val cutoff2s = eligible.lastOrNull()?.let { sampleTimesNanos[it] - 2_000_000_000L } ?: Long.MAX_VALUE
        val last2s = eligible.filter { sampleTimesNanos[it] >= cutoff2s }.map { samplesBps[it] }
            .takeIf { it.isNotEmpty() }?.average()?.roundToLong()?.coerceAtLeast(0L) ?: 0L
        return Metrics(mean, peak, steadyMean, steadySamples.size, observationMs, complete, last2s)
    }
}
