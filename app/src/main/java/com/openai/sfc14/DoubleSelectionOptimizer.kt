package com.openai.sfc14

import java.time.Duration
import java.time.Instant
import java.util.Locale
import kotlin.math.ln

/**
 * v0.8 double-selection optimiser.
 *
 * The handover document (section 八) explicitly rejects "pick the two matches
 * with the closest probabilities".  Under the standard independence
 * assumption the probability that a whole 14-match ticket is fully covered is
 *
 *     P_full(S) = Π_i ( i ∈ S ? doubleProb_i : singleProb_i )
 *
 * so adding match i to the double set multiplies the full-round coverage by
 *
 *     ratio_i = doubleProb_i / singleProb_i = 1 + secondProb_i / topProb_i
 *
 * Therefore, for a fixed number of doubles, maximising the whole-round
 * coverage means choosing the matches with the largest *ratio* — not the
 * largest *second probability*.  The two criteria genuinely disagree:
 *
 *   A: 0.90 / 0.09 → second=0.09, ratio=1.100
 *   B: 0.34 / 0.33 → second=0.33, ratio=1.971
 *
 * The legacy rule picks A (bigger absolute gain), the ratio rule picks B
 * (bigger multiplicative gain).  Both are reported so the trade-off is
 * visible; nothing here claims which one wins on real data — that is what
 * [SelectionStrategyBacktest] measures on an identical historical test set.
 *
 * Everything in this file is pure Kotlin / java.time and JVM-testable.
 */

/** Per-match decision metrics used to rank double candidates. */
data class MatchSelectionScore(
    val matchNo: Int,
    val pH: Double,
    val pD: Double,
    val pA: Double,
    val topCode: String,
    val secondCode: String,
    val thirdCode: String,
    /** Coverage of the single (most likely) pick. */
    val singleProb: Double,
    /** Coverage of the best two picks. */
    val doubleProb: Double,
    /** doubleProb − singleProb = probability of the second pick. */
    val marginalGain: Double,
    /** doubleProb / singleProb — multiplicative gain of the whole round. */
    val ratio: Double,
    /** Probability mass that even a double does not cover (= third pick). */
    val uncoveredProb: Double,
    /** p(平局). */
    val drawProb: Double,
    /** p(least likely outcome) — proxy for upset risk. */
    val upsetProb: Double,
    /** Normalised Shannon entropy in [0,1]; 1 = perfectly balanced. */
    val entropy: Double,
    /** Legacy ranking key (identical to [marginalGain]). */
    val secondChoiceProb: Double,
    /** Model disagreement spread injected by [ModelDivergence], 0 when unknown. */
    val modelDivergence: Double
) {
    val matchLabel: String get() = "第${matchNo}场"
}

/** Observable fixture metadata used only for the correlation proxy. */
data class MatchMeta(
    val matchNo: Int,
    val league: String? = null,
    val kickoffUtc: String? = null
)

/**
 * Heuristic correlation proxy.
 *
 * IMPORTANT: this is an explicitly-labelled assumption, not a learned effect.
 * We have no joint historical outcome data in this app that would let us
 * estimate true match-to-match dependence, so the optimiser:
 *   - treats fixtures as independent when metadata is missing (factor 1.0);
 *   - applies a conservative haircut when two fixtures share a league (0.90)
 *     or start within an hour of each other (0.95), because common
 *     league-level shocks and simultaneous kickoffs make independence
 *     optimistic.
 * The haircut only affects joint-combination ranking, never the per-match
 * single/double probabilities.
 */
data class CorrelationInfo(val factor: Double, val reasons: List<String>)

/** One candidate double-set with its joint coverage contribution. */
data class ComboCandidate(
    val matches: List<Int>,
    /** Π ratio_i × correlation factor. */
    val jointCoverage: Double,
    /** Baseline (all-single) × jointCoverage. */
    val fullCoverageProbability: Double,
    /** fullCoverageProbability − baseline. */
    val absoluteLift: Double,
    val correlationFactor: Double = 1.0,
    val correlationReasons: List<String> = emptyList()
)

/** A ready-to-play scheme; only the three legal tiers are ever produced. */
data class SelectionPlan(
    val tier: String,
    val title: String,
    val strategy: String,
    val doubleMatches: List<Int>,
    val combinations: Int,
    val costYuan: Int,
    val baselineFullCoverage: Double,
    val fullCoverageProbability: Double,
    val coverageLift: Double,
    val absoluteLift: Double,
    val expectedHits: Double,
    val picks: List<MatchPick>,
    /** Correlation haircut applied to the joint combination (1.0 = independent). */
    val correlationFactor: Double = 1.0,
    val correlationReasons: List<String> = emptyList()
)

object DoubleSelectionOptimizer {

    const val TIER_SINGLE = "single"
    const val TIER_DOUBLE_1 = "double_1"
    const val TIER_DOUBLE_2 = "double_2"

    const val STRATEGY_RATIO = "ratio"
    const val STRATEGY_SECOND_PROB = "second_prob"
    const val STRATEGY_ENTROPY = "entropy"
    const val STRATEGY_DRAW = "draw_risk"
    const val STRATEGY_LOW_CONF = "low_confidence"
    const val STRATEGY_DIVERGENCE = "divergence"

    val legalTiers = listOf(TIER_SINGLE, TIER_DOUBLE_1, TIER_DOUBLE_2)

    private val codes = listOf("3", "1", "0")

    // ------------------------------------------------------------------
    // Scoring
    // ------------------------------------------------------------------

    fun scores(
        matches: List<MatchInput>,
        divergence: Map<Int, Double> = emptyMap()
    ): List<MatchSelectionScore> {
        require(matches.size == 14) { "双选优化必须提供14场比赛" }
        require(matches.map { it.matchNo }.sorted() == (1..14).toList()) {
            "场次号必须为1至14且不重复"
        }
        return matches.map { m ->
            val raw = listOf(m.pHome, m.pDraw, m.pAway)
            require(raw.all { it.isFinite() && it >= 0.0 }) { "第${m.matchNo}场概率必须为有限非负数" }
            val sum = raw.sum()
            require(sum.isFinite() && sum > 0.0) { "第${m.matchNo}场概率总和必须为正" }
            val p = raw.map { it / sum }
            val order = p.indices.sortedByDescending { p[it] }
            val single = p[order[0]]
            val double = p[order[0]] + p[order[1]]
            val divergenceValue = divergence[m.matchNo] ?: 0.0
            MatchSelectionScore(
                matchNo = m.matchNo,
                pH = p[0], pD = p[1], pA = p[2],
                topCode = codes[order[0]],
                secondCode = codes[order[1]],
                thirdCode = codes[order[2]],
                singleProb = single,
                doubleProb = double,
                marginalGain = double - single,
                ratio = double / single,
                uncoveredProb = p[order[2]],
                drawProb = p[1],
                upsetProb = p.min(),
                entropy = normalisedEntropy(p),
                secondChoiceProb = p[order[1]],
                modelDivergence = divergenceValue.coerceIn(0.0, 1.0)
            )
        }
    }

    private fun normalisedEntropy(p: List<Double>): Double {
        val h = -p.filter { it > 0.0 }.sumOf { it * ln(it) }
        return (h / ln(3.0)).coerceIn(0.0, 1.0)
    }

    // ------------------------------------------------------------------
    // Coverage arithmetic
    // ------------------------------------------------------------------

    /** Product of single-pick probabilities: full coverage with no doubles. */
    fun baselineCoverage(scores: List<MatchSelectionScore>): Double =
        scores.fold(1.0) { acc, s -> acc * s.singleProb }

    /** Product of per-match coverage for the given double set (independence). */
    fun coverageWith(scores: List<MatchSelectionScore>, doubles: Set<Int>): Double =
        scores.fold(1.0) { acc, s -> acc * if (s.matchNo in doubles) s.doubleProb else s.singleProb }

    private fun ratioWith(scores: List<MatchSelectionScore>, doubles: Set<Int>): Double =
        scores.fold(1.0) { acc, s -> acc * if (s.matchNo in doubles) s.ratio else 1.0 }

    // ------------------------------------------------------------------
    // Ranking
    // ------------------------------------------------------------------

    fun rank(scores: List<MatchSelectionScore>, strategy: String): List<MatchSelectionScore> = when (strategy) {
        STRATEGY_RATIO -> scores.sortedWith(compareByDescending<MatchSelectionScore> { it.ratio }.thenBy { it.matchNo })
        STRATEGY_SECOND_PROB -> scores.sortedWith(compareByDescending<MatchSelectionScore> { it.secondChoiceProb }.thenBy { it.matchNo })
        STRATEGY_ENTROPY -> scores.sortedWith(compareByDescending<MatchSelectionScore> { it.entropy }.thenBy { it.matchNo })
        STRATEGY_DRAW -> scores.sortedWith(compareByDescending<MatchSelectionScore> { it.drawProb }.thenBy { it.matchNo })
        STRATEGY_LOW_CONF -> scores.sortedWith(compareBy<MatchSelectionScore> { it.singleProb }.thenBy { it.matchNo })
        STRATEGY_DIVERGENCE -> scores.sortedWith(compareByDescending<MatchSelectionScore> { it.modelDivergence }.thenBy { it.matchNo })
        else -> throw IllegalArgumentException("未知双选策略：$strategy")
    }

    fun doubleCountFor(tier: String): Int = when (tier) {
        TIER_SINGLE -> 0
        TIER_DOUBLE_1 -> 1
        TIER_DOUBLE_2 -> 2
        else -> throw IllegalArgumentException("方案档位只能是 single / double_1 / double_2：$tier")
    }

    // ------------------------------------------------------------------
    // Plans
    // ------------------------------------------------------------------

    fun plan(
        matches: List<MatchInput>,
        tier: String,
        strategy: String = STRATEGY_RATIO,
        divergence: Map<Int, Double> = emptyMap(),
        meta: List<MatchMeta> = emptyList()
    ): SelectionPlan {
        val count = doubleCountFor(tier)
        val scores = scores(matches, divergence)
        val ranked = rank(scores, strategy)
        val doubles = ranked.take(count).map { it.matchNo }.sorted()
        if (count >= 2) {
            // Guard: the two chosen doubles must also be the best *joint* pair
            // under the correlation proxy.  With factor 1.0 this is always true
            // because Π ratio is maximised by the two largest ratios; with
            // metadata present the penalty can reorder the pair, so we verify.
            val bestPair = rankCombinations(matches, 2, divergence, meta).firstOrNull()
            if (bestPair != null && bestPair.matches.toSet() != doubles.toSet() &&
                strategy == STRATEGY_RATIO) {
                return buildPlan(scores, tier, strategy, bestPair.matches, bestPair)
            }
        }
        val combo = comboFor(scores, doubles, meta)
        return buildPlan(scores, tier, strategy, doubles, combo)
    }

    /** Legacy v0.7 rule kept for comparison and for the existing save flow. */
    fun legacyPlan(matches: List<MatchInput>, tier: String): SelectionPlan {
        val count = doubleCountFor(tier)
        val scores = scores(matches)
        val doubles = rank(scores, STRATEGY_SECOND_PROB).take(count).map { it.matchNo }.sorted()
        return buildPlan(scores, tier, STRATEGY_SECOND_PROB, doubles, comboFor(scores, doubles, emptyList()))
    }

    private fun buildPlan(
        scores: List<MatchSelectionScore>,
        tier: String,
        strategy: String,
        doubles: List<Int>,
        combo: ComboCandidate
    ): SelectionPlan {
        val baseline = baselineCoverage(scores)
        val picks = scores.sortedBy { it.matchNo }.map { s ->
            val chosen = if (s.matchNo in doubles) listOf(s.topCode, s.secondCode) else listOf(s.topCode)
            MatchPick(
                matchNo = s.matchNo,
                selected = chosen,
                basePick = s.topCode,
                coveredProbability = if (s.matchNo in doubles) s.doubleProb else s.singleProb
            )
        }
        val count = doubles.size
        val combinations = 1 shl count
        return SelectionPlan(
            tier = tier,
            title = when (tier) {
                TIER_SINGLE -> "精准单选"
                TIER_DOUBLE_1 -> "重点双选"
                TIER_DOUBLE_2 -> "增强覆盖"
                else -> throw IllegalArgumentException("未知档位：$tier")
            },
            strategy = strategy,
            doubleMatches = doubles.sorted(),
            combinations = combinations,
            costYuan = combinations * 2,
            baselineFullCoverage = baseline,
            fullCoverageProbability = combo.fullCoverageProbability,
            coverageLift = if (baseline > 0.0) combo.fullCoverageProbability / baseline else 1.0,
            absoluteLift = combo.absoluteLift,
            expectedHits = picks.sumOf { it.coveredProbability },
            picks = picks,
            correlationFactor = combo.correlationFactor,
            correlationReasons = combo.correlationReasons
        )
    }

    private fun comboFor(
        scores: List<MatchSelectionScore>,
        doubles: List<Int>,
        meta: List<MatchMeta>
    ): ComboCandidate {
        val baseline = baselineCoverage(scores)
        val ratio = ratioWith(scores, doubles.toSet())
        val (factor, reasons) = correlationFactor(doubles, meta)
        val joint = ratio * factor
        return ComboCandidate(
            matches = doubles.sorted(),
            jointCoverage = joint,
            fullCoverageProbability = baseline * joint,
            absoluteLift = baseline * joint - baseline,
            correlationFactor = factor,
            correlationReasons = reasons
        )
    }

    // ------------------------------------------------------------------
    // Joint combination enumeration (C(14,2) = 91)
    // ------------------------------------------------------------------

    fun rankCombinations(
        matches: List<MatchInput>,
        size: Int = 2,
        divergence: Map<Int, Double> = emptyMap(),
        meta: List<MatchMeta> = emptyList()
    ): List<ComboCandidate> {
        require(size in 1..2) { "只允许枚举1场或2场双选（交接说明限制最多2场双选）" }
        val scores = scores(matches, divergence)
        val baseline = baselineCoverage(scores)
        val numbers = scores.map { it.matchNo }.sorted()
        val out = mutableListOf<ComboCandidate>()

        fun emit(combo: List<Int>) {
            val ratio = ratioWith(scores, combo.toSet())
            val (factor, reasons) = correlationFactor(combo, meta)
            val joint = ratio * factor
            out += ComboCandidate(
                matches = combo.sorted(),
                jointCoverage = joint,
                fullCoverageProbability = baseline * joint,
                absoluteLift = baseline * joint - baseline,
                correlationFactor = factor,
                correlationReasons = reasons
            )
        }

        if (size == 1) {
            numbers.forEach { emit(listOf(it)) }
        } else {
            for (i in numbers.indices) {
                for (j in i + 1 until numbers.size) emit(listOf(numbers[i], numbers[j]))
            }
        }
        return out.sortedWith(
            compareByDescending<ComboCandidate> { it.jointCoverage }
                .thenBy { it.matches.getOrElse(0) { 0 } }
                .thenBy { it.matches.getOrElse(1) { 0 } }
        )
    }

    /**
     * Conservative, explicitly-heuristic dependence haircut.
     * Returns factor 1.0 when metadata is unavailable for either fixture.
     */
    fun correlationFactor(doubles: List<Int>, meta: List<MatchMeta>): Pair<Double, List<String>> {
        if (doubles.size < 2) return 1.0 to emptyList()
        val byNo = meta.associateBy { it.matchNo }
        var factor = 1.0
        val reasons = mutableListOf<String>()
        for (i in doubles.indices) {
            for (j in i + 1 until doubles.size) {
                val a = byNo[doubles[i]] ?: continue
                val b = byNo[doubles[j]] ?: continue
                val la = a.league?.trim()?.lowercase().orEmpty()
                val lb = b.league?.trim()?.lowercase().orEmpty()
                if (la.isNotBlank() && la == lb) {
                    factor *= 0.90
                    reasons += "第${a.matchNo}场与第${b.matchNo}场同属${a.league}"
                }
                val ka = a.kickoffUtc?.let { runCatching { Instant.parse(it) }.getOrNull() }
                val kb = b.kickoffUtc?.let { runCatching { Instant.parse(it) }.getOrNull() }
                if (ka != null && kb != null) {
                    val minutes = kotlin.math.abs(Duration.between(ka, kb).toMinutes())
                    if (minutes <= 60) {
                        factor *= 0.95
                        reasons += "第${a.matchNo}场与第${b.matchNo}场开球相差${minutes}分钟"
                    }
                }
            }
        }
        return factor to reasons
    }

    // ------------------------------------------------------------------
    // Formatting
    // ------------------------------------------------------------------

    fun formatPlan(plan: SelectionPlan): String {
        val doubles = if (plan.doubleMatches.isEmpty()) "无（14场全单选）"
        else plan.doubleMatches.joinToString("、") { "第${it}场" }
        return buildString {
            appendLine("${plan.title}：${plan.combinations}注 / ${plan.costYuan}元")
            appendLine("双选场次：$doubles（策略=${plan.strategy}）")
            appendLine("整期全覆盖概率：${scientific(plan.fullCoverageProbability)}（约1/${oneIn(plan.fullCoverageProbability)}）")
            appendLine("单基准全覆盖：${scientific(plan.baselineFullCoverage)}")
            appendLine("覆盖率提升：×${"%.3f".format(Locale.US, plan.coverageLift)}（绝对+${scientific(plan.absoluteLift)}）")
            appendLine("期望覆盖场数：${"%.3f".format(Locale.US, plan.expectedHits)}/14")
            if (plan.correlationFactor < 1.0) {
                appendLine("相关性修正：×${"%.3f".format(Locale.US, plan.correlationFactor)}（" +
                    plan.correlationReasons.joinToString("；") + "）")
            }
            appendLine("--- 逐场选择 ---")
            plan.picks.forEach { pick ->
                appendLine("%02d场：%s".format(
                    pick.matchNo,
                    pick.selected.joinToString("/") { SchemeEngine.resultName(it) }
                ))
            }
        }.trim()
    }

    fun formatScores(scores: List<MatchSelectionScore>, topN: Int = 5): String {
        val head = scores.sortedWith(
            compareByDescending<MatchSelectionScore> { it.ratio }.thenBy { it.matchNo }
        ).take(topN)
        return buildString {
            appendLine("按整期覆盖率乘数(ratio)排序前${head.size}：")
            appendLine("场次  单选   双选   增量   ratio   平局   冷门   熵")
            head.forEach { s ->
                appendLine(
                    "%4d  %.3f  %.3f  %.3f  %.3f  %.3f  %.3f  %.3f".format(
                        Locale.US, s.matchNo, s.singleProb, s.doubleProb,
                        s.marginalGain, s.ratio, s.drawProb, s.upsetProb, s.entropy
                    )
                )
            }
        }.trim()
    }

    private fun scientific(value: Double): String = "%.4e".format(Locale.US, value)

    private fun oneIn(value: Double): String =
        if (value <= 0.0) "∞" else "%.3e".format(Locale.US, 1.0 / value)
}
