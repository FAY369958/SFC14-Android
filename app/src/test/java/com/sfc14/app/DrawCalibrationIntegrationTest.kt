package com.sfc14.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DrawCalibrationIntegrationTest {
    @Test
    fun forecastUsesCalibratedProbabilitiesForTheSinglePick() {
        val raw = Forecast(
            homeWin = 0.42,
            draw = 0.24,
            awayWin = 0.34,
            expectedHomeGoals = 1.1,
            expectedAwayGoals = 0.9
        )
        val fit = DrawCalibrationFit(
            bias = 1.2,
            sampleCount = 240,
            drawCount = 72,
            applied = true
        )

        val calibrated = raw.calibrated(fit)

        assertTrue(calibrated.draw > raw.draw)
        assertEquals(1.0, calibrated.homeWin + calibrated.draw + calibrated.awayWin, 1e-9)
        assertEquals("1", calibrated.bestPick)
    }

    @Test
    fun weakCalibrationLeavesForecastAndPickUnchanged() {
        val raw = Forecast(0.51, 0.20, 0.29, 1.3, 0.8)
        val fit = DrawCalibrationFit(
            bias = 0.0,
            sampleCount = 40,
            drawCount = 12,
            applied = false
        )

        val calibrated = raw.calibrated(fit)

        assertEquals(raw.homeWin, calibrated.homeWin, 1e-12)
        assertEquals(raw.draw, calibrated.draw, 1e-12)
        assertEquals(raw.awayWin, calibrated.awayWin, 1e-12)
        assertEquals(raw.bestPick, calibrated.bestPick)
    }

    @Test
    fun drawWinsOnlyWhenItsProbabilityIsActuallyHighest() {
        assertEquals("1", Forecast(0.31, 0.40, 0.29, 1.0, 1.0).bestPick)
        assertEquals("3", Forecast(0.41, 0.40, 0.19, 1.0, 1.0).bestPick)
        assertEquals("0", Forecast(0.31, 0.30, 0.39, 1.0, 1.0).bestPick)
    }

    @Test
    fun exactProbabilityTieUsesDocumentedDrawFirstTieBreak() {
        assertEquals("1", Forecast(0.40, 0.40, 0.20, 1.0, 1.0).bestPick)
    }
}
