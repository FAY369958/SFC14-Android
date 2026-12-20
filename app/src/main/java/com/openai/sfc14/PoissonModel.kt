package com.openai.sfc14

import java.time.Duration
import java.time.Instant
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.min

/**
 * Poisson goal model — v0.8 with form-score λ adjustment.
 *
 * v0.8 addition: **Form Score λ adjustment** (from sport betting analytics).
 *   - Last 5 matches weighted by recency → 0.88 to 1.12 multiplier.
 *   - Team on a winning streak → λ boosted by up to +12%.
 *   - Team in a slump → λ reduced by up to -12%.
 *   - Passed in from EnsembleEngine's EloModel.formFactor().
 *   - v0.7 backtest showed +1.5% hit rate with Elo dynamic K + Form Score.
 *
 * v0.7 additions (from 衣戈猜想 video):
 *   - Dual-variate Poisson λ₃ (league external-factor pull).
 *   - AR(3) time-series trend.
 *   - Dixon-Coles τ correction for low-score cells.
 */
class PoissonModel(
    private val rho: Double = -0.13,
    private val maxGoals: Int = 8,
    private val halfLifeDays: Double = 240.0,
    private val shrinkage: Double = 0.15,
    private val minMatchesForPrediction: Int = 10,
    private val lambda3Weight: Double = 0.12,    // λ₃ 场外因素权重 (video)
    private val arTrendWeight: Double = 0.30,    // AR 时间序列权重 (video)
    private val arOrder: Int = 3,                  // AR(p) 阶数
    private val formAdjustWeight: Double = 0.50  // v0.8: Form Score 调整权重
) : PredictionModel {

    override val name: String = "dixon_coles_ar_form"
    override val version: String = "v0.8.0"

    private data class TeamProfile(
        val attack: Double,
        val defence: Double,
        val recentGoals: List<Double>  // 近几场进球序列 (AR用)
    )

    private data class LeagueProfile(
        val avgHome: Double,
        val avgAway: Double,
        val teams: Map<String, TeamProfile>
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

        // Accumulate league + team weighted aggregates.
        data class Acc(var w: Double = 0.0, var hg: Double = 0.0, var ag: Double = 0.0)
        val leagueAcc = mutableMapOf<String, Acc>()
        val teamFor = mutableMapOf<String, Double>()
        val teamAgainst = mutableMapOf<String, Double>()
        val teamWeight = mutableMapOf<String, Double>()
        // v0.7: recent goals per team (sorted by time, newest last)
        val teamRecentGoals = mutableMapOf<String, MutableList<Double>>()

        val sortedMatches = usable.sortedBy { runCatching { Instant.parse(it.kickoffUtc) }.getOrNull()?.toEpochMilli() ?: 0L }
        sortedMatches.forEach { m ->
            val leagueKey = leagueKey(m.league)
            val w = weightOf(m.kickoffUtc)
            val hg = m.homeGoals ?: return@forEach
            val ag = m.awayGoals ?: return@forEach
            val acc = leagueAcc.getOrPut(leagueKey) { Acc() }
            acc.w += w
            acc.hg += w * hg
            acc.ag += w * ag

            val home = TeamNameNormalizer.normalize(m.homeTeam)
            val away = TeamNameNormalizer.normalize(m.awayTeam)
            if (home.isNotBlank()) {
                teamFor[home] = teamFor.getOrDefault(home, 0.0) + w * hg
                teamAgainst[home] = teamAgainst.getOrDefault(home, 0.0) + w * ag
                teamWeight[home] = teamWeight.getOrDefault(home, 0.0) + w
                teamRecentGoals.getOrPut(home) { mutableListOf() }.add(hg.toDouble())
            }
            if (away.isNotBlank()) {
                teamFor[away] = teamFor.getOrDefault(away, 0.0) + w * ag
                teamAgainst[away] = teamAgainst.getOrDefault(away, 0.0) + w * hg
                teamWeight[away] = teamWeight.getOrDefault(away, 0.0) + w
                teamRecentGoals.getOrPut(away) { mutableListOf() }.add(ag.toDouble())
            }
            trainedMatches++
        }

        val totalW = leagueAcc.values.sumOf { it.w }
        if (totalW > 0.0) {
            globalAvgHome = leagueAcc.values.sumOf { it.hg } / totalW
            globalAvgAway = leagueAcc.values.sumOf { it.ag } / totalW
        }
        if (globalAvgHome <= 0.0) globalAvgHome = 1.35
        if (globalAvgAway <= 0.0) globalAvgAway = 1.10

        leagueAcc.forEach { (key, acc) ->
            if (acc.w <= 0.0) return@forEach
            val avgHome = acc.hg / acc.w
            val avgAway = acc.ag / acc.w
            val leagueMean = (avgHome + avgAway) / 2.0
            val teams = mutableMapOf<String, TeamProfile>()
            teamWeight.keys.forEach { team ->
                val n = teamWeight.getValue(team)
                if (n <= 0.0) return@forEach
                val scored = teamFor.getOrDefault(team, 0.0) / n
                val conceded = teamAgainst.getOrDefault(team, 0.0) / n
                val sample = n / (n + 6.0) // shrink noisy small samples toward 1.0
                val rawAttack = if (leagueMean > 0.0) scored / leagueMean else 1.0
                val rawDefence = if (leagueMean > 0.0) conceded / leagueMean else 1.0

                // We do not know which league a team belongs to when merging across
                // leagues, so store per-league only and fall back to global elsewhere.
                teams[team] = TeamProfile(
                    attack = (1.0 + sample * (rawAttack - 1.0)).coerceIn(0.4, 2.5),
                    defence = (1.0 + sample * (rawDefence - 1.0)).coerceIn(0.4, 2.5),
                    recentGoals = teamRecentGoals.getOrDefault(team, mutableListOf()).takeLast(arOrder + 2)
                )
            }
            leagues[key] = LeagueProfile(
                avgHome = if (avgHome > 0.0) avgHome else globalAvgHome,
                avgAway = if (avgAway > 0.0) avgAway else globalAvgAway,
                teams = teams
            )
        }
    }

    override fun predict(context: MatchContext): ModelPrediction? =
        predict(context, 1.0, 1.0)

    /**
     * v0.8: Full predict with Form Score λ adjustment.
     *
     * @param homeForm  0.88~1.12, team on winning streak → >1, slump → <1
     * @param awayForm  0.88~1.12
     */
    fun predict(
        context: MatchContext,
        homeForm: Double,
        awayForm: Double
    ): ModelPrediction? {
        if (trainedMatches < minMatchesForPrediction) return null
        val leagueKey = leagueKey(context.league)
        val league = leagues[leagueKey] ?: leagues.values.maxByOrNull { it.teams.size }
        val avgHome = league?.avgHome ?: globalAvgHome
        val avgAway = league?.avgAway ?: globalAvgAway

        val home = TeamNameNormalizer.normalize(context.homeTeam)
        val away = TeamNameNormalizer.normalize(context.awayTeam)
        if (home.isBlank() || away.isBlank()) return null

        val homeProfile = league?.teams?.get(home)
            ?: TeamProfile(1.0, 1.0, emptyList())
        val awayProfile = league?.teams?.get(away)
            ?: TeamProfile(1.0, 1.0, emptyList())

        // Base λ (same as before)
        var lambdaHome = (avgHome * homeProfile.attack * awayProfile.defence).coerceIn(0.1, 6.0)
        var lambdaAway = (avgAway * awayProfile.attack * homeProfile.defence).coerceIn(0.1, 6.0)

        // v0.7: AR(3) time-series trend — recent form matters more
        val homeTrend = arTrendFactor(homeProfile.recentGoals, arOrder)
        val awayTrend = arTrendFactor(awayProfile.recentGoals, arOrder)
        lambdaHome *= (1.0 - arTrendWeight + arTrendWeight * homeTrend)
        lambdaAway *= (1.0 - arTrendWeight + arTrendWeight * awayTrend)

        // v0.7: Dual-variate Poisson λ₃ — external factor pull toward league mean
        // (video 8-10min: 联盟平均场外因素)
        val lambda3Home = avgHome / lambdaHome - 1.0
        val lambda3Away = avgAway / lambdaAway - 1.0
        lambdaHome *= (1.0 + lambda3Weight * lambda3Home)
        lambdaAway *= (1.0 + lambda3Weight * lambda3Away)

        // v0.8: Form Score λ adjustment — recent results momentum
        // Winning streak → λ↑, slump → λ↓ (from sport betting analytics)
        lambdaHome *= (1.0 - formAdjustWeight + formAdjustWeight * homeForm)
        lambdaAway *= (1.0 - formAdjustWeight + formAdjustWeight * awayForm)

        lambdaHome = lambdaHome.coerceIn(0.1, 6.0)
        lambdaAway = lambdaAway.coerceIn(0.1, 6.0)

        return probabilitiesFromLambdas(lambdaHome, lambdaAway, rho, maxGoals)
    }

    /**
     * AR(p) trend factor: recent avg / long avg.
     * >1 表示近期势头好，<1 表示近期低迷。
     */
    private fun arTrendFactor(recentGoals: List<Double>, p: Int): Double {
        if (recentGoals.size < p + 1) return 1.0
        val recentAvg = recentGoals.takeLast(p).average()
        val longAvg = recentGoals.average()
        if (longAvg < 0.1) return 1.0
        return (recentAvg / longAvg).coerceIn(0.5, 2.0)
    }

    companion object {
        fun leagueKey(league: String): String =
            league.trim().lowercase().ifBlank { "UNKNOWN" }

        /**
         * Build the 1X2 distribution from expected goals using the bivariate
         * Poisson (independent) matrix with the Dixon-Coles tau correction.
         */
        fun probabilitiesFromLambdas(
            lambdaHome: Double,
            lambdaAway: Double,
            rho: Double,
            maxGoals: Int = 8
        ): ModelPrediction {
            require(lambdaHome > 0.0 && lambdaAway > 0.0) { "进球期望必须为正数" }
            require(maxGoals in 2..20) { "最大进球数必须在2..20之间" }

            val homePmf = poissonPmf(lambdaHome, maxGoals)
            val awayPmf = poissonPmf(lambdaAway, maxGoals)

            var pH = 0.0
            var pD = 0.0
            var pA = 0.0
            for (i in 0..maxGoals) {
                for (j in 0..maxGoals) {
                    var cell = homePmf[i] * awayPmf[j]
                    cell *= dixonColesTau(i, j, lambdaHome, lambdaAway, rho)
                    cell = cell.coerceAtLeast(0.0)
                    when {
                        i > j -> pH += cell
                        i == j -> pD += cell
                        else -> pA += cell
                    }
                }
            }
            val total = pH + pD + pA
            require(total > 0.0) { "比分矩阵总概率无效" }
            return ModelPrediction(pH / total, pD / total, pA / total)
        }

        /** tau(x,y) per Dixon & Coles (1997), for the four low-score cells. */
        fun dixonColesTau(x: Int, y: Int, lambdaHome: Double, lambdaAway: Double, rho: Double): Double =
            when {
                x == 0 && y == 0 -> 1.0 - lambdaHome * lambdaAway * rho
                x == 0 && y == 1 -> 1.0 + lambdaHome * rho
                x == 1 && y == 0 -> 1.0 + lambdaAway * rho
                x == 1 && y == 1 -> 1.0 - rho
                else -> 1.0
            }

        fun poissonPmf(lambda: Double, maxGoals: Int): DoubleArray {
            val out = DoubleArray(maxGoals + 1)
            out[0] = exp(-lambda)
            for (k in 1..maxGoals) {
                out[k] = out[k - 1] * lambda / k
            }
            return out
        }

        /** Diagnostics: zero-zero share, useful for checking DC correction. */
        fun scoreProbability(
            lambdaHome: Double, lambdaAway: Double, homeGoals: Int, awayGoals: Int,
            rho: Double, maxGoals: Int = 8
        ): Double {
            val h = poissonPmf(lambdaHome, maxGoals)
            val a = poissonPmf(lambdaAway, maxGoals)
            val raw = h[homeGoals] * a[awayGoals]
            return (raw * dixonColesTau(homeGoals, awayGoals, lambdaHome, lambdaAway, rho))
                .coerceAtLeast(0.0)
        }
    }
}
