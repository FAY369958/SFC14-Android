package com.sfc14.app

/**
 * One provider league-season with its authoritative team catalogue.
 * Team aliases are deliberately not guessed: only provider name/shortName
 * exact matches (after trim and case folding) are accepted.
 */
data class LeagueTeamCatalogue(
    val league: OpenLigaLeague,
    val teams: List<OpenLigaTeam>
)

data class FixtureLeagueMatch(
    val league: OpenLigaLeague,
    val homeTeam: OpenLigaTeam,
    val awayTeam: OpenLigaTeam
)

sealed class FixtureLeagueResolution {
    data class Unique(val match: FixtureLeagueMatch) : FixtureLeagueResolution()
    data object NotFound : FixtureLeagueResolution()
    data class Ambiguous(val candidates: List<FixtureLeagueMatch>) : FixtureLeagueResolution()
}

/**
 * Resolves both sides in the SAME league-season. It refuses to guess when
 * either side is missing or the pair occurs in multiple provider catalogues.
 */
object OpenLigaFixtureResolver {
    fun resolve(
        catalogues: List<LeagueTeamCatalogue>,
        homeName: String,
        awayName: String,
        verifiedAliases: Map<String, String> = emptyMap()
    ): FixtureLeagueResolution {
        require(homeName.isNotBlank() && awayName.isNotBlank()) {
            "主客队名称不能为空"
        }
        val homeLookup = VerifiedTeamAliases.providerName(homeName, verifiedAliases)
        val awayLookup = VerifiedTeamAliases.providerName(awayName, verifiedAliases)
        val candidates = catalogues.mapNotNull { catalogue ->
            val home = OpenLigaDbSource.resolveExactTeam(catalogue.teams, homeLookup)
                ?: return@mapNotNull null
            val away = OpenLigaDbSource.resolveExactTeam(catalogue.teams, awayLookup)
                ?: return@mapNotNull null
            if (home.id == away.id) return@mapNotNull null
            FixtureLeagueMatch(catalogue.league, home, away)
        }.distinctBy { Triple(it.league.shortcut, it.league.season, it.league.name) }

        return when (candidates.size) {
            0 -> FixtureLeagueResolution.NotFound
            1 -> FixtureLeagueResolution.Unique(candidates.single())
            else -> FixtureLeagueResolution.Ambiguous(candidates)
        }
    }
}
