package com.openai.sfc14

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Market-implied probability model (v0.6 baseline).
 *
 * Uses Shin's de-vig method on 1X2 odds to remove the bookmaker margin,
 * then normalises the result. This is the benchmark every other model
 * must beat on the same rolling test set — a model that cannot beat
 * de-vigged market odds is not adding real information.
 */
class MarketModel : PredictionModel {
    override val name = "market_shin"
    override val version = "v0.6.0"

    override fun fit(history: List<TrainingMatch>) {
        // Market model needs no training history; odds are supplied per match.
    }

    override fun predict(context: MatchContext): ModelPrediction? {
        val home = context.marketHome ?: return null
        val draw = context.marketDraw ?: return null
        val away = context.marketAway ?: return null
        return try {
            val p = ShinDevig.fairProbabilities(listOf(home, draw, away))
            ModelPrediction(p[0], p[1], p[2]).normalised()
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * Shin (1993) de-vigging.
 *
 * Input odds o_i (decimal), raw inverse q_i = 1/o_i, total S = Σq_i > 1.
 * Solve for insider-trading parameter z such that
 *   p_i = ( sqrt(z² + 4(1-z)·q_i²/S) − z ) / (2(1-z))
 * and Σp_i = 1.
 *
 * When S <= 1 (no margin / arbitrage) we simply normalise q_i.
 */
object ShinDevig {

    fun fairProbabilities(odds: List<Double>): List<Double> {
        require(odds.size == 3) { "仅支持1X2三项赔率" }
        require(odds.all { it.isFinite() && it > 1.0 }) { "小数赔率必须大于1.0" }

        val q = odds.map { 1.0 / it }
        val s = q.sum()
        if (s <= 1.0 + 1e-9) return q.map { it / s }

        fun probsAt(z: Double): List<Double> = q.map { qi ->
            val inner = z * z + 4.0 * (1.0 - z) * qi * qi / s
            (sqrt(inner) - z) / (2.0 * (1.0 - z))
        }

        var lo = 0.0
        var hi = 0.5
        repeat(80) {
            val mid = (lo + hi) / 2.0
            val total = probsAt(mid).sum()
            if (total > 1.0) lo = mid else hi = mid
        }
        val z = (lo + hi) / 2.0
        val p = probsAt(z)
        val total = p.sum()
        require(total.isFinite() && total > 0.0) { "Shin去水结果无效" }
        return p.map { it / total }
    }

    /** Implied probabilities WITHOUT de-vig, for margin comparison. */
    fun rawImplied(odds: List<Double>): List<Double> {
        require(odds.size == 3 && odds.all { it > 1.0 })
        return odds.map { 1.0 / it }
    }

    /** Bookmaker margin = Σ(1/o_i) − 1. */
    fun margin(odds: List<Double>): Double = rawImplied(odds).sum() - 1.0

    /** Normalised naive implied probability (equivalent to proportional de-vig). */
    fun proportional(odds: List<Double>): List<Double> {
        val raw = rawImplied(odds)
        val s = raw.sum()
        return raw.map { it / s }
    }

    fun isValidTriple(home: Double?, draw: Double?, away: Double?): Boolean {
        if (home == null || draw == null || away == null) return false
        if (!home.isFinite() || !draw.isFinite() || !away.isFinite()) return false
        if (home <= 1.0 || draw <= 1.0 || away <= 1.0) return false
        val margin = margin(listOf(home, draw, away))
        return margin > -0.02 && margin < 0.30
    }

    /** Absolute difference helper used by tests. */
    fun maxAbsDiff(a: List<Double>, b: List<Double>): Double {
        require(a.size == b.size)
        return a.indices.maxOf { abs(a[it] - b[it]) }
    }
}
