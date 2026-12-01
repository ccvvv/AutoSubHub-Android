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
    private val transportFailures = setOf(
        "timeout", "connection_failed", "dns_failed", "tls_failed"
    )

    fun classify(
        delayPassCounts: List<Int>,
        applicationStatuses: List<String>,
        downloadStatus: String,
        controlNodeAvailable: Boolean,
        requiredApplicationPasses: Int = 3
    ): String {
        val passedApps = applicationStatuses.count { it == "passed" }

        if (passedApps >= requiredApplicationPasses && downloadStatus == "passed") {
            return "passed"
        }

        if (applicationStatuses.any { it == "service_restricted" || it == "http_rejected" }) {
            return "service_restricted"
        }

        if (downloadStatus == "passed") {
            return if (passedApps > 0) "service_restricted" else "insufficient_data"
        }

        if (applicationStatuses.any { it == "test_error" } || downloadStatus == "test_error") {
            return "test_error"
        }

        val repeatedDelayFailure = delayPassCounts.size >= 2 && delayPassCounts.all { it == 0 }
        val allApplicationsTransportFailed = applicationStatuses.size == 9 &&
            applicationStatuses.all { it in transportFailures }
        val transferTransportFailed = downloadStatus in transportFailures

        if (repeatedDelayFailure && allApplicationsTransportFailed && transferTransportFailed) {
            return if (controlNodeAvailable) "confirmed_dead" else "insufficient_data"
        }

        if (passedApps > 0) return "service_restricted"
        return "temporarily_failed"
    }
}
