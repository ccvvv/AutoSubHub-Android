package com.ccvvv.autosubhubclient.runtime

import kotlin.math.roundToLong

/** Trend and summary calculations for the serial Network Quality download samples. */
internal object NetworkQualitySamplingPolicy {
    const val MAX_SAMPLES = 10
    private const val DEFAULT_STEADY_WINDOW_MS = 2_000L

    data class Metrics(
        val meanBps: Long,
        val peakBps: Long,
        val last2sAverageBps: Long
    )

    /**
     * Compare the latest three samples with the three immediately before them.
     * A rise greater than 10% means the throughput is still ramping up.
     */
    fun isStillRising(samples: List<Double>, riseRatio: Double = 1.10): Boolean {
        if (samples.size < TREND_WINDOW_SIZE * 2) return false
        require(riseRatio > 1.0)
        val six = samples.takeLast(TREND_WINDOW_SIZE * 2)
        val previousMean = six.take(TREND_WINDOW_SIZE).average()
        val recentMean = six.takeLast(TREND_WINDOW_SIZE).average()
        return previousMean > 0.0 && recentMean > previousMean * riseRatio
    }

    data class Stability(
        val windowSamples: Int,
        val observationMs: Long,
        val variationPct: Double,
        val dropFromPeakPct: Double,
        val rangePct: Double,
        val stable: Boolean
    )

    /** Evaluate only the rolling tail window; earlier ramp-up is diagnostic, not a rejection. */
    fun stability(samplesBps: List<Double>, sampleTimesNanos: List<Long>, windowSeconds: Int = 3, thresholdPct: Double = 5.0): Stability {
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
        return Stability(count, spanMs, variation, drop, range, complete && variation <= thresholdPct && range <= thresholdPct && drop <= thresholdPct)
    }
    /** The last-two-second mean uses samples whose timestamps fall in that window. */
    fun metrics(
        samplesBps: List<Double>,
        sampleTimesNanos: List<Long>,
        steadyWindowMs: Long = DEFAULT_STEADY_WINDOW_MS
    ): Metrics {
        require(samplesBps.size == sampleTimesNanos.size) {
            "Network Quality sample values and timestamps must have the same size"
        }
        require(steadyWindowMs > 0L)
        if (samplesBps.isEmpty()) return Metrics(0L, 0L, 0L)

        val mean = samplesBps.average().roundToLong().coerceAtLeast(0L)
        val peak = samplesBps.maxOrNull()!!.roundToLong().coerceAtLeast(0L)
        val cutoffNanos = sampleTimesNanos.last() - steadyWindowMs * 1_000_000L
        val steadySamples = samplesBps.filterIndexed { index, _ ->
            sampleTimesNanos[index] >= cutoffNanos
        }
        val steadyMean = steadySamples.average().roundToLong().coerceAtLeast(0L)
        return Metrics(mean, peak, steadyMean)
    }
}
