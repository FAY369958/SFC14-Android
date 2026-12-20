package com.openai.sfc14

import java.time.Instant

/** One fixture inside a historical SFC14 round. */
data class RoundMatch(
    val matchNo: Int,
    val league: String,
    val homeTeam: String,
    val awayTeam: String,
    val kickoffUtc: String,
    val actual: String,
    val homeGoals: Int? = null,
    val awayGoals: Int? = null,
    val marketHome: Double? = null,
    val marketDraw: Double? = null,
    val marketAway: Double? = null
)

/** A complete 14-match round with a single pre-kickoff freeze time. */
data class HistoricalRound(
    val issue: String,
    val freezeUtc: String,
    val matches: List<RoundMatch>,
    val grade: TrustGrade = TrustGrade.A
)

data class ModelEvaluation(
    val modelName: String,
    val modelVersion: String,
    val roundsEvaluated: Int,
    val report: BacktestReport
)

data class WalkForwardReport(
    val totalRounds: Int,
    val warmupRounds: Int,
    val evaluatedRounds: Int,
    val models: List<ModelEvaluation>,
    /**
     * v0.8: raw per-match forecasts on the common evaluation rounds, keyed by
     * model name.  Used by [SelectionStrategyBacktest] and [ModelDivergence]
     * so the double-selection comparison runs on exactly the same test set.
     */
    val forecastsByModel: Map<String, List<HistoricalForecast>> = emptyMap()
) {
    fun model(name: String): ModelEvaluation? = models.firstOrNull { it.modelName == name }

    /** Brier-score improvement vs the market baseline (positive = better). */
    fun brierImprovementVsBaseline(name: String, baselineName: String = "market_shin"): Double? {
        val m = model(name) ?: return null
        val b = model(baselineName) ?: return null
        return b.report.brierScore - m.report.brierScore
    }

    fun forecastsFor(name: String): List<HistoricalForecast> = forecastsByModel[name].orEmpty()
}

/**
 * Strict chronological walk-forward backtest.
 *
 * Rules enforced (matching the handover document, section 六 & 七):
 *  1. Every round must contain exactly 14 normal fixtures (1..14).
 *  2. The round freeze time must be strictly before every kickoff.
 *  3. A model may only train on matches whose kickoff < the round freeze time.
 *     No future information, no random shuffling.
 *  4. All models are scored on exactly the same set of rounds — the intersection
 *     of rounds every model could predict. Otherwise the comparison is invalid.
 */
object WalkForwardEngine {

    fun run(
        rounds: List<HistoricalRound>,
        models: List<PredictionModel>,
        warmupRounds: Int = 1
    ): WalkForwardReport {
        require(rounds.isNotEmpty()) { "没有历史期次可用于滚动回测" }
        require(models.isNotEmpty()) { "至少需要一个预测模型" }
        require(warmupRounds >= 0) { "warmupRounds不能为负" }
        require(models.map { it.name }.toSet().size == models.size) { "模型名称必须唯一" }

        val ordered = rounds.sortedWith(compareBy({ it.freezeUtc }, { it.issue }))
        validateRounds(ordered)

        require(ordered.size > warmupRounds) {
            "历史期次不足：共${ordered.size}期，warmup=$warmupRounds，至少需要${warmupRounds + 1}期"
        }

        // predictions[modelName][roundIndex] = list of 14 forecasts
        val predictions = models.associate { it.name to mutableMapOf<Int, List<HistoricalForecast>>() }

        for (t in warmupRounds until ordered.size) {
            val round = ordered[t]
            val freeze = Instant.parse(round.freezeUtc)
            val history = ordered.subList(0, t).flatMap { past ->
                past.matches.mapNotNull { m ->
                    val kickoff = runCatching { Instant.parse(m.kickoffUtc) }.getOrNull()
                        ?: return@mapNotNull null
                    if (!kickoff.isBefore(freeze)) return@mapNotNull null
                    TrainingMatch(
                        league = m.league,
                        homeTeam = m.homeTeam,
                        awayTeam = m.awayTeam,
                        kickoffUtc = m.kickoffUtc,
                        homeGoals = m.homeGoals,
                        awayGoals = m.awayGoals,
                        result = m.actual,
                        marketHome = m.marketHome,
                        marketDraw = m.marketDraw,
                        marketAway = m.marketAway
                    )
                }
            }

            // --- Inject prior-Brier scores for ensemble models BEFORE we fit or predict ---
            // WalkForwardEngine maintains a running "per-model prior-Brier table"
            // across rounds, evaluated strictly on rounds already predicted.
            // Members of LinearWeightedEnsemble get weighted by 1/(meanBrier+smoothing).
            val priorScores = mutableMapOf<String, MutableList<Pair<Double, Long>>>()
            models.forEach { model -> priorScores[model.name] = mutableListOf() }
            for (s in warmupRounds until t) {
                val freezeMs = Instant.parse(ordered[s].freezeUtc).toEpochMilli()
                models.forEach { m ->
                    val preds = predictions.getValue(m.name).getOrDefault(s, emptyList()) ?: return@forEach
                    if (preds.isEmpty()) return@forEach
                    val brier = preds.map { f ->
                        val row = listOf(f.pHome, f.pDraw, f.pAway)
                        val actual = mapOf("3" to 0, "1" to 1, "0" to 2).getValue(f.actual)
                        row.indices.sumOf { i ->
                            val target = if (i == actual) 1.0 else 0.0
                            (row[i] - target) * (row[i] - target)
                        }
                    }.average()
                    priorScores[m.name]!! += brier to freezeMs
                }
            }

            models.forEach { model ->
                model.fit(history)
                if (model is LinearWeightedEnsemble) {
                    // Filter to only the history of the ensemble's own members
                    val memberNames = model.buildMembers.map { it.name }
                    val filtered = priorScores
                        .filter { (name, _) -> name in memberNames }
                        .mapValues { (_, list) -> list }
                    model.injectPriorScores(filtered)
                }
                // --- now predict ---
                val forecasts = mutableListOf<HistoricalForecast>()
                var failed = false
                for (m in round.matches.sortedBy { it.matchNo }) {
                    val ctx = MatchContext(
                        matchNo = m.matchNo,
                        league = m.league,
                        homeTeam = m.homeTeam,
                        awayTeam = m.awayTeam,
                        kickoffUtc = m.kickoffUtc,
                        marketHome = m.marketHome,
                        marketDraw = m.marketDraw,
                        marketAway = m.marketAway,
                        externalIssue = round.issue
                    )
                    val prediction = model.predict(ctx)
                    if (prediction == null) {
                        failed = true
                        break
                    }
                    val n = prediction.normalised()
                    forecasts += HistoricalForecast(
                        issue = round.issue,
                        matchNo = m.matchNo,
                        kickoffAt = m.kickoffUtc,
                        capturedAt = round.freezeUtc,
                        pHome = n.pH,
                        pDraw = n.pD,
                        pAway = n.pA,
                        actual = m.actual
                    )
                }
                if (!failed && forecasts.size == 14) {
                    predictions.getValue(model.name)[t] = forecasts
                }
            }
        }

        // Fair comparison: only rounds every model could fully predict.
        val commonIndices = ordered.indices.filter { idx ->
            idx >= warmupRounds && models.all { predictions.getValue(it.name).containsKey(idx) }
        }

        require(commonIndices.isNotEmpty()) {
            "所有模型都无法在同一期次上完成预测；请提供更多历史数据或减少模型"
        }

        val evaluations = models.map { model ->
            val rows = commonIndices.flatMap { predictions.getValue(model.name).getValue(it) }
            val report = BacktestEngine.run(rows)
            ModelEvaluation(
                modelName = model.name,
                modelVersion = model.version,
                roundsEvaluated = commonIndices.size,
                report = report
            )
        }

        val forecastsByModel = models.associate { model ->
            model.name to commonIndices.flatMap { predictions.getValue(model.name).getValue(it) }
        }

        return WalkForwardReport(
            totalRounds = ordered.size,
            warmupRounds = warmupRounds,
            evaluatedRounds = commonIndices.size,
            models = evaluations,
            forecastsByModel = forecastsByModel
        )
    }

    private fun validateRounds(rounds: List<HistoricalRound>) {
        rounds.forEach { round ->
            require(round.issue.isNotBlank()) { "期号不能为空" }
            require(round.freezeUtc.endsWith("Z")) { "期号${round.issue}冻结时间必须为UTC(ISO-8601，以Z结尾)" }
            val freeze = runCatching { Instant.parse(round.freezeUtc) }.getOrElse {
                throw IllegalArgumentException("期号${round.issue}冻结时间无法解析：${round.freezeUtc}")
            }
            require(round.matches.size == 14) { "期号${round.issue}必须恰好14场，实际${round.matches.size}场" }
            require(round.matches.map { it.matchNo }.sorted() == (1..14).toList()) {
                "期号${round.issue}场次号必须为1至14且不重复"
            }
            round.matches.forEach { m ->
                require(m.actual in setOf("3", "1", "0")) {
                    "期号${round.issue}第${m.matchNo}场赛果必须为3、1或0"
                }
                require(m.kickoffUtc.endsWith("Z")) {
                    "期号${round.issue}第${m.matchNo}场开赛时间必须为UTC"
                }
                val kickoff = runCatching { Instant.parse(m.kickoffUtc) }.getOrElse {
                    throw IllegalArgumentException("期号${round.issue}第${m.matchNo}场开赛时间无法解析")
                }
                require(kickoff.isAfter(freeze)) {
                    "期号${round.issue}第${m.matchNo}场：冻结时间不早于开赛时间，拒绝回测"
                }
            }
        }
    }

    /** Human-readable comparison table (used by the UI and reports). */
    fun formatReport(report: WalkForwardReport): String = buildString {
        appendLine("滚动回测：总期数${report.totalRounds}，预热${report.warmupRounds}，共同评估${report.evaluatedRounds}期")
        appendLine("模型            单选命中率  场均命中  12+/13+/14  4元覆盖  8元覆盖  Brier   LogLoss")
        report.models.sortedBy { it.report.brierScore }.forEach { e ->
            val r = e.report
            appendLine(
                "%-14s %8.2f%% %9.2f %8d/%d/%d %8d %8d %7.4f %8.4f".format(
                    e.modelName,
                    r.singleHitRate * 100.0,
                    r.meanHitsPerIssue,
                    r.issuesWith12Plus, r.issuesWith13Plus, r.issuesWith14,
                    r.doubleOneFullCoverCount, r.doubleTwoFullCoverCount,
                    r.brierScore, r.logLoss
                )
            )
        }
    }
}
