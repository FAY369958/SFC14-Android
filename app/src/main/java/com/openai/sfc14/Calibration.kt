package com.openai.sfc14

import kotlin.math.exp
import kotlin.math.ln

/**
 * Probability calibration utilities (v0.7).
 *
 * Most raw model outputs are miscalibrated: e.g. a "70% home win" prediction
 * is actually correct closer to 65% or 75% of the time.  Calibration remaps
 * the model's confidence to something that matches observed frequencies,
 * while keeping the _relative_ ordering of the three outcomes intact.
 *
 * Two techniques are provided:
 *
 *  - **Platt scaling**: logistic regression on the softmax logit of the
 *    most-likely class.  Fast and works with small calibration sets.
 *  - **Isotonic regression**: fully non-parametric, monotone remap, using
 *    the PAV algorithm.  Needs more calibration data.
 *
 * Both accept the same training points (model-confidence, correctness)
 * and return a remapping function.  They are deliberately _separate_
 * from the prediction models themselves – a caller can calibrate each
 * model independently or skip calibration entirely.
 */
object Calibration {

    data class PlattParams(val a: Double, val b: Double)

    /**
     * Fit Platt scaling on the top-choice confidence vs. correctness.
     *
     * Classic paper mapping – a simple logistic regression of
     *   observedHit ~ logit(modelConfidence)
     * with pseudo-labels 1/2+ and 1/2− for the positive and negative
     * classes to avoid numerical issues when p is near 0 or 1.
     */
    fun fitPlatt(pairs: List<Pair<Double, Boolean>>, maxIter: Int = 200): PlattParams {
        require(pairs.size >= 10) { "Platt校准至少需要10个样本，当前${pairs.size}" }

        // pseudo-labels following Lin+2007 "Platt Scaling Revisited"
        val nPos = pairs.count { it.second }.toDouble()
        val nNeg = pairs.size.toDouble() - nPos
        val yT = (nPos + 1.0) / (nPos + 2.0)
        val yF = 1.0 / (nNeg + 2.0)

        val xs = pairs.map { (p, hit) -> ln(p.coerceAtLeast(1e-10) / (1 - p.coerceAtMost(1 - 1e-10))) }
        val ys = pairs.map { if (it.second) yT else yF }

        var a = 0.0
        var b = ln(nPos.coerceAtLeast(1.0) / nNeg.coerceAtLeast(1.0))
        var converged = false

        for (iter in 0 until maxIter) {
            if (converged) break
            var gA = 0.0; var gB = 0.0
            var hAA = 0.0; var hBB = 0.0; var hAB = 0.0
            for (i in pairs.indices) {
                val z = a * xs[i] + b
                val p = 1.0 / (1.0 + exp(-z.coerceIn(-50.0, 50.0)))
                val err = p - ys[i]
                gA += err * xs[i]
                gB += err
                val w = p * (1 - p)
                hAA += w * xs[i] * xs[i]
                hBB += w
                hAB += w * xs[i]
            }
            val det = hAA * hBB - hAB * hAB
            if (kotlin.math.abs(det) < 1e-14) { converged = true; break }
            val stepA = (gA * hBB - gB * hAB) / det
            val stepB = (hAA * gB - hAB * gA) / det
            a -= stepA.coerceIn(-5.0, 5.0)
            b -= stepB.coerceIn(-5.0, 5.0)
            if (kotlin.math.abs(stepA) < 1e-6 && kotlin.math.abs(stepB) < 1e-6) converged = true
        }
        return PlattParams(a, b)
    }

    fun applyPlatt(p: Double, params: PlattParams): Double {
        val safe = p.coerceIn(1e-6, 1 - 1e-6)
        val logit = ln(safe / (1 - safe))
        val z = params.a * logit + params.b
        return 1.0 / (1.0 + exp(-z.coerceIn(-50.0, 50.0)))
    }

    /**
     * Isotonic regression via Pool-Adjacent-Violators algorithm.
     *
     * Input is a list of (modelConfidence, correctness) sorted ascending
     * by confidence.  Returns a map `originalConfidence → calibratedProb`
     * where calibrated probability is non-decreasing and minimises MSE.
     *
     * We keep the full per-point remap so callers can interpolate.  The
     * remap always preserves the ordering of original confidences.
     */
    fun fitIsotonic(pairs: List<Pair<Double, Boolean>>): List<Pair<Double, Double>> {
        require(pairs.size >= 5) { "保序回归至少需要5个样本，当前${pairs.size}" }
        val sorted = pairs.sortedBy { it.first }
        val xs = sorted.map { it.first }
        val ys = sorted.map { if (it.second) 1.0 else 0.0 }

        // PAV
        val w = DoubleArray(xs.size) { 1.0 }
        val r = DoubleArray(xs.size) { 0.0 }
        val idxStack = ArrayDeque<Int>() // end-index of each block
        for (i in ys.indices) {
            r[i] = ys[i]
            idxStack.addLast(i)
            while (idxStack.size >= 2) {
                val b2 = idxStack.removeLast()
                val b1 = idxStack.last()
                val mean1 = r[b1] / w[b1]
                val mean2 = r[b2] / w[b2]
                if (mean1 <= mean2) {
                    idxStack.addLast(b2)
                    break
                }
                // merge block b2 into b1
                r[b1] += r[b2]
                w[b1] += w[b2]
            }
        }
        // Expand back to full-length array
        val calibrated = DoubleArray(xs.size)
        var pos = 0
        for (endIdx in idxStack) {
            val mean = r[endIdx] / w[endIdx]
            val start = if (pos == 0) 0 else idxStack.elementAt(pos - 1) + 1
            for (j in start..endIdx) calibrated[j] = mean
            pos++
        }
        return xs.mapIndexed { i, x -> x to calibrated[i] }
    }

    /** Linear interpolation for isotonic remap; returns the calibrated p. */
    fun interpolateIsotonic(remap: List<Pair<Double, Double>>, p: Double): Double {
        require(remap.isNotEmpty())
        if (p <= remap.first().first) return remap.first().second
        if (p >= remap.last().first) return remap.last().second
        for (i in 1 until remap.size) {
            if (remap[i].first >= p) {
                val (x0, y0) = remap[i - 1]
                val (x1, y1) = remap[i]
                val t = (p - x0) / (x1 - x0).coerceAtLeast(1e-12)
                return y0 + t * (y1 - y0)
            }
        }
        return remap.last().second
    }
}

/**
 * Outcome-specific Platt scaling for a 1x2 prediction row.
 *
 * We fit three independent Platt scalers: one each for home-win, draw and
 * away-win, calibrated on the same historical set of (predictedProb, hit)
 * pairs collected per-outcome.  Then the triple is re-normalised.  This
 * keeps the row properly summing to 1.0 even after calibration.
 */
class OutcomePlattCalibrator(val paramsHome: Calibration.PlattParams,
                             val paramsDraw: Calibration.PlattParams,
                             val paramsAway: Calibration.PlattParams) {
    fun calibrate(p: ModelPrediction): ModelPrediction {
        val rawH = Calibration.applyPlatt(p.pH, paramsHome)
        val rawD = Calibration.applyPlatt(p.pD, paramsDraw)
        val rawA = Calibration.applyPlatt(p.pA, paramsAway)
        val sum = rawH + rawD + rawA
        require(sum > 0.0) { "校准后概率和无效" }
        return ModelPrediction(rawH / sum, rawD / sum, rawA / sum)
    }

    companion object {
        fun build(rows: List<CalibrationRow>): OutcomePlattCalibrator {
            require(rows.size >= 10) { "校准数据至少10场" }
            val homePairs = rows.map { it.pH to (it.actual == "3") }
            val drawPairs = rows.map { it.pD to (it.actual == "1") }
            val awayPairs = rows.map { it.pA to (it.actual == "0") }
            return OutcomePlattCalibrator(
                Calibration.fitPlatt(homePairs),
                Calibration.fitPlatt(drawPairs),
                Calibration.fitPlatt(awayPairs)
            )
        }
    }
}

data class CalibrationRow(
    val pH: Double, val pD: Double, val pA: Double, val actual: String
)
