package com.ccvvv.autosubhubclient.runtime

import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * Structured, privacy-conscious observability for the download prefilter.
 * ERROR events are diagnostic-only and are never counted as speed failures.
 */
internal object PrefilterObservability {
    private val allowedErrorCodes = setOf(
        "TIMEOUT", "CONNECTION_FAILED", "DEPENDENCY_UNAVAILABLE", "PARSE_ERROR",
        "SCRIPT_EXCEPTION", "ENV_ERROR", "DATA_MISSING", "RESULT_INVALID", "UNKNOWN"
    )
    private val timestampFormat = DateTimeFormatter.ISO_INSTANT.withZone(ZoneOffset.UTC)

    data class Classification(
        val code: String,
        val category: String,
        val retryable: Boolean?
    )

    data class Summary(
        val total: Int,
        val passed: Int,
        val failed: Int,
        val errors: Int,
        val errorCounts: Map<String, Int>,
        val retryableErrors: Int,
        val retryabilityKnown: Int
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("stage", "download_prefilter")
            .put("total", total)
            .put("passed", passed)
            .put("failed", failed)
            .put("errors", errors)
            .put("error_code_counts", JSONObject().also { out ->
                allowedErrorCodes.sorted().forEach { out.put(it, errorCounts[it] ?: 0) }
            })
            .put("retryable_error_count", retryableErrors)
            .put("retryability_known_count", retryabilityKnown)
            .put("retryable_ratio", if (retryabilityKnown == 0) JSONObject.NULL else retryableErrors.toDouble() / retryabilityKnown)
            .put("speed_failure_count_from_errors", 0)
    }

    fun classify(
        exceptionType: String?,
        message: String?,
        failureCategory: String?,
        retryable: Boolean?
    ): Classification {
        val type = exceptionType.orEmpty()
        val text = (message.orEmpty() + " " + failureCategory.orEmpty()).lowercase()
        val code = when {
            type.contains("SocketTimeoutException") || type.contains("TimeoutException") ||
                text.contains("timed out") || text.contains("timeout") -> "TIMEOUT"
            type.contains("HttpStatusException") -> "DEPENDENCY_UNAVAILABLE"
            type.contains("UnknownHostException") || type.contains("ConnectException") ||
                type.contains("SocketException") || text.contains("connection refused") ||
                text.contains("connection reset") || text.contains("network is unreachable") -> "CONNECTION_FAILED"
            text.contains("dependency") || text.contains("core not ready") ||
                text.contains("service unavailable") -> "DEPENDENCY_UNAVAILABLE"
            type.contains("ParseException") || type.contains("JsonException") || type.contains("JSONException") ||
                type.contains("Yaml") || text.contains("parse") || text.contains("invalid json") -> "PARSE_ERROR"
            type.contains("SecurityException") || text.contains("permission denied") ||
                text.contains("operation not permitted") -> "ENV_ERROR"
            text.contains("missing") || text.contains("no data") || text.contains("empty response") -> "DATA_MISSING"
            text.contains("invalid result") || text.contains("result invalid") -> "RESULT_INVALID"
            type.isNotBlank() && (type.contains("RuntimeException") || type.contains("IllegalStateException")) -> "SCRIPT_EXCEPTION"
            else -> "UNKNOWN"
        }
        val safeCode = if (code in allowedErrorCodes) code else "UNKNOWN"
        val category = when (safeCode) {
            "TIMEOUT" -> "NETWORK_TIMEOUT"
            "CONNECTION_FAILED" -> "NETWORK_CONNECTION"
            "DEPENDENCY_UNAVAILABLE" -> "TEST_DEPENDENCY"
            "PARSE_ERROR" -> "INPUT_OR_RESPONSE_PARSE"
            "SCRIPT_EXCEPTION" -> "UNHANDLED_TEST_EXCEPTION"
            "ENV_ERROR" -> "RUNTIME_ENVIRONMENT"
            "DATA_MISSING" -> "REQUIRED_DATA_MISSING"
            "RESULT_INVALID" -> "INVALID_MEASUREMENT"
            else -> "UNCLASSIFIED"
        }
        return Classification(safeCode, category, retryable)
    }

    fun event(
        nodeId: String,
        traceId: String,
        status: String,
        speedMbps: Double,
        totalBytes: Long,
        elapsedMs: Long,
        configElapsedMs: Long,
        configAttempts: Int,
        configRetrySucceeded: Int,
        configRetryFailed: Int,
        downloadAttempts: Int,
        downloadRetrySucceeded: Int,
        downloadRetryFailed: Int,
        requestCount: Int,
        error: String?,
        failureCategory: String?,
        exceptionType: String?,
        stackTrace: String?,
        retryable: Boolean?,
        startedAtEpochMs: Long,
        thresholdMbps: Double,
        windowMs: Long,
        concurrency: Int
    ): JSONObject {
        val isError = status == "prefilter_error"
        val isFailed = status == "prefilter_failed"
        val outcome = when {
            isError -> "ERROR"
            isFailed -> "FAILED"
            else -> "PASSED"
        }
        val classification = if (isError) classify(exceptionType, error, failureCategory, retryable) else null
        val endedAt = System.currentTimeMillis()
        val safeStack = redact(stackTrace?.lineSequence()?.take(12)?.joinToString("\n")?.take(6000))
        val digest = sha256(nodeId)
        val params = JSONObject()
            .put("threshold_unit", "Mbps")
            .put("threshold_MBps", thresholdMbps / 8.0)
            .put("window_ms", windowMs)
            .put("concurrency", concurrency)
            .put("config_connect_timeout_ms", DownloadPrefilter.CONFIG_CONNECT_TIMEOUT_MS)
            .put("config_read_timeout_ms", DownloadPrefilter.CONFIG_READ_TIMEOUT_MS)
             .put("config_elapsed_ms", configElapsedMs)
            .put("config_attempts", configAttempts)
            .put("config_retry_succeeded", configRetrySucceeded)
            .put("config_retry_failed", configRetryFailed)
            .put("download_attempts", downloadAttempts)
            .put("download_retry_succeeded", downloadRetrySucceeded)
            .put("download_retry_failed", downloadRetryFailed)
            .put("request_count", requestCount)
        return JSONObject()
            .put("event_id", "evt-" + UUID.randomUUID().toString())
            .put("trace_id", traceId)
            .put("node_id", nodeId)
            .put("stage", "download_prefilter")
            .put("test_case", if (failureCategory == "config_failed") "apple_cdn_config" else "apple_cdn_download")
            .put("outcome", outcome)
            .put("error_code", classification?.code ?: JSONObject.NULL)
            .put("error_category", classification?.category ?: JSONObject.NULL)
            .put("error_message", redact(error)?.take(500) ?: JSONObject.NULL)
            .put("start_time", timestampFormat.format(Instant.ofEpochMilli(startedAtEpochMs)))
            .put("end_time", timestampFormat.format(Instant.ofEpochMilli(endedAt)))
            .put("duration_ms", (endedAt - startedAtEpochMs).coerceAtLeast(0L))
            .put("attempt", maxOf(1, configAttempts, downloadAttempts))
            .put("retry_count", configRetrySucceeded + configRetryFailed + downloadRetrySucceeded + downloadRetryFailed)
            .put("threshold", thresholdMbps)
            .put("expected", "actual_download_Mbps >= $thresholdMbps")
            .put("actual", if (isError) JSONObject.NULL else speedMbps)
            .put("result_valid", !isError)
            .put("input_digest", digest)
            .put("params", params)
            .put("env", JSONObject().put("os_sdk", Build.VERSION.SDK_INT).put("os_release", Build.VERSION.RELEASE ?: "UNKNOWN"))
            .put("exception_type", if (isError) exceptionType ?: JSONObject.NULL else JSONObject.NULL)
            .put("stack_trace_hash", if (isError && safeStack != null) sha256(safeStack) else JSONObject.NULL)
            .put("stack_trace", if (isError) safeStack ?: JSONObject.NULL else JSONObject.NULL)
            .put("raw_result_ref", JSONObject.NULL)
            .put("log_level", if (isError) "ERROR" else if (isFailed) "WARN" else "INFO")
            .put("retryable", if (isError) retryable ?: JSONObject.NULL else JSONObject.NULL)
            .put("total_bytes", totalBytes)
            .put("elapsed_ms", elapsedMs)
            .put("avg_speed_mbps", speedMbps)
            .put("avg_speed_MBps", speedMbps / 8.0)
    }

    fun summarize(events: List<JSONObject>): Summary {
        var passed = 0
        var failed = 0
        var errors = 0
        var retryable = 0
        var retryabilityKnown = 0
        val counts = allowedErrorCodes.associateWith { 0 }.toMutableMap()
        events.forEach { event ->
            when (event.optString("outcome")) {
                "PASSED" -> passed++
                "FAILED" -> failed++
                "ERROR" -> {
                    errors++
                    val code = event.optString("error_code", "UNKNOWN").takeIf { it in allowedErrorCodes } ?: "UNKNOWN"
                    counts[code] = (counts[code] ?: 0) + 1
                    if (!event.isNull("retryable") && event.has("retryable")) {
                        retryabilityKnown++
                        if (event.optBoolean("retryable")) retryable++
                    }
                }
            }
        }
        return Summary(events.size, passed, failed, errors, counts, retryable, retryabilityKnown)
    }

    fun reportMarkdown(events: List<JSONObject>): String {
        val summary = summarize(events)
        val out = StringBuilder()
        val failedSpeeds = events.filter { it.optString("outcome") == "FAILED" && it.optBoolean("result_valid") }
            .mapNotNull { event -> if (event.isNull("actual")) null else event.optDouble("actual") / 8.0 }
        val testCounts = events.filter { it.optString("outcome") == "ERROR" }
            .groupingBy { it.optString("test_case", "UNKNOWN") }.eachCount()
        val envCounts = events.filter { it.optString("outcome") == "ERROR" }
            .groupingBy { it.optJSONObject("env")?.optString("os_sdk", "UNKNOWN") ?: "UNKNOWN" }.eachCount()
        val topCodes = summary.errorCounts.entries.filter { it.value > 0 }.sortedByDescending { it.value }.take(3)
        out.appendLine("# 快速筛选阶段质量分析")
        out.appendLine()
        out.appendLine("| 指标 | 数量 |")
        out.appendLine("|---|---:|")
        out.appendLine("| 总数 | ${summary.total} |")
        out.appendLine("| PASSED | ${summary.passed} |")
        out.appendLine("| FAILED（有效速度不达标） | ${summary.failed} |")
        out.appendLine("| ERROR（测试异常，不计入速度不达标） | ${summary.errors} |")
        out.appendLine()
        out.appendLine("## FAILED 实测速度分布（MB/s）")
        out.appendLine()
        out.appendLine("- 低于 3 MB/s：${failedSpeeds.count { it < 3.0 }}")
        out.appendLine("- 3～5 MB/s：${failedSpeeds.count { it >= 3.0 && it < 5.0 }}")
        out.appendLine("- 5 MB/s 及以上：${failedSpeeds.count { it >= 5.0 }}（需核对阈值/判定规则一致性）")
        out.appendLine()
        out.appendLine("## ERROR 错误码分布")
        out.appendLine()
        out.appendLine("| error_code | count |")
        out.appendLine("|---|---:|")
        summary.errorCounts.toSortedMap().forEach { (code, count) -> out.appendLine("| $code | $count |") }
        out.appendLine()
        out.appendLine("### Top 3 错误类别")
        topCodes.forEachIndexed { index, item -> out.appendLine("${index + 1}. ${item.key}：${item.value}") }
        if (topCodes.isEmpty()) out.appendLine("暂无 ERROR 样本。")
        out.appendLine()
        out.appendLine("## 测试项与环境分布（ERROR）")
        out.appendLine()
        testCounts.toSortedMap().forEach { (test, count) -> out.appendLine("- test_case=$test：$count") }
        envCounts.toSortedMap().forEach { (sdk, count) -> out.appendLine("- os_sdk=$sdk：$count") }
        out.appendLine()
        out.appendLine("## 重试情况")
        out.appendLine()
        out.appendLine("- 可重试 ERROR：${summary.retryableErrors}")
        out.appendLine("- 重试属性已知 ERROR：${summary.retryabilityKnown}")
        out.appendLine("- 可重试比例：${if (summary.retryabilityKnown == 0) "UNKNOWN" else "%.2f%%".format(java.util.Locale.US, summary.retryableErrors * 100.0 / summary.retryabilityKnown)}")
        out.appendLine()
        out.appendLine("## 口径")
        out.appendLine()
        out.appendLine("只有 outcome=FAILED 且 result_valid=true 的记录计入速度不达标。ERROR 仅用于异常分类；ERROR 速度不达标计数固定为 0。")
        return out.toString()
    }

    fun analyzeSingle(event: JSONObject): JSONObject {
        val outcome = event.optString("outcome", "UNKNOWN")
        val evidence = JSONObject()
            .put("outcome", outcome)
            .put("node_id", event.optString("node_id", "UNKNOWN"))
            .put("test_case", event.optString("test_case", "UNKNOWN"))
            .put("exception_type", if (event.isNull("exception_type")) JSONObject.NULL else event.optString("exception_type"))
            .put("error_message", if (event.isNull("error_message")) JSONObject.NULL else redact(event.optString("error_message")))
            .put("stack_trace_hash", if (event.isNull("stack_trace_hash")) JSONObject.NULL else event.optString("stack_trace_hash"))
            .put("duration_ms", if (event.has("duration_ms")) event.optLong("duration_ms") else JSONObject.NULL)
        return when (outcome) {
            "ERROR" -> {
                val classification = classify(
                    event.optString("exception_type").takeIf { it.isNotBlank() },
                    event.optString("error_message").takeIf { it.isNotBlank() },
                    event.optString("error_category").takeIf { it.isNotBlank() },
                    if (event.has("retryable") && !event.isNull("retryable")) event.optBoolean("retryable") else null
                )
                val action = when (classification.code) {
                    "TIMEOUT", "CONNECTION_FAILED" -> "可重试：保留原始事件并按原参数进行一次受控重测"
                    "DEPENDENCY_UNAVAILABLE", "ENV_ERROR", "SCRIPT_EXCEPTION", "PARSE_ERROR" -> "需修复：先检查依赖、环境或解析/脚本异常，再重测"
                    "DATA_MISSING", "RESULT_INVALID" -> "需人工复核：检查数据完整性与结果校验链路"
                    else -> "需人工复核：证据不足，补充原始结果和上下文"
                }
                JSONObject()
                    .put("node_id", event.optString("node_id", "UNKNOWN"))
                    .put("outcome", "ERROR")
                    .put("error_code", classification.code)
                    .put("root_cause_hypothesis", classification.category)
                    .put("evidence", evidence)
                    .put("is_speed_failure", false)
                    .put("recommendation", action)
                    .put("confidence", if (classification.code == "UNKNOWN") "LOW" else "MEDIUM")
            }
            "FAILED" -> {
                val valid = event.optBoolean("result_valid", false)
                val hasActual = event.has("actual") && !event.isNull("actual")
                val hasThreshold = event.has("threshold") && !event.isNull("threshold")
                val verified = valid && hasActual && hasThreshold
                JSONObject()
                    .put("node_id", event.optString("node_id", "UNKNOWN"))
                    .put("outcome", "FAILED")
                    .put("error_code", JSONObject.NULL)
                    .put("root_cause_hypothesis", if (verified) "VALID_LOW_SPEED_MEASUREMENT" else "INSUFFICIENT_EVIDENCE")
                    .put("evidence", evidence.put("threshold", if (hasThreshold) event.optDouble("threshold") else JSONObject.NULL)
                        .put("actual", if (hasActual) event.optDouble("actual") else JSONObject.NULL))
                    .put("is_speed_failure", verified)
                    .put("recommendation", if (verified) "确认速度不达标；无需按 ERROR 重试" else "需人工复核：FAILED 记录缺少有效阈值或实测值")
                    .put("confidence", if (verified) "HIGH" else "LOW")
            }
            "PASSED" -> JSONObject()
                .put("node_id", event.optString("node_id", "UNKNOWN"))
                .put("outcome", "PASSED")
                .put("is_speed_failure", false)
                .put("recommendation", "无需处理")
                .put("confidence", "HIGH")
            else -> JSONObject()
                .put("node_id", event.optString("node_id", "UNKNOWN"))
                .put("outcome", "UNKNOWN")
                .put("error_code", "UNKNOWN")
                .put("root_cause_hypothesis", "INSUFFICIENT_EVIDENCE")
                .put("evidence", evidence)
                .put("is_speed_failure", false)
                .put("recommendation", "需人工复核：缺少有效 outcome 或关键字段")
                .put("confidence", "LOW")
        }
    }

    private fun redact(value: String?): String? {
        if (value == null) return null
        return value
            .replace(Regex("(?i)(token|authorization|password|secret|key)=([^\\s&]+)"), "$1=[REDACTED]")
            .replace(Regex("(?i)bearer\\s+[A-Za-z0-9._~+/-]+=*"), "Bearer [REDACTED]")
            .replace(Regex("(?:\\d{1,3}\\.){3}\\d{1,3}"), "[IP]")
            .replace(Regex("(?i)(/data/user/[^\\s]+|/storage/emulated/[^\\s]+)"), "[PATH]")
    }

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}
