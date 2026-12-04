package com.ccvvv.autosubhubclient.runtime

import org.json.JSONObject

/**
 * Conservative streaming classification: a generic landing-page response is
 * not sufficient proof of regional catalog or playback availability.
 */
internal object StreamingVerdictClassifier {
    private val regionBlockedMarkers = listOf(
        "not available in your country",
        "not available in your region",
        "unavailable in your country",
        "unavailable in your region",
        "isn't available in your country",
        "is not available in your location"
    )

    fun classify(name: String, code: Int, body: ByteArray): JSONObject {
        val text = String(body, Charsets.UTF_8).lowercase()
        val blockedRegion = regionBlockedMarkers.any(text::contains)
        var status = "unknown"
        var confidence = "low"
        var detail = "缺少足够的地区可用性证据"
        when {
            code == 403 || code == 451 || blockedRegion -> {
                status = "no"
                confidence = "medium"
                detail = if (blockedRegion) "页面明确提示当前地区不可用" else "服务返回 HTTP $code"
            }
            name == "netflix" && code == 200 && text.contains("80018499") -> {
                status = "yes"
                confidence = "medium"
                detail = "Netflix 指定测试片目页面包含目标片目 ID；不代表实际播放已验证"
            }
            name == "bilibili" && code == 200 -> {
                val apiCode = try { JSONObject(text).optInt("code", Int.MIN_VALUE) }
                    catch (_: Exception) { Int.MIN_VALUE }
                if (apiCode == 0) {
                    status = "partial"
                    detail = "Bilibili 导航 API 可访问，但未验证地区视频播放"
                } else {
                    status = "partial"
                    detail = "Bilibili API 非零或无法解析；不能据此判定地区封锁"
                }
            }
            code == 200 -> {
                status = "partial"
                detail = when (name) {
                    "netflix" -> "Netflix 页面可访问，但未发现指定片目证据"
                    "youtube_premium" -> if (text.contains("premium"))
                        "Premium 页面可访问，但页面标记不等于地区/会员权益验证"
                        else "页面可访问，但未发现 Premium 页面证据"
                    "disney_plus" -> "Disney+ 页面可访问，但未验证地区目录或播放权限"
                    "spotify" -> "Spotify 页面可访问，但未验证地区曲库或播放权限"
                    "tiktok" -> "TikTok 页面可访问，但未验证地区内容可用性"
                    else -> "页面可访问，但缺少地区解锁证据"
                }
            }
            code in setOf(301, 302, 303, 307, 308) -> {
                status = "partial"
                detail = "服务发生重定向；重定向本身不能证明地区解锁"
            }
            code == 429 || code >= 500 -> {
                status = "unknown"
                detail = "服务端限流或暂时异常 HTTP $code，不能判定节点地区能力"
            }
            else -> {
                status = "unknown"
                detail = "未获得可判定的服务响应 HTTP $code"
            }
        }
        return JSONObject().put("status", status).put("confidence", confidence)
            .put("detail", detail).put("http_status", code)
    }
}
