package com.ccvvv.autosubhubclient.runtime

/**
 * Explicit acceptance pipeline for phone-side node probing.
 * TCP is a coarse precheck, followed by a real sing-box HTTP request, application
 * checks, streaming checks, and the final download-speed gate. No exit-IP or delay API is used.
 */
object PhoneProbeStagePolicy {
    enum class Stage { TCP, SINGBOX_PROXY, APPLICATIONS, STREAMING, DOWNLOAD, COMPLETE }

    enum class Gate { PASSED, FAILED, NOT_APPLICABLE, INFRASTRUCTURE_ERROR }

    fun nextStage(stage: Stage, gate: Gate): Stage? {
        if (gate != Gate.PASSED && !(stage == Stage.TCP && gate == Gate.NOT_APPLICABLE)) return null
        return when (stage) {
            Stage.TCP -> Stage.SINGBOX_PROXY
            Stage.SINGBOX_PROXY -> Stage.APPLICATIONS
            Stage.APPLICATIONS -> Stage.STREAMING
            Stage.STREAMING -> Stage.DOWNLOAD
            Stage.DOWNLOAD -> Stage.COMPLETE
            Stage.COMPLETE -> null
        }
    }

    fun mayEnter(stage: Stage, precedingGate: Gate): Boolean =
        if (stage == Stage.TCP) true else nextStage(precedingStage(stage), precedingGate) == stage

    private fun precedingStage(stage: Stage): Stage = when (stage) {
        Stage.TCP -> Stage.TCP
        Stage.SINGBOX_PROXY -> Stage.TCP
        Stage.APPLICATIONS -> Stage.SINGBOX_PROXY
        Stage.STREAMING -> Stage.APPLICATIONS
        Stage.DOWNLOAD -> Stage.STREAMING
        Stage.COMPLETE -> Stage.DOWNLOAD
    }

    fun applicationGate(statuses: List<String>, requiredPasses: Int = 3): Gate {
        require(requiredPasses in 1..statuses.size)
        return if (statuses.count { it == "passed" } >= requiredPasses) Gate.PASSED else Gate.FAILED
    }

    fun streamingGate(confirmedUnlocks: Int, requiredYes: Int = 1): Gate {
        require(confirmedUnlocks >= 0 && requiredYes >= 1)
        return if (confirmedUnlocks >= requiredYes) Gate.PASSED else Gate.FAILED
    }

    fun shouldContinueApplicationChecks(passedCount: Int, requiredPasses: Int = 3): Boolean {
        require(passedCount >= 0 && requiredPasses >= 1)
        return passedCount < requiredPasses
    }

    fun shouldContinueStreamingChecks(confirmedUnlocks: Int, requiredYes: Int = 1): Boolean {
        require(confirmedUnlocks >= 0 && requiredYes >= 1)
        return confirmedUnlocks < requiredYes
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
        return minOf(20, requestedWorkers, eligibleNodes)
    }
}
