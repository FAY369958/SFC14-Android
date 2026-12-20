package com.openai.sfc14

/**
 * Ensemble prediction engine — 5 models fused.
 *
 *   1. Market (Shin devig on odds)  — 40% when available
 *   2. Elo rating                   — 15%
 *   3. Dixon-Coles Poisson          — 15%
 *   4. Skellam                      — 15%
 *   5. Bayesian Attack-Defence      — 15%
 */
data class PredictionRow(
    val matchNo: Int,
    val home: String,
    val away: String,
    val league: String,
    val pick: String,           // "3" / "1" / "0"
    val pH: Double,
    val pD: Double,
    val pA: Double,
    val confidence: Double,
    val hasOdds: Boolean,
    val source: String
)

object PredictionEngine {

    fun shinDevig(h: Double, d: Double, a: Double): Triple<Double, Double, Double> {
        var z = 0.96
        repeat(1000) {
            val ph = 1.0 / h * z; val pd = 1.0 / d * z; val pa = 1.0 / a * z
            val s = ph + pd + pa
            if (kotlin.math.abs(s - 1.0) < 0.0005) return Triple(ph, pd, pa)
            z /= s
        }
        return Triple(1.0/h*z, 1.0/d*z, 1.0/a*z)
    }

    /**
     * Predict all 14. Accept odds directly (no OddsFeedParser dependency).
     */
    fun predictAll(
        rawMatches: List<SportteryAdapter.RawMatch>,
        kickoffUtc: String = ""
    ): List<PredictionRow> {
        return rawMatches.sortedBy { it.matchNo }.map { rm ->
            val market = if (rm.hasOdds) {
                val h = rm.oddsHome!!; val d = rm.oddsDraw!!; val a = rm.oddsAway!!
                shinDevig(h, d, a)
            } else null
            val (pH, pD, pA) = EnsembleEngine.predict(
                league = rm.league,
                home = rm.home,
                away = rm.away,
                marketProbabilities = market,
                kickoff = rm.kickoff
            )
            val (pick, conf) = listOf("3" to pH, "1" to pD, "0" to pA)
                .maxByOrNull { it.second } ?: ("3" to pH)
            PredictionRow(
                matchNo = rm.matchNo, home = rm.home, away = rm.away,
                league = rm.league, pick = pick,
                pH = pH, pD = pD, pA = pA,
                confidence = conf,
                hasOdds = market != null,
                source = if (market != null) "市场+4模型" else "4数学模型"
            )
        }
    }

    /**
     * Renjiu 9 picks with highest confidence.
     * drawAdjusted is kept for backward compatibility but ignored:
     * forcing draw counts reduced hit rate in backtests and violates
     * "pick the highest-probability outcome per match".
     */
    fun renjiu(predictions: List<PredictionRow>, drawAdjusted: Boolean = false): List<PredictionRow> {
        return predictions.sortedByDescending { it.confidence }.take(9).sortedBy { it.matchNo }
    }
}
