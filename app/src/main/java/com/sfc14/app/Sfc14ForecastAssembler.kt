package com.sfc14.app

/** One official fixture paired with independently resolved pre-kickoff histories. */
data class FixtureHistoryInput(
    val fixture: OfficialSfcFixture,
    val homeHistory: TeamHistorySummary,
    val awayHistory: TeamHistorySummary,
    val leagueAverageGoals: Double = 1.35
)

/** Complete result of running the same forecast engine across an entire SFC14 issue. */
data class ForecastedSfc14Issue(
    val issue: String,
    val selection: Sfc14Selection
)

/**
 * Joins the official 14 fixtures to provider histories and the Poisson baseline.
 * Fails closed: no partial 14-match ticket is produced if any fixture is missing,
 * duplicated, mismatched, or lacks adequate pre-match history.
 */
object Sfc14ForecastAssembler {
    fun assemble(
        issue: String,
        histories: List<FixtureHistoryInput>,
        drawCalibrationFit: DrawCalibrationFit = DrawProbabilityCalibrator.fit(emptyList())
    ): ForecastedSfc14Issue {
        require(issue.isNotBlank())
        require(histories.size == 14) { "必须为本期14场全部取得赛前历史数据" }
        require(histories.all { it.fixture.issue == issue }) {
            "比赛公告期号与预测期号不一致，拒绝混用不同期次"
        }
        val numbers = histories.map { it.fixture.number }
        require(numbers.sorted() == (1..14).toList()) {
            "历史数据必须对应本期完整且不重复的1至14场"
        }

        val predictions = histories.map { input ->
            val fixture = input.fixture
            require(fixture.homeTeam.isNotBlank() && fixture.awayTeam.isNotBlank())
            val rawForecast = Sfc14ForecastEngine.predictFromHistory(
                issue = issue,
                matchNumber = fixture.number,
                homeTeam = fixture.homeTeam,
                awayTeam = fixture.awayTeam,
                homeHistory = input.homeHistory,
                awayHistory = input.awayHistory,
                leagueAverageGoals = input.leagueAverageGoals
            )
            // Calibration is optional and must be fitted only on a separate,
            // time-ordered pre-kickoff calibration window. Empty/weak data is a no-op.
            val forecast = rawForecast.calibrated(drawCalibrationFit)
            PredictedFixture(
                matchNumber = fixture.number,
                homeTeam = fixture.homeTeam,
                awayTeam = fixture.awayTeam,
                forecast = forecast
            )
        }
        return ForecastedSfc14Issue(issue, Sfc14Selection.create(predictions))
    }
}
