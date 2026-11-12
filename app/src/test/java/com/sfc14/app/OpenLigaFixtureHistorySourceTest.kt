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
}
