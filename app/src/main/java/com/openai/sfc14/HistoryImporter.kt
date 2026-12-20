package com.openai.sfc14

import java.time.Duration
import java.time.Instant

data class RejectedRound(val issue: String, val reasons: List<String>)

data class HistoryImportResult(
    val rounds: List<HistoricalRound>,
    val rejected: List<RejectedRound>,
    val totalRows: Int,
    val acceptedRows: Int
) {
    fun summary(): String = buildString {
        appendLine("历史导入：有效行${acceptedRows}/${totalRows}，可用期次${rounds.size}，拒绝期次${rejected.size}")
        rounds.forEach { r ->
            appendLine("  ✓ ${r.issue} 等级${r.grade.name} 冻结${r.freezeUtc}")
        }
        rejected.forEach { r ->
            appendLine("  ✗ ${r.issue}：${r.reasons.joinToString("；")}")
        }
    }
}

/**
 * v0.6 historical round importer.
 *
 * Expected CSV header (column order does not matter):
 *   issue, match_no, league, home_team, away_team,
 *   kickoff_at, captured_at, actual,
 *   home_goals, away_goals, market_home, market_draw, market_away
 *
 * `captured_at` is the moment the historical prediction/odds snapshot was
 * frozen. Rows whose capture time is not strictly before kickoff are rejected —
 * this is the core anti-leakage gate.
 *
 * Result is only usable for strict backtests when every fixture in the round
 * is present, unique, and at least trust grade B.
 */
object HistoryImporter {

    private val required = setOf(
        "issue", "match_no", "league", "home_team", "away_team",
        "kickoff_at", "captured_at", "actual"
    )

    fun importCsv(rawText: String): HistoryImportResult {
        val lines = rawText.split("\n").map { it.trim().removeSuffix("\r") }
        require(lines.size >= 2) { "CSV必须包含表头和至少一行数据" }

        val header = CsvParser.parseLine(lines.first()).map { it.trim().lowercase() }
        require(required.all { it in header }) {
            val missing = required.filter { it !in header }
            "CSV缺少必需列：${missing.joinToString(",")}"
        }
        val colIndex = header.withIndex().associate { it.value to it.index }

        data class RawRow(
            val rowNo: Int,
            val issue: String,
            val matchNo: Int,
            val league: String,
            val home: String,
            val away: String,
            val kickoff: String,
            val captured: String,
            val actual: String,
            val homeGoals: Int?,
            val awayGoals: Int?,
            val mh: Double?,
            val md: Double?,
            val ma: Double?,
            val problem: String? = null
        )

        val rows = mutableListOf<RawRow>()
        lines.drop(1).filter { it.isNotBlank() }.forEachIndexed { idx, line ->
            val rowNo = idx + 2
            val c = CsvParser.parseLine(line)
            fun col(name: String): String {
                val i = colIndex[name] ?: return ""
                return c.getOrElse(i) { "" }.trim()
            }
            val issue = col("issue")
            val matchNo = col("match_no").toIntOrNull()
            val problem = when {
                issue.isBlank() -> "第${rowNo}行期号为空"
                matchNo == null || matchNo !in 1..14 -> "第${rowNo}行场次号无效"
                col("home_team").isBlank() || col("away_team").isBlank() -> "第${rowNo}行主客队为空"
                col("kickoff_at").isBlank() -> "第${rowNo}行缺少开赛时间"
                col("captured_at").isBlank() -> "第${rowNo}行缺少冻结时间"
                col("actual") !in setOf("3", "1", "0") -> "第${rowNo}行赛果必须为3/1/0"
                else -> null
            }
            val mh = col("market_home").toDoubleOrNull()
            val md = col("market_draw").toDoubleOrNull()
            val ma = col("market_away").toDoubleOrNull()
            val marketProblem = when {
                mh != null && mh <= 1.0 -> "第${rowNo}行主胜赔率无效"
                md != null && md <= 1.0 -> "第${rowNo}行平局赔率无效"
                ma != null && ma <= 1.0 -> "第${rowNo}行客胜赔率无效"
                else -> null
            }

            rows += RawRow(
                rowNo = rowNo,
                issue = issue,
                matchNo = matchNo ?: 0,
                league = col("league"),
                home = col("home_team"),
                away = col("away_team"),
                kickoff = col("kickoff_at"),
                captured = col("captured_at"),
                actual = col("actual"),
                homeGoals = col("home_goals").toIntOrNull(),
                awayGoals = col("away_goals").toIntOrNull(),
                mh = mh, md = md, ma = ma,
                problem = problem ?: marketProblem
            )
        }

        require(rows.isNotEmpty()) { "CSV没有数据行" }

        val accepted = mutableListOf<HistoricalRound>()
        val rejected = mutableListOf<RejectedRound>()

        rows.filter { it.issue.isNotBlank() }.groupBy { it.issue }.forEach { (issue, group) ->
            val reasons = mutableListOf<String>()
            group.mapNotNull { it.problem }.forEach { reasons += it }
            if (group.size != 14) reasons += "期次只包含${group.size}场，必须14场"
            if (group.map { it.matchNo }.toSet().size != group.size) reasons += "存在重复场次号"
            if (group.map { it.matchNo }.sorted() != (1..14).toList()) reasons += "场次号必须完整覆盖1至14"

            if (reasons.isEmpty()) {
                val timings = group.map { r ->
                    val kickoff = runCatching { Instant.parse(r.kickoff) }.getOrNull()
                    val captured = runCatching { Instant.parse(r.captured) }.getOrNull()
                    when {
                        kickoff == null -> reasons += "第${r.rowNo}行开赛时间无法解析"
                        captured == null -> reasons += "第${r.rowNo}行冻结时间无法解析"
                        else -> Triple(r, kickoff, captured)
                    }
                }
                if (reasons.isEmpty()) {
                    val parsed = timings.filterIsInstance<Triple<RawRow, Instant, Instant>>()
                    parsed.forEach { (r, kickoff, captured) ->
                        val lead = Duration.between(captured, kickoff)
                        if (lead.compareTo(Duration.ZERO) <= 0) {
                            reasons += "第${r.rowNo}行冻结时间不早于开赛时间（疑似赛后数据）"
                        }
                    }
                    if (reasons.isEmpty()) {
                        val grade = if (parsed.all { (r, _, _) ->
                                r.kickoff.endsWith("Z") && r.captured.endsWith("Z")
                            }) TrustGrade.A else TrustGrade.B
                        val freeze = parsed.minOf { it.third }.toString()
                        val matches = group.sortedBy { it.matchNo }.map { r ->
                            RoundMatch(
                                matchNo = r.matchNo,
                                league = r.league,
                                homeTeam = r.home,
                                awayTeam = r.away,
                                kickoffUtc = r.kickoff,
                                actual = r.actual,
                                homeGoals = r.homeGoals,
                                awayGoals = r.awayGoals,
                                marketHome = r.mh,
                                marketDraw = r.md,
                                marketAway = r.ma
                            )
                        }
                        accepted += HistoricalRound(issue, freeze, matches, grade)
                    }
                }
            }

            if (reasons.isNotEmpty()) rejected += RejectedRound(issue, reasons.distinct())
        }

        val totalRows = rows.size
        val acceptedRows = accepted.sumOf { it.matches.size }
        return HistoryImportResult(accepted, rejected, totalRows, acceptedRows)
    }

    /** CSV template header for documentation and the sample file. */
    fun templateHeader(): String =
        "issue,match_no,league,home_team,away_team,kickoff_at,captured_at,actual,home_goals,away_goals,market_home,market_draw,market_away"
}
