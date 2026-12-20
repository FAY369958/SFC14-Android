package com.openai.sfc14

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * v0.8 tests: whole-round coverage double selection, same-test-set strategy
 * comparison, model divergence and the persisted forecast plumbing.
 */
class DoubleSelectionOptimizerTest {

    /** X: high second probability but low ratio.  Y: lower second probability but high ratio. */
    private fun adversarialMatches(): List<MatchInput> = (1..14).map { no ->
        when (no) {
            1 -> MatchInput(1, "A", "B", 0.60, 0.34, 0.06)
            2 -> MatchInput(2, "C", "D", 0.35, 0.33, 0.32)
            else -> MatchInput(no, "H$no", "A$no", 0.40, 0.30, 0.30)
        }
    }

    @Test
    fun scoreUsesMultiplicativeCoverageGain() {
        val scores = DoubleSelectionOptimizer.scores(adversarialMatches())
        val x = scores.first { it.matchNo == 1 }
        val y = scores.first { it.matchNo == 2 }
        assertEquals(0.60, x.singleProb, 1e-9)
        assertEquals(0.94, x.doubleProb, 1e-9)
        assertEquals(0.34, x.marginalGain, 1e-9)
        assertEquals(0.94 / 0.60, x.ratio, 1e-9)
        assertEquals(0.35, y.singleProb, 1e-9)
        assertEquals(0.68, y.doubleProb, 1e-9)
        assertEquals(0.68 / 0.35, y.ratio, 1e-9)
        // The two criteria genuinely disagree on this fixture set.
        assertTrue("X must win the legacy second-probability rule", x.secondChoiceProb > y.secondChoiceProb)
        assertTrue("Y must win the multiplicative ratio rule", y.ratio > x.ratio)
    }

    @Test
    fun ratioAndSecondProbChooseDifferentMatches() {
        val matches = adversarialMatches()
        val ratioPlan = DoubleSelectionOptimizer.plan(matches, DoubleSelectionOptimizer.TIER_DOUBLE_1)
        val legacy = DoubleSelectionOptimizer.legacyPlan(matches, DoubleSelectionOptimizer.TIER_DOUBLE_1)
        assertEquals(listOf(2), ratioPlan.doubleMatches)
        assertEquals(listOf(1), legacy.doubleMatches)
    }

    @Test
    fun plansStayInsideTheThreeLegalBetTiers() {
        val plans = DoubleSelectionOptimizer.legalTiers.map {
            DoubleSelectionOptimizer.plan(adversarialMatches(), it)
        }
        assertEquals(listOf(1, 2, 4), plans.map { it.combinations })
        assertEquals(listOf(2, 4, 8), plans.map { it.costYuan })
        assertEquals(listOf(0, 1, 2), plans.map { it.doubleMatches.size })
        plans.forEach { plan ->
            assertTrue(plan.doubleMatches.size <= 2)
            assertEquals(1 shl plan.doubleMatches.size, plan.combinations)
            assertEquals(plan.combinations * 2, plan.costYuan)
        }
    }

    @Test
    fun illegalTierIsRejected() {
        try {
            DoubleSelectionOptimizer.plan(adversarialMatches(), "double_3")
            throw AssertionError("必须拒绝超过两场双选的方案")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("single"))
        }
    }

    @Test
    fun needsExactlyFourteenMatches() {
        try {
            DoubleSelectionOptimizer.scores(adversarialMatches().take(13))
            throw AssertionError("必须拒绝非14场输入")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("14"))
        }
    }

    @Test
    fun fullCoverageUsesProductOfAllMatchPicks() {
        val matches = adversarialMatches()
        val scores = DoubleSelectionOptimizer.scores(matches)
        val plan = DoubleSelectionOptimizer.plan(matches, DoubleSelectionOptimizer.TIER_DOUBLE_1)
        val baseline = DoubleSelectionOptimizer.baselineCoverage(scores)
        val expected = baseline * scores.first { it.matchNo == 2 }.ratio
        assertEquals(expected, plan.fullCoverageProbability, 1e-15)
        assertEquals(expected / baseline, plan.coverageLift, 1e-12)
        // Expected covered matches = sum of per-match coverage.
        val expectedHits = scores.sumOf { if (it.matchNo == 2) it.doubleProb else it.singleProb }
        assertEquals(expectedHits, plan.expectedHits, 1e-9)
    }

    @Test
    fun twoDoublePlansEnumerateNinetyOneCombinations() {
        val combos = DoubleSelectionOptimizer.rankCombinations(adversarialMatches(), 2)
        assertEquals(91, combos.size)
        val best = combos.first()
        assertEquals(listOf(2, 3), best.matches) // Y (ratio 1.943) + any uniform match (1.75)
        assertTrue(combos.zipWithNext().all { (a, b) -> a.jointCoverage >= b.jointCoverage })
        val singleCombos = DoubleSelectionOptimizer.rankCombinations(adversarialMatches(), 1)
        assertEquals(14, singleCombos.size)
        assertEquals(2, singleCombos.first().matches.single())
    }

    @Test
    fun correlationProxyReducesJointCoverage() {
        val meta = listOf(
            MatchMeta(2, "英超", "2026-01-10T12:00:00Z"),
            MatchMeta(3, "英超", "2026-01-10T12:30:00Z")
        )
        val (factor, reasons) = DoubleSelectionOptimizer.correlationFactor(listOf(2, 3), meta)
        assertTrue(factor < 1.0)
        assertEquals(0.90 * 0.95, factor, 1e-12)
        assertTrue(reasons.isNotEmpty())
        val without = DoubleSelectionOptimizer.rankCombinations(adversarialMatches(), 2, emptyMap(), meta)
            .first { it.matches == listOf(2, 3) }
        val plain = DoubleSelectionOptimizer.rankCombinations(adversarialMatches(), 2)
            .first { it.matches == listOf(2, 3) }
        assertTrue(without.jointCoverage < plain.jointCoverage)
    }

    @Test
    fun correlationPenaltyAvoidsCorrelatedPairInTwoDoublePlan() {
        val meta = listOf(MatchMeta(2, "英超"), MatchMeta(3, "英超"))
        val plain = DoubleSelectionOptimizer.plan(
            adversarialMatches(), DoubleSelectionOptimizer.TIER_DOUBLE_2
        )
        assertEquals(listOf(2, 3), plain.doubleMatches)
        val adjusted = DoubleSelectionOptimizer.plan(
            adversarialMatches(), DoubleSelectionOptimizer.TIER_DOUBLE_2, meta = meta
        )
        assertFalse("相关性惩罚后不应继续选同一联赛的两场", 3 in adjusted.doubleMatches)
        assertEquals(1.0, adjusted.correlationFactor, 1e-12)
    }

    @Test
    fun schemaEngineUsesTheRatioOptimiser() {
        val schemes = SchemeEngine.build(adversarialMatches())
        assertEquals(3, schemes.size)
        assertEquals("single", schemes[0].id)
        assertEquals("double_1", schemes[1].id)
        assertEquals("double_2", schemes[2].id)
        assertEquals(listOf(2), schemes[1].doubleMatches)
        assertEquals(4, schemes[1].costYuan)
        assertEquals(8, schemes[2].costYuan)
        val legacy = SchemeEngine.build(adversarialMatches(), DoubleSelectionOptimizer.STRATEGY_SECOND_PROB)
        assertEquals(listOf(1), legacy[1].doubleMatches)
    }
}

class SelectionStrategyBacktestTest {

    private fun issueRows(issue: String, kickoffBase: String, actualFor: (Int) -> String): List<HistoricalForecast> =
        (1..14).map { no ->
            val (h, d, a) = when (no) {
                1 -> Triple(0.60, 0.34, 0.06)
                2 -> Triple(0.35, 0.33, 0.32)
                else -> Triple(0.40, 0.30, 0.30)
            }
            HistoricalForecast(
                issue = issue,
                matchNo = no,
                kickoffAt = kickoffBase,
                capturedAt = "2025-12-31T00:00:00Z",
                pHome = h, pDraw = d, pAway = a,
                actual = actualFor(no)
            )
        }

    // Match 2 is the ratio pick; its actual result is "1" (the second choice),
    // so the ratio strategy covers the round while the legacy rule does not.
    private fun rows(): List<HistoricalForecast> = buildList {
        addAll(issueRows("2026001", "2026-01-10T12:00:00Z") { if (it == 2) "1" else "3" })
        addAll(issueRows("2026002", "2026-01-17T12:00:00Z") { "3" })
    }

    @Test
    fun allStrategiesShareTheSameTestSet() {
        val reports = SelectionStrategyBacktest.run(rows())
        assertEquals(DoubleStrategy.values().size, reports.size)
        reports.forEach { r ->
            assertEquals(2, r.issueCount)
            assertEquals(setOf("2026001", "2026002"), r.outcomes.map { it.issue }.toSet())
        }
    }

    @Test
    fun ratioStrategyBeatsLegacyOnThisTestSet() {
        val reports = SelectionStrategyBacktest.run(rows())
        val ratio = reports.first { it.strategy == DoubleStrategy.RATIO_MAX }
        val legacy = reports.first { it.strategy == DoubleStrategy.SECOND_PROB_MAX }
        assertEquals(2, ratio.oneFullCoverCount)
        assertEquals(1, legacy.oneFullCoverCount)
        assertTrue(ratio.meanOneCoverage > legacy.meanOneCoverage)
    }

    @Test
    fun legacyStrategyMatchesBacktestEngine() {
        val expected = BacktestEngine.run(rows())
        val legacy = SelectionStrategyBacktest.run(rows())
            .first { it.strategy == DoubleStrategy.SECOND_PROB_MAX }
        assertEquals(expected.doubleOneFullCoverCount, legacy.oneFullCoverCount)
        assertEquals(expected.doubleTwoFullCoverCount, legacy.twoFullCoverCount)
        assertEquals(expected.meanHitsPerIssue, legacy.meanSingleHits, 1e-9)
    }

    @Test
    fun randomControlIsDeterministic() {
        val first = SelectionStrategyBacktest.run(rows(), listOf(DoubleStrategy.RANDOM_CONTROL)).first()
        val second = SelectionStrategyBacktest.run(rows(), listOf(DoubleStrategy.RANDOM_CONTROL)).first()
        assertEquals(first.outcomes.map { it.oneDouble }, second.outcomes.map { it.oneDouble })
        assertEquals(first.outcomes.map { it.twoDoubles }, second.outcomes.map { it.twoDoubles })
    }

    @Test
    fun postMatchCaptureIsRejected() {
        val bad = issueRows("2026003", "2026-01-10T12:00:00Z") { "3" }
            .map { it.copy(capturedAt = "2026-01-10T13:00:00Z") }
        try {
            SelectionStrategyBacktest.run(bad)
            throw AssertionError("赛后采集的数据必须被拒绝")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("不早于开赛"))
        }
    }

    @Test
    fun incompleteRoundIsRejected() {
        val bad = issueRows("2026004", "2026-01-10T12:00:00Z") { "3" }.dropLast(1)
        try {
            SelectionStrategyBacktest.run(bad)
            throw AssertionError("缺场的期次必须被拒绝")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("14"))
        }
    }

    @Test
    fun comparisonRejectsMismatchedTestSets() {
        val reports = SelectionStrategyBacktest.run(rows())
        val tampered = reports.mapIndexed { i, r ->
            if (i == 0) r.copy(issueCount = 1, outcomes = r.outcomes.take(1)) else r
        }
        try {
            SelectionStrategyBacktest.formatComparison(tampered)
            throw AssertionError("不同测试集的策略报告不能直接对比")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("测试集"))
        }
    }
}

class ModelDivergenceTest {

    private fun fixture(matchNo: Int, p: ModelPrediction) = matchNo to p

    @Test
    fun identicalModelsHavePerfectAgreement() {
        val p = ModelPrediction(0.5, 0.3, 0.2)
        val models = mapOf(
            "a" to (1..14).associateWith { p },
            "b" to (1..14).associateWith { p }
        )
        val report = ModelDivergence.analyse(models)
        assertEquals(14, report.rows.size)
        assertEquals(1.0, report.meanAgreement, 1e-12)
        report.rows.forEach {
            assertEquals(0.0, it.maxPairwiseTv, 1e-12)
            assertFalse(it.conflicting)
        }
        assertTrue(report.conflictMatches.isEmpty())
    }

    @Test
    fun splitVoteIsFlaggedAsConflict() {
        val models = mapOf(
            "a" to (1..14).associateWith { ModelPrediction(0.7, 0.2, 0.1) },
            "b" to (1..14).associateWith { ModelPrediction(0.2, 0.7, 0.1) }
        )
        val report = ModelDivergence.analyse(models)
        assertEquals(0.5, report.rows.first().maxPairwiseTv, 1e-12)
        assertEquals(14, report.conflictMatches.size)
        report.rows.forEach { assertTrue(it.conflicting) }
    }

    @Test
    fun divergenceMapIsBoundForTheOptimiser() {
        val models = mapOf(
            "a" to mapOf(1 to ModelPrediction(0.6, 0.3, 0.1)),
            "b" to mapOf(1 to ModelPrediction(0.4, 0.4, 0.2))
        )
        val report = ModelDivergence.analyse(models)
        val map = report.divergenceMap()
        assertEquals(0.2, map.getValue(1), 1e-12)
        assertTrue(map.getValue(1) in 0.0..1.0)
    }

    @Test
    fun needsAtLeastTwoModels() {
        try {
            ModelDivergence.analyse(mapOf("a" to mapOf(1 to ModelPrediction(0.5, 0.3, 0.2))))
            throw AssertionError("单个模型无法分析分歧")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("2"))
        }
    }
}

class WalkForwardForecastSnapshotTest {

    private class FixedModel(private val fixed: ModelPrediction) : PredictionModel {
        override val name: String = "fixed"
        override val version: String = "test"
        override fun fit(history: List<TrainingMatch>) {}
        override fun predict(context: MatchContext): ModelPrediction = fixed
    }

    private fun round(issue: String, freeze: String, kickoff: String, actual: String): HistoricalRound =
        HistoricalRound(
            issue = issue,
            freezeUtc = freeze,
            matches = (1..14).map { no ->
                RoundMatch(no, "联赛", "主$no", "客$no", kickoff, actual)
            }
        )

    @Test
    fun rawForecastsAreExposedForKeyedComparison() {
        val rounds = listOf(
            round("R1", "2026-01-01T00:00:00Z", "2026-01-02T12:00:00Z", "3"),
            round("R2", "2026-01-08T00:00:00Z", "2026-01-09T12:00:00Z", "1")
        )
        val model = FixedModel(ModelPrediction(0.5, 0.3, 0.2))
        val report = WalkForwardEngine.run(rounds, listOf(model), warmupRounds = 1)
        assertEquals(1, report.evaluatedRounds)
        val rows = report.forecastsFor("fixed")
        assertEquals(14, rows.size)
        assertEquals(setOf("R2"), rows.map { it.issue }.toSet())
        assertTrue(abs(rows.first().pHome - 0.5) < 1e-12)
    }
}
