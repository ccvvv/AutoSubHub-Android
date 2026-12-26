package com.ccvvv.autosubhubclient.runtime

/** Deterministic download confirmation state; timestamps are monotonic milliseconds. */
internal class NetworkQualityDownloadConfirmation(
    private val phaseStartedAtMs: Long,
    private val minimumSpeedBps: Double,
    private val minimumDurationMs: Long,
    private val noDownloadTimeoutMs: Long,
    private val schedulingGraceMs: Long = 500L
) {
    private var qualifyingSinceMs: Long? = null
    private var confirmedAtMs: Long? = null
    private var everQualified = false

    data class Snapshot(val confirmed: Boolean, val failed: Boolean, val qualifyingSinceMs: Long?, val confirmedAtMs: Long?, val reason: String?)

    fun onSample(speedBps: Double, atMs: Long): Snapshot {
        if (confirmedAtMs != null) return snapshot(false)
        if (speedBps >= minimumSpeedBps) {
            everQualified = true
            if (qualifyingSinceMs == null) qualifyingSinceMs = atMs
            if (atMs - qualifyingSinceMs!! >= minimumDurationMs) {
                confirmedAtMs = atMs
                return snapshot(false)
            }
        } else {
            qualifyingSinceMs = null
        }
        return snapshot(false)
    }

    fun evaluateTimeout(nowMs: Long): Snapshot {
        if (confirmedAtMs != null) return snapshot(false)
        val initialDeadline = phaseStartedAtMs + noDownloadTimeoutMs
        val firstSampleDeadline = initialDeadline + schedulingGraceMs
        val hardDeadline = initialDeadline + minimumDurationMs + schedulingGraceMs * 2L
        val since = qualifyingSinceMs
        val deadline = when {
            since != null -> minOf(since + minimumDurationMs + schedulingGraceMs, hardDeadline)
            everQualified -> hardDeadline
            else -> firstSampleDeadline
        }
        // Equality remains eligible: the reader may have enqueued a sample at this instant.
        if (nowMs <= deadline) return snapshot(false)
        return snapshot(true, if (everQualified) "download_confirmation_timeout" else "no_valid_download_sample")
    }

    private fun snapshot(failed: Boolean, reason: String? = null) = Snapshot(confirmedAtMs != null, failed, qualifyingSinceMs, confirmedAtMs, reason)
}