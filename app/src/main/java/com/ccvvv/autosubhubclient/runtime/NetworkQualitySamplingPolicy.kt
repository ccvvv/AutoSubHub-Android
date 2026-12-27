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

    data class RpmObservation(val timestampNanos: Long, val rpm: Int)

    /** Last valid RPM observation inside the final steady window; missing means zero. */
    fun lastRpmInWindow(
        observations: List<RpmObservation>,
        windowEndNanos: Long,
        windowMs: Long = DEFAULT_STEADY_WINDOW_MS
    ): Int {
        require(windowMs > 0L)
        val windowStartNanos = windowEndNanos - windowMs * 1_000_000L
        return observations.lastOrNull {
            it.timestampNanos in windowStartNanos..windowEndNanos && it.rpm >= 0
        }?.rpm ?: 0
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
