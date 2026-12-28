package com.ccvvv.autosubhubclient.runtime

import kotlin.math.roundToLong

/** Trend and summary calculations for the serial Network Quality download samples. */
internal object NetworkQualitySamplingPolicy {
    const val MAX_SAMPLES = 10
    private const val TREND_WINDOW_SIZE = 3
    private const val DEFAULT_STEADY_WINDOW_MS = 2_000L

    data class Metrics(
        val meanBps: Long,
        val peakBps: Long,
        val last2sAverageBps: Long
    )

    data class SteadyWindowMetrics(
        val meanBps: Long,
        val sampleCount: Int,
        val spanMs: Long,
        val windowMs: Long
    ) {
        val isComplete: Boolean
            get() = sampleCount >= 3 && spanMs >= windowMs
    }

    /**
     * A complete trailing window requires at least three samples spanning
     * the entire requested duration; a short tail is not treated as steady.
     */
    fun lastWindowMetrics(
        samplesBps: List<Double>,
        sampleTimesNanos: List<Long>,
        windowMs: Long = DEFAULT_STEADY_WINDOW_MS
    ): SteadyWindowMetrics {
        require(samplesBps.size == sampleTimesNanos.size) {
            "Network Quality sample values and timestamps must have the same size"
        }
        require(windowMs > 0L)
        require(sampleTimesNanos.zipWithNext().all { (a, b) -> b >= a }) {
            "Network Quality sample timestamps must be monotonic"
        }
        val lastAt = sampleTimesNanos.lastOrNull()
            ?: return SteadyWindowMetrics(0L, 0, 0L, windowMs)
        val cutoffNanos = lastAt - windowMs * 1_000_000L
        val selected = samplesBps.indices.filter { sampleTimesNanos[it] >= cutoffNanos }
        val values = selected.map { samplesBps[it] }
        val spanMs = if (selected.size >= 2) {
            (sampleTimesNanos[selected.last()] - sampleTimesNanos[selected.first()]) / 1_000_000L
        } else 0L
        val mean = values.average().takeIf { it.isFinite() }?.roundToLong()?.coerceAtLeast(0L) ?: 0L
        return SteadyWindowMetrics(mean, selected.size, spanMs, windowMs)
    }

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
