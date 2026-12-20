package com.openai.sfc14

data class MatchInput(
    val matchNo: Int,
    var home: String,
    var away: String,
    var pHome: Double,
    var pDraw: Double,
    var pAway: Double,
    var actual: String? = null
)

data class MatchPick(
    val matchNo: Int,
    val selected: List<String>,
    val basePick: String,
    val coveredProbability: Double
)

data class Scheme(
    val id: String,
    val title: String,
    val doubleMatches: List<Int>,
    val combinations: Int,
    val costYuan: Int,
    val picks: List<MatchPick>
)

object SchemeEngine {

    /**
     * Build the three legal schemes (14 singles / 1 double / 2 doubles).
     *
     * v0.8: the double positions are chosen by [DoubleSelectionOptimizer]
     * which maximises the whole-round coverage product (ratio rule) instead
     * of the v0.7 "largest second-choice probability" heuristic.  Pass
     * [DoubleSelectionOptimizer.STRATEGY_SECOND_PROB] to reproduce the
     * legacy behaviour for comparison.
     */
    fun build(
        matches: List<MatchInput>,
        strategy: String = DoubleSelectionOptimizer.STRATEGY_RATIO,
        meta: List<MatchMeta> = emptyList()
    ): List<Scheme> {
        require(matches.size == 14) { "必须提供14场比赛" }
        val plans = DoubleSelectionOptimizer.legalTiers.map { tier ->
            DoubleSelectionOptimizer.plan(matches, tier, strategy, meta = meta)
        }
        return plans.map { plan ->
            Scheme(
                id = plan.tier,
                title = plan.title,
                doubleMatches = plan.doubleMatches,
                combinations = plan.combinations,
                costYuan = plan.costYuan,
                picks = plan.picks
            )
        }
    }

    fun resultName(code: String): String = when (code) {
        "3" -> "主胜"
        "1" -> "平局"
        "0" -> "客胜"
        else -> "未录入"
    }

    fun parseResult(name: String): String? = when (name) {
        "主胜" -> "3"
        "平局" -> "1"
        "客胜" -> "0"
        else -> null
    }
}


/** A pre-match 1X2 odds observation. capturedAt must be the actual capture time. */
data class OddsSnapshot(
    val issue: String,
    val matchNo: Int,
    val sourceName: String,
    val sourceUrl: String,
    val capturedAt: String,
    val homeOdds: Double,
    val drawOdds: Double,
    val awayOdds: Double
) {
    fun validate() {
        require(issue.isNotBlank()) { "赔率记录缺少期号" }
        require(matchNo in 1..14) { "赔率记录场次必须为1至14" }
        require(sourceName.isNotBlank() && sourceUrl.startsWith("https://")) { "必须记录HTTPS数据来源" }
        require(capturedAt.isNotBlank()) { "必须记录赔率采集时间" }
        require(listOf(homeOdds, drawOdds, awayOdds).all { it.isFinite() && it > 0.0 }) {
            "赔率必须是有限正数"
        }
    }
}
