package com.sfc14.app

/** One fully resolved pre-match forecast for a traditional SFC14 fixture. */
data class PredictedFixture(
    val matchNumber: Int,
    val homeTeam: String,
    val awayTeam: String,
    val forecast: Forecast
) {
    val confidence: Double
        get() = maxOf(forecast.homeWin, forecast.draw, forecast.awayWin)
}

/** Strict single-pick outputs: 14 singles, or the 9 highest-confidence singles. */
data class Sfc14Selection(
    val all14: List<PredictedFixture>,
    val best9: List<PredictedFixture>
) {
    companion object {
        fun create(predictions: List<PredictedFixture>): Sfc14Selection {
            require(predictions.size == 14) { "必须先取得完整14场预测，不能用缺失场次凑数" }
            require(predictions.map { it.matchNumber }.sorted() == (1..14).toList()) {
                "预测场次必须是完整且不重复的1至14场"
            }
            predictions.forEach { item ->
                require(item.homeTeam.isNotBlank() && item.awayTeam.isNotBlank())
                val p = listOf(item.forecast.homeWin, item.forecast.draw, item.forecast.awayWin)
                require(p.all { it.isFinite() && it in 0.0..1.0 }) { "存在无效概率" }
                require(kotlin.math.abs(p.sum() - 1.0) < 0.002) { "单场三项概率未归一化" }
            }
            val ordered = predictions.sortedBy { it.matchNumber }
            val nine = ordered.sortedWith(
                compareByDescending<PredictedFixture> { it.confidence }
                    .thenBy { it.matchNumber }
            ).take(9).sortedBy { it.matchNumber }
            return Sfc14Selection(ordered, nine)
        }
    }
}

data class Sfc14BacktestResult(
    val rounds: Int,
    val total14MatchHits: Int,
    val totalMatches: Int,
    val exact14Rounds: Int,
    val exact9Rounds: Int,
    val averageHitsPer14Round: Double,
    val averageHitsPerSelected9: Double
)

/**
 * Scores only forecasts that were stored before kickoff. Actual outcomes must
 * be supplied from independently verified final results (3=home, 1=draw, 0=away).
 */
object Sfc14Backtester {
    fun evaluate(
        rounds: List<Pair<Sfc14Selection, Map<Int, String>>>
    ): Sfc14BacktestResult {
        require(rounds.isNotEmpty()) { "没有可评估的历史轮次" }
        var allHits = 0
        var exact14 = 0
        var exact9 = 0
        var selected9Hits = 0
        var selected9Total = 0

        rounds.forEach { (selection, actual) ->
            require(actual.keys == (1..14).toSet()) { "每一期必须提供完整14场真实赛果" }
            require(actual.values.all { it in setOf("3", "1", "0") }) { "赛果只能是3、1或0" }

            val hits14 = selection.all14.count { actual[it.matchNumber] == it.forecast.bestPick }
            val hits9 = selection.best9.count { actual[it.matchNumber] == it.forecast.bestPick }
            allHits += hits14
            selected9Hits += hits9
            selected9Total += 9
            if (hits14 == 14) exact14++
            if (hits9 == 9) exact9++
        }
        val matchTotal = rounds.size * 14
        return Sfc14BacktestResult(
            rounds = rounds.size,
            total14MatchHits = allHits,
            totalMatches = matchTotal,
            exact14Rounds = exact14,
            exact9Rounds = exact9,
            averageHitsPer14Round = allHits.toDouble() / rounds.size,
            averageHitsPerSelected9 = selected9Hits.toDouble() / selected9Total
        )
    }
}
