package com.ccvvv.autosubhubclient.runtime

/**
 * Deterministic promotion policy for the three global Network Quality rounds.
 * Promotion is based only on limiter saturation evidence, never on a measured
 * bitrate that has already been capped by the limiter.
 */
internal object NetworkQualityRoundPolicy {
    const val ROUND_1_LIMIT_BPS = 41_943_040L // 5 MiB/s expressed as bits per second
    const val ROUND_2_LIMIT_BPS = 83_886_080L // 10 MiB/s expressed as bits per second
    const val ROUND_3_LIMIT_BPS = 587_202_560L // 70 MiB/s expressed as bits per second
    const val UPLOAD_LIMIT_BPS = 8_388_608L // 1 MiB/s expressed as bits per second

    data class RoundSpec(
        val round: Int,
        val workers: Int,
        val downloadLimitBps: Long,
        val uploadLimitBps: Long
    )

    data class Decision(
        val promote: Boolean,
        val finished: Boolean,
        val reason: String
    )

    fun spec(round: Int): RoundSpec = when (round) {
        1 -> RoundSpec(1, 6, ROUND_1_LIMIT_BPS, UPLOAD_LIMIT_BPS)
        2 -> RoundSpec(2, 3, ROUND_2_LIMIT_BPS, UPLOAD_LIMIT_BPS)
        3 -> RoundSpec(3, 1, ROUND_3_LIMIT_BPS, UPLOAD_LIMIT_BPS)
        else -> throw IllegalArgumentException("Network Quality 轮次无效：$round")
    }

    fun decide(
        round: Int,
        status: String,
        downloadLimited: Boolean,
        @Suppress("UNUSED_PARAMETER") uploadLimited: Boolean
    ): Decision {
        require(round in 1..3) { "Network Quality 轮次无效：$round" }
        if (status != "measured") {
            return Decision(promote = false, finished = true, reason = "measurement_failed")
        }
        if (round == 3) {
            return Decision(promote = false, finished = true, reason = "final_round_completed")
        }
        if (downloadLimited) {
            return Decision(promote = true, finished = false, reason = "download_limit_reached")
        }
        return Decision(promote = false, finished = true, reason = "download_below_limit")
    }

    fun nextRound(round: Int): Int? = when (round) {
        1 -> 2
        2 -> 3
        3 -> null
        else -> throw IllegalArgumentException("Network Quality 轮次无效：$round")
    }
}
