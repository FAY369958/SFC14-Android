package com.sfc14.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class Sfc14ForecastEngineTest {
    private fun history(name: String, matches: Int = 10) = TeamHistorySummary(
        teamName = name,
        matches = matches,
        goalsForPerMatch = 1.6,
        goalsAgainstPerMatch = 1.1,
        wins = 4,
        draws = 3,
        losses = 3,
        sampleFrom = "2026-01-01T00:00:00",
        sampleTo = "2026-03-01T00:00:00"
    )

    @Test
    fun poissonForecastReturnsFiniteNormalizedProbabilities() {
        val forecast = Sfc14ForecastEngine.predictFromHistory(
            issue = "26165",
            matchNumber = 1,
            homeTeam = "Alpha",
            awayTeam = "Beta",
            homeHistory = history("Alpha"),
            awayHistory = history("Beta")
        )

        val probabilities = listOf(forecast.homeWin, forecast.draw, forecast.awayWin)
        assertTrue(probabilities.all { it.isFinite() && it in 0.0..1.0 })
        assertEquals(1.0, probabilities.sum(), 0.002)
        assertTrue(forecast.expectedHomeGoals > 0.0)
        assertTrue(forecast.expectedAwayGoals > 0.0)
        assertTrue(forecast.bestPick in setOf("3", "1", "0"))
    }

    @Test
    fun refusesHistoryBelongingToAnotherTeam() {
        assertThrows(IllegalArgumentException::class.java) {
            Sfc14ForecastEngine.predictFromHistory(
                issue = "26165",
                matchNumber = 1,
                homeTeam = "Alpha",
                awayTeam = "Beta",
                homeHistory = history("Alpha FC"),
                awayHistory = history("Beta")
            )
        }
    }

    @Test
    fun refusesInsufficientHistory() {
        assertThrows(IllegalArgumentException::class.java) {
            Sfc14ForecastEngine.predictFromHistory(
                issue = "26165",
                matchNumber = 1,
                homeTeam = "Alpha",
                awayTeam = "Beta",
                homeHistory = history("Alpha", 4),
                awayHistory = history("Beta")
            )
        }
    }

    @Test
    fun sparseHistoryForecastUsesNeutralPriorAndReturnsNormalizedProbabilities() {
        val forecast = Sfc14ForecastEngine.predictWithSparseHistory(
            issue = "26165",
            matchNumber = 1,
            homeTeam = "中国",
            awayTeam = "巴林",
            homeHistory = null,
            awayHistory = null
        )
        val probabilities = listOf(forecast.homeWin, forecast.draw, forecast.awayWin)
        assertTrue(probabilities.all { it.isFinite() && it in 0.0..1.0 })
        assertEquals(1.0, probabilities.sum(), 0.002)
        assertTrue("平局概率必须保留", forecast.draw > 0.0)
    }
}
