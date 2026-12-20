package com.openai.sfc14

/**
 * Immutable snapshot of a single forecast version for one 14-match issue.
 *
 * v0.5 adds strict versioning: we never overwrite a prior forecast. Every
 * save produces a new row in the `prediction_versions` table with a fresh
 * version_id. The `matches` table still holds the "current working copy"
 * that the UI shows, but version history is preserved for audit.
 */
data class PredictionVersion(
    val versionId: String,           // UUID-ish or monotonic timestamp
    val issue: String,
    val modelName: String?,          // null = manual entry
    val sourceName: String?,         // null = manual entry
    val sourceUrl: String?,
    val capturedAt: String,          // freeze time, ISO-8601 UTC
    val sha256: String,              // checksum over the 14-row payload
    val grade: TrustGrade,           // A/B/C/D after audit
    val auditJson: String,           // compact JSON of findings for later inspection
    val createdAt: String            // wall-clock creation time
) {
    /** Convenience flag — when true, this snapshot is safe to feed into backtests. */
    val okForBacktest: Boolean get() = grade != TrustGrade.D
}

/**
 * Single-row fragment of a saved version — matches the columns we store
 * in `prediction_versions_rows`.
 */
data class PredictionVersionRow(
    val versionId: String,
    val issue: String,
    val matchNo: Int,
    val league: String?,
    val homeTeam: String,
    val awayTeam: String,
    val kickoffAt: String,  // ISO-8601 UTC
    val pH: Double,
    val pD: Double,
    val pA: Double,
    val marketHome: Double?,
    val marketDraw: Double?,
    val marketAway: Double?
)
