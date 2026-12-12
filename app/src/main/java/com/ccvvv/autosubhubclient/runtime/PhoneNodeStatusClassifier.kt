package com.ccvvv.autosubhubclient.runtime

/**
 * Converts independent phone-side evidence into a lifecycle status.
 *
 * Delay-test evidence is deliberately not part of this classifier. A node is
 * confirmed dead only when all nine application probes and the real transfer
 * fail at the transport layer, and a same-batch control node is available.
 */
object PhoneNodeStatusClassifier {
    // download_speed_bps is retained as the receipt field name; its measured
    // unit is bytes/second. 500 KB/s is therefore 500,000 bytes/second.
    const val MIN_DOWNLOAD_SPEED_BPS = 500000L
    private val transportFailures = setOf(
        "timeout", "connection_failed", "dns_failed", "tls_failed"
    )

    fun classify(
        applicationStatuses: List<String>,
        downloadStatus: String,
        controlNodeAvailable: Boolean,
        downloadSpeedBps: Long? = null,
        requiredApplicationPasses: Int = 3,
        exitIpStatus: String = "unknown"
    ): String {
        val passedApps = applicationStatuses.count { it == "passed" }

        if (passedApps >= requiredApplicationPasses && downloadStatus == "passed") {
            if (downloadSpeedBps == null) return "insufficient_data"
            if (downloadSpeedBps < MIN_DOWNLOAD_SPEED_BPS) return "temporarily_failed"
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

        val allApplicationsTransportFailed = applicationStatuses.size == 9 &&
            applicationStatuses.all { it in transportFailures }
        val transferTransportFailed = downloadStatus in transportFailures

        if (allApplicationsTransportFailed && transferTransportFailed) {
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
