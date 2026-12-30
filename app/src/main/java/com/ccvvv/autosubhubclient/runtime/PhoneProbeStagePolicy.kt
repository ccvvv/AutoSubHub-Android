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

    fun networkQualityDecisionReason(result: JSONObject, referenceThresholdBps: Long = 5_000_000L): String {
        val status = result.optString("status", "unknown")
        val reason = result.optString("early_stop_reason")
        val meanBps = result.optLong("download_capacity_mean_bps", 0L)
        val steadyBps = result.optLong("download_capacity_last_3s_bps", 0L)
        val peakBps = result.optLong("download_capacity_peak_bps", 0L)
        val steadySamples = result.optInt("download_capacity_steady_sample_count", 0)
        val steadyObservationMs = result.optLong("download_capacity_steady_observation_ms", 0L)
        val thresholdMbps = String.format(java.util.Locale.US, "%.2f", referenceThresholdBps / 1_000_000.0)
        val steadyMbps = String.format(java.util.Locale.US, "%.2f", steadyBps / 1_000_000.0)
        val meanMbps = String.format(java.util.Locale.US, "%.2f", meanBps / 1_000_000.0)
        val peakMbps = String.format(java.util.Locale.US, "%.2f", peakBps / 1_000_000.0)
        val measuredSummary = if (steadyBps > 0L || meanBps > 0L || peakBps > 0L) {
            "；最近3秒稳态均值 " + steadyMbps + " Mbps（排除进入下载阶段后的前3秒爬坡期；稳态有效样本 " +
                steadySamples + " 个，覆盖 " + steadyObservationMs + "ms）；整窗均值 " +
                meanMbps + " Mbps；峰值 " + peakMbps + " Mbps"
        } else "；稳态均值样本不足"
        val comparison = if (steadyBps >= referenceThresholdBps) {
            "稳态下载 " + steadyMbps + " Mbps ≥ 参考阈值 " + thresholdMbps + " Mbps"
        } else {
            "稳态下载 " + steadyMbps + " Mbps < 参考阈值 " + thresholdMbps + " Mbps"
        }
        val variationPct = result.optDouble("download_variation_pct", Double.NaN)
        val variationStatus = result.optString("download_variation_status")
        val variationSummary = when {
            variationStatus == "high" || (variationPct.isFinite() && variationPct > result.optDouble("download_variation_threshold_pct", 5.0)) ->
                "下载波动率 " + String.format(java.util.Locale.US, "%.2f", variationPct) + "%（高波动；仅作诊断，不单独判失败）"
            variationStatus == "normal" && variationPct.isFinite() ->
                "下载波动率 " + String.format(java.util.Locale.US, "%.2f", variationPct) + "%（正常）"
            else -> "下载波动率样本不足，暂不评级"
        }
        val maxRuntimeSeconds = result.optInt("max_runtime_seconds", 20)
        val noDownloadSeconds = result.optInt("no_download_seconds", 3)
        val validSpeedBps = result.optLong("download_minimum_valid_speed_bps", 100_000L)
        val validDurationSeconds = result.optInt("download_minimum_valid_duration_seconds", 2)
        val lowSpeedBps = result.optLong("low_speed_threshold_bps", 10_000L)
        val lowSpeedSeconds = result.optInt("low_speed_duration_seconds", 10)
        val cause = when {
            status == "dns_error" -> "DNS 预检失败，原生测速未启动"
            status == "timeout_startup" || reason == "startup_timeout" ->
                "启动阶段超过 " + result.optInt("startup_timeout_seconds", 30) + " 秒仍未进入下载阶段，已主动终止原生进程"
            reason == "insufficient_steady_samples" || result.optString("measurement_error_reason") == "insufficient_steady_samples" ->
                "有效稳态采样不足：最近3秒窗口未达到至少4个有效采样且覆盖3000ms"
            status == "measured" && steadyBps > 0L && steadyBps < referenceThresholdBps ->
                "稳态下载速度不足，低于参考阈值"
            reason == "upload_phase_detected_download_only" && status == "measured" ->
                "仅下载模式检测到 Upload 阶段，正常结束下载测速并跳过上传"
            reason == "max_runtime_exceeded" -> "触发 " + maxRuntimeSeconds + " 秒硬超时，测速未完整结束"
            reason == "no_download_within_3s_after_download_phase" || reason == "no_valid_download_sample" ->
                "进入下载阶段后 " + noDownloadSeconds + " 秒内未出现有效下载采样（≥" + (validSpeedBps / 1000.0) + " Kbps；另留调度余量）"
            reason == "download_confirmation_timeout" ->
                "已出现有效下载采样，但未能连续达到 " + validDurationSeconds + " 秒（≥" + (validSpeedBps / 1000.0) + " Kbps）"
            reason == "download_below_minimum_speed_timeout" ->
                "下载低于 " + (lowSpeedBps / 1000.0) + " Kbps 持续超过 " + lowSpeedSeconds + " 秒"
            reason == "download_throughput_stable" -> "下载阶段达到提前结束条件；最终速度仍只按最近3秒稳态均值判定"
            reason == "download_sample_inactivity_timeout" ->
                "下载阶段连续 " + result.optInt("download_sample_inactivity_timeout_seconds", 15) + " 秒没有新的有效采样，已终止测速"
            status != "measured" -> "测速状态为 " + status + "；原因：" + reason.ifBlank { "无" }
            steadyBps <= 0L -> "稳态样本不足，不能计算有效的最近3秒稳态均值"
            steadyBps < referenceThresholdBps -> "稳态下载速度不足，低于参考阈值"
            else -> "稳态下载速度达到参考阈值"
        }
        return cause + "；" + comparison + measuredSummary + "；" + variationSummary + "（波动率不单独改变速度通过判定）"
    }

    fun networkQualityGate(result: JSONObject): Gate {
        if (result.optString("status") != "measured") return Gate.FAILED
        val steadyBps = result.optLong("download_capacity_last_3s_bps", 0L)
        val steadySamples = result.optInt("download_capacity_steady_sample_count", 0)
        val steadyObservationMs = result.optLong("download_capacity_steady_observation_ms", 0L)
        if (steadyBps <= 0L || steadySamples < 4 || steadyObservationMs < 3_000L) return Gate.FAILED
        // The download-only verdict uses only the complete post-ramp three-second mean.
        // Whole-window mean, peak, RPM and variation remain diagnostic only.
        if (steadyBps < 5_000_000L) return Gate.FAILED
        if (result.optBoolean("skip_upload", false)) return Gate.PASSED
        if (result.optInt("download_rpm", -1) < 0) return Gate.FAILED
        if (result.optBoolean("early_stop", false)) {
            if (result.optString("early_stop_reason") != "download_throughput_stable") return Gate.FAILED
            return Gate.PASSED
        }
        if (result.optLong("upload_capacity_bps", 0L) <= 0L) return Gate.FAILED
        if (result.optInt("upload_rpm", -1) < 0) return Gate.FAILED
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
