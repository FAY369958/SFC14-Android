package com.sfc14.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class Sfc14SelectionTest {
    private fun prediction(number: Int, confidence: Double): PredictedFixture {
        val remaining = (1.0 - confidence) / 2.0
        return PredictedFixture(
            matchNumber = number,
            homeTeam = "主队$number",
            awayTeam = "客队$number",
            forecast = Forecast(confidence, remaining, remaining, 1.4, 1.0)
        )
    }

    @Test
    fun selectsExactlyFourteenSinglesAndNineHighestConfidence() {
        val input = (1..14).map { prediction(it, 0.40 + it * 0.01) }.reversed()
        val selection = Sfc14Selection.create(input)

        assertEquals((1..14).toList(), selection.all14.map { it.matchNumber })
        assertEquals((6..14).toList(), selection.best9.map { it.matchNumber })
        assertEquals(14, selection.all14.size)
        assertEquals(9, selection.best9.size)
    }

    @Test
    fun rejectsMissingOrDuplicateFixtureNumbers() {
        assertThrows(IllegalArgumentException::class.java) {
            Sfc14Selection.create((1..13).map { prediction(it, 0.6) })
        }
        val duplicate = (1..13).map { prediction(it, 0.6) } + prediction(13, 0.6)
        assertThrows(IllegalArgumentException::class.java) {
            Sfc14Selection.create(duplicate)
        }
    }

    @Test
    fun backtestCountsExact14AndExact9Separately() {
        val selection = Sfc14Selection.create(
            (1..14).map { prediction(it, 0.50) }
        )
        val actual = (1..14).associateWith { "3" }
        val result = Sfc14Backtester.evaluate(listOf(selection to actual))

        assertEquals(1, result.rounds)
        assertEquals(14, result.total14MatchHits)
        assertEquals(1, result.exact14Rounds)
        assertEquals(1, result.exact9Rounds)
        assertEquals(14.0, result.averageHitsPer14Round, 0.0001)
        assertEquals(1.0, result.averageHitsPerSelected9, 0.0001)
    }
}
