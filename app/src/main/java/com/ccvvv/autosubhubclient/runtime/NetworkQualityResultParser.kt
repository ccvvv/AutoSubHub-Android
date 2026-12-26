package com.ccvvv.autosubhubclient.runtime

import org.json.JSONObject
import kotlin.math.roundToLong

/**
 * Parses the stable summary emitted by sing-box v1.14.11 tools networkquality.
 * The CLI writes this summary to stderr; the process runner captures both streams.
 */
internal object NetworkQualityResultParser {
    private val idlePattern = Regex("""(?m)^\s*Idle Latency:\s*(\d+)\s*ms\s*$""")
    private val capacityPattern = Regex(
        """(?m)^\s*(Download|Upload) Capacity:\s*([0-9]+(?:\.[0-9]+)?)\s*(Gbps|Mbps|Kbps|bps)\s+Accuracy:\s*(Low|Medium|High)\s*$""",
        RegexOption.IGNORE_CASE
    )
    private val rpmPattern = Regex(
        """(?m)^\s*(Download|Upload) Responsiveness:\s*(\d+)\s*RPM\s+Accuracy:\s*(Low|Medium|High)\s*$""",
        RegexOption.IGNORE_CASE
    )
    private val limiterPattern = Regex("""(?m)^AUTOSUBHUB_NQ_LIMITER_(DOWNLOAD|UPLOAD)=(\{.*\})$""")

    fun parse(output: String, engineVersion: String, binarySha256: String): JSONObject {
        val idleLatency = idlePattern.find(output)?.groupValues?.get(1)?.toLongOrNull()
            ?: error("Network Quality 缺少有效 Idle Latency")
        require(idleLatency > 0L) { "Network Quality Idle Latency 无效" }

        val capacities = capacityPattern.findAll(output).associate {
            it.groupValues[1].lowercase() to Triple(
                parseBitrate(it.groupValues[2], it.groupValues[3]),
                it.groupValues[2] + " " + it.groupValues[3],
                it.groupValues[4].replaceFirstChar { c -> c.uppercase() }
            )
        }
        val downloadCapacity = capacities["download"] ?: error("Network Quality 缺少 Download Capacity")
        val uploadCapacity = capacities["upload"] ?: error("Network Quality 缺少 Upload Capacity")

        val responsiveness = rpmPattern.findAll(output).associate {
            it.groupValues[1].lowercase() to Pair(
                it.groupValues[2].toIntOrNull() ?: error("Network Quality RPM 数值无效"),
                it.groupValues[3].replaceFirstChar { c -> c.uppercase() }
            )
        }
        val downloadRpm = responsiveness["download"] ?: error("Network Quality 缺少 Download Responsiveness")
        val uploadRpm = responsiveness["upload"] ?: error("Network Quality 缺少 Upload Responsiveness")

        return JSONObject()
            .put("status", "measured")
            .put("idle_latency_ms", idleLatency)
            .put("download_capacity_bps", downloadCapacity.first)
            .put("download_capacity", downloadCapacity.second)
            .put("download_capacity_accuracy", downloadCapacity.third)
            .put("upload_capacity_bps", uploadCapacity.first)
            .put("upload_capacity", uploadCapacity.second)
            .put("upload_capacity_accuracy", uploadCapacity.third)
            .put("download_rpm", downloadRpm.first)
            .put("download_rpm_accuracy", downloadRpm.second)
            .put("upload_rpm", uploadRpm.first)
            .put("upload_rpm_accuracy", uploadRpm.second)
            .put("download_limiter", limiterStats(output, "DOWNLOAD"))
            .put("upload_limiter", limiterStats(output, "UPLOAD"))
            .put("engine", engineVersion.trim() + "-tools-networkquality")
            .put("engine_binary_sha256", binarySha256)
    }

    private fun limiterStats(output: String, direction: String): JSONObject {
        val raw = limiterPattern.findAll(output).firstOrNull { it.groupValues[1] == direction }?.groupValues?.get(2)
            ?: return JSONObject().put("enabled", false)
        return JSONObject(raw)
    }

    private fun parseBitrate(value: String, unit: String): Long {
        val multiplier = when (unit.lowercase()) {
            "gbps" -> 1_000_000_000.0
            "mbps" -> 1_000_000.0
            "kbps" -> 1_000.0
            "bps" -> 1.0
            else -> error("Network Quality 速率单位无效：$unit")
        }
        val parsed = value.toDoubleOrNull() ?: error("Network Quality 速率数值无效")
        require(parsed.isFinite() && parsed > 0.0) { "Network Quality 速率无效" }
        return (parsed * multiplier).roundToLong().coerceAtLeast(1L)
    }
}
