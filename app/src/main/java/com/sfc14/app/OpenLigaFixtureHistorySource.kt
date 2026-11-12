package com.sfc14.app

/**
 * Result of looking up both clubs in one provider league-season.
 * A null history means there are not enough completed pre-kickoff matches.
 */
data class FixtureTeamHistories(
    val home: TeamHistorySummary,
    val away: TeamHistorySummary
)

/**
 * End-to-end free-provider lookup for one fixture after its league-season has
 * been independently established. Names must match the provider catalogue
 * exactly; this method intentionally has no fuzzy alias guessing.
 */
object OpenLigaFixtureHistorySource {
    fun fetch(
        leagueShortcut: String,
        season: Int,
        homeTeamName: String,
        awayTeamName: String,
        cutoffIso: String,
        minMatches: Int = 5,
        maxMatches: Int = 10
    ): FixtureTeamHistories? {
        require(homeTeamName.isNotBlank() && awayTeamName.isNotBlank())
        val teams = OpenLigaDbSource.fetchAvailableTeams(leagueShortcut, season)
        val home = OpenLigaDbSource.resolveExactTeam(teams, homeTeamName) ?: return null
        val away = OpenLigaDbSource.resolveExactTeam(teams, awayTeamName) ?: return null
        if (home.id == away.id) return null

        val matches = OpenLigaDbSource.fetchSeasonMatches(leagueShortcut, season)
        val homeHistory = OpenLigaDbSource.summarizeTeam(
            matches, home.name, cutoffIso, maxMatches, minMatches
        ) ?: return null
        val awayHistory = OpenLigaDbSource.summarizeTeam(
            matches, away.name, cutoffIso, maxMatches, minMatches
        ) ?: return null

        // Keep model input names identical to the provider-resolved names.
        return FixtureTeamHistories(homeHistory, awayHistory)
    }
}
