package com.sfc14.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OpenLigaDbSourceTest {
    private fun match(
        id: Int,
        date: String,
        team: String = "Alpha",
        finished: Boolean = true,
        homeGoals: Int? = 2,
        awayGoals: Int? = 1
    ) = OpenLigaMatch(
        matchId = id,
        dateTime = date,
        leagueName = "Test League",
        season = 2026,
        homeTeam = team,
        awayTeam = "Opponent$id",
        homeTeamId = 1,
        awayTeamId = id + 1,
        finished = finished,
        homeGoals = homeGoals,
        awayGoals = awayGoals
    )

    @Test
    fun summaryUsesOnlyCompletedMatchesStrictlyBeforeKickoff() {
        val records = listOf(
            match(0, "2025-12-31T12:00:00Z"),
            match(1, "2026-01-01T12:00:00Z"),
            match(2, "2026-01-02T12:00:00Z", finished = false),
            match(3, "2026-01-03T12:00:00Z", homeGoals = null, awayGoals = null),
            match(4, "2026-01-04T12:00:00Z"),
            match(5, "2026-01-05T12:00:00Z"),
            match(6, "2026-01-06T12:00:00Z"),
            match(7, "2026-01-07T12:00:00Z"),
            match(8, "2026-01-08T12:00:00Z"),
            match(9, "2026-01-09T12:00:00Z"),
            match(10, "2026-01-10T12:00:00Z"),
            match(11, "2026-01-11T12:00:00Z"),
            match(12, "2026-01-12T12:00:00Z"),
            match(13, "2026-01-13T12:00:00Z")
        )

        val summary = OpenLigaDbSource.summarizeTeam(
            matches = records,
            teamName = " Alpha ",
            cutoffIso = "2026-01-13T12:00:00Z"
        )

        requireNotNull(summary)
        // 13th Jan is exactly kickoff and must not leak into the pre-match data.
        // The unfinished and scoreless rows are also excluded.
        assertEquals(10, summary.matches)
        assertEquals("2026-01-01T12:00:00Z", summary.sampleFrom)
        assertEquals("2026-01-12T12:00:00Z", summary.sampleTo)
        assertEquals(2.0, summary.goalsForPerMatch, 0.0001)
        assertEquals(1.0, summary.goalsAgainstPerMatch, 0.0001)
        assertEquals(10, summary.wins)
    }

    @Test
    fun exactTeamNameMatchingDoesNotIncludeSimilarNames() {
        val records = (1..5).map {
            match(it, "2026-01-0${it}T12:00:00Z", team = "Alpha FC")
        }

        assertNull(
            OpenLigaDbSource.summarizeTeam(
                matches = records,
                teamName = "Alpha",
                cutoffIso = "2026-02-01T00:00:00"
            )
        )
    }

    @Test
    fun insufficientPreMatchHistoryReturnsNull() {
        val records = (1..4).map {
            match(it, "2026-01-0${it}T12:00:00Z")
        }

        assertNull(
            OpenLigaDbSource.summarizeTeam(
                matches = records,
                teamName = "Alpha",
                cutoffIso = "2026-02-01T00:00:00"
            )
        )
    }
}
