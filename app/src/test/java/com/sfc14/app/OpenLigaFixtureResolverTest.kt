package com.sfc14.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenLigaFixtureResolverTest {
    private fun league(shortcut: String, season: Int = 2026) =
        OpenLigaLeague(shortcut, shortcut, season, 1, "Football")

    private fun team(id: Int, name: String) =
        OpenLigaTeam(id, name, null, null)

    @Test
    fun resolvesBothTeamsOnlyWhenTheyBelongToSameLeagueSeason() {
        val catalogue = LeagueTeamCatalogue(
            league("BL1"),
            listOf(team(1, "Alpha"), team(2, "Beta"))
        )
        val result = OpenLigaFixtureResolver.resolve(
            listOf(catalogue), " Alpha ", "BETA"
        )
        assertTrue(result is FixtureLeagueResolution.Unique)
        val match = (result as FixtureLeagueResolution.Unique).match
        assertEquals("BL1", match.league.shortcut)
        assertEquals(1, match.homeTeam.id)
        assertEquals(2, match.awayTeam.id)
    }

    @Test
    fun refusesToCombineTeamsFoundInDifferentLeagues() {
        val catalogues = listOf(
            LeagueTeamCatalogue(league("BL1"), listOf(team(1, "Alpha"))),
            LeagueTeamCatalogue(league("BL2"), listOf(team(2, "Beta")))
        )
        assertEquals(
            FixtureLeagueResolution.NotFound,
            OpenLigaFixtureResolver.resolve(catalogues, "Alpha", "Beta")
        )
    }

    @Test
    fun refusesAmbiguousPairAcrossLeagueSeasons() {
        val catalogues = listOf(
            LeagueTeamCatalogue(league("BL1", 2025), listOf(team(1, "Alpha"), team(2, "Beta"))),
            LeagueTeamCatalogue(league("BL1", 2026), listOf(team(3, "Alpha"), team(4, "Beta")))
        )
        val result = OpenLigaFixtureResolver.resolve(catalogues, "Alpha", "Beta")
        assertTrue(result is FixtureLeagueResolution.Ambiguous)
        assertEquals(2, (result as FixtureLeagueResolution.Ambiguous).candidates.size)
    }
}
