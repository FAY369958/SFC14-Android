package com.openai.sfc14

import java.util.Locale
import kotlin.math.abs

/**
 * v0.8 model-divergence diagnostics.
 *
 * For every fixture we compare the 1X2 triples produced by several models
 * (built-in models, ensembles and imported external predictors such as an
 * XGBoost CSV dump).  Nothing here decides which model is right — it only
 * quantifies *how much they disagree*, which is useful input to double
 * selection: a fixture where models heavily disagree is a legitimate
 * double-selection candidate even when its second-choice probability is
 * moderate.
 *
 * Metrics per match:
 *   maxSpread        max over outcomes of (max p − min p)
 *   maxPairwiseTv    max total-variation distance between any two models
 *                    (0 = identical, 1 = disjoint)
 *   agreement        1 − maxPairwiseTv
 *   consensus        share of models whose top pick equals the average top pick
 *   conflict         a strict majority does NOT agree AND TV ≥ 0.15
 */
data class DivergenceRow(
    val matchNo: Int,
    val mean: ModelPrediction,
    val maxSpread: Double,
    val maxPairwiseTv: Double,
    val agreement: Double,
    val topCode: String,
    val consensus: Double,
    val conflicting: Boolean,
    val voteSplit: Map<String, Int>
)

data class DivergenceReport(
    val modelNames: List<String>,
    val rows: List<DivergenceRow>,
    val meanAgreement: Double
) {
    val conflictMatches: List<Int> get() = rows.filter { it.conflicting }.map { it.matchNo }

    /** matchNo → maxPairwiseTv, ready to feed [DoubleSelectionOptimizer]. */
    fun divergenceMap(): Map<Int, Double> = rows.associate { it.matchNo to it.maxPairwiseTv }
}

object ModelDivergence {

    const val CONFLICT_TV_THRESHOLD = 0.15
    const val CONFLICT_CONSENSUS_THRESHOLD = 0.5

    fun analyse(predictionsByModel: Map<String, Map<Int, ModelPrediction>>): DivergenceReport {
        require(predictionsByModel.size >= 2) { "模型分歧分析至少需要2个模型" }
        require(predictionsByModel.values.all { it.isNotEmpty() }) { "每个模型至少需要一个场次预测" }

        val allMatches = predictionsByModel.values.flatMap { it.keys }.toSortedSet()
        require(allMatches.isNotEmpty()) { "没有可用于分歧分析的预测" }

        val rows = allMatches.map { matchNo ->
            val triples = predictionsByModel.entries
                .mapNotNull { (name, byMatch) -> byMatch[matchNo]?.normalised()?.let { name to it } }
            require(triples.size >= 2) { "第${matchNo}场至少有2个模型预测才能分析分歧" }
            val mean = average(triples.map { it.second })
            val spread = maxOf(
                maxRange(triples.map { it.second.pH }),
                maxRange(triples.map { it.second.pD }),
                maxRange(triples.map { it.second.pA })
            )
            var pairwise = 0.0
            for (i in triples.indices) {
                for (j in i + 1 until triples.size) {
                    pairwise = maxOf(pairwise, totalVariation(triples[i].second, triples[j].second))
                }
            }
            val votes = triples.map { it.first to it.second.topCode() }
            val split = votes.groupingBy { it.second }.eachCount().toSortedMap()
            val topVoteShare = (split.values.maxOrNull() ?: 0) / triples.size.toDouble()
            val meanTop = mean.topCode()
            val consensus = votes.count { it.second == meanTop }.toDouble() / triples.size
            DivergenceRow(
                matchNo = matchNo,
                mean = mean,
                maxSpread = spread,
                maxPairwiseTv = pairwise,
                agreement = (1.0 - pairwise).coerceIn(0.0, 1.0),
                topCode = meanTop,
                consensus = consensus,
                conflicting = topVoteShare <= CONFLICT_CONSENSUS_THRESHOLD &&
                    pairwise >= CONFLICT_TV_THRESHOLD,
                voteSplit = split
            )
        }

        return DivergenceReport(
            modelNames = predictionsByModel.keys.toList().sorted(),
            rows = rows,
            meanAgreement = rows.map { it.agreement }.average()
        )
    }

    private fun average(ps: List<ModelPrediction>): ModelPrediction =
        ModelPrediction(
            ps.map { it.pH }.average(),
            ps.map { it.pD }.average(),
            ps.map { it.pA }.average()
        ).normalised()

    private fun maxRange(values: List<Double>): Double =
        (values.maxOrNull() ?: 0.0) - (values.minOrNull() ?: 0.0)

    private fun totalVariation(a: ModelPrediction, b: ModelPrediction): Double =
        (0.5 * (abs(a.pH - b.pH) + abs(a.pD - b.pD) + abs(a.pA - b.pA))).coerceIn(0.0, 1.0)

    fun format(report: DivergenceReport): String = buildString {
        appendLine("模型分歧分析（${report.modelNames.joinToString(" / ")}）")
        appendLine("平均一致度：${"%.3f".format(Locale.US, report.meanAgreement)}")
        val conflicts = report.conflictMatches
        appendLine("强分歧场次：${if (conflicts.isEmpty()) "无" else conflicts.joinToString("、") { "第${it}场" }}")
        appendLine("场次  分歧度  一致度  共识   主选   票型")
        report.rows.sortedByDescending { it.maxPairwiseTv }.take(14).forEach { row ->
            appendLine(
                "%4d  %.3f  %.3f  %.3f  %-3s  %s".format(
                    Locale.US, row.matchNo, row.maxPairwiseTv, row.agreement,
                    row.consensus, SchemeEngine.resultName(row.topCode),
                    row.voteSplit.entries.joinToString(" ") { (code, n) -> "${SchemeEngine.resultName(code)}×$n" }
                )
            )
        }
    }.trim()
}
