package com.sfc14.app

import kotlin.math.exp
import kotlin.math.ln

/**
 * Learns a single draw-vs-non-draw log-odds correction from a dedicated,
 * time-separated calibration set. It never forces a target draw count.
 *
 * IMPORTANT: fit only on forecasts frozen before kickoff and outcomes from a
 * calibration window. Do not fit on the final test window.
 */
data class DrawCalibrationRow(
    val homeWin: Double,
    val draw: Double,
    val awayWin: Double,
    val actual: String
) {
    init {
        val values = listOf(homeWin, draw, awayWin)
        require(values.all { it.isFinite() && it in 0.0..1.0 })
        require(kotlin.math.abs(values.sum() - 1.0) < 0.002)
        require(actual in setOf("3", "1", "0"))
    }
}

data class DrawCalibrationFit(
    val bias: Double,
    val sampleCount: Int,
    val drawCount: Int,
    val applied: Boolean
)

object DrawProbabilityCalibrator {
    private const val MIN_SAMPLES = 100
    private const val MIN_DRAWS = 10
    private const val MIN_NON_DRAWS = 10
    private const val RIDGE = 1.0
    private const val MAX_ABS_BIAS = 1.5

    /** Fit one regularized intercept; returns a no-op fit when evidence is weak. */
    fun fit(rows: List<DrawCalibrationRow>): DrawCalibrationFit {
        val draws = rows.count { it.actual == "1" }
        val nonDraws = rows.size - draws
        if (rows.size < MIN_SAMPLES || draws < MIN_DRAWS || nonDraws < MIN_NON_DRAWS) {
            return DrawCalibrationFit(0.0, rows.size, draws, false)
        }

        var bias = 0.0
        repeat(100) {
            var gradient = RIDGE * bias
            var hessian = RIDGE
            rows.forEach { row ->
                val p = row.draw.coerceIn(1e-6, 1.0 - 1e-6)
                val q = sigmoid(logit(p) + bias)
                val y = if (row.actual == "1") 1.0 else 0.0
                gradient += q - y
                hessian += q * (1.0 - q)
            }
            val step = gradient / hessian
            bias = (bias - step).coerceIn(-MAX_ABS_BIAS, MAX_ABS_BIAS)
            if (kotlin.math.abs(step) < 1e-8) return@repeat
        }
        return DrawCalibrationFit(bias, rows.size, draws, true)
    }

    /** Adjust draw-vs-non-draw odds, preserving the home/away ratio. */
    fun apply(
        homeWin: Double,
        draw: Double,
        awayWin: Double,
        fit: DrawCalibrationFit
    ): Triple<Double, Double, Double> {
        val values = listOf(homeWin, draw, awayWin)
        require(values.all { it.isFinite() && it >= 0.0 })
        val total = values.sum()
        require(total > 0.0)
        val h = homeWin / total
        val d = draw / total
        val a = awayWin / total
        if (!fit.applied) return Triple(h, d, a)

        val safeDraw = d.coerceIn(1e-9, 1.0 - 1e-9)
        val adjustedDraw = sigmoid(logit(safeDraw) + fit.bias)
        val nonDraw = h + a
        if (nonDraw <= 0.0) return Triple((1.0 - adjustedDraw) / 2.0, adjustedDraw, (1.0 - adjustedDraw) / 2.0)
        return Triple(
            (1.0 - adjustedDraw) * h / nonDraw,
            adjustedDraw,
            (1.0 - adjustedDraw) * a / nonDraw
        )
    }

    private fun logit(p: Double): Double = ln(p / (1.0 - p))
    private fun sigmoid(x: Double): Double = 1.0 / (1.0 + exp(-x))
}
