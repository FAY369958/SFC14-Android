package com.openai.sfc14

import java.security.MessageDigest

/**
 * Deterministic SHA-256 hashing used for:
 *  - external prediction payload checksum
 *  - audit trail for every imported data file
 *  - deduplication of identical forecast snapshots
 *
 * Pure Kotlin/JVM — works both on Android and in unit tests.
 */
object Hashing {
    /** SHA-256 over a raw byte array, returned as lowercase hex. */
    fun sha256Hex(bytes: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        val digest = md.digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    /** SHA-256 over a UTF-8 string, returned as lowercase hex. */
    fun sha256Hex(text: String): String = sha256Hex(text.toByteArray(Charsets.UTF_8))

    /** SHA-256 for a single forecast row (used for per-row checksum verification). */
    fun forecastRowHash(
        issue: String, matchNo: Int, home: String, away: String,
        kickoffUtc: String, capturedUtc: String,
        pH: Double, pD: Double, pA: Double
    ): String {
        val body = String.format(
            "%s|%02d|%s|%s|%s|%s|%.10f,%.10f,%.10f",
            issue.trim(), matchNo, home.trim(), away.trim(),
            kickoffUtc.trim(), capturedUtc.trim(), pH, pD, pA
        )
        return sha256Hex(body)
    }

    /**
     * Build a canonical JSON checksum for a prediction snapshot so we can
     * detect whether two supposedly-different imports carry identical payloads.
     * Order of fields inside a JSON object is irrelevant here — we re-sort
     * match_no before hashing.
     */
    fun predictionSnapshotHash(
        issue: String,
        kickoffTimes: Map<Int, String>, // matchNo -> ISO-8601 UTC
        capturedAt: String,             // single freeze time covering all 14 rows
        probabilities: Map<Int, Triple<Double, Double, Double>> // matchNo -> (pH, pD, pA)
    ): String {
        val body = buildString {
            append(issue.trim())
            append('|')
            append(capturedAt.trim())
            append('|')
            (1..14).forEach { n ->
                val kickoff = kickoffTimes[n]
                    ?: throw IllegalArgumentException("哈希快照缺少第${n}场开赛时间")
                val p = probabilities[n]
                    ?: throw IllegalArgumentException("哈希快照缺少第${n}场概率")
                append(String.format(
                    "%02d:%s:%.10f,%.10f,%.10f|",
                    n, kickoff.trim(), p.first, p.second, p.third
                ))
            }
        }
        return sha256Hex(body)
    }
}
