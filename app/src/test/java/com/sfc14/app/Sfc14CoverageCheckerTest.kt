package com.sfc14.app

import org.junit.Assert.assertEquals
import org.junit.Test

class Sfc14CoverageCheckerTest {
    private val league = OpenLigaLeague("Bundesliga", "BL1", 2026, 1, "Football")
    private val catalogue = LeagueTeamCatalogue(
        league,
        listOf(
            OpenLigaTeam(1, "Bayern", "FC Bayern", null),
            OpenLigaTeam(2, "Dortmund", "BVB", null)
        )
    )

    private fun fixture(date: String) = OfficialSfcFixture(
        issue = "26123",
        number = 1,
        competition = "League",
        homeTeam = "Bayern",
        awayTeam = "Dortmund",
        matchDate = date
    )

    @Test
    fun exactPairWithDateOnlyIsNotClearedForPrediction() {
        val result = Sfc14CoverageChecker.check(fixture("2026-11-13"), listOf(catalogue))
        assertEquals(FixtureCoverageStatus.MATCHED_BUT_DATE_ONLY, result.status)
    }

    @Test
    fun exactPairWithKickoffTimestampIsMarkedForHistoryCheck() {
        val result = Sfc14CoverageChecker.check(
            fixture("2026-11-13T20:30:00"), listOf(catalogue)
        )
        assertEquals(FixtureCoverageStatus.MATCHED_WITH_KICKOFF, result.status)
    }

    @Test
    fun unknownPairIsNotGuessed() {
        val result = Sfc14CoverageChecker.check(
            fixture("2026-11-13T20:30:00"), emptyList()
        )
        assertEquals(FixtureCoverageStatus.NOT_FOUND, result.status)
    }

    @Test
    fun pairPresentInMultipleSeasonsIsAmbiguous() {
        val otherSeason = catalogue.copy(league = league.copy(season = 2025))
        val result = Sfc14CoverageChecker.check(
            fixture("2026-11-13T20:30:00"), listOf(catalogue, otherSeason)
        )
        assertEquals(FixtureCoverageStatus.AMBIGUOUS, result.status)
    }
}
