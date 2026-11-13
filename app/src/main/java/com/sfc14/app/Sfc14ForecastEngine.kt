package com.sfc14.app

import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * Normalized team-strength input for the match model.
 * Values must be computed from data captured before kickoff.
 */
data class TeamStrength(
    val attackPerMatch: Double,
    val defenseConcededPerMatch: Double,
    val homeAdvantage: Double = 1.0
)

data class FixtureInput(
    val issue: String,
    val matchNumber: Int,
    val homeTeam: String,
    val awayTeam: String,
    val home: TeamStrength,
    val away: TeamStrength,
    val leagueAverageGoals: Double = 1.35
)

data class Forecast(
    val homeWin: Double,
    val draw: Double,
    val awayWin: Double,
    val expectedHomeGoals: Double,
    val expectedAwayGoals: Double
) {
    /** The single outcome with the highest calibrated probability.
     * Exact ties are resolved draw, then home, then away; no outcome is forced.
     */
    val bestPick: String
        get() {
            val highest = maxOf(homeWin, draw, awayWin)
            return when {
                draw == highest -> "1"
                homeWin == highest -> "3"
                else -> "0"
            }
        }

    /** Applies draw-vs-non-draw calibration while preserving the home/away ratio. */
    fun calibrated(fit: DrawCalibrationFit): Forecast {
        val adjusted = DrawProbabilityCalibrator.apply(homeWin, draw, awayWin, fit)
        return copy(
            homeWin = adjusted.first,
            draw = adjusted.second,
            awayWin = adjusted.third
        )
    }
}

/**
 * Independent Poisson baseline. This is a model component, not a claim of
 * validated predictive accuracy. It must only receive pre-match snapshots.
 */
object Sfc14ForecastEngine {
    private const val MAX_GOALS = 10

    /**
     * Builds a conservative Poisson baseline from pre-kickoff team summaries.
     * Five league-average pseudo-matches shrink small samples toward the
     * league mean; the returned probabilities are not calibrated until backtested.
     */
    fun predictFromHistory(
        issue: String,
        matchNumber: Int,
        homeTeam: String,
        awayTeam: String,
        homeHistory: TeamHistorySummary,
        awayHistory: TeamHistorySummary,
        leagueAverageGoals: Double = 1.35,
        homeAdvantage: Double = 1.08
    ): Forecast {
        require(homeHistory.teamName.equals(homeTeam, ignoreCase = true)) {
            "主队历史数据名称不匹配"
        }
        require(awayHistory.teamName.equals(awayTeam, ignoreCase = true)) {
            "客队历史数据名称不匹配"
        }
        require(homeHistory.matches >= 5 && awayHistory.matches >= 5) {
            "球队历史样本不足5场，拒绝生成预测"
        }
        require(leagueAverageGoals.isFinite() && leagueAverageGoals > 0.0)
        require(homeAdvantage.isFinite() && homeAdvantage in 0.9..1.3)

        fun shrinkToLeague(value: Double, count: Int): Double {
            require(value.isFinite() && value >= 0.0)
            val priorMatches = 5.0
            return (value * count + leagueAverageGoals * priorMatches) /
                (count + priorMatches)
        }

        val homeStrength = TeamStrength(
            attackPerMatch = shrinkToLeague(
                homeHistory.goalsForPerMatch, homeHistory.matches
            ),
            defenseConcededPerMatch = shrinkToLeague(
                homeHistory.goalsAgainstPerMatch, homeHistory.matches
            ),
            homeAdvantage = homeAdvantage
        )
        val awayStrength = TeamStrength(
            attackPerMatch = shrinkToLeague(
                awayHistory.goalsForPerMatch, awayHistory.matches
            ),
            defenseConcededPerMatch = shrinkToLeague(
                awayHistory.goalsAgainstPerMatch, awayHistory.matches
            )
        )
        return predict(
            FixtureInput(
                issue = issue,
                matchNumber = matchNumber,
                homeTeam = homeTeam,
                awayTeam = awayTeam,
                home = homeStrength,
                away = awayStrength,
                leagueAverageGoals = leagueAverageGoals
            )
        )
    }

    /**
     * Conservative cold-start path for teams with fewer than five verified
     * pre-kickoff results. Available samples are shrunk toward the league mean;
     * a team with no verified rows receives only the neutral league prior.
     */
    fun predictWithSparseHistory(
        issue: String,
        matchNumber: Int,
        homeTeam: String,
        awayTeam: String,
        homeHistory: TeamHistorySummary?,
        awayHistory: TeamHistorySummary?,
        leagueAverageGoals: Double = 1.35,
        homeAdvantage: Double = 1.08
    ): Forecast {
        require(leagueAverageGoals.isFinite() && leagueAverageGoals > 0.0)
        fun strength(summary: TeamHistorySummary?): TeamStrength {
            val count = summary?.matches?.coerceAtLeast(0) ?: 0
            val priorMatches = 5.0
            fun shrink(value: Double?): Double {
                val observed = value?.takeIf { it.isFinite() && it >= 0.0 }
                    ?: leagueAverageGoals
                return (observed * count + leagueAverageGoals * priorMatches) /
                    (count + priorMatches)
            }
            return TeamStrength(
                attackPerMatch = shrink(summary?.goalsForPerMatch),
                defenseConcededPerMatch = shrink(summary?.goalsAgainstPerMatch)
            )
        }
        val home = strength(homeHistory).copy(homeAdvantage = homeAdvantage)
        val away = strength(awayHistory)
        return predict(
            FixtureInput(
                issue = issue,
                matchNumber = matchNumber,
                homeTeam = homeTeam,
                awayTeam = awayTeam,
                home = home,
                away = away,
                leagueAverageGoals = leagueAverageGoals
            )
        )
    }

    fun predict(input: FixtureInput): Forecast {
        require(input.matchNumber in 1..14)
        require(input.homeTeam.isNotBlank() && input.awayTeam.isNotBlank())
        require(input.leagueAverageGoals > 0.0)
        validate(input.home)
        validate(input.away)

        val base = input.leagueAverageGoals
        val homeLambda = clamp(
            base * input.home.attackPerMatch / base *
                input.away.defenseConcededPerMatch / base *
                input.home.homeAdvantage,
            0.08, 4.5
        )
        val awayLambda = clamp(
            base * input.away.attackPerMatch / base *
                input.home.defenseConcededPerMatch / base,
            0.08, 4.5
        )

        val homeDist = poisson(homeLambda)
        val awayDist = poisson(awayLambda)
        var homeWin = 0.0
        var draw = 0.0
        var awayWin = 0.0

        for (h in 0..MAX_GOALS) {
            for (a in 0..MAX_GOALS) {
                val p = homeDist[h] * awayDist[a]
                when {
                    h > a -> homeWin += p
                    h == a -> draw += p
                    else -> awayWin += p
                }
            }
        }
        val total = homeWin + draw + awayWin
        require(total > 0.0 && total.isFinite())
        return Forecast(
            homeWin / total, draw / total, awayWin / total,
            homeLambda, awayLambda
        )
    }

    private fun poisson(lambda: Double): DoubleArray {
        val values = DoubleArray(MAX_GOALS + 1)
        values[0] = exp(-lambda)
        for (k in 1..MAX_GOALS) values[k] = values[k - 1] * lambda / k
        return values
    }

    private fun validate(team: TeamStrength) {
        require(team.attackPerMatch.isFinite() && team.attackPerMatch > 0.0)
        require(team.defenseConcededPerMatch.isFinite() && team.defenseConcededPerMatch > 0.0)
        require(team.homeAdvantage.isFinite() && team.homeAdvantage in 0.7..1.5)
    }

    private fun clamp(value: Double, low: Double, high: Double) =
        min(high, max(low, value))
}

/** A complete issue is accepted only when all 14 ordered fixtures exist. */
data class Sfc14Issue(val issue: String, val fixtures: List<FixtureInput>) {
    init {
        require(issue.isNotBlank())
        require(fixtures.size == 14) { "传统足彩期次必须恰好包含14场" }
        require(fixtures.map { it.matchNumber }.sorted() == (1..14).toList())
        require(fixtures.all { it.issue == issue })
    }
}
