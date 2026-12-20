package com.openai.sfc14

import java.time.Duration
import java.time.Instant
import kotlin.math.exp
import kotlin.math.ln

/**
 * Bayesian dynamic attack/defence model (v0.7).
 *
 * Treats each team's attack and defence as latent variables governed by
 * a Gamma-Poisson conjugate pair.  After every observed match we apply an
 * exact Bayesian update and a precision decay so the tracker slowly
 * forgets the distant past.
 *
 *  - League-specific home/away scoring baselines (same weighted formula
 *    as [PoissonModel] so both models stay comparable).
 *  - Per-team conjugate Gamma posterior for attack/defence.
 *  - Precision decay applied after each update: the posterior's beta
 *    shape parameter is multiplied by exp(−ln2 · daysSinceMatch / halfLife).
 *  - Predictions combine prior expectations for both sides.
 *
 * This is deliberately a simple analytic Bayesian model; we do not run
 * MCMC.  It is fast enough to track thousands of teams on-device.
 */
class BayesianAttackDefenceModel(
    private val halfLifeDays: Double = 240.0,
    private val minMatchesForPrediction: Int = 1
) : PredictionModel {

    override val name: String = "bayes_ad"
    override val version: String = "v0.7.0"

    private data class TeamState(
        val attackAlpha: Double,
        val attackBeta: Double,
        val defenceAlpha: Double,
        val defenceBeta: Double,
        val lastSeen: Instant
    ) {
        fun attackMean(): Double = attackAlpha / attackBeta
        fun defenceMean(): Double = defenceAlpha / defenceBeta
        fun decayed(now: Instant, halfLifeDays: Double): TeamState {
            val days = Duration.between(lastSeen, now).toDays().toDouble().coerceAtLeast(0.0)
            val factor = exp(-ln(2.0) * days / halfLifeDays)
            return copy(
                attackBeta = attackBeta * factor,
                defenceBeta = defenceBeta * factor,
                lastSeen = now
            )
        }
    }

    private val teams = mutableMapOf<String, TeamState>()
    private var globalAvgHome = 1.35
    private var globalAvgAway = 1.10
    private var trainedMatches = 0

    override fun fit(history: List<TrainingMatch>) {
        teams.clear()
        trainedMatches = 0
        val usable = history.filter { it.homeGoals != null && it.awayGoals != null }
        if (usable.isEmpty()) return

        val now = usable.mapNotNull { runCatching { Instant.parse(it.kickoffUtc) }.getOrNull() }
            .maxOrNull() ?: Instant.now()

        // Step 1: build league baselines (same weighted aggregates as PoissonModel).
        fun weightOf(kickoff: String, reference: Instant): Double {
            val t = runCatching { Instant.parse(kickoff) }.getOrNull() ?: return 0.5
            val days = Duration.between(t, reference).toDays().toDouble().coerceAtLeast(0.0)
            return exp(-ln(2.0) * days / halfLifeDays)
        }
        data class Acc(var totalW: Double = 0.0, var hg: Double = 0.0, var ag: Double = 0.0)
        val leagueAcc = mutableMapOf<String, Acc>()
        usable.forEach { m ->
            val weight = weightOf(m.kickoffUtc, now)
            val leagueKey = m.league.trim().lowercase().ifBlank { "UNKNOWN" }
            val acc = leagueAcc.getOrPut(leagueKey) { Acc() }
            acc.totalW += weight
            acc.hg += weight * (m.homeGoals ?: 0)
            acc.ag += weight * (m.awayGoals ?: 0)
        }
        val totalW = leagueAcc.values.sumOf { it.totalW }
        if (totalW > 0.0) {
            globalAvgHome = leagueAcc.values.sumOf { it.hg } / totalW
            globalAvgAway = leagueAcc.values.sumOf { it.ag } / totalW
        }
        if (globalAvgHome <= 0.0) globalAvgHome = 1.35
        if (globalAvgAway <= 0.0) globalAvgAway = 1.10

        // Step 2: replay every match in kickoff order and apply conjugate updates.
        val ordered = usable.sortedBy { runCatching { Instant.parse(it.kickoffUtc) }.getOrDefault(Instant.MIN) }
        ordered.forEach { m ->
            val kickoff = runCatching { Instant.parse(m.kickoffUtc) }.getOrDefault(Instant.MIN)
            val leagueKey = m.league.trim().lowercase().ifBlank { "UNKNOWN" }
            val leagueW = leagueAcc[leagueKey]?.totalW ?: 0.0
            val avgHome = if (leagueW > 0.0) (leagueAcc[leagueKey]!!.hg / leagueW) else globalAvgHome
            val avgAway = if (leagueW > 0.0) (leagueAcc[leagueKey]!!.ag / leagueW) else globalAvgAway

            val home = TeamNameNormalizer.normalize(m.homeTeam)
            val away = TeamNameNormalizer.normalize(m.awayTeam)
            if (home.isBlank() || away.isBlank()) return@forEach
            val hg = m.homeGoals!!
            val ag = m.awayGoals!!

            val homeState = teams.getOrDefault(home, defaultState(kickoff)).decayed(kickoff, halfLifeDays)
            val awayState = teams.getOrDefault(away, defaultState(kickoff)).decayed(kickoff, halfLifeDays)

            // expected goals for home given current beliefs
            val expHomeGoal = (avgHome * homeState.attackMean() * awayState.defenceMean()).coerceAtLeast(0.01)
            val expAwayGoal = (avgAway * awayState.attackMean() * homeState.defenceMean()).coerceAtLeast(0.01)

            // Conjugate Gamma-Poisson update.
            // For the home team's attack, we observe hg with expected rate
            // leagueHomeBaseline * attack * opponentDefence, so posterior:
            //   α' = α + hg, β' = β + leagueHomeBaseline * opponentDefence
            val homeAttack = TeamState(
                attackAlpha = homeState.attackAlpha + hg,
                attackBeta = homeState.attackBeta + avgHome * awayState.defenceMean(),
                defenceAlpha = homeState.defenceAlpha + ag,
                defenceBeta = homeState.defenceBeta + avgAway * awayState.attackMean(),
                lastSeen = kickoff
            )
            val awayAttack = TeamState(
                attackAlpha = awayState.attackAlpha + ag,
                attackBeta = awayState.attackBeta + avgAway * homeState.attackMean(),
                defenceAlpha = awayState.defenceAlpha + hg,
                defenceBeta = awayState.defenceBeta + avgHome * homeState.defenceMean(),
                lastSeen = kickoff
            )
            teams[home] = homeAttack
            teams[away] = awayAttack
            trainedMatches++
        }
    }

    override fun predict(context: MatchContext): ModelPrediction? {
        if (trainedMatches < minMatchesForPrediction) return null
        val home = TeamNameNormalizer.normalize(context.homeTeam)
        val away = TeamNameNormalizer.normalize(context.awayTeam)
        if (home.isBlank() || away.isBlank()) return null
        val leagueKey = context.league.trim().lowercase().ifBlank { "UNKNOWN" }
        val leagueW = 0.0 // league baselines only available after fit; here fall back to global
        val avgHome = globalAvgHome
        val avgAway = globalAvgAway
        val now = runCatching { context.kickoffUtc?.let { Instant.parse(it) } }.getOrNull() ?: Instant.now()
        val homeState = teams.getOrDefault(home, defaultState(now)).decayed(now, halfLifeDays)
        val awayState = teams.getOrDefault(away, defaultState(now)).decayed(now, halfLifeDays)
        val lambdaH = (avgHome * homeState.attackMean() * awayState.defenceMean()).coerceIn(0.1, 6.0)
        val lambdaA = (avgAway * awayState.attackMean() * homeState.defenceMean()).coerceIn(0.1, 6.0)
        return PoissonModel.probabilitiesFromLambdas(lambdaH, lambdaA, rho = -0.13, maxGoals = 8)
    }

    private fun defaultState(now: Instant) = TeamState(
        attackAlpha = 1.0, attackBeta = 1.0,
        defenceAlpha = 1.0, defenceBeta = 1.0,
        lastSeen = now
    )
}
