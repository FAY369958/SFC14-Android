package com.openai.sfc14

import java.time.Instant
import kotlin.math.ln

/**
 * Strict chronological backtest.
 *
 * Every probability row must have been captured before kickoff. No post-match
 * odds or result-derived data is accepted. This class is deterministic and
 * independent of Android APIs so it can be unit-tested on the JVM.
 */
data class HistoricalForecast(
    val issue: String,
    val matchNo: Int,
    val kickoffAt: String,
    val capturedAt: String,
    val pHome: Double,
    val pDraw: Double,
    val pAway: Double,
    val actual: String,
    val actualStatus: String = "NORMAL"
)

data class IssueBacktest(
    val issue: String,
    val singleHits: Int,
    val doubleOneCovered: Boolean,
    val doubleTwoCovered: Boolean,
    val expectedSingleHits: Double
)

data class CalibrationBin(
    val lowerBound: Double,
    val upperBound: Double,
    val count: Int,
    val meanConfidence: Double,
    val observedAccuracy: Double
)

data class BacktestReport(
    val issueCount: Int,
    val matchCount: Int,
    val singleHitRate: Double,
    val meanHitsPerIssue: Double,
    val issuesWith12Plus: Int,
    val issuesWith13Plus: Int,
    val issuesWith14: Int,
    val doubleOneFullCoverCount: Int,
    val doubleTwoFullCoverCount: Int,
    val brierScore: Double,
    val logLoss: Double,
    val calibration: List<CalibrationBin>,
    val issueResults: List<IssueBacktest>
)

object BacktestEngine {
    private val resultIndex = mapOf("3" to 0, "1" to 1, "0" to 2)
    private val excludedStatuses = setOf("POSTPONED", "CANCELLED", "ABANDONED", "SPECIAL_SETTLEMENT")

    fun run(rows: List<HistoricalForecast>, calibrationBins: Int = 10): BacktestReport {
        require(calibrationBins in 2..20) { "校准分箱数必须为2至20" }
        require(rows.isNotEmpty()) { "没有可回测的历史预测数据" }

        val eligible = rows.filter { it.actualStatus !in excludedStatuses }
        require(eligible.isNotEmpty()) { "没有正常完赛且可用于回测的比赛" }

        eligible.forEach { row ->
            require(row.issue.isNotBlank() && row.matchNo in 1..14) { "期号或场次无效" }
            require(row.actual in resultIndex) { "赛果编码必须为3、1或0" }
            val kickoff = parseInstant(row.kickoffAt, "开赛时间")
            val captured = parseInstant(row.capturedAt, "预测采集时间")
            require(captured.isBefore(kickoff)) {
                "期号${row.issue}第${row.matchNo}场：预测采集时间不早于开赛时间，拒绝回测"
            }
            val p = listOf(row.pHome, row.pDraw, row.pAway)
            require(p.all { it.isFinite() && it >= 0.0 }) { "概率必须是有限非负数" }
            require(p.sum().isFinite() && p.sum() > 0.0) { "概率总和无效" }
        }

        val byIssue = eligible.groupBy { it.issue }
        require(byIssue.values.all { group ->
            group.size == 14 && group.map { it.matchNo }.toSet() == (1..14).toSet()
        }) { "每个期号必须恰好包含1至14场正常比赛，不能缺场或重复" }

        val orderedIssues = byIssue.toSortedMap().values
        val issueResults = orderedIssues.map { group ->
            val sorted = group.sortedBy { it.matchNo }
            val pRows = sorted.map { normalized(it) }
            val actualIndices = sorted.map { resultIndex.getValue(it.actual) }
            val baseIndices = pRows.map { p -> p.indices.maxBy { p[it] } }
            val secondIndices = pRows.map { p -> p.indices.sortedByDescending { p[it] }[1] }

            // Consistent policy: choose the 1 or 2 matches with the largest
            // second-choice probability (marginal probability coverage gain).
            val doubleOrder = pRows.indices.sortedByDescending { secondIndices[it].let { ix -> pRows[it][ix] } }
            val oneDouble = setOf(doubleOrder[0])
            val twoDoubles = doubleOrder.take(2).toSet()
            val oneCovered = actualIndices.indices.all { i ->
                actualIndices[i] == baseIndices[i] || i in oneDouble && actualIndices[i] == secondIndices[i]
            }
            val twoCovered = actualIndices.indices.all { i ->
                actualIndices[i] == baseIndices[i] || i in twoDoubles && actualIndices[i] == secondIndices[i]
            }
            IssueBacktest(
                issue = sorted.first().issue,
                singleHits = baseIndices.indices.count { baseIndices[it] == actualIndices[it] },
                doubleOneCovered = oneCovered,
                doubleTwoCovered = twoCovered,
                expectedSingleHits = pRows.sumOf { p -> p.maxOrNull() ?: 0.0 }
            )
        }

        val normalizedRows = eligible.map { it to normalized(it) }
        var brierSum = 0.0
        var logSum = 0.0
        var correct = 0
        val confidencePairs = mutableListOf<Pair<Double, Boolean>>()
        normalizedRows.forEach { (row, p) ->
            val actual = resultIndex.getValue(row.actual)
            brierSum += p.indices.sumOf { i ->
                val target = if (i == actual) 1.0 else 0.0
                (p[i] - target) * (p[i] - target)
            }
            logSum -= ln(p[actual].coerceAtLeast(1e-15))
            val top = p.indices.maxBy { p[it] }
            val hit = top == actual
            if (hit) correct++
            confidencePairs.add(p[top] to hit)
        }

        val meanHits = issueResults.map { it.singleHits }.average()
        return BacktestReport(
            issueCount = issueResults.size,
            matchCount = eligible.size,
            singleHitRate = correct.toDouble() / eligible.size,
            meanHitsPerIssue = meanHits,
            issuesWith12Plus = issueResults.count { it.singleHits >= 12 },
            issuesWith13Plus = issueResults.count { it.singleHits >= 13 },
            issuesWith14 = issueResults.count { it.singleHits == 14 },
            doubleOneFullCoverCount = issueResults.count { it.doubleOneCovered },
            doubleTwoFullCoverCount = issueResults.count { it.doubleTwoCovered },
            brierScore = brierSum / eligible.size,
            logLoss = logSum / eligible.size,
            calibration = calibration(confidencePairs, calibrationBins),
            issueResults = issueResults
        )
    }

    private fun normalized(row: HistoricalForecast): List<Double> {
        val raw = listOf(row.pHome, row.pDraw, row.pAway)
        val sum = raw.sum()
        return raw.map { it / sum }
    }

    private fun parseInstant(value: String, field: String): Instant =
        try { Instant.parse(value) } catch (_: Exception) {
            throw IllegalArgumentException("${field}必须使用UTC ISO-8601格式，例如2026-10-01T12:30:00Z")
        }

    private fun calibration(
        pairs: List<Pair<Double, Boolean>>,
        binCount: Int
    ): List<CalibrationBin> = (0 until binCount).map { index ->
        val lower = index.toDouble() / binCount
        val upper = (index + 1).toDouble() / binCount
        val inBin = pairs.filter { (confidence, _) ->
            confidence >= lower && (confidence < upper || index == binCount - 1 && confidence <= upper)
        }
        CalibrationBin(
            lowerBound = lower,
            upperBound = upper,
            count = inBin.size,
            meanConfidence = if (inBin.isEmpty()) 0.0 else inBin.map { it.first }.average(),
            observedAccuracy = if (inBin.isEmpty()) 0.0 else inBin.count { it.second }.toDouble() / inBin.size
        )
    }
}
