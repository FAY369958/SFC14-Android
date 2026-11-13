package com.sfc14.app

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.sqrt

/** One independently calculated 1X2 probability vector per model. */
typealias Sfc14ModelProbabilities = Map<String, Triple<Double, Double, Double>>

/**
 * Deterministic multi-model probability stack. Components remain separately
 * observable so their weights can later be learned only from prior frozen
 * forecasts whose outcomes are already known.
 */
object Sfc14EnsembleEngine {
    const val MODEL_VERSION = "2026.11.ensemble.13"
    private const val MAX_GOALS = 10

    fun componentProbabilities(
        poisson: Forecast,
        homeHistory: TeamHistorySummary,
        awayHistory: TeamHistorySummary,
        leagueAverage: Double,
        historicalMatches: List<OpenLigaMatch>,
        cutoff: String,
        marketOdds: Triple<Double?, Double?, Double?>
    ): Sfc14ModelProbabilities {
        val components = linkedMapOf<String, Triple<Double, Double, Double>>()
        components["poisson"] = Triple(poisson.homeWin, poisson.draw, poisson.awayWin)
        val eligibleLeagueMatches = historicalMatches.filter { match ->
            match.finished && match.homeGoals != null && match.awayGoals != null &&
                MatchTime.isStrictlyBefore(match.dateTime, cutoff)
        }
        // Estimate low-score dependence and shared-goal covariance from
        // completed league matches strictly before this fixture.
        if (eligibleLeagueMatches.size >= 30) {
            val dixonColesRho = estimateDixonColesRho(eligibleLeagueMatches)
            components["dixon_coles"] = scoreMatrix(
                poisson.expectedHomeGoals, poisson.expectedAwayGoals, 0.0, dixonColesRho
            )
        }
        if (eligibleLeagueMatches.size >= 30) {
            val shared = estimateSharedGoalComponent(
                eligibleLeagueMatches, poisson.expectedHomeGoals, poisson.expectedAwayGoals
            )
            components["bivariate_poisson"] = scoreMatrix(
                poisson.expectedHomeGoals, poisson.expectedAwayGoals, shared, 0.0
            )
        }
        // Skellam is retained as a mathematical diagnostic utility below,
        // but is not assigned a second ensemble vote: for independent Poisson
        // goal counts its 1X2 probabilities are the same distribution as the
        // score-matrix Poisson component, so weighting both would double-count it.

        // Gamma-Poisson posterior shrinkage of attack and defensive concession rates.
        val priorMatches = 5.0
        val homeAttack = posteriorRate(homeHistory.goalsForPerMatch, homeHistory.matches, leagueAverage, priorMatches)
        val awayDefense = posteriorRate(awayHistory.goalsAgainstPerMatch, awayHistory.matches, leagueAverage, priorMatches)
        val awayAttack = posteriorRate(awayHistory.goalsForPerMatch, awayHistory.matches, leagueAverage, priorMatches)
        val homeDefense = posteriorRate(homeHistory.goalsAgainstPerMatch, homeHistory.matches, leagueAverage, priorMatches)
        val bayesHomeLambda = (homeAttack * awayDefense / leagueAverage * 1.08).coerceIn(0.08, 4.5)
        val bayesAwayLambda = (awayAttack * homeDefense / leagueAverage).coerceIn(0.08, 4.5)
        components["bayesian_attack_defence"] = scoreMatrix(bayesHomeLambda, bayesAwayLambda, 0.0, 0.0)

        val elo = eloProbabilities(historicalMatches, cutoff, homeHistory.teamName, awayHistory.teamName)
        if (elo != null) {
            val draw = poisson.draw.coerceIn(0.02, 0.65)
            val nonDraw = 1.0 - draw
            components["elo"] = Triple(nonDraw * elo, draw, nonDraw * (1.0 - elo))
        }
        val shinMarket = shinProbabilities(marketOdds)
        if (shinMarket != null) {
            components["shin_market"] = shinMarket
        } else {
            marketProbabilities(marketOdds)?.let { components["market_implied"] = it }
        }
        return components
    }

    /** Public 1X2 market baseline; prefer Shin correction, then normalized implied odds. */
    fun marketProbabilities(odds: Triple<Double?, Double?, Double?>): Triple<Double, Double, Double>? {
        shinProbabilities(odds)?.let { return it }
        val prices = listOf(odds.first, odds.second, odds.third)
        if (prices.any { it == null || !it.isFinite() || it <= 1.0 }) return null
        val raw = prices.map { 1.0 / it!! }
        val total = raw.sum()
        if (!total.isFinite() || total <= 0.0) return null
        return Triple(raw[0] / total, raw[1] / total, raw[2] / total)
    }

    fun combineComponents(
        base: Forecast,
        components: Sfc14ModelProbabilities,
        learnedWeights: Map<String, Double> = emptyMap()
    ): Forecast {
        val valid = components.filterValues { p ->
            p.first.isFinite() && p.second.isFinite() && p.third.isFinite() &&
                p.first >= 0.0 && p.second >= 0.0 && p.third >= 0.0 &&
                kotlin.math.abs(p.first + p.second + p.third - 1.0) < 0.002
        }
        if (valid.isEmpty()) return base
        val weighted = valid.map { (name, p) ->
            val weight = if (learnedWeights.isEmpty()) {
                1.0
            } else {
                learnedWeights[name]?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
            }
            Triple(p, weight, name)
        }
        val weightSum = weighted.sumOf { it.second }
        val activeWeighted = if (weightSum > 0.0) weighted else
            weighted.map { Triple(it.first, 1.0, it.third) }
        val normalizedWeightSum = activeWeighted.sumOf { it.second }
        val h = activeWeighted.sumOf { it.first.first * it.second } / normalizedWeightSum
        val d = activeWeighted.sumOf { it.first.second * it.second } / normalizedWeightSum
        val a = activeWeighted.sumOf { it.first.third * it.second } / normalizedWeightSum
        val total = h + d + a
        require(total.isFinite() && total > 0.0)
        return base.copy(homeWin = h / total, draw = d / total, awayWin = a / total)
    }

    fun combine(
        poisson: Forecast,
        homeHistory: TeamHistorySummary,
        awayHistory: TeamHistorySummary,
        leagueAverage: Double,
        historicalMatches: List<OpenLigaMatch>,
        cutoff: String,
        marketOdds: Triple<Double?, Double?, Double?>,
        learnedWeights: Map<String, Double> = emptyMap()
    ): Forecast = combineComponents(
        poisson,
        componentProbabilities(
            poisson, homeHistory, awayHistory, leagueAverage,
            historicalMatches, cutoff, marketOdds
        ),
        learnedWeights
    )

    /**
     * Maximum-likelihood estimate of the Dixon-Coles low-score correction.
     * A weak zero-centred penalty prevents unstable estimates on small samples.
     */
    private fun estimateDixonColesRho(matches: List<OpenLigaMatch>): Double {
        if (matches.size < 30) return 0.0
        val homeMean = matches.map { it.homeGoals!!.toDouble() }.average().coerceAtLeast(0.1)
        val awayMean = matches.map { it.awayGoals!!.toDouble() }.average().coerceAtLeast(0.1)
        val n00 = matches.count { it.homeGoals == 0 && it.awayGoals == 0 }.toDouble()
        val n01 = matches.count { it.homeGoals == 0 && it.awayGoals == 1 }.toDouble()
        val n10 = matches.count { it.homeGoals == 1 && it.awayGoals == 0 }.toDouble()
        val n11 = matches.count { it.homeGoals == 1 && it.awayGoals == 1 }.toDouble()
        var bestRho = 0.0
        var bestScore = Double.NEGATIVE_INFINITY
        for (step in -100..100) {
            val rho = step * 0.002
            val tau00 = 1.0 - homeMean * awayMean * rho
            val tau01 = 1.0 + homeMean * rho
            val tau10 = 1.0 + awayMean * rho
            val tau11 = 1.0 - rho
            if (minOf(tau00, tau01, tau10, tau11) <= 0.05) continue
            val score = n00 * ln(tau00) + n01 * ln(tau01) +
                n10 * ln(tau10) + n11 * ln(tau11) - 10.0 * rho * rho
            if (score > bestScore) {
                bestScore = score
                bestRho = rho
            }
        }
        return bestRho.coerceIn(-0.20, 0.20)
    }

    /**
     * Estimates the shared Poisson goal component from empirical home/away
     * score covariance, shrunk toward zero to reduce league-season noise.
     */
    private fun estimateSharedGoalComponent(
        matches: List<OpenLigaMatch>,
        expectedHome: Double,
        expectedAway: Double
    ): Double {
        require(matches.size >= 30)
        val homeValues = matches.map { it.homeGoals!!.toDouble() }
        val awayValues = matches.map { it.awayGoals!!.toDouble() }
        val homeMean = homeValues.average()
        val awayMean = awayValues.average()
        val covariance = homeValues.indices.sumOf { index ->
            (homeValues[index] - homeMean) * (awayValues[index] - awayMean)
        } / (matches.size - 1).toDouble()
        val shrinkage = matches.size / (matches.size + 50.0)
        return (covariance * shrinkage).coerceIn(
            0.0, min(expectedHome, expectedAway) * 0.30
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

    private fun skellamProbabilities(homeLambda: Double, awayLambda: Double): Triple<Double, Double, Double> {
        val x = 2.0 * sqrt(homeLambda * awayLambda)
        val scale = exp(-(homeLambda + awayLambda))
        var home = 0.0
        var draw = 0.0
        var away = 0.0
        for (difference in -40..40) {
            val probability = scale *
                exp(difference * 0.5 * ln(homeLambda / awayLambda)) *
                modifiedBesselI(abs(difference), x)
            when {
                difference > 0 -> home += probability
                difference == 0 -> draw += probability
                else -> away += probability
            }
        }
        val total = home + draw + away
        return Triple(home / total, draw / total, away / total)
    }

    private fun modifiedBesselI(order: Int, x: Double): Double {
        val half = x / 2.0
        var term = if (order == 0) 1.0 else {
            var denominator = 1.0
            for (i in 1..order) denominator *= i
            half.powInt(order) / denominator
        }
        var sum = term
        for (m in 1..100) {
            term *= (half * half) / (m.toDouble() * (m + order))
            sum += term
            if (term <= sum * 1e-14) break
        }
        return sum
    }

    private fun Double.powInt(power: Int): Double {
        var result = 1.0
        repeat(power) { result *= this }
        return result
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
        val lastUpdated = mutableMapOf<String, java.time.Instant>()
        val homeKey = homeTeam.trim().lowercase()
        val awayKey = awayTeam.trim().lowercase()
        val cutoffInstant = MatchTime.parseInstant(cutoff) ?: return null
        val ordered = matches.asSequence()
            .filter { it.finished && it.homeGoals != null && it.awayGoals != null }
            .mapNotNull { match ->
                MatchTime.parseInstant(match.dateTime)?.let { instant -> match to instant }
            }
            .filter { (match, _) -> MatchTime.isStrictlyBefore(match.dateTime, cutoff) }
            .filter { (_, instant) -> instant.isBefore(cutoffInstant) }
            .sortedBy { it.second }
        for ((m, matchInstant) in ordered) {
            val h = m.homeTeam.trim().lowercase()
            val a = m.awayTeam.trim().lowercase()
            if (h.isBlank() || a.isBlank()) continue
            fun decayedRating(team: String): Double {
                val previous = ratings[team] ?: 1500.0
                val last = lastUpdated[team] ?: return previous
                val days = java.time.Duration.between(last, matchInstant).toDays().coerceAtLeast(0)
                val retention = exp(-days / 730.0)
                return 1500.0 + (previous - 1500.0) * retention
            }
            val rh = decayedRating(h)
            val ra = decayedRating(a)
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
            lastUpdated[h] = matchInstant
            lastUpdated[a] = matchInstant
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
