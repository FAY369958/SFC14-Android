package com.sfc14.app

/**
 * Transparent, non-predictive coverage result for one official SFC14 fixture.
 * A team pair is only considered matched when both clubs resolve uniquely
 * inside the same provider league-season. Date-only official notices are not
 * treated as a kickoff timestamp and therefore cannot enter a pre-match model.
 */
enum class FixtureCoverageStatus {
    NOT_FOUND,
    AMBIGUOUS,
    MATCHED_BUT_DATE_ONLY,
    MATCHED_WITH_KICKOFF
}

data class FixtureCoverage(
    val issue: String,
    val matchNumber: Int,
    val homeTeam: String,
    val awayTeam: String,
    val status: FixtureCoverageStatus,
    val providerLeague: String? = null,
    val detail: String
)

object Sfc14CoverageChecker {
    private val timestampPattern = Regex("^20\\d{2}-\\d{2}-\\d{2}[T ]\\d{2}:\\d{2}(:\\d{2})?.*$")

    fun check(
        fixture: OfficialSfcFixture,
        catalogues: List<LeagueTeamCatalogue>
    ): FixtureCoverage {
        val resolution = OpenLigaFixtureResolver.resolve(
            catalogues, fixture.homeTeam, fixture.awayTeam
        )
        return when (resolution) {
            FixtureLeagueResolution.NotFound -> FixtureCoverage(
                fixture.issue, fixture.number, fixture.homeTeam, fixture.awayTeam,
                FixtureCoverageStatus.NOT_FOUND,
                detail = "免费数据源中未找到两队在同一联赛赛季的精确名称匹配"
            )
            is FixtureLeagueResolution.Ambiguous -> FixtureCoverage(
                fixture.issue, fixture.number, fixture.homeTeam, fixture.awayTeam,
                FixtureCoverageStatus.AMBIGUOUS,
                detail = "两队组合匹配到多个联赛赛季，不能自动猜测"
            )
            is FixtureLeagueResolution.Unique -> {
                val league = resolution.match.league
                val hasKickoff = timestampPattern.matches(fixture.matchDate.trim())
                FixtureCoverage(
                    fixture.issue, fixture.number, fixture.homeTeam, fixture.awayTeam,
                    if (hasKickoff) FixtureCoverageStatus.MATCHED_WITH_KICKOFF
                    else FixtureCoverageStatus.MATCHED_BUT_DATE_ONLY,
                    providerLeague = "${league.name} (${league.shortcut} ${league.season})",
                    detail = if (hasKickoff)
                        "球队与联赛唯一匹配，公告含开赛时间；仍需检查赛前历史样本是否充足"
                    else
                        "球队与联赛唯一匹配，但官方公告只有比赛日期，没有准确开赛时间；暂不允许生成赛前概率"
                )
            }
        }
    }

    fun checkIssue(
        issue: OfficialSfcIssue,
        catalogues: List<LeagueTeamCatalogue>
    ): List<FixtureCoverage> {
        require(issue.fixtures.size == 14 && issue.fixtures.all { it.issue == issue.issue }) {
            "覆盖检查只接受同一期完整14场"
        }
        return issue.fixtures.sortedBy { it.number }.map { check(it, catalogues) }
    }
}
