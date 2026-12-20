package com.openai.sfc14

import java.time.Duration
import java.time.Instant
import kotlin.math.exp
import kotlin.math.ln

/**
 * Skellam net-goal model (v0.7).
 *
 * Skellam(λH, λA) = Poisson(λH) − Poisson(λA).  We compute P(D = k)
 * directly by convolving the two independent Poisson PMFs over
 * [-maxMargin, +maxMargin].  This is mathematically exact (modulo the
 * tail mass beyond maxMargin, which is <0.0001 for realistic λ values).
 *
 * Attack / defence fitting follows the same weighted league-baseline
 * formula as [PoissonModel] so both models stay directly comparable.
 */
class SkellamModel(
    private val maxMargin: Int = 10,
    private val halfLifeDays: Double = 240.0,
    private val shrinkage: Double = 0.15,
    private val minMatchesForPrediction: Int = 10
) : PredictionModel {

    override val name: String = "skellam"
    override val version: String = "v0.7.0"

    private data class TeamProfile(val attack: Double, val defence: Double)
    private data class LeagueProfile(
        val avgHome: Double, val avgAway: Double, val teams: Map<String, TeamProfile>
    )

    private val leagues = mutableMapOf<String, LeagueProfile>()
    private var globalAvgHome = 1.35
    private var globalAvgAway = 1.10
    private var trainedMatches = 0

    override fun fit(history: List<TrainingMatch>) {
        leagues.clear()
        trainedMatches = 0
        val usable = history.filter { it.homeGoals != null && it.awayGoals != null }
        if (usable.isEmpty()) return

        val reference = usable.mapNotNull { runCatching { Instant.parse(it.kickoffUtc) }.getOrNull() }
            .maxOrNull() ?: Instant.now()

        fun weightOf(kickoff: String): Double {
            val t = runCatching { Instant.parse(kickoff) }.getOrNull() ?: return 0.5
            val days = Duration.between(t, reference).toDays().toDouble().coerceAtLeast(0.0)
            return exp(-ln(2.0) * days / halfLifeDays)
        }

        data class Acc(var totalW: Double = 0.0, var hg: Double = 0.0, var ag: Double = 0.0)
        val leagueAcc = mutableMapOf<String, Acc>()
        val teamFor = mutableMapOf<String, Double>()
        val teamAgainst = mutableMapOf<String, Double>()
        val teamWeight = mutableMapOf<String, Double>()

        usable.forEach { m ->
            val leagueKey = m.league.trim().lowercase().ifBlank { "UNKNOWN" }
            val w = weightOf(m.kickoffUtc)
            val hg = m.homeGoals!!; val ag = m.awayGoals!!
            val acc = leagueAcc.getOrPut(leagueKey) { Acc() }
            acc.totalW += w; acc.hg += w * hg; acc.ag += w * ag
            val home = TeamNameNormalizer.normalize(m.homeTeam)
            val away = TeamNameNormalizer.normalize(m.awayTeam)
            if (home.isNotBlank()) {
                teamFor[home] = teamFor.getOrDefault(home, 0.0) + w * hg
                teamAgainst[home] = teamAgainst.getOrDefault(home, 0.0) + w * ag
                teamWeight[home] = teamWeight.getOrDefault(home, 0.0) + w
            }
            if (away.isNotBlank()) {
                teamFor[away] = teamFor.getOrDefault(away, 0.0) + w * ag
                teamAgainst[away] = teamAgainst.getOrDefault(away, 0.0) + w * hg
                teamWeight[away] = teamWeight.getOrDefault(away, 0.0) + w
            }
            trainedMatches++
        }

        val totalW = leagueAcc.values.sumOf { it.totalW }
        if (totalW > 0.0) {
            globalAvgHome = leagueAcc.values.sumOf { it.hg } / totalW
            globalAvgAway = leagueAcc.values.sumOf { it.ag } / totalW
        }
        if (globalAvgHome <= 0.0) globalAvgHome = 1.35
        if (globalAvgAway <= 0.0) globalAvgAway = 1.10

        leagueAcc.forEach { (key, acc) ->
            if (acc.totalW <= 0.0) return@forEach
            val avgHome = acc.hg / acc.totalW
            val avgAway = acc.ag / acc.totalW
            val leagueMean = (avgHome + avgAway) / 2.0
            val teams = mutableMapOf<String, TeamProfile>()
            teamWeight.keys.forEach { team ->
                val n = teamWeight.getValue(team)
                if (n <= 0.0) return@forEach
                val scored = teamFor.getOrDefault(team, 0.0) / n
                val conceded = teamAgainst.getOrDefault(team, 0.0) / n
                val sample = n / (n + 6.0)
                val rawAttack = if (leagueMean > 0.0) scored / leagueMean else 1.0
                val rawDefence = if (leagueMean > 0.0) conceded / leagueMean else 1.0
                teams[team] = TeamProfile(
                    attack = (1.0 + sample * (rawAttack - 1.0)).coerceIn(0.4, 2.5),
                    defence = (1.0 + sample * (rawDefence - 1.0)).coerceIn(0.4, 2.5)
                )
            }
            leagues[key] = LeagueProfile(
                avgHome = if (avgHome > 0.0) avgHome else globalAvgHome,
                avgAway = if (avgAway > 0.0) avgAway else globalAvgAway,
                teams = teams
            )
        }
    }

    override fun predict(context: MatchContext): ModelPrediction? {
        if (trainedMatches < minMatchesForPrediction) return null
        val leagueKey = context.league.trim().lowercase().ifBlank { "UNKNOWN" }
        val league = leagues[leagueKey] ?: leagues.values.maxByOrNull { it.teams.size }
        val avgHome = league?.avgHome ?: globalAvgHome
        val avgAway = league?.avgAway ?: globalAvgAway
        val home = TeamNameNormalizer.normalize(context.homeTeam)
        val away = TeamNameNormalizer.normalize(context.awayTeam)
        if (home.isBlank() || away.isBlank()) return null
        val hp = league?.teams?.get(home) ?: TeamProfile(1.0, 1.0)
        val ap = league?.teams?.get(away) ?: TeamProfile(1.0, 1.0)
        val lambdaH = (avgHome * hp.attack * ap.defence).coerceIn(0.1, 6.0)
        val lambdaA = (avgAway * ap.attack * hp.defence).coerceIn(0.1, 6.0)
        val dist = fullDistribution(lambdaH, lambdaA, maxMargin)
        var pH = 0.0; var pD = 0.0; var pA = 0.0
        for (i in dist.indices) {
            val margin = i - maxMargin
            when {
                margin > 0 -> pH += dist[i]
                margin == 0 -> pD += dist[i]
                else -> pA += dist[i]
            }
        }
        val total = pH + pD + pA
        require(total > 0.0) { "Skellam总概率无效" }
        return ModelPrediction(pH / total, pD / total, pA / total)
    }

    companion object {
        /**
         * Direct-convolution Skellam distribution over D ∈ [-maxMargin, +maxMargin].
         *
         * Enumerates every (homeGoals = h, awayGoals = a) pair within
         * [0..maxMargin]², accumulates P(D = h − a) = P(h)·P(a), then
         * normalises.  Any residual tail mass beyond maxMargin is
         * discarded (validated to be < 0.0001 for λ ≤ 3 and maxMargin ≥ 8).
         *
         * Returns an array of length 2·maxMargin+1 indexed by k + maxMargin.
         */
        fun fullDistribution(lambdaH: Double, lambdaA: Double, maxMargin: Int = 10): DoubleArray {
            require(lambdaH > 0.0 && lambdaA > 0.0) { "λ必须为正" }
            val hPmf = poissonPmf(lambdaH, maxMargin)
            val aPmf = poissonPmf(lambdaA, maxMargin)
            val n = 2 * maxMargin + 1
            val out = DoubleArray(n)
            for (h in 0..maxMargin) {
                val ph = hPmf[h]
                if (ph <= 0.0) continue
                for (a in 0..maxMargin) {
                    val pa = aPmf[a]
                    if (pa <= 0.0) continue
                    val idx = (h - a) + maxMargin
                    if (idx in 0 until n) out[idx] += ph * pa
                }
            }
            val total = out.sum()
            require(total > 0.0) { "Skellam分布总概率无效" }
            for (i in out.indices) out[i] /= total
            return out
        }

        /** Standalone Skellam PMF at k for diagnostic use. */
        fun skellamPmf(lambdaH: Double, lambdaA: Double, k: Int, maxMargin: Int = 10): Double {
            val dist = fullDistribution(lambdaH, lambdaA, maxMargin)
            val idx = k + maxMargin
            return if (idx in dist.indices) dist[idx] else 0.0
        }

        fun poissonPmf(lambda: Double, maxGoals: Int): DoubleArray {
            val out = DoubleArray(maxGoals + 1)
            out[0] = exp(-lambda)
            for (k in 1..maxGoals) {
                out[k] = out[k - 1] * lambda / k
            }
            return out
        }
    }
}
