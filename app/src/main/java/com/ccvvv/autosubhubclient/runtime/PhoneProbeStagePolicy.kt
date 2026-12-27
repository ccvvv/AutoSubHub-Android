package com.ccvvv.autosubhubclient.runtime

import org.json.JSONObject

/**
 * Explicit acceptance pipeline for phone-side node probing.
 * TCP is a coarse precheck; each successful gate admits survivors to the next
 * stage, with a sing-box Network Quality verification always last. sing-box delay API is not used.
 */
object PhoneProbeStagePolicy {
    /** One rollback point: set to 20 if the device/network shows connection pressure. */
    const val LIGHTWEIGHT_STAGE_WORKERS = 40
    const val DOWNLOAD_PREFILTER_WORKERS = 5
    const val NETWORK_QUALITY_WORKERS = 1

    enum class Stage { TCP, SINGBOX_PROXY, APPLICATIONS, STREAMING, DOWNLOAD_PREFILTER, NETWORK_QUALITY, COMPLETE }

    enum class Gate { PASSED, FAILED, NOT_APPLICABLE, INFRASTRUCTURE_ERROR }

    data class DownloadPrefilterSummary(
        val belowThree: Int, val threeToFive: Int, val fiveToTen: Int,
        val tenToTwenty: Int, val twentyOrMore: Int, val noDataErrors: Int,
        val passed: Int, val lowSpeedRejected: Int, val otherFailures: Int,
        val configFailures: Int, val downloadFailures: Int,
        val configRetrySucceeded: Int, val configRetryFailed: Int,
        val downloadRetrySucceeded: Int, val downloadRetryFailed: Int
    ) {
        val classified: Int get() = belowThree + threeToFive + fiveToTen + tenToTwenty + twentyOrMore
        val total: Int get() = classified + configFailures + downloadFailures + otherFailures
        fun logLines(timestamp: String): String =
            "[$timestamp] 预筛速度区间分布（MB/s）：<3: $belowThree | 3-5: $threeToFive | 5-10: $fiveToTen | 10-20: $tenToTwenty | >=20: $twentyOrMore" +
                "\n[$timestamp] 预筛结果：通过 $passed，低速淘汰 $lowSpeedRejected，配置失败 $configFailures，下载失败 $downloadFailures" +
                "\n[$timestamp] 其他错误 $otherFailures（无数据 $noDataErrors）" +
                "\n[$timestamp] 重试统计：配置成功 $configRetrySucceeded / 失败 $configRetryFailed；下载成功 $downloadRetrySucceeded / 失败 $downloadRetryFailed"
    }

    /** Uses prefilter's own three-second Mbps measurements; never reads Network Quality fields. */
    fun downloadPrefilterSummary(rows: List<JSONObject>): DownloadPrefilterSummary {
        var belowThree = 0; var threeToFive = 0; var fiveToTen = 0
        var tenToTwenty = 0; var twentyOrMore = 0; var noDataErrors = 0
        var passed = 0; var lowSpeedRejected = 0; var otherFailures = 0
        var configFailures = 0; var downloadFailures = 0
        var configRetrySucceeded = 0; var configRetryFailed = 0
        var downloadRetrySucceeded = 0; var downloadRetryFailed = 0
        rows.forEach { row ->
            val detail = row.optJSONObject("download_prefilter") ?: return@forEach
            val status = detail.optString("status")
            val bytes = detail.optLong("total_bytes", 0L)
            val category = detail.optString("failure_category")
            configRetrySucceeded += detail.optInt("config_retry_succeeded", 0)
            configRetryFailed += detail.optInt("config_retry_failed", 0)
            downloadRetrySucceeded += detail.optInt("download_retry_succeeded", 0)
            downloadRetryFailed += detail.optInt("download_retry_failed", 0)
            if (status == "prefilter_error") {
                if (bytes == 0L) noDataErrors++
                when (category) {
                    "config_failed" -> configFailures++
                    "download_failed" -> downloadFailures++
                    else -> otherFailures++
                }
                return@forEach
            }
            val speed = detail.optDouble("avg_speed_mbps", Double.NaN)
            if (speed.isFinite()) {
                when {
                    speed < 24.0 -> belowThree++
                    speed < 40.0 -> threeToFive++
                    speed < 80.0 -> fiveToTen++
                    speed < 160.0 -> tenToTwenty++
                    else -> twentyOrMore++
                }
            }
            when {
                status == "prefilter_passed" -> passed++
                status == "prefilter_failed" -> lowSpeedRejected++
                else -> otherFailures++
            }
        }
        return DownloadPrefilterSummary(
            belowThree, threeToFive, fiveToTen, tenToTwenty, twentyOrMore,
            noDataErrors, passed, lowSpeedRejected, otherFailures,
            configFailures, downloadFailures, configRetrySucceeded, configRetryFailed,
            downloadRetrySucceeded, downloadRetryFailed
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

    fun networkQualityDecisionReason(result: JSONObject, referenceThresholdBps: Long = 40_000_000L): String {
        val status = result.optString("status", "unknown")
        val reason = result.optString("early_stop_reason")
        val downloadBps = result.optLong("download_capacity_bps", 0L)
        val meanBps = result.optLong("download_capacity_mean_bps", downloadBps)
        val maxRuntimeSeconds = result.optInt("max_runtime_seconds", 20)
        val idleTimeoutSeconds = result.optInt("idle_latency_timeout_seconds", 12)
        val noDownloadSeconds = result.optInt("no_download_seconds", 3)
        val validSpeedBps = result.optLong("download_minimum_valid_speed_bps", 100_000L)
        val validDurationSeconds = result.optInt("download_minimum_valid_duration_seconds", 2)
        val lowSpeedBps = result.optLong("low_speed_threshold_bps", 10_000L)
        val lowSpeedSeconds = result.optInt("low_speed_duration_seconds", 10)
        val downloadMbps = String.format(java.util.Locale.US, "%.2f", meanBps / 1_000_000.0)
        val downloadMBps = String.format(java.util.Locale.US, "%.2f", meanBps / 8_000_000.0)
        val peakBps = result.optLong("download_capacity_peak_bps", 0L)
        val steadyBps = result.optLong("download_capacity_last_2s_bps", 0L)
        val peakMbps = String.format(java.util.Locale.US, "%.2f", peakBps / 1_000_000.0)
        val peakMBps = String.format(java.util.Locale.US, "%.2f", peakBps / 8_000_000.0)
        val steadyMbps = String.format(java.util.Locale.US, "%.2f", steadyBps / 1_000_000.0)
        val steadyMBps = String.format(java.util.Locale.US, "%.2f", steadyBps / 8_000_000.0)
        val measuredSummary = if (peakBps > 0L || steadyBps > 0L) {
            "；均值 $downloadMBps MB/s（$downloadMbps Mbps）、峰值 $peakMBps MB/s（$peakMbps Mbps）、最近2秒稳态均值 $steadyMBps MB/s（$steadyMbps Mbps）"
        } else ""
        val thresholdMbps = String.format(java.util.Locale.US, "%.2f", referenceThresholdBps / 1_000_000.0)
        val comparisonBps = steadyBps
        val comparisonMbps = String.format(java.util.Locale.US, "%.2f", comparisonBps / 1_000_000.0)
        val comparison = if (comparisonBps < referenceThresholdBps) {
            "稳态下载 $comparisonMbps Mbps < 参考阈值 $thresholdMbps Mbps"
        } else {
            "稳态下载 $comparisonMbps Mbps ≥ 参考阈值 $thresholdMbps Mbps"
        }
        val lowSpeedPassNote = if (status == "measured" && comparisonBps > 0L && comparisonBps < referenceThresholdBps) {
            "；低于 5 MB/s（40 Mbps）门槛，低速失败"
        } else ""
        val variationPct = result.optDouble("download_variation_pct", Double.NaN)
        val variationKnown = variationPct.isFinite() && result.optString("download_variation_status") != "insufficient"
        val variationSummary = when {
            variationKnown && variationPct > NETWORK_QUALITY_HIGH_VARIATION_THRESHOLD_PCT ->
                "稳态波动率 ${String.format(java.util.Locale.US, "%.2f", variationPct)}%（高波动；超过20%）"
            variationKnown ->
                "稳态波动率 ${String.format(java.util.Locale.US, "%.2f", variationPct)}%（不超过20%）"
            else -> "稳态波动率样本不足，暂不评级"
        }
        val cause = when {
            status == "dns_error" -> "DNS 预检失败，原生测速未启动"
            reason == "max_runtime_exceeded" -> "触发 ${maxRuntimeSeconds} 秒硬超时，测速未完整结束"
            reason == "idle_latency_output_timeout_high_latency_skip" -> "${idleTimeoutSeconds} 秒内未收到 Measuring idle latency...，按 idle latency 超时跳过"
            reason == "no_download_within_3s_after_download_phase" || reason == "no_valid_download_sample" -> "进入下载阶段后 ${noDownloadSeconds} 秒内未出现有效下载采样（≥${validSpeedBps / 1000.0} Kbps；另留调度余量）"
            reason == "download_confirmation_timeout" -> "已出现有效下载采样，但未能连续达到 ${validDurationSeconds} 秒（≥${validSpeedBps / 1000.0} Kbps）"
            reason == "download_below_minimum_speed_timeout" -> "下载低于 ${lowSpeedBps / 1000.0} Kbps 持续超过 ${lowSpeedSeconds} 秒"
            reason == "download_throughput_stable" -> "6/10 有效采样；最近稳定窗口满足阈值且最近3样本均值未比前3样本高出10%，主动提前结束"
            reason == "download_max_samples_reached" -> "已完成10/10有效采样，达到采样上限后结束"
            status != "measured" -> "测速状态为 $status；原因：${reason.ifBlank { "无" }}"
            else -> "满足原有 Network Quality 结果条件"
        }
        val finalRpm = result.optInt("download_rpm_final", 0)
        val failureReason = networkQualityFailureReason(result, referenceThresholdBps)
        val rpmSummary = "最终稳态下载 RPM：$finalRpm（最低要求 ${NETWORK_QUALITY_MINIMUM_DOWNLOAD_RPM}）"
        val failureSummary = failureReason?.let { "；失败原因：$it" }.orEmpty()
        return "$cause；$comparison$measuredSummary；$rpmSummary$failureSummary；$variationSummary"
    }

    const val NETWORK_QUALITY_HIGH_VARIATION_THRESHOLD_PCT = 20.0
    const val NETWORK_QUALITY_MAX_IDLE_LATENCY_MS = 1200L

    /** RPM >= 50 is a hard acceptance condition, alongside steady download throughput. */
    fun networkQualityVerdict(result: JSONObject, referenceThresholdBps: Long = 40_000_000L): String {
        val status = result.optString("status", "unknown")
        if (status != "measured") {
            return when {
                status == "dns_error" -> "不通过（连接错误：DNS）"
                status == "test_error" || status == "error" -> "不通过（连接错误）"
                result.optString("early_stop_reason").contains("timeout", true) ||
                    result.optString("early_stop_reason").contains("exceeded", true) -> "不通过（超时错误）"
                else -> "不通过（连接/测速错误：$status）"
            }
        }
        val steadyBps = result.optLong("download_capacity_last_2s_bps", 0L)
        if (steadyBps < referenceThresholdBps) return "不通过（速度不足）"
        val rpm = result.optInt("download_rpm_final", 0)
        if (rpm <= 0) return "不通过（rpm_zero）"
        if (rpm < NETWORK_QUALITY_MINIMUM_DOWNLOAD_RPM) return "不通过（low_rpm）"

        val variation = result.optDouble("download_variation_pct", Double.NaN)
        val variationKnown = variation.isFinite() && result.optString("download_variation_status") != "insufficient"
        val highVariation = variationKnown && variation > NETWORK_QUALITY_HIGH_VARIATION_THRESHOLD_PCT
        return when {
            highVariation -> "通过（高波动）"
            !variationKnown -> "通过（体验数据不足）"
            else -> "优质通过"
        }
    }

    fun networkQualityGate(result: JSONObject): Gate {
        if (result.optString("status") != "measured") return Gate.FAILED
        val steadyBps = result.optLong("download_capacity_last_2s_bps", 0L)
        if (steadyBps < 40_000_000L) return Gate.FAILED

        // Only the final RPM captured in the download steady window is authoritative.
        // Missing data is normalized to zero by the runtime and must never pass.
        val finalRpm = result.optInt("download_rpm_final", 0)
        if (finalRpm < NETWORK_QUALITY_MINIMUM_DOWNLOAD_RPM) return Gate.FAILED

        if (result.optBoolean("skip_upload", false)) return Gate.PASSED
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

    fun networkQualityFailureReason(result: JSONObject, referenceThresholdBps: Long = 40_000_000L): String? {
        val status = result.optString("status", "unknown")
        if (status != "measured") {
            return when {
                status == "dns_error" -> "dns_error"
                status == "test_error" || status == "error" -> "test_error"
                result.optString("early_stop_reason").contains("timeout", true) ||
                    result.optString("early_stop_reason").contains("exceeded", true) -> "timeout"
                else -> "connection_error"
            }
        }
        val steadyBps = result.optLong("download_capacity_last_2s_bps", 0L)
        if (steadyBps < referenceThresholdBps) return "low_speed"
        val rpm = result.optInt("download_rpm_final", 0)
        return when {
            rpm <= 0 -> "rpm_zero"
            rpm < NETWORK_QUALITY_MINIMUM_DOWNLOAD_RPM -> "low_rpm"
            else -> null
        }
    }

    const val NETWORK_QUALITY_MINIMUM_DOWNLOAD_RPM = 50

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
        return minOf(5, eligibleNodes)
    }

    fun streamingWorkers(requestedWorkers: Int, eligibleNodes: Int): Int {
        require(requestedWorkers >= 1)
        require(eligibleNodes >= 0)
        return minOf(LIGHTWEIGHT_STAGE_WORKERS, requestedWorkers, eligibleNodes)
    }

    /** Separates ordinary service/unlock rejection from transport pressure and test faults. */
    fun classifyProbeFailure(status: String?, errorType: String? = null, message: String? = null): String {
        val state = status.orEmpty().lowercase()
        val type = errorType.orEmpty()
        val detail = message.orEmpty()
        val combined = "$state $type $detail".lowercase()
        return when {
            state == "passed" || state == "yes" -> "passed"
            state in setOf("service_restricted", "http_rejected", "no") ||
                Regex("""http\s+[45]\d{2}""").containsMatchIn(combined) -> "unlock_failed"
            listOf("too many open files", "too many connections", "connection limit",
                "max connections", "emfile", "enfile", "连接数过多", "连接数量过多")
                .any { combined.contains(it) } -> "connection_limit"
            state == "timeout" || type.contains("SocketTimeoutException", true) ||
                combined.contains("timed out") || combined.contains("timeout") -> "timeout"
            state in setOf("connection_failed", "connection_error", "dns_failed", "dns_error", "tls_failed") ||
                type.contains("ConnectException", true) || type.contains("SocketException", true) ||
                combined.contains("socketexception") || combined.contains("unknownhostexception") ||
                combined.contains("sslException".lowercase()) || combined.contains("handshake") ||
                combined.contains("no such host") || combined.contains("connection reset") ||
                combined.contains("connection refused") || combined.contains("broken pipe") -> "connection_error"
            state in setOf("test_error", "failed", "error", "unknown") -> "test_error"
            else -> "unlock_failed"
        }
    }
}
