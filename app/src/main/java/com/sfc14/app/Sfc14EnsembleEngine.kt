package com.sfc14.app

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Transparent, deterministic probability ensemble. Component models are kept
 * separate so future chronological validation can estimate weights without
 * contaminating the current forecast with post-kickoff information.
 */
object Sfc14EnsembleEngine {
    private const val MAX_GOALS = 10

    fun combine(
        poisson: Forecast,
        homeHistory: TeamHistorySummary,
        awayHistory: TeamHistorySummary,
        leagueAverage: Double,
        historicalMatches: List<OpenLigaMatch>,
        cutoff: String,
        marketOdds: Triple<Double?, Double?, Double?>
    ): Forecast {
        val components = mutableListOf<Triple<Double, Double, Double>>()
        components += Triple(poisson.homeWin, poisson.draw, poisson.awayWin)

        // Dixon-Coles low-score dependence correction.
        components += scoreMatrix(
            poisson.expectedHomeGoals, poisson.expectedAwayGoals,
            common = 0.0, rho = -0.08
        )

        // Bivariate Poisson: a small shared scoring component models match tempo.
        val shared = min(poisson.expectedHomeGoals, poisson.expectedAwayGoals) * 0.08
        components += scoreMatrix(
            poisson.expectedHomeGoals, poisson.expectedAwayGoals,
            common = shared, rho = 0.0
        )

        // Skellam score-difference distribution (computed from the same
        // independent Poisson marginals, then summed by goal difference).
        components += scoreMatrix(
            poisson.expectedHomeGoals, poisson.expectedAwayGoals,
            common = 0.0, rho = 0.0
        )

        // Gamma-Poisson posterior shrinkage for attack/defence rates.
        val priorMatches = 5.0
        val homeAttack = posteriorRate(homeHistory.goalsForPerMatch, homeHistory.matches, leagueAverage, priorMatches)
        val awayDefense = posteriorRate(awayHistory.goalsAgainstPerMatch, awayHistory.matches, leagueAverage, priorMatches)
        val awayAttack = posteriorRate(awayHistory.goalsForPerMatch, awayHistory.matches, leagueAverage, priorMatches)
        val homeDefense = posteriorRate(homeHistory.goalsAgainstPerMatch, homeHistory.matches, leagueAverage, priorMatches)
        val bayesHomeLambda = (homeAttack * awayDefense / leagueAverage * 1.08).coerceIn(0.08, 4.5)
        val bayesAwayLambda = (awayAttack * homeDefense / leagueAverage).coerceIn(0.08, 4.5)
        components += scoreMatrix(bayesHomeLambda, bayesAwayLambda, 0.0, 0.0)

        // Sequential Elo ratings are reconstructed only from finished games
        // whose timestamps are strictly earlier than this fixture's kickoff.
        val elo = eloProbabilities(historicalMatches, cutoff, homeHistory.teamName, awayHistory.teamName)
        if (elo != null) {
            val draw = poisson.draw.coerceIn(0.02, 0.65)
            val nonDraw = 1.0 - draw
            val eloHomeShare = elo / (elo + (1.0 - elo))
            components += Triple(nonDraw * eloHomeShare, draw, nonDraw * (1.0 - eloHomeShare))
        }

        // Shin de-vigged 1X2 market probabilities, if all three prices exist.
        shinProbabilities(marketOdds)?.let { components += it }

        val h = components.map { it.first }.average()
        val d = components.map { it.second }.average()
        val a = components.map { it.third }.average()
        val total = h + d + a
        require(total.isFinite() && total > 0.0)
        return poisson.copy(
            homeWin = h / total,
            draw = d / total,
            awayWin = a / total
        )
    }

    private fun posteriorRate(rate: Double, count: Int, prior: Double, priorCount: Double): Double =
        ((rate * count + prior * priorCount) / (count + priorCount)).coerceIn(0.05, 4.5)

    private fun scoreMatrix(homeLambda: Double, awayLambda: Double, common: Double, rho: Double): Triple<Double, Double, Double> {
        val c = common.coerceIn(0.0, min(homeLambda, awayLambda) * 0.95)
        val homeDist = poisson((homeLambda - c).coerceAtLeast(0.001))
        val awayDist = poisson((awayLambda - c).coerceAtLeast(0.001))
        val sharedDist = poisson(c)
        val matrix = Array(MAX_GOALS + 1) { DoubleArray(MAX_GOALS + 1) }
        for (h in 0..MAX_GOALS) for (a in 0..MAX_GOALS) {
            var p = 0.0
            for (z in 0..min(h, a)) p += homeDist[h - z] * awayDist[a - z] * sharedDist[z]
            if (rho != 0.0) {
                val tau = when {
                    h == 0 && a == 0 -> 1.0 - homeLambda * awayLambda * rho
                    h == 0 && a == 1 -> 1.0 + homeLambda * rho
                    h == 1 && a == 0 -> 1.0 + awayLambda * rho
                    h == 1 && a == 1 -> 1.0 - rho
                    else -> 1.0
                }
                p *= tau.coerceAtLeast(0.05)
            }
            matrix[h][a] = p
        }
        var hw = 0.0; var dr = 0.0; var aw = 0.0
        for (h in 0..MAX_GOALS) for (a in 0..MAX_GOALS) when {
            h > a -> hw += matrix[h][a]
            h == a -> dr += matrix[h][a]
            else -> aw += matrix[h][a]
        }
        val total = hw + dr + aw
        return Triple(hw / total, dr / total, aw / total)
    }

    private fun poisson(lambda: Double): DoubleArray {
        val p = DoubleArray(MAX_GOALS + 1)
        p[0] = exp(-lambda)
        for (i in 1..MAX_GOALS) p[i] = p[i - 1] * lambda / i
        return p
    }

    private fun eloProbabilities(
        matches: List<OpenLigaMatch>,
        cutoff: String,
        homeTeam: String,
        awayTeam: String
    ): Double? {
        val ratings = mutableMapOf<String, Double>()
        val homeKey = homeTeam.trim().lowercase()
        val awayKey = awayTeam.trim().lowercase()
        val cutoffInstant = MatchTime.parseInstant(cutoff) ?: return null
        val ordered = matches.asSequence()
            .filter { it.finished && it.homeGoals != null && it.awayGoals != null }
            .filter { MatchTime.parseInstant(it.dateTime)?.isBefore(cutoffInstant) == true }
            .sortedBy { MatchTime.parseInstant(it.dateTime) }
        for (m in ordered) {
            val h = m.homeTeam.trim().lowercase()
            val a = m.awayTeam.trim().lowercase()
            if (h.isBlank() || a.isBlank()) continue
            val rh = ratings[h] ?: 1500.0
            val ra = ratings[a] ?: 1500.0
            val expected = 1.0 / (1.0 + Math.pow(10.0, -((rh + 55.0 - ra) / 400.0)))
            val actual = when {
                m.homeGoals!! > m.awayGoals!! -> 1.0
                m.homeGoals == m.awayGoals -> 0.5
                else -> 0.0
            }
            val margin = 1.0 + ln(1.0 + kotlin.math.abs(m.homeGoals!! - m.awayGoals!!).toDouble())
            val change = 20.0 * margin * (actual - expected)
            ratings[h] = rh + change
            ratings[a] = ra - change
        }
        val rh = ratings[homeKey] ?: return null
        val ra = ratings[awayKey] ?: return null
        return 1.0 / (1.0 + Math.pow(10.0, -((rh + 55.0 - ra) / 400.0)))
    }

    /** Shin's insider-trading correction solved by bisection on z. */
    private fun shinProbabilities(odds: Triple<Double?, Double?, Double?>): Triple<Double, Double, Double>? {
        val prices = listOf(odds.first, odds.second, odds.third)
        if (prices.any { it == null || !it.isFinite() || it <= 1.0 }) return null
        val implied = prices.map { 1.0 / it!! }
        val overround = implied.sum()
        if (overround <= 1.0 || overround > 1.5) return null
        fun probs(z: Double): List<Double> = implied.map { p ->
            (sqrt(z * z + 4.0 * (1.0 - z) * p * p / overround) - z) /
                (2.0 * (1.0 - z).coerceAtLeast(1e-9))
        }
        var lo = 0.0
        var hi = 0.25
        repeat(80) {
            val mid = (lo + hi) / 2.0
            if (probs(mid).sum() > 1.0) lo = mid else hi = mid
        }
        val q = probs((lo + hi) / 2.0)
        val total = q.sum()
        if (!total.isFinite() || total <= 0.0) return null
        return Triple(q[0] / total, q[1] / total, q[2] / total)
    }
}
