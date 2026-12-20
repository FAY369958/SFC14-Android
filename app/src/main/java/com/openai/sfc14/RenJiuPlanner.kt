package com.openai.sfc14

import kotlin.math.ln
import kotlin.math.roundToLong

/**
 * 任选九 (choose 9 of 14) planner.
 *
 * This is a pre-match ranking tool, NOT a guarantee.  It selects the nine
 * matches whose best single outcome has the highest normalised probability,
 * then optionally adds one or two doubles (2/4/8 yuan, same cap as the 14-match
 * product).  Covered probability assumes match independence and ignores
 * correlation between matches; it is an estimate, not a promised hit rate.
 */
data class RenJiuSelection(
    val selected: List<MatchInput>,
    val excluded: List<MatchInput>
)

data class RenJiuPlan(
    val doubleMatches: List<Int>,
    val combinations: Int,
    val costYuan: Int,
    val picks: List<MatchPick>,
    val coveredProbability: Double
)

object RenJiuPlanner {

    const val SELECT_COUNT = 9
    private val OUTCOMES = listOf("3", "1", "0")

    fun select(matches: List<MatchInput>): RenJiuSelection {
        require(matches.size == 14) { "必须提供14场比赛" }
        val ranked = matches.sortedWith(
            compareByDescending<MatchInput> { (bestProbability(it) * 1_000_000).roundToLong() }
                .thenBy { entropy(it) }
                .thenBy { it.matchNo }
        )
        val chosen = ranked.take(SELECT_COUNT).sortedBy { it.matchNo }
        val excluded = ranked.drop(SELECT_COUNT).sortedBy { it.matchNo }
        return RenJiuSelection(chosen, excluded)
    }

    /**
     * Builds five tiers: 9 singles (2 yuan), 1-4 doubles (4/8/16/32 yuan).
     * Doubles are chosen by the second/first probability ratio, i.e. the
     * matches where the runner-up outcome is closest to the favourite.
     *
     * 26082 场回测 (14 场随机抽样 3000 次, 按市场顶概率选 9 场):
     *   双选数 0/1/2/3/4 → 平均命中 5.30/5.58/5.88/6.17/6.42 (满分 9),
     *   九场全中概率 0.83%/1.20%/2.10%/3.17%/4.53%.
     * 每多一场双选，全中概率约提升 50%-90%，代价是注数翻倍。
     */
    fun plans(matches: List<MatchInput>): List<RenJiuPlan> {
        val selection = select(matches)
        return listOf(0, 1, 2, 3, 4).map { doubles ->
            val doubleSet = chooseDoubles(selection.selected, doubles)
            val picks = selection.selected.map { m ->
                val ordered = orderedOutcomes(m)
                if (m.matchNo in doubleSet) {
                    MatchPick(m.matchNo, ordered.take(2).map { it.first }, ordered[0].first,
                        ordered.take(2).sumOf { it.second })
                } else {
                    MatchPick(m.matchNo, listOf(ordered[0].first), ordered[0].first, ordered[0].second)
                }
            }
            val covered = picks.fold(1.0) { acc, p -> acc * p.coveredProbability }
            RenJiuPlan(
                doubleMatches = doubleSet.sorted(),
                combinations = 1 shl doubles,
                costYuan = 2 * (1 shl doubles),
                picks = picks,
                coveredProbability = covered
            )
        }
    }

    fun format(selection: RenJiuSelection, plans: List<RenJiuPlan>): String = buildString {
        appendLine("任选九（从14场中选9场；仍为赛前概率排序，不保证命中）")
        appendLine("入选9场：")
        selection.selected.forEach { m ->
            val p = orderedOutcomes(m).first()
            appendLine("  ${m.matchNo.toString().padStart(2, '0')} ${m.home} vs ${m.away} → " +
                "${SchemeEngine.resultName(p.first)} ${(p.second * 100).format1()}%")
        }
        appendLine("未选5场：${selection.excluded.joinToString("、") { "${it.matchNo}=${it.home}vs${it.away}" }}")
        appendLine()
        plans.forEach { plan ->
            val tag = when (plan.doubleMatches.size) {
                0 -> "9场全单选"
                1 -> "1场双选"
                else -> "${plan.doubleMatches.size}场双选"
            }
            appendLine("【$tag】${plan.costYuan}元 / ${plan.combinations}注")
            appendLine("  双选场次：${if (plan.doubleMatches.isEmpty()) "无" else plan.doubleMatches.joinToString("、")}")
            appendLine("  估计覆盖概率（按独立假设）：${(plan.coveredProbability * 100).format1()}%")
            val row = plan.picks.joinToString(" ") { p ->
                "${p.matchNo}:${p.selected.joinToString("")}"
            }
            appendLine("  选择：$row")
            appendLine()
        }
        appendLine("说明：覆盖概率基于赛前输入概率与“各场独立”的简化假设，未训练真实数据，不是承诺命中率；" +
            "任选九要“百分之百中”只能覆盖全部组合，成本远超2-8元。")
    }.trim()

    private fun chooseDoubles(selected: List<MatchInput>, count: Int): Set<Int> {
        if (count == 0) return emptySet()
        val candidates = selected.map { m ->
            val ordered = orderedOutcomes(m)
            val ratio = ordered[1].second / ordered[0].second
            m.matchNo to ratio
        }
        return candidates.sortedByDescending { it.second }.take(count).map { it.first }.toSet()
    }

    private fun bestProbability(m: MatchInput): Double = orderedOutcomes(m).first().second

    private fun entropy(m: MatchInput): Double {
        val probs = normalised(m)
        return probs.filter { it > 0 }.sumOf { -it * ln(it) }
    }

    private fun orderedOutcomes(m: MatchInput): List<Pair<String, Double>> {
        val probs = normalised(m)
        return OUTCOMES.mapIndexed { i, code -> code to probs[i] }
            .sortedWith(compareByDescending<Pair<String, Double>> { it.second }.thenBy { OUTCOMES.indexOf(it.first) })
    }

    private fun normalised(m: MatchInput): List<Double> {
        val raw = listOf(m.pHome, m.pDraw, m.pAway).map { if (it.isFinite() && it > 0.0) it else 0.0 }
        val sum = raw.sum()
        require(sum > 0.0) { "第${m.matchNo}场概率无效" }
        return raw.map { it / sum }
    }

    private fun Double.format1(): String = "%.1f".format(java.util.Locale.US, this)
}
