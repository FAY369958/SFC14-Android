package com.sfc14.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class Sfc14ForecastAssemblerTest {
    private fun history(name: String) = TeamHistorySummary(
        teamName = name,
        matches = 8,
        goalsForPerMatch = 1.5,
        goalsAgainstPerMatch = 1.0,
        wins = 4,
        draws = 2,
        losses = 2,
        sampleFrom = "2026-01-01T00:00:00Z",
        sampleTo = "2026-03-01T00:00:00Z"
    )

    private fun input(number: Int) = FixtureHistoryInput(
        fixture = OfficialSfcFixture(
            issue = "26150",
            number = number,
            competition = "League",
            homeTeam = "Home $number",
            awayTeam = "Away $number",
            matchDate = "2026-11-20"
        ),
        homeHistory = history("Home $number"),
        awayHistory = history("Away $number")
    )

    @Test
    fun assemblesFourteenPredictionsAndNineHighestConfidenceSingles() {
        val result = Sfc14ForecastAssembler.assemble("26150", (1..14).map(::input))
        assertEquals(14, result.selection.all14.size)
        assertEquals(9, result.selection.best9.size)
        assertEquals((1..14).toList(), result.selection.all14.map { it.matchNumber })
    }

    @Test
    fun refusesIncompleteIssueRatherThanMakingPartialTicket() {
        assertThrows(IllegalArgumentException::class.java) {
            Sfc14ForecastAssembler.assemble("26150", (1..13).map(::input))
        }
    }

    @Test
    fun refusesHistoryForWrongTeam() {
        val wrong = input(1).copy(homeHistory = history("Different Club"))
        assertThrows(IllegalArgumentException::class.java) {
            Sfc14ForecastAssembler.assemble("26150", listOf(wrong) + (2..14).map(::input))
        }
    }
    @Test
    fun refusesFixturesFromAnotherIssue() {
        val wrongIssue = input(1).copy(
            fixture = input(1).fixture.copy(issue = "26149")
        )
        assertThrows(IllegalArgumentException::class.java) {
            Sfc14ForecastAssembler.assemble("26150", listOf(wrongIssue) + (2..14).map(::input))
        }
    }

}
