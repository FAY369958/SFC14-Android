package com.sfc14.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenMatchdayCsvSourceTest {
    @Test
    fun mapsCalendarYearCompetitionsTo2026AndEuropeanLeaguesTo2627() {
        val index = """
            | `ENG_1_premier-league` | Premier League | England |
            | `CHN_1_super-league` | Chinese Super League | China |
            | `JPN_1_j1-league` | J1 League | Japan |
            | `BRA_1_serie-a` | Brasileirão Série A | Brazil |
        """.trimMargin()

        val files = OpenMatchdayCsvSource.parseCompetitionIndex(index)
            .associate { it.folder to it.seasonCode }

        assertEquals("2627", files["ENG_1_premier-league"])
        assertEquals("2026", files["CHN_1_super-league"])
        assertEquals("2026", files["JPN_1_j1-league"])
        assertEquals("2026", files["BRA_1_serie-a"])
    }

    @Test
    fun ignoresNonCompetitionRowsAndDeduplicatesFolders() {
        val index = """
            | # League index
            | no folder on this row
            | `ENG_1_premier-league` | Premier League |
            | `ENG_1_premier-league` | Duplicate |
        """.trimMargin()

        val files = OpenMatchdayCsvSource.parseCompetitionIndex(index)

        assertEquals(1, files.size)
        assertTrue(files.single().folder == "ENG_1_premier-league")
    }
}
