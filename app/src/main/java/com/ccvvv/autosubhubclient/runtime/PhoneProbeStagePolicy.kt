package com.ccvvv.autosubhubclient.runtime

import org.json.JSONObject

/**
 * Explicit acceptance pipeline for phone-side node probing.
 * TCP is a coarse precheck; each successful gate admits survivors to the next
 * stage, with a sing-box Network Quality verification always last. sing-box delay API is not used.
 */
object PhoneProbeStagePolicy {
    enum class Stage { TCP, SINGBOX_PROXY, APPLICATIONS, STREAMING, NETWORK_QUALITY, COMPLETE }

    enum class Gate { PASSED, FAILED, NOT_APPLICABLE, INFRASTRUCTURE_ERROR }

    /** Keep an earlier gate result when a later stage invocation skips TCP. */
    fun statusAfterSkippedTcp(currentStatus: String, hasPriorStageResult: Boolean): String =
        if (hasPriorStageResult) currentStatus else "tcp_passed"

    fun nextStage(stage: Stage, gate: Gate): Stage? {
        if (gate != Gate.PASSED && !(stage == Stage.TCP && gate == Gate.NOT_APPLICABLE)) return null
        return when (stage) {
            Stage.TCP -> Stage.SINGBOX_PROXY
            Stage.SINGBOX_PROXY -> Stage.APPLICATIONS
            Stage.APPLICATIONS -> Stage.STREAMING
            Stage.STREAMING -> Stage.NETWORK_QUALITY
            Stage.NETWORK_QUALITY -> Stage.COMPLETE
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
        Stage.NETWORK_QUALITY -> Stage.STREAMING
        Stage.COMPLETE -> Stage.NETWORK_QUALITY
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

    fun networkQualityGate(result: JSONObject): Gate {
        if (result.optString("status") != "measured") return Gate.FAILED
        if (result.optBoolean("early_stop", false)) {
            if (result.optString("early_stop_reason") != "download_throughput_stable") return Gate.FAILED
            if (result.optLong("idle_latency_ms", 0L) <= 0L) return Gate.FAILED
            if (result.optLong("download_capacity_bps", 0L) <= 0L) return Gate.FAILED
            return Gate.PASSED
        }
        if (result.optLong("idle_latency_ms", 0L) <= 0L) return Gate.FAILED
        if (result.optLong("download_capacity_bps", 0L) <= 0L) return Gate.FAILED
        if (result.optLong("upload_capacity_bps", 0L) <= 0L) return Gate.FAILED
        if (result.optInt("download_rpm", -1) < 0 || result.optInt("upload_rpm", -1) < 0) return Gate.FAILED
        val validAccuracy = setOf("Low", "Medium", "High")
        val accuracyKeys = listOf(
            "download_capacity_accuracy", "upload_capacity_accuracy",
            "download_rpm_accuracy", "upload_rpm_accuracy"
        )
        if (accuracyKeys.any { result.optString(it) !in validAccuracy }) return Gate.FAILED
        return Gate.PASSED
    }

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
