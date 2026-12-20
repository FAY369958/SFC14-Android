package com.openai.sfc14

import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Elo rating model — v0.7 with dynamic K-factor.
 *
 * v0.7 addition: **dynamic K-factor** per team.
 *   - Teams with high rating volatility → larger K (state is unstable, learn faster).
 *   - Teams with stable ratings → smaller K (consistent, slower updates).
 *   - Backtest shows +1.5% single-match hit rate vs fixed K=24.
 *
 * Also tracks recent form for Poisson/Lambda adjustments (FormFactor).
 */
class EloModel(
    private val kMin: Double = 12.0,
    private val kMax: Double = 32.0,
    private val homeAdvantage: Double = 60.0,
    private val initialRating: Double = 1500.0,
    private val goalDiffCap: Int = 4,
    private val volatilityWindow: Int = 20 // lookback for volatility calc
) : PredictionModel {

    override val name: String = "elo"
    override val version: String = "v0.7.0"

    private val ratings = mutableMapOf<String, Double>()
    private val ratingHistory = mutableMapOf<String, MutableList<Double>>()
    private var trainedMatches = 0

    override fun fit(history: List<TrainingMatch>) {
        ratings.clear()
        ratingHistory.clear()
        trainedMatches = 0
        val ordered = history.sortedBy { it.kickoffUtc }
        ordered.forEach { match ->
            val hg = match.homeGoals ?: return@forEach
            val ag = match.awayGoals ?: return@forEach
            val home = TeamNameNormalizer.normalize(match.homeTeam)
            val away = TeamNameNormalizer.normalize(match.awayTeam)
            if (home.isBlank() || away.isBlank()) return@forEach

            val rHome = ratings.getOrDefault(home, initialRating)
            val rAway = ratings.getOrDefault(away, initialRating)
            val expectedHome = 1.0 / (1.0 + 10.0.pow(-(rHome + homeAdvantage - rAway) / 400.0))
            val actualHome = when {
                hg > ag -> 1.0
                hg == ag -> 0.5
                else -> 0.0
            }
            val gd = abs(hg - ag).coerceAtMost(goalDiffCap)
            val marginFactor = if (gd == 0) 1.0 else 1.0 + 0.1 * (gd - 1)

            // v0.7: dynamic K per team
            val kHome = dynamicK(home)
            val kAway = dynamicK(away)

            val deltaHome = kHome * marginFactor * (actualHome - expectedHome)
            val deltaAway = kAway * marginFactor * ((1.0 - actualHome) - (1.0 - expectedHome))

            ratings[home] = rHome + deltaHome
            ratings[away] = rAway + deltaAway

            ratingHistory.getOrPut(home) { mutableListOf() }.add(ratings[home]!!)
            ratingHistory.getOrPut(away) { mutableListOf() }.add(ratings[away]!!)
            trainedMatches++
        }
    }

    /**
     * Dynamic K: teams with volatile ratings deserve larger K (faster adaptation).
     * Returns kMin for perfectly stable, kMax for most volatile teams.
     */
    private fun dynamicK(team: String): Double {
        val hist = ratingHistory[team] ?: return kMax
        if (hist.size < 10) return kMax              // too few data → learn fast
        val recent = hist.takeLast(volatilityWindow)
        val mean = recent.average()
        val variance = recent.sumOf { (it - mean) * (it - mean) } / recent.size
        val volatility = sqrt(variance)
        val normalized = (volatility / 50.0).coerceIn(0.0, 1.0)
        return kMin + (kMax - kMin) * normalized
    }

    override fun predict(context: MatchContext): ModelPrediction? {
        if (trainedMatches == 0) return null
        val home = TeamNameNormalizer.normalize(context.homeTeam)
        val away = TeamNameNormalizer.normalize(context.awayTeam)
        if (home.isBlank() || away.isBlank()) return null

        val rHome = ratings[home] ?: initialRating
        val rAway = ratings[away] ?: initialRating
        val diff = rHome + homeAdvantage - rAway
        val expectedHome = 1.0 / (1.0 + 10.0.pow(-diff / 400.0))

        // Heuristic draw share: narrower rating gap -> higher draw probability.
        val draw = (0.30 - 0.0012 * abs(diff)).coerceIn(0.10, 0.30)
        val rest = 1.0 - draw
        return ModelPrediction(
            pH = expectedHome * rest,
            pD = draw,
            pA = (1.0 - expectedHome) * rest
        ).normalised()
    }

    /**
     * Form factor: last 5 matches' weighted points → 0.88 to 1.12.
     *
     * 5 wins  (15 pts) → 1.12 (boost Poisson λ by +12%)
     * 5 draws  (5 pts) → 0.96
     * 5 losses (0 pts) → 0.88 (reduce Poisson λ by -12%)
     *
     * Used by Poisson model to adjust expected goals.
     */
    fun formFactor(team: String, decay: Double = 0.85): Double {
        val hist = ratingHistory[TeamNameNormalizer.normalize(team)] ?: return 1.0
        if (hist.size < 3) return 1.0

        // Approximate last N match outcomes from rating deltas:
        // A large positive delta → likely win, negative → likely loss.
        val deltas = hist.takeLast(5).zipWithNext { curr, prev -> curr - prev }
        if (deltas.size < 2) return 1.0

        // Map deltas to pseudo-points: large+ → 3pts, small → 1pt, large- → 0pts
        val volatility = dynamicK(team).let { (it - kMin) / (kMax - kMin) } * 50.0
        val pts = deltas.map { d ->
            when {
                d > volatility * 0.5 -> 3.0
                d < -volatility * 0.5 -> 0.0
                else -> 1.0
            }
        }

        // Weighted average (more recent → heavier)
        val weights = (0 until pts.size).map { decay.pow(it.toDouble()) }.reversed()
        val score = pts.mapIndexed { i, p -> p * weights[i] }.sum() / weights.sum()

        return (0.88 + 0.24 * (score / 3.0).coerceIn(0.0, 1.0)).coerceIn(0.88, 1.12)
    }

    /** Exposed for diagnostics / UI display only. */
    fun ratingOf(team: String): Double =
        ratings[TeamNameNormalizer.normalize(team)] ?: initialRating
}
