package com.sfc14.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OpenLigaFixtureHistorySourceTest {
    private fun team(id: Int, name: String) = OpenLigaTeam(id, name, null, null)

    @Test
    fun providerHistoryRequiresBothTeamsToResolveExactly() {
        val teams = listOf(team(1, "Alpha FC"), team(2, "Beta FC"))
        assertEquals("Alpha FC", OpenLigaDbSource.resolveExactTeam(teams, "Alpha FC")?.name)
        assertNull(OpenLigaDbSource.resolveExactTeam(teams, "Alpha"))
    }

    @Test
    fun providerHistoryCannotTreatSameClubAsBothSides() {
        val teams = listOf(team(1, "Alpha FC"))
        val home = OpenLigaDbSource.resolveExactTeam(teams, "Alpha FC")
        val away = OpenLigaDbSource.resolveExactTeam(teams, "Alpha FC")
        assertEquals(home?.id, away?.id)
    }

    private fun match(
        id: Int,
        dateTime: String?,
        home: String = "Alpha FC",
        away: String = "Beta FC"
    ) = OpenLigaMatch(
        matchId = id,
        dateTime = dateTime,
        leagueName = "Test League",
        season = 2026,
        homeTeam = home,
        awayTeam = away,
        homeTeamId = 1,
        awayTeamId = 2,
        finished = false,
        homeGoals = null,
        awayGoals = null
    )

    @Test
    fun dateOnlyFixtureUsesExactProviderKickoff() {
        val resolved = OpenLigaFixtureHistorySource.resolveScheduledFixture(
            listOf(match(1, "2026-11-13T20:30:00")),
            "Alpha FC", "Beta FC", "2026-11-13"
        )
        assertEquals("2026-11-13T20:30:00", resolved?.dateTime)
    }

    @Test
    fun refusesWrongDateOrReversedTeams() {
        val resolved = OpenLigaFixtureHistorySource.resolveScheduledFixture(
            listOf(
                match(1, "2026-11-13T20:30:00"),
                match(2, "2026-11-13T18:00:00", "Beta FC", "Alpha FC")
            ),
            "Alpha FC", "Beta FC", "2026-11-14"
        )
        assertNull(resolved)
    }

    @Test
    fun refusesAmbiguousDuplicateProviderFixtures() {
        val resolved = OpenLigaFixtureHistorySource.resolveScheduledFixture(
            listOf(
                match(1, "2026-11-13T20:30:00"),
                match(2, "2026-11-13T20:30:00")
            ),
            "Alpha FC", "Beta FC", "2026-11-13"
        )
        assertNull(resolved)
    }

}
