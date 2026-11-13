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
    val dataSource: String,
    val backtest: Sfc14BacktestResult? = null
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
        "澳超" to "A-Leagues",
        "英格兰冠军联赛" to "EFL Championship",
        "英格兰甲级联赛" to "EFL League One",
        "英格兰乙级联赛" to "EFL League Two",
        "苏格兰超级联赛" to "Scottish Premiership",
        "西班牙乙级联赛" to "Segunda División",
        "意大利乙级联赛" to "Serie B",
        "法国乙级联赛" to "Ligue 2",
        "德国乙级联赛" to "2. Bundesliga",
        "荷兰甲级联赛" to "Eredivisie",
        "葡萄牙超级联赛" to "Primeira Liga",
        "比利时甲级联赛" to "Belgian Pro League",
        "土耳其超级联赛" to "Süper Lig",
        "希腊超级联赛" to "Super League Greece",
        "瑞士超级联赛" to "Swiss Super League",
        "奥地利甲级联赛" to "Austrian Bundesliga",
        "丹麦超级联赛" to "Danish Superliga",
        "瑞典超级联赛" to "Allsvenskan",
        "挪威超级联赛" to "Eliteserien",
        "罗马尼亚甲级联赛" to "Liga I",
        "俄罗斯超级联赛" to "Russian Premier Liga",
        "波兰超级联赛" to "Ekstraklasa",
        "阿根廷甲级联赛" to "Liga Profesional",
        "墨西哥超级联赛" to "Liga MX",
        "澳大利亚超级联赛" to "A-Leagues",
        "日本J联赛" to "J1 League",
        "中超联赛" to "Chinese Super League",
        "巴西甲级联赛" to "Brasileirão Série A",
        "美洲职业足球大联盟" to "Major League Soccer",
        "欧洲协会联赛" to "UEFA Conference League",
        "欧会杯" to "UEFA Conference League",
        "欧洲联赛" to "UEFA Europa League",
        "欧洲冠军杯" to "UEFA Champions League"
    )

    private fun hasExactKickoff(raw: String): Boolean {
        val value = raw.trim()
        return value.endsWith("Z", true) ||
            Regex("[+-]\\d{2}:?\\d{2}$").containsMatchIn(value) ||
            Regex("20\\d{2}[-/]\\d{1,2}[-/]\\d{1,2}[ T]\\d{1,2}:\\d{2}").containsMatchIn(value)
    }

    private fun safeCutoff(raw: String): String? {
        val value = raw.trim().replace('/', '-').replace(' ', 'T')
        if (value.endsWith("Z", true) ||
            Regex("[+-]\\d{2}:?\\d{2}$").containsMatchIn(value)
        ) return value.takeIf { MatchTime.parseInstant(it) != null }
        val match = Regex("(20\\d{2}-\\d{1,2}-\\d{1,2})(?:T(\\d{1,2}):(\\d{2})(?::(\\d{2}))?)?").find(value)
            ?: return null
        val dateParts = match.groupValues[1].split('-')
        val date = "${dateParts[0]}-${dateParts[1].padStart(2, '0')}-${dateParts[2].padStart(2, '0')}"
        // The official SFC14 endpoint in the user's original working app
        // often publishes only startTime=yyyy-MM-dd. For a future match date,
        // use China-local midnight as a conservative history cutoff. This is
        // NOT represented as the real kickoff and is never saved as a blind-
        // test snapshot (see hasExactKickoff). Same-day date-only fixtures are
        // blocked because their started/not-started state cannot be verified.
        if (match.groupValues[2].isBlank()) {
            return "${date}T00:00:00+08:00"
        }
        val hour = match.groupValues[2].toIntOrNull() ?: return null
        val minute = match.groupValues[3].toIntOrNull() ?: return null
        val second = match.groupValues[4].ifBlank { "00" }.toIntOrNull() ?: return null
        if (hour !in 0..23 || minute !in 0..59 || second !in 0..59) return null
        return "${date}T${hour.toString().padStart(2, '0')}:${minute.toString().padStart(2, '0')}:${second.toString().padStart(2, '0')}"
    }

    private data class OpenLigaHistory(
        val matches: List<OpenLigaMatch>,
        val homeName: String,
        val awayName: String
    )

    private fun loadOpenLigaHistory(
        wantedLeague: String,
        homeAlias: String,
        awayAlias: String,
        available: List<OpenLigaLeague>,
        cache: MutableMap<String, List<OpenLigaMatch>>,
        teamCache: MutableMap<String, List<OpenLigaTeam>>
    ): OpenLigaHistory? = runCatching {
        val key = wantedLeague.trim().lowercase()
        // OpenLigaDB's display names differ slightly from common competition
        // labels (for example "Bundesliga" vs "1. Bundesliga"). Match only
        // an explicit allow-list; never use substring or fuzzy league matching.
        val providerNames = when (key) {
            "bundesliga" -> setOf("bundesliga", "1. bundesliga")
            "2. bundesliga" -> setOf("2. bundesliga", "2 bundesliga")
            "la liga" -> setOf("la liga", "primera division", "primera división")
            "premier league" -> setOf("premier league", "english premier league")
            "serie a" -> setOf("serie a", "italy serie a")
            "serie b" -> setOf("serie b", "italy serie b")
            "ligue 1" -> setOf("ligue 1", "france ligue 1")
            "ligue 2" -> setOf("ligue 2", "france ligue 2")
            "uefa champions league" -> setOf("uefa champions league", "champions league")
            "uefa europa league" -> setOf("uefa europa league", "europa league")
            "uefa conference league" -> setOf("uefa conference league", "conference league")
            "eredivisie" -> setOf("eredivisie", "netherlands eredivisie")
            "primeira liga" -> setOf("primeira liga", "liga portugal")
            "scottish premiership" -> setOf("scottish premiership", "premiership")
            "chinese super league" -> setOf("chinese super league", "super league")
            "brasileirão série a" -> setOf("brasileirão série a", "brasileirao serie a", "serie a")
            "major league soccer" -> setOf("major league soccer", "mls")
            "j1 league" -> setOf("j1 league", "j league")
            "efl championship" -> setOf("efl championship", "championship")
            "efl league one" -> setOf("efl league one", "league one")
            "efl league two" -> setOf("efl league two", "league two")
            "segunda división" -> setOf("segunda división", "segunda division", "laliga hyermotion")
            else -> setOf(key)
        }
        val leagueCandidates = available.filter { league ->
            league.name.trim().lowercase() in providerNames ||
                league.shortcut.trim().lowercase() in providerNames
        }
        // Never select an arbitrary competition if provider names collide.
        val shortcuts = leagueCandidates.map { it.shortcut }.distinct()
        if (shortcuts.size != 1) return null
        val shortcut = shortcuts.single()
        val seasons = available.filter { it.shortcut == shortcut }
            .map { it.season }.distinct().sortedDescending().take(3)
        if (seasons.isEmpty()) return null
        val allMatches = seasons.flatMap { season ->
            cache.getOrPut("${shortcut}_${season}") {
                OpenLigaDbSource.fetchSeasonMatches(shortcut, season)
            }
        }.distinctBy { it.matchId }
        // A promoted/relegated team may be absent from the newest season's roster.
        val teamCatalogues = seasons.flatMap { season ->
            teamCache.getOrPut("${shortcut}_${season}") {
                runCatching { OpenLigaDbSource.fetchAvailableTeams(shortcut, season) }
                    .getOrDefault(emptyList())
            }
        }
        fun resolveAcrossSeasons(alias: String): String? {
            val matches = teamCatalogues.mapNotNull {
                OpenLigaDbSource.resolveExactTeam(listOf(it), alias)?.name
            }.distinctBy { it.trim().lowercase() }
            return matches.singleOrNull()
        }
        val home = resolveAcrossSeasons(homeAlias) ?: return null
        val away = resolveAcrossSeasons(awayAlias) ?: return null
        val homeExists = allMatches.any { it.homeTeam.equals(home, true) || it.awayTeam.equals(home, true) }
        val awayExists = allMatches.any { it.homeTeam.equals(away, true) || it.awayTeam.equals(away, true) }
        if (!homeExists || !awayExists) return null
        OpenLigaHistory(allMatches, home, away)
    }.getOrNull()

    fun analyze(issue: OfficialSfcIssue, cacheDirectory: File, onProgress: ((String) -> Unit)? = null): AutomaticSfc14Result {
        require(issue.fixtures.size == 14)
        OpenLigaDbSource.configurePersistentCache(File(cacheDirectory, "openligadb"))
        onProgress?.invoke("正在读取免费赛事目录和历史数据缓存…")
        val competitionIndexResult = runCatching {
            OpenMatchdayCsvSource.fetchCompetitionIndex(cacheDirectory)
        }
        val competitions = competitionIndexResult.getOrDefault(emptyList())
        onProgress?.invoke("赛事目录读取完成，正在准备14场比赛的历史数据…")
        val csvCache = File(cacheDirectory, "competitions")
        val rowsByFolder = mutableMapOf<String, List<OpenLigaMatch>>()
        val openLigaLeagueResult by lazy {
            runCatching { OpenLigaDbSource.fetchAvailableLeagues() }
        }
        val openLigaLeagues by lazy { openLigaLeagueResult.getOrDefault(emptyList()) }
        val openLigaRows = mutableMapOf<String, List<OpenLigaMatch>>()
        val openLigaTeams = mutableMapOf<String, List<OpenLigaTeam>>()
        val officialHistoryResult by lazy {
            onProgress?.invoke("正在下载最近一期中国体彩网历史赛果…")
            // Load the newest 100 rounds first. Older pages can be added later;
            // do not block the first fixture on five sequential network pages.
            runCatching { SportteryOfficialHistorySource.fetchHistoricalMatches(cacheDirectory, 100) }
        }
        val officialHistory by lazy { officialHistoryResult.getOrDefault(emptyList()) }
        // Imported archive contributes final scores only, never archived odds.
        val bundledHistory = Sfc14BundledDatasetSource.read(File(cacheDirectory, "bundled_matches.jsonl"))
        val snapshotFile = File(cacheDirectory, "forecast_snapshots.json")
        // All model training for this issue is frozen before its earliest
        // scheduled kickoff, preventing later matches in the same round from leaking.
        val issueKickoffs = issue.fixtures.mapNotNull { fixture ->
            safeCutoff(fixture.matchDate)?.let { MatchTime.parseInstant(it) }
        }
        // If even one kickoff is unknown, do not train on snapshots from a
        // potentially earlier match in this same issue.
        val issueTrainingCutoff = issueKickoffs
            .takeIf { it.size == issue.fixtures.size }
            ?.minOrNull()
        // Resolve published outcomes before any fixture can early-return to
        // an odds-only fallback; this also keeps the local rolling blind-test
        // ledger current even when today's free history coverage is incomplete.
        ForecastSnapshotStore.resolveActuals(snapshotFile, officialHistory)
        val weightFit by lazy {
            ForecastSnapshotStore.fitWeights(snapshotFile, issueTrainingCutoff)
        }
        val calibrationFit by lazy {
            ForecastSnapshotStore.fitDrawCalibration(snapshotFile, issueTrainingCutoff)
        }
        val results = mutableListOf<AutomaticFixtureResult>()
        val forecastsByNumber = mutableMapOf<Int, Forecast>()
        fun marketOnly(f: OfficialSfcFixture): Forecast? {
            val probabilities = Sfc14EnsembleEngine.marketProbabilities(
                Triple(f.homeOdds, f.drawOdds, f.awayOdds)
            ) ?: return null
            return Forecast(
                probabilities.first, probabilities.second, probabilities.third, 0.0, 0.0
            )
        }
        issue.fixtures.sortedBy { it.number }.forEach { fixture ->
            onProgress?.invoke("正在分析第${fixture.number}/14场：${fixture.homeTeam} vs ${fixture.awayTeam}…")
            try {
                val wantedLeague = competitionAliases[fixture.competition.trim()]
                    ?: fixture.competition.trim()
                val candidates = competitions.filter {
                    it.leagueName.equals(wantedLeague, ignoreCase = true)
                }
                val homeAlias = VerifiedTeamAliases.providerName(
                    fixture.homeTeam, VerifiedTeamAliases.bundled
                )
                val awayAlias = VerifiedTeamAliases.providerName(
                    fixture.awayTeam, VerifiedTeamAliases.bundled
                )
                // CSV and OpenLigaDB are club-competition feeds. Do not query
                // either provider for international friendlies, qualifiers or
                // national teams (for example China vs Malaysia).
                val isSupportedClubLeague = wantedLeague in competitionAliases.values
                val csvMatches = if (isSupportedClubLeague && candidates.size == 1) {
                    val competition = candidates.single()
                    onProgress?.invoke("第${fixture.number}场：读取${fixture.competition}历史赛果…")
                    rowsByFolder.getOrPut(competition.folder) {
                        OpenMatchdayCsvSource.fetchHistoricalResults(
                            csvCache, competition.folder, competition.seasonCode, seasonsBack = 2
                        )
                    }.also {
                        onProgress?.invoke("第${fixture.number}场：赛事历史数据读取完成…")
                    }
                } else emptyList()
                // Keep both free result feeds when available. The official
                // Sporttery kickoff remains the sole prediction cutoff; provider
                // local times must never replace it.
                val openLigaResolved = if (isSupportedClubLeague) {
                    onProgress?.invoke("第${fixture.number}场：匹配球队并读取联赛历史…")
                    loadOpenLigaHistory(
                        wantedLeague, homeAlias, awayAlias, openLigaLeagues, openLigaRows, openLigaTeams
                    )
                } else null
                val homeName = openLigaResolved?.homeName ?: homeAlias
                val awayName = openLigaResolved?.awayName ?: awayAlias
                fun alignKnownFixtureTeam(raw: String, alias: String, resolved: String): String =
                    if (raw.trim().equals(alias, true) || raw.trim().equals(resolved, true)) resolved
                    else raw.trim()
                val csvHistory = csvMatches.map { match ->
                    match.copy(
                        homeTeam = alignKnownFixtureTeam(match.homeTeam, homeAlias, homeName),
                        awayTeam = alignKnownFixtureTeam(match.awayTeam, awayAlias, awayName)
                    )
                }
                val bundledLeagueHistory = bundledHistory.filter { row ->
                    row.leagueName.equals(fixture.competition, ignoreCase = true) ||
                        row.leagueName.equals(wantedLeague, ignoreCase = true)
                }
                val matches = openLigaResolved?.matches.orEmpty() + csvHistory + bundledLeagueHistory
                val cutoff = safeCutoff(fixture.matchDate)
                if (cutoff == null) {
                    // A market-only pick still needs a trustworthy kickoff time:
                    // otherwise we cannot prove the odds were observed pre-match.
                    // Fail closed instead of emitting a potentially post-kickoff forecast.
                    results += AutomaticFixtureResult(
                        fixture, null, "缺少可核验的官方开赛时间，禁止生成赛前预测；时间接口诊断：" + SportteryOfficialApiSource.lastKickoffEnrichmentDiagnostic
                    )
                    return@forEach
                }
                val kickoffInstant = MatchTime.parseInstant(cutoff)
                    ?: error("官方比赛时间无法解析")
                val exactKickoff = hasExactKickoff(fixture.matchDate)
                if (!kickoffInstant.isAfter(java.time.Instant.now())) {
                    val reason = if (exactKickoff) {
                        "比赛已开赛或开赛时间已过，禁止生成赛前预测"
                    } else {
                        "官方只提供比赛日期，没有具体开赛时刻；比赛日期已到，无法确认是否已开赛"
                    }
                    results += AutomaticFixtureResult(fixture, null, reason)
                    return@forEach
                }
                // Team form must use the national team's matches across ALL
                // competitions, not only the current fixture's competition.
                // A country such as Germany may have recent friendlies, qualifiers
                // and Nations League games; restricting to 欧国联 can leave fewer
                // than five samples and suppress every prediction in a round.
                onProgress?.invoke("第${fixture.number}场：正在整理体彩历史赛果和球队名称…")
                val officialTeamRows = officialHistory.asSequence()
                    .filter { it.kickoff != null && it.homeGoals != null && it.awayGoals != null }
                    .map { row ->
                        fun resolvedHistoricalName(raw: String): String {
                            val alias = VerifiedTeamAliases.providerName(raw, VerifiedTeamAliases.bundled)
                            val normalized = raw.trim().lowercase()
                            return when {
                                normalized == fixture.homeTeam.trim().lowercase() ||
                                    alias.equals(homeAlias, ignoreCase = true) -> homeName
                                normalized == fixture.awayTeam.trim().lowercase() ||
                                    alias.equals(awayAlias, ignoreCase = true) -> awayName
                                else -> alias
                            }
                        }
                        val hName = resolvedHistoricalName(row.homeTeam)
                        val aName = resolvedHistoricalName(row.awayTeam)
                        OpenLigaMatch(
                            matchId = "${row.issue}_${row.matchNumber}".hashCode(),
                            dateTime = row.kickoff,
                            leagueName = row.league,
                            season = row.kickoff!!.take(4).toIntOrNull() ?: 2026,
                            homeTeam = hName,
                            awayTeam = aName,
                            homeTeamId = null,
                            awayTeamId = null,
                            finished = true,
                            homeGoals = row.homeGoals,
                            awayGoals = row.awayGoals
                        )
                    }.toList()
                val officialLeagueRows = officialTeamRows.filter {
                    it.leagueName.equals(fixture.competition, ignoreCase = true) ||
                        it.leagueName.equals(wantedLeague, ignoreCase = true)
                }
                val historySourceLabel = buildList {
                    if (csvHistory.isNotEmpty()) add("Open-Matchday多赛季")
                    if (bundledLeagueHistory.isNotEmpty()) add("用户提供历史数据库")
                    if (openLigaResolved != null) add("OpenLigaDB多赛季")
                    if (officialLeagueRows.isNotEmpty()) add("中国体彩网历史赛果")
                }.distinct().joinToString(" + ").ifBlank { "免费历史源" }
                val historyMatches = (matches + officialTeamRows).distinctBy {
                    "${it.dateTime}|${it.homeTeam.lowercase()}|${it.awayTeam.lowercase()}|${it.homeGoals}|${it.awayGoals}"
                }
                onProgress?.invoke("第${fixture.number}场：正在统计两队赛前近况…")
                val homeHistory = OpenLigaDbSource.summarizeTeam(
                    historyMatches, homeName, cutoff, maxMatches = 10, minMatches = 1
                )
                val awayHistory = OpenLigaDbSource.summarizeTeam(
                    historyMatches, awayName, cutoff, maxMatches = 10, minMatches = 1
                )
                if (homeHistory == null || awayHistory == null ||
                    homeHistory.matches < 5 || awayHistory.matches < 5
                ) {
                    val marketFallback = marketOnly(fixture)
                    val fallback = marketFallback ?: Sfc14ForecastEngine.predictWithSparseHistory(
                        issue = issue.issue,
                        matchNumber = fixture.number,
                        homeTeam = fixture.homeTeam,
                        awayTeam = fixture.awayTeam,
                        homeHistory = homeHistory,
                        awayHistory = awayHistory,
                        leagueAverageGoals = 1.35
                    )
                    forecastsByNumber[fixture.number] = fallback
                    if (exactKickoff && marketFallback != null) ForecastSnapshotStore.save(
                        snapshotFile, issue.issue, fixture, fallback,
                        kickoffOverride = cutoff, rawForecast = fallback
                    )
                    val dateNote = if (exactKickoff) "" else
                        "；官方仅提供比赛日期，无法核验具体开赛时刻，不保存赛前盲测快照"
                    val sampleNote = "主队有效样本${homeHistory?.matches ?: 0}场、客队有效样本${awayHistory?.matches ?: 0}场"
                    val detail = if (marketFallback != null) {
                        "样本不足5场，采用官方胜平负赔率去水基线；$sampleNote$dateNote"
                    } else {
                        "样本不足5场，采用联赛均值收缩先验；$sampleNote，低样本预测可信度较低$dateNote"
                    }
                    results += AutomaticFixtureResult(fixture, fallback, detail)
                    return@forEach
                }
                val priorMatches = historyMatches.filter {
                    it.finished && it.homeGoals != null && it.awayGoals != null &&
                        (it.leagueName.equals(fixture.competition, ignoreCase = true) ||
                            it.leagueName.equals(wantedLeague, ignoreCase = true)) &&
                        MatchTime.isStrictlyBefore(it.dateTime, cutoff)
                }
                val leagueAverage = if (priorMatches.size >= 10) {
                    priorMatches.sumOf { it.homeGoals!! + it.awayGoals!! }.toDouble() /
                        (2.0 * priorMatches.size)
                } else 1.35

                onProgress?.invoke("第${fixture.number}场：正在计算泊松、贝叶斯和赔率融合模型…")
                val modelForecast = Sfc14ForecastEngine.predictFromHistory(
                    issue = issue.issue,
                    matchNumber = fixture.number,
                    homeTeam = fixture.homeTeam,
                    awayTeam = fixture.awayTeam,
                    homeHistory = homeHistory.copy(teamName = fixture.homeTeam),
                    awayHistory = awayHistory.copy(teamName = fixture.awayTeam),
                    leagueAverageGoals = leagueAverage.coerceIn(0.7, 2.2)
                )
                // Resolve older outcomes before fitting weights; the current issue's
                // newly generated predictions are saved only after the fit is fixed.
                val activeCalibrationFit = calibrationFit
                val activeWeightFit = weightFit
                val components = Sfc14EnsembleEngine.componentProbabilities(
                    poisson = modelForecast,
                    homeHistory = homeHistory,
                    awayHistory = awayHistory,
                    leagueAverage = leagueAverage.coerceIn(0.7, 2.2),
                    historicalMatches = historyMatches,
                    cutoff = cutoff,
                    marketOdds = Triple(fixture.homeOdds, fixture.drawOdds, fixture.awayOdds)
                )
                val rawEnsembleForecast = Sfc14EnsembleEngine.combineComponents(
                    modelForecast, components, activeWeightFit.weights
                )
                val finalForecast = rawEnsembleForecast.calibrated(activeCalibrationFit)
                // Date-only official schedules can support a conservative
                // forecast for a future match date, but cannot prove exact
                // pre-kickoff capture time. Never write those as blind-test rows.
                if (exactKickoff) ForecastSnapshotStore.save(
                    snapshotFile, issue.issue, fixture, finalForecast,
                    components, kickoffOverride = cutoff, rawForecast = rawEnsembleForecast
                )
                forecastsByNumber[fixture.number] = finalForecast
                val modelNames = components.keys.mapNotNull { name ->
                    when (name) {
                        "poisson" -> "泊松"
                        "dixon_coles" -> "Dixon-Coles"
                        "bivariate_poisson" -> "双变量泊松"
                        "bayesian_attack_defence" -> "贝叶斯攻防"
                        "elo" -> "时间衰减Elo"
                        "shin_market" -> "Shin赔率去水"
                        "market_implied" -> "赔率归一化"
                        else -> null
                    }
                }
                val modelDescription = historySourceLabel + "；" +
                    (if (activeWeightFit.applied) "历史冻结样本学习权重融合"
                    else "初始等权融合（权重训练至少需要100场冻结预测）") +
                    "；实际参与模型：" + modelNames.joinToString(" + ") +
                    "；主队历史样本：" + homeHistory.matches + "场" +
                    "；客队历史样本：" + awayHistory.matches + "场" +
                    "；联赛历史样本：" + priorMatches.size + "场" +
                    "；权重训练样本：" + activeWeightFit.sampleCount +
                    "；平局校准样本：" + activeCalibrationFit.sampleCount +
                    (if (activeCalibrationFit.applied) "（已启用）" else "（样本不足，未启用）") +
                    (if (exactKickoff) "" else "；注意：官方仅提供比赛日期，未提供具体开赛时刻；本场不计入赛前盲测")
                results += AutomaticFixtureResult(
                    fixture, forecastsByNumber[fixture.number], modelDescription
                )
            } catch (error: Exception) {
                results += AutomaticFixtureResult(
                    fixture, null,
                    error.message ?: "自动数据处理失败"
                )
            }
        }

        val selection = if (forecastsByNumber.size == 14) {
            runCatching {
                Sfc14Selection.create(issue.fixtures.map { fixture ->
                    PredictedFixture(
                        fixture.number, fixture.homeTeam, fixture.awayTeam,
                        forecastsByNumber.getValue(fixture.number)
                    )
                })
            }.getOrNull()
        } else null

        val completedResults = results.map { item ->
            val forecast = forecastsByNumber[item.fixture.number]
            if (forecast != null) item.copy(forecast = forecast) else item
        }

        onProgress?.invoke("14场概率计算完成，正在生成14场与任选9单选方案…")
        return AutomaticSfc14Result(
            issue = issue.issue,
            fixtures = completedResults.sortedBy { it.fixture.number },
            selection = selection,
            dataSource = "已接入数据源（按场次覆盖情况选用）：中国竞彩网官方赛程/赔率/历史赛果 + OpenLigaDB + Open-Matchday免费历史赛果",
            backtest = ForecastSnapshotStore.evaluateFrozenRounds(snapshotFile)
        )
    }
}
