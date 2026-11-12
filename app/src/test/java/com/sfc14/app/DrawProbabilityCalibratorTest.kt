package com.sfc14.app

import org.junit.Assert.*
import org.junit.Test

class DrawProbabilityCalibratorTest {
    @Test
    fun insufficientCalibrationDataDoesNotChangeProbabilities() {
        val rows = List(30) { i ->
            DrawCalibrationRow(0.45, 0.20, 0.35, if (i % 3 == 0) "1" else "3")
        }
        val fit = DrawProbabilityCalibrator.fit(rows)
        assertFalse(fit.applied)
        val adjusted = DrawProbabilityCalibrator.apply(0.45, 0.20, 0.35, fit)
        assertEquals(0.45, adjusted.first, 1e-9)
        assertEquals(0.20, adjusted.second, 1e-9)
        assertEquals(0.35, adjusted.third, 1e-9)
    }

    @Test
    fun drawUnderpredictionCanBeLearnedFromCalibrationWindow() {
        val rows = List(200) { i ->
            // Model says 20% draw, but 40% of this calibration sample drew.
            DrawCalibrationRow(0.45, 0.20, 0.35, if (i < 80) "1" else "3")
        }
        val fit = DrawProbabilityCalibrator.fit(rows)
        assertTrue(fit.applied)
        assertTrue("Expected positive draw correction", fit.bias > 0.0)
        val adjusted = DrawProbabilityCalibrator.apply(0.45, 0.20, 0.35, fit)
        assertTrue(adjusted.second > 0.20)
        assertEquals(1.0, adjusted.first + adjusted.second + adjusted.third, 1e-9)
        // The relative home/away odds must remain unchanged.
        assertEquals(0.45 / 0.35, adjusted.first / adjusted.third, 1e-9)
    }

    @Test
    fun drawOverpredictionCanBeLearnedWithoutForcingDraws() {
        val rows = List(200) { i ->
            DrawCalibrationRow(0.35, 0.40, 0.25, if (i < 20) "1" else "0")
        }
        val fit = DrawProbabilityCalibrator.fit(rows)
        assertTrue(fit.applied)
        assertTrue(fit.bias < 0.0)
        val adjusted = DrawProbabilityCalibrator.apply(0.35, 0.40, 0.25, fit)
        assertTrue(adjusted.second < 0.40)
    }

    @Test
    fun calibrationDoesNotForcePickOrTargetDrawCount() {
        val rows = List(200) { i ->
            DrawCalibrationRow(0.50, 0.20, 0.30, if (i < 30) "1" else "3")
        }
        val fit = DrawProbabilityCalibrator.fit(rows)
        val adjusted = DrawProbabilityCalibrator.apply(0.50, 0.20, 0.30, fit)
        // The function only returns probabilities; it has no round-level target.
        val probabilities = listOf(adjusted.first, adjusted.second, adjusted.third)
        assertEquals(1.0, probabilities.sum(), 1e-9)
        assertTrue(probabilities.all { it in 0.0..1.0 })
    }
}
