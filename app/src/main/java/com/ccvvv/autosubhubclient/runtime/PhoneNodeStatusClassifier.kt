package com.ccvvv.autosubhubclient.runtime

/**
 * Converts independent phone-side evidence into a lifecycle status.
 *
 * A node is never declared dead from one failed URL or one failed run. The
 * caller must provide two complete delay rounds, nine application outcomes,
 * a failed real transfer, and a successful same-batch control node before
 * this classifier can return confirmed_dead.
 */
object PhoneNodeStatusClassifier {
    const val MIN_DOWNLOAD_SPEED_BPS = 200000L
    private val transportFailures = setOf(
        "timeout", "connection_failed", "dns_failed", "tls_failed"
    )

    fun classify(
        delayTransportFailureCounts: List<Int>,
        applicationStatuses: List<String>,
        downloadStatus: String,
        controlNodeAvailable: Boolean,
        downloadSpeedBps: Long? = null,
        requiredApplicationPasses: Int = 5,
        exitIpStatus: String = "unknown"
    ): String {
        val passedApps = applicationStatuses.count { it == "passed" }

        if (passedApps >= requiredApplicationPasses && downloadStatus == "passed") {
            // A successful status without a measured speed is incomplete evidence.
            if (downloadSpeedBps == null) return "insufficient_data"
            // A completed transfer below the declared 200 KB/s minimum is not a usable pass.
            if (downloadSpeedBps < MIN_DOWNLOAD_SPEED_BPS) {
                return "temporarily_failed"
            }
            if (exitIpStatus != "passed") {
                return if (exitIpStatus == "failed") "temporarily_failed" else "insufficient_data"
            }
            return "passed"
        }

        if (applicationStatuses.any { it == "service_restricted" || it == "http_rejected" } ||
            downloadStatus == "service_restricted" || downloadStatus == "http_rejected") {
            return "service_restricted"
        }

        if (downloadStatus == "passed") {
            return if (passedApps > 0) "service_restricted" else "insufficient_data"
        }

        if (applicationStatuses.any { it == "test_error" } || downloadStatus == "test_error") {
            return "test_error"
        }

        // Each round must independently fail all five connectivity URLs with
        // transport timeouts; HTTP rejections do not count as node death.
        val repeatedDelayFailure = delayTransportFailureCounts.size >= 2 &&
            delayTransportFailureCounts.all { it == 5 }
        val allApplicationsTransportFailed = applicationStatuses.size == 9 &&
            applicationStatuses.all { it in transportFailures }
        val transferTransportFailed = downloadStatus in transportFailures

        if (repeatedDelayFailure && allApplicationsTransportFailed && transferTransportFailed) {
            return if (controlNodeAvailable) "confirmed_dead" else "insufficient_data"
        }

        if (passedApps in 1 until requiredApplicationPasses) return "service_restricted"
        return "temporarily_failed"
    }
}

/** Retry only transient transport failures; never retry target policy/HTTP rejections. */
object PhoneProbeRetryPolicy {
    private val retryableStatuses = setOf(
        "timeout", "dns_failed", "tls_failed", "connection_failed", "incomplete"
    )

    fun shouldRetry(status: String): Boolean = status in retryableStatuses
}
