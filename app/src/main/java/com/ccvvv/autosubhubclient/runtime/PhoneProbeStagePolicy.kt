package com.ccvvv.autosubhubclient.runtime

/**
 * Explicit four-stage acceptance policy for phone-side node probing.
 *
 * A stage may only be entered when the preceding stage passed. This policy
 * deliberately does not treat unsupported TCP transports as successful TCP
 * checks: they are marked not_applicable and must still pass Mihomo delay.
 */
object PhoneProbeStagePolicy {
    enum class Stage { TCP, MIHOMO_DELAY, APPLICATIONS_AND_DOWNLOAD, STREAMING, COMPLETE }

    enum class Gate { PASSED, FAILED, NOT_APPLICABLE, INFRASTRUCTURE_ERROR }

    fun nextStage(stage: Stage, gate: Gate): Stage? {
        if (gate != Gate.PASSED && !(stage == Stage.TCP && gate == Gate.NOT_APPLICABLE)) return null
        return when (stage) {
            Stage.TCP -> Stage.MIHOMO_DELAY
            Stage.MIHOMO_DELAY -> Stage.APPLICATIONS_AND_DOWNLOAD
            Stage.APPLICATIONS_AND_DOWNLOAD -> Stage.STREAMING
            Stage.STREAMING -> Stage.COMPLETE
            Stage.COMPLETE -> null
        }
    }

    fun mayEnter(stage: Stage, precedingGate: Gate): Boolean =
        if (stage == Stage.TCP) true else nextStage(precedingStage(stage), precedingGate) == stage

    private fun precedingStage(stage: Stage): Stage = when (stage) {
        Stage.TCP -> Stage.TCP // TCP is the first stage; special-cased below.
        Stage.MIHOMO_DELAY -> Stage.TCP
        Stage.APPLICATIONS_AND_DOWNLOAD -> Stage.MIHOMO_DELAY
        Stage.STREAMING -> Stage.APPLICATIONS_AND_DOWNLOAD
        Stage.COMPLETE -> Stage.STREAMING
    }

    fun applicationGate(statuses: List<String>, requiredPasses: Int = 3): Gate {
        require(requiredPasses in 1..statuses.size)
        return if (statuses.count { it == "passed" } >= requiredPasses) Gate.PASSED else Gate.FAILED
    }

    fun delayGate(passedAddresses: Int, requiredPasses: Int = 1): Gate {
        require(requiredPasses >= 1)
        return if (passedAddresses >= requiredPasses) Gate.PASSED else Gate.FAILED
    }

    /** Retry one complete five-address round only when the first round has no passing address. */
    fun shouldRetryDelay(passedAddresses: Int, requiredPasses: Int = 1): Boolean {
        require(passedAddresses >= 0 && requiredPasses >= 1)
        return passedAddresses < requiredPasses
    }

    /** Mihomo uses 504 for a URLTest timeout and 503 for a non-timeout URLTest failure. */
    fun classifyDelayHttpStatus(httpStatus: Int): String = when (httpStatus) {
        408, 504 -> "node_timeout_or_unreachable"
        503 -> "delay_test_failed"
        else -> "url_test_failed"
    }

    fun streamingGate(confirmedUnlocks: Int, requiredYes: Int = 1): Gate {
        require(confirmedUnlocks >= 0 && requiredYes >= 1)
        return if (confirmedUnlocks >= requiredYes) Gate.PASSED else Gate.FAILED
    }

    fun downloadGate(status: String, speedBps: Long?, minimumBps: Long): Gate =
        if (status == "passed" && speedBps != null && speedBps >= minimumBps) Gate.PASSED
        else Gate.FAILED

    /** Classifies only explicit endpoint-connect failures as definitive node failures. */
    fun classifyTcpFailure(errorType: String?, message: String?): String {
        val type = errorType.orEmpty()
        val detail = message.orEmpty()
        return when {
            type.contains("SocketTimeoutException", true) ||
                detail.contains("dial tcp", true) && detail.contains("i/o timeout", true) ||
                detail.contains("connect timed out", true) -> "failed_timeout"
            type.contains("ConnectException", true) ||
                detail.contains("connection refused", true) -> "failed_connection_refused"
            type.contains("UnknownHostException", true) ||
                detail.contains("no such host", true) -> "inconclusive_dns"
            type.contains("SocketException", true) ||
                detail.contains("network is unreachable", true) -> "inconclusive_network"
            else -> "inconclusive"
        }
    }

    fun streamingWorkers(requestedWorkers: Int, eligibleNodes: Int): Int {
        require(requestedWorkers >= 1)
        require(eligibleNodes >= 0)
        return minOf(24, requestedWorkers, eligibleNodes)
    }
}
