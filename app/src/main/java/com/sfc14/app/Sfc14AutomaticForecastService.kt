package com.sfc14.app

import java.io.File

data class AutomaticFixtureResult(
    val fixture: OfficialSfcFixture,
    val forecast: Forecast?,
    val detail: String
)

data class AutomaticSfc14Result(
    val issue: String,
    val fixtures: List<AutomaticFixtureResult>,
    val selection: Sfc14Selection?,
    val dataSource: String
) {
    val ready: Boolean get() = selection != null
}

/**
 * Fully automatic free-data pipeline. It downloads the public competition
 * index and only the CSVs needed by the official issue. It never asks the
 * user to type teams or probabilities and fails closed on uncertain matches.
 */
object Sfc14AutomaticForecastService {
    private val competitionAliases = mapOf(
        "英超" to "Premier League",
        "英格兰超级联赛" to "Premier League",
        "西甲" to "La Liga",
        "西班牙甲级联赛" to "La Liga",
        "德甲" to "Bundesliga",
        "德国甲级联赛" to "Bundesliga",
        "意甲" to "Serie A",
        "意大利甲级联赛" to "Serie A",
        "法甲" to "Ligue 1",
        "法国甲级联赛" to "Ligue 1",
        "欧冠" to "UEFA Champions League",
        "欧洲冠军联赛" to "UEFA Champions League",
        "欧联" to "UEFA Europa League",
        "欧罗巴联赛" to "UEFA Europa League",
        "荷甲" to "Eredivisie",
        "葡超" to "Primeira Liga",
        "苏超" to "Scottish Premiership",
        "中超" to "Chinese Super League",
        "中国足球超级联赛" to "Chinese Super League",
        "巴甲" to "Brasileirão Série A",
        "美职联" to "Major League Soccer",
        "日职联" to "J1 League",
        "欧协联" to "UEFA Conference League",
        "英冠" to "EFL Championship",
        "英甲" to "EFL League One",
        "英乙" to "EFL League Two",
        "西乙" to "Segunda División",
        "意乙" to "Serie B",
        "法乙" to "Ligue 2",
        "德乙" to "2. Bundesliga",
        "比甲" to "Belgian Pro League",
        "土超" to "Süper Lig",
        "希腊超" to "Super League Greece",
        "瑞士超" to "Swiss Super League",
        "奥甲" to "Austrian Bundesliga",
        "丹超" to "Danish Superliga",
        "瑞典超" to "Allsvenskan",
        "挪超" to "Eliteserien",
        "罗甲" to "Liga I",
        "俄超" to "Russian Premier Liga",
        "波兰超" to "Ekstraklasa",
        "阿甲" to "Liga Profesional",
        "墨超" to "Liga MX",
        "澳超" to "A-Leagues"
    )

    fun analyze(issue: OfficialSfcIssue, cacheDirectory: File): AutomaticSfc14Result {
        require(issue.fixtures.size == 14)
        val competitions = OpenMatchdayCsvSource.fetchCompetitionIndex(cacheDirectory)
        val csvCache = File(cacheDirectory, "competitions")
        val rowsByFolder = mutableMapOf<String, List<OpenLigaMatch>>()
        val results = mutableListOf<AutomaticFixtureResult>()
        val historyInputs = mutableListOf<FixtureHistoryInput>()

        issue.fixtures.sortedBy { it.number }.forEach { fixture ->
            try {
                val wantedLeague = competitionAliases[fixture.competition.trim()]
                    ?: fixture.competition.trim()
                val candidates = competitions.filter {
                    it.leagueName.equals(wantedLeague, ignoreCase = true)
                }
                if (candidates.size != 1) {
                    results += AutomaticFixtureResult(
                        fixture, null,
                        if (candidates.isEmpty()) "免费数据目录没有找到对应赛事"
                        else "赛事对应到多个数据目录，拒绝猜测"
                    )
                    return@forEach
                }

                val competition = candidates.single()
                val matches = rowsByFolder.getOrPut(competition.folder) {
                    OpenMatchdayCsvSource.fetchResults(
                        csvCache, competition.folder, competition.seasonCode
                    )
                }
                val homeName = VerifiedTeamAliases.providerName(
                    fixture.homeTeam, VerifiedTeamAliases.bundled
                )
                val awayName = VerifiedTeamAliases.providerName(
                    fixture.awayTeam, VerifiedTeamAliases.bundled
                )
                val scheduled = resolveScheduledFixture(
                    matches, homeName, awayName, fixture.matchDate
                )
                if (scheduled == null) {
                    results += AutomaticFixtureResult(
                        fixture, null,
                        "未找到同赛事、同主客顺序、同日期的唯一赛程"
                    )
                    return@forEach
                }
                val cutoff = scheduled.dateTime
                    ?: run {
                        results += AutomaticFixtureResult(fixture, null, "数据源没有可靠开赛时间")
                        return@forEach
                    }
                val homeHistory = OpenLigaDbSource.summarizeTeam(
                    matches, homeName, cutoff, maxMatches = 10, minMatches = 5
                )
                val awayHistory = OpenLigaDbSource.summarizeTeam(
                    matches, awayName, cutoff, maxMatches = 10, minMatches = 5
                )
                if (homeHistory == null || awayHistory == null) {
                    results += AutomaticFixtureResult(
                        fixture, null, "开赛前可用完赛样本不足5场"
                    )
                    return@forEach
                }

                val priorMatches = matches.filter {
                    it.finished && it.homeGoals != null && it.awayGoals != null &&
                        !it.dateTime.isNullOrBlank() && it.dateTime < cutoff
                }
                val leagueAverage = if (priorMatches.size >= 10) {
                    priorMatches.sumOf { it.homeGoals!! + it.awayGoals!! }.toDouble() /
                        (2.0 * priorMatches.size)
                } else 1.35

                historyInputs += FixtureHistoryInput(
                    fixture = fixture,
                    homeHistory = homeHistory.copy(teamName = fixture.homeTeam),
                    awayHistory = awayHistory.copy(teamName = fixture.awayTeam),
                    leagueAverageGoals = leagueAverage.coerceIn(0.7, 2.2)
                )
                results += AutomaticFixtureResult(
                    fixture, null,
                    "赛程、球队和开赛前历史样本已匹配"
                )
            } catch (error: Exception) {
                results += AutomaticFixtureResult(
                    fixture, null,
                    error.message ?: "自动数据处理失败"
                )
            }
        }

        val assembly = if (historyInputs.size == 14) {
            runCatching {
                Sfc14ForecastAssembler.assemble(issue.issue, historyInputs).selection
            }
        } else null
        val selection = assembly?.getOrNull()

        val completedResults = if (selection == null) {
            val error = assembly?.exceptionOrNull()?.message
            if (error.isNullOrBlank()) results
            else results.map { item ->
                if (item.forecast == null && item.detail == "赛程、球队和开赛前历史样本已匹配") {
                    item.copy(detail = "模型计算失败：" + error)
                } else item
            }
        } else {
            val predictions = selection.all14.associateBy { it.matchNumber }
            results.map { result ->
                val prediction = predictions[result.fixture.number]
                if (prediction == null) result
                else result.copy(
                    forecast = prediction.forecast,
                    detail = "已完成赛前概率计算"
                )
            }
        }

        return AutomaticSfc14Result(
            issue = issue.issue,
            fixtures = completedResults.sortedBy { it.fixture.number },
            selection = selection,
            dataSource = "中国竞彩网官方赛程 + Open-Matchday免费赛果CSV"
        )
    }
}
