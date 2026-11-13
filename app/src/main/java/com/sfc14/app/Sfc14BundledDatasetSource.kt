package com.sfc14.app

import org.json.JSONObject
import java.io.File

/**
 * Reads the user-supplied historical match archive. Final scores and dates
 * are imported; archived odds/closing prices are intentionally ignored.
 */
object Sfc14BundledDatasetSource {
    fun read(file: File): List<OpenLigaMatch> {
        if (!file.isFile || file.length() <= 0L) return emptyList()
        return buildList {
            file.bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.forEachIndexed { index, line ->
                    if (line.isBlank()) return@forEachIndexed
                    runCatching {
                        val row = JSONObject(line)
                        val date = row.optString("date").take(10)
                        val home = row.optString("home").trim()
                        val away = row.optString("away").trim()
                        val league = row.optString("league").trim()
                        val score = row.optString("score").trim()
                        val parts = Regex("^(\\d{1,2})[:：-](\\d{1,2})$").matchEntire(score)
                            ?: return@runCatching
                        val homeGoals = parts.groupValues[1].toInt()
                        val awayGoals = parts.groupValues[2].toInt()
                        if (!date.matches(Regex("20\\d{2}-\\d{2}-\\d{2}")) ||
                            home.isBlank() || away.isBlank() || league.isBlank() ||
                            homeGoals !in 0..20 || awayGoals !in 0..20
                        ) return@runCatching
                        add(OpenLigaMatch(
                            matchId = (row.optString("fid").ifBlank { "$date-$index" }).hashCode(),
                            dateTime = date,
                            leagueName = league,
                            season = date.take(4).toIntOrNull() ?: 2026,
                            homeTeam = VerifiedTeamAliases.providerName(home, VerifiedTeamAliases.bundled),
                            awayTeam = VerifiedTeamAliases.providerName(away, VerifiedTeamAliases.bundled),
                            homeTeamId = null,
                            awayTeamId = null,
                            finished = true,
                            homeGoals = homeGoals,
                            awayGoals = awayGoals
                        ))
                    }
                }
            }
        }.distinctBy {
            "${it.dateTime}|${it.leagueName}|${it.homeTeam.lowercase()}|${it.awayTeam.lowercase()}"
        }
    }
}
