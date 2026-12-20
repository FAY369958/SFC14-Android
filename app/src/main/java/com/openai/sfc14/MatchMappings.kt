package com.openai.sfc14

/**
 * Maps between an arbitrary external tournament period and the official
 * 中国体育彩票胜负彩 period (体彩期号).
 *
 * SFC14 issue codes follow a pattern like 2026001 (YYYY + 3-digit serial).
 * Every issue exactly covers 14 fixtures. A fixture is matched by
 * [TeamNameNormalizer] against a known canonical (league, home, away) pair.
 *
 * The matching logic is intentionally simple at v0.5 — it only uses team
 * normalisation plus kickoff date. The goal here is not to auto-correct
 * everything but to expose MISMATCH rows so the auditor can flag them.
 */
object MatchMappings {

    data class CanonicalFixture(
        val league: String,
        val home: String,  // canonical
        val away: String,  // canonical
        val kickoffUtcDate: String // yyyy-mm-dd only
    )

    data class MappingResult(
        val matched: Boolean,
        val issue: String?,
        val reason: String?
    )

    /**
     * Given a (league, home, away, kickoffUtc) tuple from some external source,
     * try to find an SFC14 issue that contains it. Because SFC14 issue
     * databases are populated separately, here we just emit either
     * MATCHED or UNKNOWN — the real resolution happens in the auditor
     * against the live [DbHelper.match_mapping] table (added in v0.5).
     */
    fun classify(
        league: String,
        home: String,
        away: String,
        kickoffUtc: String,
        knownIssues: List<CanonicalFixture>
    ): MappingResult {
        val (normHome, normAway) = TeamNameNormalizer.normalisePair(home, away)
        val kickoffDate = kickoffUtc.substringBefore('T')

        knownIssues.forEach { canon ->
            val (ch, ca) = TeamNameNormalizer.normalisePair(canon.home, canon.away)
            val sameLeague = canon.league.isBlank() ||
                league.isBlank() ||
                canon.league.equals(league, ignoreCase = true)
            val sameDate = canon.kickoffUtcDate == kickoffDate
            val teamsMatch = (normHome == ch && normAway == ca) ||
                (normHome == ca && normAway == ch)
            if (sameLeague && sameDate && teamsMatch) {
                return MappingResult(true, canon.league, null)
            }
        }
        return MappingResult(false, null,
            "未能在已知体彩期次中匹配该场比赛：${league} ${home} vs ${away} (${kickoffUtc})")
    }
}
