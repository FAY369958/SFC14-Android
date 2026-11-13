package com.sfc14.app

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Stable application-facing prediction API.
 *
 * This is an in-process API used by the Android UI and future integrations;
 * it deliberately delegates to the same audited data and ensemble pipeline.
 */
object Sfc14PredictionApi {
    const val API_VERSION = "1.0"
    const val MODEL_VERSION = Sfc14EnsembleEngine.MODEL_VERSION

    /** Exact component identifiers emitted by the current ensemble implementation. */
    val registeredModels: List<String> = listOf(
        "poisson",
        "dixon_coles",
        "bivariate_poisson",
        "bayesian_attack_defence",
        "elo",
        "shin_market",
        "market_implied"
    )

    /** Meta-learning layers are exposed separately; they are not standalone match models. */
    val learningLayers: List<String> = listOf(
        "frozen_forecast_weight_learning",
        "draw_probability_calibration"
    )

    /** Fetches the latest official issue, then runs the complete automatic pipeline. */
    fun forecastLatest(cacheDirectory: File): AutomaticSfc14Result {
        require(cacheDirectory.exists() || cacheDirectory.mkdirs()) {
            "无法创建预测数据缓存目录"
        }
        val issue = SportteryOfficialApiSource.fetchLatestIssue(cacheDirectory)
        return forecast(issue, cacheDirectory)
    }

    /** Runs prediction for an already validated official 14-match issue. */
    fun forecast(issue: OfficialSfcIssue, cacheDirectory: File, onProgress: ((String) -> Unit)? = null): AutomaticSfc14Result {
        require(issue.fixtures.size == 14) { "API拒绝不完整的14场赛程" }
        require(issue.fixtures.map { it.number }.sorted() == (1..14).toList()) {
            "API拒绝场次缺失或重复的赛程"
        }
        return Sfc14AutomaticForecastService.analyze(issue, cacheDirectory, onProgress)
    }

    /** Stable JSON response for UI, diagnostics, or a future HTTP adapter. */
    fun toJson(result: AutomaticSfc14Result): String {
        val root = JSONObject()
            .put("apiVersion", API_VERSION)
            .put("modelVersion", MODEL_VERSION)
            .put("issue", result.issue)
            .put("ready", result.ready)
            .put("dataSource", result.dataSource)
            .put("modelsRegistered", JSONArray(registeredModels))
            .put("learningLayers", JSONArray(learningLayers))
        val matches = JSONArray()
        result.fixtures.sortedBy { it.fixture.number }.forEach { item ->
            val row = JSONObject()
                .put("number", item.fixture.number)
                .put("home", item.fixture.homeTeam)
                .put("away", item.fixture.awayTeam)
                .put("detail", item.detail)
            val forecast = item.forecast
            if (forecast == null) {
                row.put("forecast", JSONObject.NULL)
            } else {
                row.put("forecast", JSONObject()
                    .put("homeWin", forecast.homeWin)
                    .put("draw", forecast.draw)
                    .put("awayWin", forecast.awayWin)
                    .put("bestPick", forecast.bestPick)
                    .put("confidence", maxOf(forecast.homeWin, forecast.draw, forecast.awayWin)))
            }
            matches.put(row)
        }
        root.put("matches", matches)
        val selection = result.selection
        if (selection == null) {
            root.put("selection", JSONObject.NULL)
        } else {
            fun picks(items: List<PredictedFixture>) = JSONArray().also { array ->
                items.forEach { item ->
                    array.put(JSONObject()
                        .put("number", item.matchNumber)
                        .put("home", item.homeTeam)
                        .put("away", item.awayTeam)
                        .put("pick", item.forecast.bestPick)
                        .put("homeWin", item.forecast.homeWin)
                        .put("draw", item.forecast.draw)
                        .put("awayWin", item.forecast.awayWin)
                        .put("confidence", item.confidence))
                }
            }
            root.put("selection", JSONObject()
                .put("stakeCny", 2)
                .put("mode14", picks(selection.all14))
                .put("mode9", picks(selection.best9)))
        }
        result.backtest?.let { backtest ->
            root.put("blindTest", JSONObject()
                .put("rounds", backtest.rounds)
                .put("averageHits14", backtest.averageHitsPer14Round)
                .put("exact14Rounds", backtest.exact14Rounds)
                .put("exact9Rounds", backtest.exact9Rounds)
                .put("totalHits", backtest.total14MatchHits)
                .put("totalMatches", backtest.totalMatches))
        }
        return root.toString()
    }
}
