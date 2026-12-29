package com.ccvvv.autosubhubclient.runtime

import org.json.JSONObject

/**
 * Explicit acceptance pipeline for phone-side node probing.
 * TCP is a coarse precheck; each successful gate admits survivors to the next
 * stage, with a sing-box Network Quality verification always last. sing-box delay API is not used.
 */
object PhoneProbeStagePolicy {
    /** Concurrency for sing-box proxy, application-site, and streaming stages only. */
    const val LIGHTWEIGHT_STAGE_WORKERS = 40

    enum class Stage { TCP, SINGBOX_PROXY, APPLICATIONS, STREAMING, DOWNLOAD_PREFILTER, NETWORK_QUALITY, COMPLETE }

    enum class Gate { PASSED, FAILED, NOT_APPLICABLE, INFRASTRUCTURE_ERROR }

    /** Maximum number of fast-prefilter survivors sent to the final Network Quality stage. */
    const val NETWORK_QUALITY_CANDIDATE_LIMIT = 50

    /** Rank only successful prefilter results by their measured five-second throughput (stored in Mbps). */
    fun rankDownloadPrefilterCandidates(rows: List<JSONObject>, limit: Int = NETWORK_QUALITY_CANDIDATE_LIMIT): List<JSONObject> {
        require(limit >= 0)
        return rows.withIndex()
            .filter { (_, row) -> row.optString("status") in setOf("prefilter_passed", "passed") }
            .sortedWith(compareByDescending<IndexedValue<JSONObject>> { (_, row) ->
                val recorded = row.optDouble("avg_speed_mbps_prefilter", Double.NaN)
                if (recorded.isFinite()) recorded
                else row.optJSONObject("download_prefilter")?.optDouble("avg_speed_mbps", 0.0) ?: 0.0
            }.thenBy { it.index })
            .take(limit)
            .map { it.value }
    }

    data class DownloadPrefilterSummary(
        val belowOne: Int, val oneToThree: Int, val threeToFive: Int,
        val fiveToTen: Int, val tenOrMore: Int, val noDataErrors: Int,
        val passed: Int, val lowSpeedRejected: Int, val otherFailures: Int
    ) {
        val classified: Int get() = belowOne + oneToThree + threeToFive + fiveToTen + tenOrMore
        val total: Int get() = classified + noDataErrors
        fun logLines(timestamp: String): String =
            "[$timestamp] 预筛速度区间分布：<1 Mbps: $belowOne | 1-3 Mbps: $oneToThree | 3-5 Mbps: $threeToFive | 5-10 Mbps: $fiveToTen | >=10 Mbps: $tenOrMore" +
                "\n[$timestamp] 预筛完成：通过 $passed/$total，淘汰 ${lowSpeedRejected + otherFailures}（低速 $lowSpeedRejected + 失败 $otherFailures）" +
                (if (noDataErrors > 0) "；无有效速度错误 $noDataErrors" else "")
    }

    /** Uses prefilter's own five-second Mbps measurements (5 MB/s = 40 Mbps); never reads Network Quality fields. */
    fun downloadPrefilterSummary(rows: List<JSONObject>): DownloadPrefilterSummary {
        var belowOne = 0; var oneToThree = 0; var threeToFive = 0
        var fiveToTen = 0; var tenOrMore = 0; var noDataErrors = 0
        var passed = 0; var lowSpeedRejected = 0; var otherFailures = 0
        rows.forEach { row ->
            val detail = row.optJSONObject("download_prefilter") ?: return@forEach
            val status = detail.optString("status")
            val bytes = detail.optLong("total_bytes", 0L)
            val speed = detail.optDouble("avg_speed_mbps", Double.NaN)
            if (status == "prefilter_error" && bytes == 0L) {
                noDataErrors++
                otherFailures++
                return@forEach
            }
            if (speed.isFinite()) {
                when {
                    speed < 1.0 -> belowOne++
                    speed < 3.0 -> oneToThree++
                    speed < 5.0 -> threeToFive++
                    speed < 10.0 -> fiveToTen++
                    else -> tenOrMore++
                }
            }
            when {
                status == "prefilter_passed" -> passed++
                status == "prefilter_failed" -> lowSpeedRejected++
                else -> otherFailures++
            }
        }
        return DownloadPrefilterSummary(
            belowOne, oneToThree, threeToFive, fiveToTen, tenOrMore,
            noDataErrors, passed, lowSpeedRejected, otherFailures
        )
    }

    /** Keep an earlier gate result when a later stage invocation skips TCP. */
    fun statusAfterSkippedTcp(currentStatus: String, hasPriorStageResult: Boolean): String =
        if (hasPriorStageResult) currentStatus else "tcp_passed"

    fun nextStage(stage: Stage, gate: Gate): Stage? {
        if (gate != Gate.PASSED && !(stage == Stage.TCP && gate == Gate.NOT_APPLICABLE)) return null
        return when (stage) {
            Stage.TCP -> Stage.SINGBOX_PROXY
            Stage.SINGBOX_PROXY -> Stage.APPLICATIONS
            Stage.APPLICATIONS -> Stage.STREAMING
            Stage.STREAMING -> Stage.DOWNLOAD_PREFILTER
            Stage.DOWNLOAD_PREFILTER -> Stage.NETWORK_QUALITY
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
        Stage.DOWNLOAD_PREFILTER -> Stage.STREAMING
        Stage.NETWORK_QUALITY -> Stage.DOWNLOAD_PREFILTER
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

    fun networkQualityDecisionReason(result: JSONObject): String {
        val status = result.optString("status", "unknown")
        val reason = result.optString("early_stop_reason")
        val capacityBps = result.optLong("download_capacity_bps", 0L)
        val accuracy = result.optString("download_capacity_accuracy", "Unknown")
        val rpm = result.optInt("download_rpm", 0)
        val capacityMBps = capacityBps / 8.0 / 1024.0 / 1024.0
        return when {
            status != "measured" ->
                "sing-box 核心下载测量未完成；状态=$status；原因=${reason.ifBlank { "无" }}"
            capacityBps <= 0L ->
                "sing-box 核心未返回有效 DownloadCapacity"
            else ->
                "核心最终 DownloadCapacity=${String.format(java.util.Locale.US, "%.2f", capacityMBps)} MB/s；Accuracy=$accuracy；RPM=$rpm；速度仅用于排序，不设置最终速度淘汰线"
        }
    }

    fun networkQualityGate(result: JSONObject): Gate {
        if (result.optString("status") != "measured") return Gate.FAILED
        if (result.optLong("download_capacity_bps", 0L) <= 0L) return Gate.FAILED
        if (result.optBoolean("skip_upload", false) &&
            !result.optBoolean("download_core_result_received", false)) return Gate.FAILED
        return Gate.PASSED
    }

    /** Sort successful Network Quality results by sing-box's final DownloadCapacity. */
    fun rankNetworkQualityResults(rows: List<JSONObject>): List<JSONObject> =
        rows.withIndex().sortedWith(
            compareByDescending<IndexedValue<JSONObject>> { it.value.optString("status") == "passed" }
                .thenByDescending {
                    it.value.optJSONObject("network_quality_check")
                        ?.optLong("download_capacity_bps", 0L) ?: 0L
                }
                .thenBy { it.index }
        ).map { it.value }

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

    fun downloadPrefilterWorkers(eligibleNodes: Int): Int {
        require(eligibleNodes >= 0)
        return minOf(4, eligibleNodes)
    }

    fun streamingWorkers(requestedWorkers: Int, eligibleNodes: Int): Int {
        require(requestedWorkers >= 1)
        require(eligibleNodes >= 0)
        return minOf(LIGHTWEIGHT_STAGE_WORKERS, requestedWorkers, eligibleNodes)
    }
}
