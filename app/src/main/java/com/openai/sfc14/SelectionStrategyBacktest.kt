package com.openai.sfc14

import java.util.Locale
import kotlin.random.Random

/**
 * v0.8 strategy comparison backtest.
 *
 * Compares the new double-selection strategies against the v0.7 rule on
 * **exactly the same historical forecasts** — identical issues, identical
 * rows, identical chronology checks.  If a strategy cannot be scored on a
 * round, the whole round is dropped for every strategy so no comparison is
 * ever made between different test sets.
 *
 * What is measured per strategy:
 *   - 4元 (1 double) full-round coverage count
 *   - 8元 (2 doubles) full-round coverage count
 *   - mean single-pick hits per round
 *   - mean *modelled* full-round coverage probability
 *   - mean coverage lift over the all-single baseline
 *
 * The strategies are:
 *   RATIO_MAX          Π(double/single) maximised (theory-optimal under independence)
 *   SECOND_PROB_MAX    v0.7 legacy: largest second-choice probability
 *   ENTROPY_MAX        most balanced 1X2 matches
 *   DRAW_RISK_MAX      largest p(draw)
 *   LOW_CONFIDENCE_MAX smallest top-pick probability
 *   RANDOM_CONTROL     deterministic pseudo-random (a control, never a recommendation)
 */
enum class DoubleStrategy(val code: String, val label: String) {
    RATIO_MAX("ratio_max", "整期覆盖率最优(ratio)"),
    SECOND_PROB_MAX("second_prob_max", "次选概率最大(v0.7旧策略)"),
    ENTROPY_MAX("entropy_max", "不确定性(熵)最大"),
    DRAW_RISK_MAX("draw_risk_max", "平局概率最大"),
    LOW_CONFIDENCE_MAX("low_conf_max", "首选置信度最低"),
    RANDOM_CONTROL("random_control", "确定性伪随机对照");

    val optimizerStrategy: String?
        get() = when (this) {
            RATIO_MAX -> DoubleSelectionOptimizer.STRATEGY_RATIO
            SECOND_PROB_MAX -> DoubleSelectionOptimizer.STRATEGY_SECOND_PROB
            ENTROPY_MAX -> DoubleSelectionOptimizer.STRATEGY_ENTROPY
            DRAW_RISK_MAX -> DoubleSelectionOptimizer.STRATEGY_DRAW
            LOW_CONFIDENCE_MAX -> DoubleSelectionOptimizer.STRATEGY_LOW_CONF
            RANDOM_CONTROL -> null
        }
}

data class StrategyIssueOutcome(
    val issue: String,
    val strategy: DoubleStrategy,
    val singleHits: Int,
    val oneCovered: Boolean,
    val twoCovered: Boolean,
    val oneDouble: Int,
    val twoDoubles: List<Int>,
    val oneCoverageProbability: Double,
    val twoCoverageProbability: Double,
    val baselineCoverage: Double
)

data class StrategyReport(
    val strategy: DoubleStrategy,
    val issueCount: Int,
    val oneFullCoverCount: Int,
    val twoFullCoverCount: Int,
    val meanSingleHits: Double,
    val meanOneCoverage: Double,
    val meanTwoCoverage: Double,
    val meanBaselineCoverage: Double,
    val outcomes: List<StrategyIssueOutcome>
) {
    fun oneCoverRate(): Double = ratio(oneFullCoverCount, issueCount)
    fun twoCoverRate(): Double = ratio(twoFullCoverCount, issueCount)
    /** Average multiplicative lift achieved by the chosen 4元 doubles. */
    fun meanOneLift(): Double = ratio(meanOneCoverage, meanBaselineCoverage)
    fun meanTwoLift(): Double = ratio(meanTwoCoverage, meanBaselineCoverage)

    private fun ratio(a: Int, b: Int): Double = if (b == 0) 0.0 else a.toDouble() / b
    private fun ratio(a: Double, b: Double): Double = if (b <= 0.0) 1.0 else a / b
}

object SelectionStrategyBacktest {

    val defaultStrategies: List<DoubleStrategy> = DoubleStrategy.values().toList()

    fun run(
        rows: List<HistoricalForecast>,
        strategies: List<DoubleStrategy> = defaultStrategies
    ): List<StrategyReport> {
        require(rows.isNotEmpty()) { "没有可回测的历史预测数据" }
        require(strategies.isNotEmpty()) { "至少需要一种双选策略" }
        require(strategies.toSet().size == strategies.size) { "策略不能重复" }

        val eligible = validateAndFilter(rows)
        val byIssue = eligible.groupBy { it.issue }
        val issues = byIssue.keys.sorted()

        // Every strategy is evaluated on this exact, identical issue list.
        val outcomesByStrategy = strategies.associateWith { mutableListOf<StrategyIssueOutcome>() }

        issues.forEach { issue ->
            val group = byIssue.getValue(issue).sortedBy { it.matchNo }
            val inputs = group.map {
                MatchInput(it.matchNo, "", "", it.pHome, it.pDraw, it.pAway)
            }
            val scores = DoubleSelectionOptimizer.scores(inputs)
            val actualIndices = group.map { resultIndex(it.actual) }
            val baseIndices = scores.map { codeIndex(it.topCode) }
            val secondIndices = scores.map { codeIndex(it.secondCode) }
            val baseline = DoubleSelectionOptimizer.baselineCoverage(scores)

            strategies.forEach { strategy ->
                val (oneDouble, twoDoubles) = choose(strategy, scores, issue)
                val oneSet = setOf(oneDouble)
                val twoSet = twoDoubles.toSet()
                val oneCovered = actualIndices.indices.all { i ->
                    actualIndices[i] == baseIndices[i] ||
                        ((i + 1) in oneSet && actualIndices[i] == secondIndices[i])
                }
                val twoCovered = actualIndices.indices.all { i ->
                    actualIndices[i] == baseIndices[i] ||
                        ((i + 1) in twoSet && actualIndices[i] == secondIndices[i])
                }
                val singleHits = baseIndices.indices.count { baseIndices[it] == actualIndices[it] }
                outcomesByStrategy.getValue(strategy) += StrategyIssueOutcome(
                    issue = issue,
                    strategy = strategy,
                    singleHits = singleHits,
                    oneCovered = oneCovered,
                    twoCovered = twoCovered,
                    oneDouble = oneDouble,
                    twoDoubles = twoDoubles,
                    oneCoverageProbability = DoubleSelectionOptimizer.coverageWith(scores, oneSet),
                    twoCoverageProbability = DoubleSelectionOptimizer.coverageWith(scores, twoSet),
                    baselineCoverage = baseline
                )
            }
        }

        return strategies.map { strategy ->
            val list = outcomesByStrategy.getValue(strategy)
            require(list.size == issues.size) { "策略${strategy.code}评估期数与共同测试集不一致" }
            StrategyReport(
                strategy = strategy,
                issueCount = list.size,
                oneFullCoverCount = list.count { it.oneCovered },
                twoFullCoverCount = list.count { it.twoCovered },
                meanSingleHits = list.map { it.singleHits }.average(),
                meanOneCoverage = list.map { it.oneCoverageProbability }.average(),
                meanTwoCoverage = list.map { it.twoCoverageProbability }.average(),
                meanBaselineCoverage = list.map { it.baselineCoverage }.average(),
                outcomes = list
            )
        }
    }

    private fun choose(
        strategy: DoubleStrategy,
        scores: List<MatchSelectionScore>,
        issue: String
    ): Pair<Int, List<Int>> {
        val optimizerStrategy = strategy.optimizerStrategy
        if (optimizerStrategy == null) {
            // Deterministic control: seeded by the issue string so the run
            // is reproducible but unrelated to any model output.
            val rnd = Random(issue.hashCode().toLong())
            val numbers = scores.map { it.matchNo }.toMutableList()
            val shuffled = numbers.shuffled(rnd)
            return shuffled[0] to listOf(shuffled[1], shuffled[2]).sorted()
        }
        val ranked = DoubleSelectionOptimizer.rank(scores, optimizerStrategy)
        val one = ranked[0].matchNo
        val two = ranked.take(2).map { it.matchNo }.sorted()
        return one to two
    }

    private fun validateAndFilter(rows: List<HistoricalForecast>): List<HistoricalForecast> {
        val excluded = setOf("POSTPONED", "CANCELLED", "ABANDONED", "SPECIAL_SETTLEMENT")
        val eligible = rows.filter { it.actualStatus !in excluded }
        require(eligible.isNotEmpty()) { "没有正常完赛且可用于回测的比赛" }

        eligible.forEach { row ->
            require(row.issue.isNotBlank() && row.matchNo in 1..14) { "期号或场次无效" }
            require(row.actual in setOf("3", "1", "0")) { "赛果编码必须为3、1或0" }
            val kickoff = runCatching { java.time.Instant.parse(row.kickoffAt) }.getOrElse {
                throw IllegalArgumentException("开赛时间必须使用UTC ISO-8601格式，例如2026-10-01T12:30:00Z")
            }
            val captured = runCatching { java.time.Instant.parse(row.capturedAt) }.getOrElse {
                throw IllegalArgumentException("预测采集时间必须使用UTC ISO-8601格式")
            }
            require(captured.isBefore(kickoff)) {
                "期号${row.issue}第${row.matchNo}场：预测采集时间不早于开赛时间，拒绝回测"
            }
            val p = listOf(row.pHome, row.pDraw, row.pAway)
            require(p.all { it.isFinite() && it >= 0.0 }) { "概率必须是有限非负数" }
            require(p.sum() > 0.0) { "概率总和无效" }
        }

        val byIssue = eligible.groupBy { it.issue }
        require(byIssue.values.all { group ->
            group.size == 14 && group.map { it.matchNo }.toSet() == (1..14).toSet()
        }) { "每个期号必须恰好包含1至14场正常比赛，不能缺场或重复" }
        return eligible
    }

    private fun resultIndex(code: String): Int = when (code) {
        "3" -> 0
        "1" -> 1
        "0" -> 2
        else -> throw IllegalArgumentException("赛果编码必须为3、1或0")
    }

    private fun codeIndex(code: String): Int = resultIndex(code)

    /** Comparison table sorted by 4元 coverage, then 8元 coverage. */
    fun formatComparison(reports: List<StrategyReport>): String {
        require(reports.isNotEmpty()) { "没有策略报告" }
        val issueCounts = reports.map { it.issueCount }.toSet()
        require(issueCounts.size == 1) { "策略必须在相同的测试集上比较（期数不一致）" }
        val issueSets = reports.map { r -> r.outcomes.map { it.issue }.toSet() }
        require(issueSets.toSet().size == 1) { "策略必须在完全相同的期次上比较" }

        return buildString {
            appendLine("双选策略对比（共同测试集：${reports.first().issueCount}期）")
            appendLine("策略                          4元全覆盖  8元全覆盖  场均单选  4元覆盖率  8元覆盖率  4元乘数")
            reports.sortedWith(
                compareByDescending<StrategyReport> { it.oneFullCoverCount }
                    .thenByDescending { it.twoFullCoverCount }
                    .thenByDescending { it.meanSingleHits }
            ).forEach { r ->
                appendLine(
                    "%-28s %9d %10d %10.2f %10.2f%% %10.2f%% %8.3f".format(
                        Locale.US,
                        r.strategy.label,
                        r.oneFullCoverCount,
                        r.twoFullCoverCount,
                        r.meanSingleHits,
                        r.meanOneCoverage * 100.0,
                        r.meanTwoCoverage * 100.0,
                        r.meanOneLift()
                    )
                )
            }
            appendLine("说明：所有策略在同一批期次、同一批概率上评分；伪随机策略仅作对照，不构成推荐。")
        }.trim()
    }

    /** Per-issue detail for one strategy (used by the UI / database). */
    fun formatOutcomes(report: StrategyReport): String = buildString {
        appendLine("${report.strategy.label} 逐期明细：")
        report.outcomes.forEach { o ->
            appendLine(
                "期号%s  单选命中%d/14  4元双选[%d]%s  8元双选[%s]%s".format(
                    o.issue, o.singleHits,
                    o.oneDouble, if (o.oneCovered) "全覆盖" else "未覆盖",
                    o.twoDoubles.joinToString(","), if (o.twoCovered) "全覆盖" else "未覆盖"
                )
            )
        }
    }.trim()
}
