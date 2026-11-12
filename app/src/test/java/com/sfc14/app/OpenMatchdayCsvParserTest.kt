package com.sfc14.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenMatchdayCsvParserTest {
    @Test
    fun parsesQuotedNamesAndKeepsMissingScoresNull() {
        val csv = "date,time,home,away,ft_home,ft_away\r\n" +
            "2026-08-01,18:30,\"Club, A\",\"B \"\"United\"\"",2,1\r\n" +
            "2026-08-08,20:00,Alpha,Beta,,\r\n"

        val matches = OpenMatchdayCsvParser.parseResults(csv, "Test League", 2026)

        assertEquals(2, matches.size)
        assertEquals("Club, A", matches[0].homeTeam)
        assertEquals("B \"United\"", matches[0].awayTeam)
        assertEquals("2026-08-01T18:30", matches[0].dateTime)
        assertTrue(matches[0].finished)
        assertEquals(2, matches[0].homeGoals)
        assertFalse(matches[1].finished)
        assertNull(matches[1].homeGoals)
        assertNull(matches[1].awayGoals)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsMissingRequiredColumns() {
        OpenMatchdayCsvParser.parseResults(
            "date,home,away\n2026-08-01,A,B\n", "Test League", 2026
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUnclosedCsvQuotes() {
        OpenMatchdayCsvParser.parseResults(
            "date,time,home,away,ft_home,ft_away\n2026-08-01,12:00,\"Alpha,Beta,1,0\n",
            "Test League",
            2026
        )
    }
}
